package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D12 implementation of the vanilla {@link GpuDeviceBackend} factory.
 *
 * P2 scope: every resource-creating method (texture / buffer / sampler /
 * texture view) creates real D3D12 resources through dx12_mc.dll. The render
 * pipeline methods (surface / command encoder / pipeline / query pool) are
 * stubbed and arrive in P3+.
 */
@Environment(EnvType.CLIENT)
public class Dx12Device implements GpuDeviceBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    /** P15 诊断：标记 DX12 后端是否已成功初始化。 */
    private static volatile boolean initialized = false;
    public static boolean isInitialized() { return initialized; }

    /** P38 诊断：捕获 "Lightmap" 标签的 16×16 纹理（世界 + UI 光照贴图），供 submit() 后读回验证内容与朝向。 */
    private static volatile long debugLightmapHandle = 0L;
    public static long getDebugLightmapHandle() { return debugLightmapHandle; }

    /** P38 诊断：lightmap dump 帧计数器和状态。 */
    private static int dx12DebugLightmapTick = 0;
    private static int dx12DebugLightmapDumps = 0;
    private static final int MAX_LIGHTMAP_DUMPS = 5;
    private static final int LIGHTMAP_DUMP_INTERVAL = 120;

    /** P38 诊断：每帧 submit 后读回 lightmap 纹理并 dump 到文件。 */
    public static void dumpDebugLightmap() {
        long h = debugLightmapHandle;
        if (h == 0L) return;
        dx12DebugLightmapTick++;
        if (dx12DebugLightmapTick % LIGHTMAP_DUMP_INTERVAL == 0
            && dx12DebugLightmapDumps < MAX_LIGHTMAP_DUMPS) {
            dx12DebugLightmapDumps++;
            System.err.println("[dx12-java] P38 dump lightmap at tick="
                + dx12DebugLightmapTick + " handle=0x"
                + Long.toHexString(h));
            System.err.flush();
            Dx12Native.dx12DumpTextureToFile(h, "lightmap_tick" + dx12DebugLightmapTick);
        }
    }
    private final DeviceInfo deviceInfo;
    private long timestampCtx;

    // 官方 VulkanDevice 构造时创建一次共享 CommandEncoder，createCommandEncoder()
    // 每次返回同一实例（blit 与 submit 用同一 encoder，整帧命令一次提交）。
    // 之前每次 new 一个独立 CommandContext：绘制指令记在 A、帧末 submit 却提交
    // 新建的空 ctx B → GPU 每帧执行空命令列表 → backbuffer 呈现未初始化垃圾
    // （疯狂闪烁）。改为懒加载共享单例复现官方语义。
    private @Nullable Dx12CommandEncoderBackend sharedCommandEncoder;

    /**
     * 当前设备的共享编码器静态引用：供光影包渲染器等旁路录制方在
     * {@code RenderSystem.getDevice().createCommandEncoder()} 只暴露包装类时取到
     * 真正的 backend（原生 ctx 句柄）。
     */
    private static volatile @Nullable Dx12CommandEncoderBackend sharedEncoder;

    public static @Nullable Dx12CommandEncoderBackend sharedEncoder() {
        return sharedEncoder;
    }

    // P4: pipeline + shader caches（镜像官方 VulkanDevice）
    /**
     * P31：flipY 变体管线缓存（GUI 离屏 pass 专用，避免与主世界实体管线共享）。
     * 注意：键是值语义的 {@link FlipYKey}（每次调用都会新建实例），必须用 HashMap
     * 按 equals/hashCode 查找；若误用 IdentityHashMap 则按 `==` 比较，永远 miss
     * → flipY 管线每帧重编译（spvc + HLSL dump + D3DCompile），是低帧率主因。
     */
    @Nullable
    private Dx12ShaderCompiler glslCompiler;
    /** 默认 ShaderSource（createDevice 传入的官方 shader 管理器）；precompile/getOrCompilePipeline 用。 */
    @Nullable
    private final ShaderSource defaultShaderSource;

    public Dx12Device() {
        String probe = Dx12Native.dx12CreateDevice();
        LOGGER.info("[dx12] Device probe + resource self-test: {}", probe);
        LOGGER.info("[dx12] Capabilities: {}", Dx12Native.dx12GetCapabilities());
        // P67：DXR 冒烟测试——验证 BLAS/TLAS/RTPSO/DispatchRays/readback 全链路。
        LOGGER.info("[dx12] {}", Dx12Native.dx12RunDxrSmokeTest());
        long frequency = Dx12Native.dx12GetTimestampFrequency();
        if (frequency == 0) {
            LOGGER.warn("[dx12] GetTimestampFrequency returned 0; timestampPeriod=1.0");
        }
        this.deviceInfo = buildDeviceInfo(parseAdapterName(probe), frequency);
        // P33：启动独立渲染线程（异步流水线：渲染线程负责 acquire/present/fence-wait，
        // 主线程负责命令录制）。在 createCommandEncoder 之前初始化，确保渲染线程已就绪。
        Dx12Native.dx12InitAsyncRenderer(1);
        // P33：初始化 CPU/GPU 并行录制上下文（分区描述符堆 + bundle 池 + worker 池）。
        // 失败会自动退回单线程录制，不影响功能。
        Dx12AsyncContext.init();
        initialized = true;
    }

    // -----------------------------------------------------------------------
    // P2: real D3D12 resources
    // -----------------------------------------------------------------------

    @Override
    public GpuSampler createSampler(AddressMode addressModeU, AddressMode addressModeV,
        FilterMode minFilter, FilterMode magFilter, int maxAnisotropy, OptionalDouble maxLod) {
        return new Dx12GpuSampler(addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
    }

    @Override
    public GpuTexture createTexture(@Nullable Supplier<String> label, int usage,
        GpuFormat format, int width, int height, int depthOrLayers, int mipLevels) {
        String name = label == null ? "" : label.get();
        return captureDebugLightmap(new Dx12GpuTexture(usage, name, format, width, height,
            depthOrLayers, mipLevels), name, width, height);
    }

    @Override
    public GpuTexture createTexture(@Nullable String label, int usage,
        GpuFormat format, int width, int height, int depthOrLayers, int mipLevels) {
        String name = label == null ? "" : label;
        return captureDebugLightmap(new Dx12GpuTexture(usage, name, format, width, height,
            depthOrLayers, mipLevels), name, width, height);
    }

    /** P38 诊断：Lightmap 类创建的两张 16×16 光照纹理（世界 + UI）都打 "Lightmap" 标签；捕获第一张。 */
    private static GpuTexture captureDebugLightmap(Dx12GpuTexture tex, String name,
        int width, int height) {
        if (debugLightmapHandle == 0L && "Lightmap".equals(name)
            && width == 16 && height == 16) {
            debugLightmapHandle = tex.handle();
            System.err.println("[dx12-java] P38 capture Lightmap texture handle=0x"
                + Long.toHexString(debugLightmapHandle) + " usage=" + tex.usage());
            System.err.flush();
        }
        return tex;
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture) {
        return this.createTextureView(texture, 0, texture.getMipLevels());
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        return new Dx12GpuTextureView(texture, baseMipLevel, mipLevels);
    }

    @Override
    public GpuBuffer createBuffer(@Nullable Supplier<String> label, int usage, long size) {
        return new Dx12GpuBuffer(usage, size);
    }

    @Override
    public GpuBuffer createBuffer(@Nullable Supplier<String> label, int usage,
        ByteBuffer data) {
        // Mirror of the official VulkanDevice.createBuffer(data): allocate a buffer
        // with COPY_DST and upload the data through the command encoder.
        GpuBuffer buffer = this.createBuffer(label, usage | GpuBuffer.USAGE_COPY_DST, data.remaining());
        Dx12CommandEncoderBackend encoder = new Dx12CommandEncoderBackend();
        try {
            encoder.writeToBuffer(buffer.slice(), data);
            encoder.submit();
        } finally {
            encoder.close();
        }
        return buffer;
    }

    // -----------------------------------------------------------------------
    // P3+: stubbed until the render layer lands
    // -----------------------------------------------------------------------

    @Override
    public GpuSurfaceBackend createSurface(long windowHandle, BooleanSupplier vsyncSupplier) {
        long props = SDLVideo.SDL_GetWindowProperties(windowHandle);
        long hwnd = SDLProperties.SDL_GetPointerProperty(props, SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L);
        if (hwnd == 0) {
            throw new IllegalStateException("SDL returned no Win32 HWND for window " + windowHandle);
        }
        return new Dx12GpuSurface(hwnd);
    }

    @Override
    public CommandEncoderBackend createCommandEncoder() {
        // 共享单例：全帧 blit/绘制/submit 落同一 CommandContext（官方语义）。
        Dx12CommandEncoderBackend encoder = this.sharedCommandEncoder;
        if (encoder == null) {
            encoder = new Dx12CommandEncoderBackend(this);
            this.sharedCommandEncoder = encoder;
            sharedEncoder = encoder;
        }
        return encoder;
    }

    /** P31：管线+flipY 的组合缓存键。 */
    /** Pipelines are owned by the game's frontend now; kept for API compatibility. */
    public void clearPipelineCache() {
    }

    @Override
    public GpuQueryPool createTimestampQueryPool(int size) {
        return new Dx12GpuQueryPool(size);
    }

    @Override
    public long getTimestampCalibrationOffset() {
        return 0L;
    }

    public long getTimestampNow() {
        // The native call needs a command context; keep one lazily for timestamps.
        if (this.timestampCtx == 0) {
            this.timestampCtx = Dx12Native.dx12CreateCommandEncoder();
            if (this.timestampCtx == 0) {
                throw new IllegalStateException("dx12CreateCommandEncoder returned a null handle");
            }
        }
        return Dx12Native.dx12GetTimestampNow(this.timestampCtx);
    }

    @Override
    public List<String> getLastDebugMessages() {
        return List.of();
    }

    @Override
    public boolean isDebuggingEnabled() {
        return false;
    }

    @Override
    public DeviceInfo getDeviceInfo() {
        return this.deviceInfo;
    }

    @Override
    public void close() {
        // P12b 诊断：看门狗线程——若 close() 5 秒未完成，dump 全部线程栈到
        // %TEMP%\dx12-java.log（System.err 在 Worker shutdown 后不再写入
        // debug.log，卡死时只有独立文件能看到渲染线程卡在哪一行）。
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(5000);
            } catch (InterruptedException e) {
                return;
            }
            StringBuilder sb = new StringBuilder("[dx12-java] WATCHDOG: device.close() hung >5s\n");
            for (Map.Entry<Thread, StackTraceElement[]> en : Thread.getAllStackTraces().entrySet()) {
                Thread t = en.getKey();
                sb.append("Thread ").append(t.getName()).append(" [").append(t.getState()).append("]\n");
                for (StackTraceElement el : en.getValue()) {
                    sb.append("    at ").append(el).append('\n');
                }
            }
            appendJavaLog(sb.toString());
        }, "dx12-close-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        appendJavaLog("device.close: begin");
        // 镜像官方 VulkanDevice.close()：先销毁共享 encoder 再清管线缓存。
        // 注意：encoder.close() 对共享 encoder 不调用 dx12DestroyCommandEncoder
        // （避免 CubeMap.render() 内部 close 时意外销毁 ctx），此处显式销毁。
        Dx12CommandEncoderBackend encoder = this.sharedCommandEncoder;
        if (encoder != null) {
            encoder.close();
            Dx12Native.dx12DestroyCommandEncoder(encoder.nativeHandle());
            this.sharedCommandEncoder = null;
            sharedEncoder = null;
        }
        appendJavaLog("device.close: after sharedEncoder.close");
        // P33：先停 worker 池并销毁 bundle/描述符 native 资源，再销毁渲染线程。
        Dx12AsyncContext.shutdown();
        appendJavaLog("device.close: after asyncContext.shutdown");
        // P33：销毁独立渲染线程。
        Dx12Native.dx12DestroyAsyncRenderer();
        appendJavaLog("device.close: done");
        watchdog.interrupt();
    }

    /** P12b：关闭流程日志双写（System.err -> debug.log + 文件 %TEMP%\dx12-java.log）。 */
    private static void appendJavaLog(String msg) {
        System.err.println("[dx12-java] " + msg);
        System.err.flush();
        try {
            String path = System.getProperty("java.io.tmpdir");
            if (path == null) path = ".";
            java.io.FileWriter fw = new java.io.FileWriter(path + "\\dx12-java.log", true);
            fw.write("[dx12-java] " + msg + "\n");
            fw.close();
        } catch (Exception ignored) {
        }
    }

    // -----------------------------------------------------------------------
    // P4: pipeline + shader compilation（镜像官方 VulkanDevice）
    // -----------------------------------------------------------------------

    /**
     * 编译一条管线：取顶点/片元 shader（缓存）-> GLSL 编译 -> HLSL -> 打包
     * desc -> 原生层 D3DCompile + root signature + 双 PSO。任何失败都返回
     * handle=0 的无效管线（isValid()==false），镜像官方 compilePipeline。
     *
     * @param flipY P31：true 时注入 shader Y-flip + 关闭背面剔除（GUI 离屏 pass 专用）。
     */
    @Override
    public BackendRenderPipeline.Pending compilePipeline(BackendRenderPipeline.CreateInfo info) {
        final String name = info.name();
        try {
            SpvModule vs = null;
            SpvModule fs = null;
            for (BackendRenderPipeline.CreateInfo.Shader shader : info.shaders()) {
                if (shader.module().type() == ShaderType.VERTEX) {
                    vs = shader.module();
                } else {
                    fs = shader.module();
                }
            }
            if (vs == null || fs == null) {
                throw new ShaderCompileException("pipeline " + name + " needs a vertex and a fragment shader");
            }

            // The game already assigned a dense binding number per uniform name.
            // Put everything in descriptor set 0 so HLSL registers equal the binding numbers.
            Map<String, BindGroupLayout.UniformDescription> uniformsByName = new HashMap<>();
            for (BindGroupLayout.UniformDescription u : info.uniforms()) {
                uniformsByName.put(u.name(), u);
            }
            Map<Integer, Dx12BindGroupEntry> byBinding = new java.util.TreeMap<>();
            for (SpvModule module : List.of(vs, fs)) {
                for (SpvModule.Reflection.Descriptor d : module.reflect().descriptors()) {
                    d.descriptorSetIndex(0);
                    BindGroupLayout.UniformDescription u = uniformsByName.get(d.name());
                    Dx12BindGroupEntry.Type type;
                    GpuFormat texelFormat = null;
                    if (u != null) {
                        switch (u.type()) {
                            case UNIFORM_BUFFER -> type = Dx12BindGroupEntry.Type.UNIFORM_BUFFER;
                            case TEXEL_BUFFER -> {
                                type = Dx12BindGroupEntry.Type.TEXEL_BUFFER;
                                texelFormat = u.gpuFormat();
                            }
                            default -> type = Dx12BindGroupEntry.Type.SAMPLED_IMAGE;
                        }
                    } else {
                        type = d.type().dimensions() == 5
                            ? Dx12BindGroupEntry.Type.TEXEL_BUFFER : Dx12BindGroupEntry.Type.SAMPLED_IMAGE;
                    }
                    byBinding.putIfAbsent(d.binding(), new Dx12BindGroupEntry(type, d.name(), texelFormat));
                }
            }
            List<Dx12BindGroupEntry> entries = new ArrayList<>();
            for (int i = 0; i < byBinding.size(); i++) {
                Dx12BindGroupEntry e = byBinding.get(i);
                if (e == null) {
                    throw new ShaderCompileException("pipeline " + name + " has non-dense bindings: " + byBinding.keySet());
                }
                entries.add(e);
            }
            if (info.pushConstantsSize() > 0) {
                LOGGER.warn("[dx12] pipeline {} uses push constants ({} bytes); not supported yet", name,
                    info.pushConstantsSize());
            }

            // Vertex input layout
            int maxSlot = -1;
            for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : info.vertexBuffers()) {
                maxSlot = Math.max(maxSlot, vb.bufferSlot());
            }
            int[] strides = new int[maxSlot + 1];
            int[] stepRates = new int[maxSlot + 1];
            for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : info.vertexBuffers()) {
                strides[vb.bufferSlot()] = vb.stride();
                stepRates[vb.bufferSlot()] = vb.stepRate();
            }
            List<BackendRenderPipeline.CreateInfo.AttribBinding> attribs = new ArrayList<>(info.attribBindings());
            attribs.sort(Comparator.comparingInt(BackendRenderPipeline.CreateInfo.AttribBinding::location));
            List<int[]> inputElements = new ArrayList<>();
            List<String> semantics = new ArrayList<>();
            for (BackendRenderPipeline.CreateInfo.AttribBinding a : attribs) {
                int slot = a.bufferSlot();
                inputElements.add(new int[] {a.location(), slot, a.format().ordinal(), a.offset(),
                    strides[slot], stepRates[slot]});
                semantics.add(a.location() == 0 ? "POSITION" : "TEXCOORD" + (a.location() - 1));
            }

            final Dx12CompiledShader raw = Dx12ShaderCompiler.compileRaw(name, vs.spv(), fs.spv());
            final Dx12CompiledShader normal = Dx12ShaderCompiler.finish(name, raw, false);
            final boolean hasDepth = info.depthStencilState() != null;
            final List<Dx12BindGroupEntry> bindings = List.copyOf(entries);
            final long normalHandle = createNativePipeline(name, normal, info, inputElements, semantics, bindings, false);
            if (normalHandle == 0) {
                LOGGER.error("[dx12] {} COMPILE FAILED (native)", name);
            } else {
                LOGGER.info("[dx12] {} COMPILE OK", name);
            }
            final Dx12CompiledRenderPipeline pipeline = new Dx12CompiledRenderPipeline(name, normalHandle,
                () -> createNativePipeline(name, Dx12ShaderCompiler.finish(name, raw, true), info,
                    inputElements, semantics, bindings, true),
                bindings, strides, hasDepth);
            return () -> pipeline;
        } catch (ShaderCompileException | RuntimeException e) {
            LOGGER.error("[dx12] {} COMPILE FAILED: {}", name, e.toString());
            final Dx12CompiledRenderPipeline invalid = new Dx12CompiledRenderPipeline(name, 0L, () -> 0L,
                List.of(), new int[0], false);
            return () -> invalid;
        }
    }

    private static long createNativePipeline(String name, Dx12CompiledShader compiled,
        BackendRenderPipeline.CreateInfo info, List<int[]> inputElements, List<String> semantics,
        List<Dx12BindGroupEntry> entries, boolean flipY) {
        try {
            ByteBuffer desc = buildNativeDesc(name, compiled, info, inputElements, semantics, entries, flipY);
            return Dx12Native.dx12CreateGraphicsPipeline(desc);
        } catch (RuntimeException e) {
            LOGGER.error("[dx12] {} native pipeline creation failed (flipY={}): {}", name, flipY, e.toString());
            return 0L;
        }
    }

    private static ByteBuffer buildNativeDesc(String loc, Dx12CompiledShader compiled,
        BackendRenderPipeline.CreateInfo info, List<int[]> inputElements, List<String> semanticNames,
        List<Dx12BindGroupEntry> entries, boolean flipY) {
        byte[] vsBytes = compiled.vertexHlsl().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] psBytes = compiled.fragmentHlsl().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        List<ColorTargetState> colorTargets = info.colorTargetStates();
        int colorCount = colorTargets == null ? 0 : colorTargets.size();
        DepthStencilState depthState = info.depthStencilState();
        boolean hasDepth = depthState != null;

        int semanticCount = semanticNames.size();
        int semanticTotalBytes = 0;
        for (String sn : semanticNames) {
            semanticTotalBytes += sn.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }

        int size = 4 + vsBytes.length + 4 + psBytes.length;
        size += 4 + colorCount * 12;
        size += 1 + (hasDepth ? (4 + 2) : 0);
        size += 4 + 1 + 4;
        size += 4 + inputElements.size() * (4 * 6);
        size += 4 + semanticCount * 4 + semanticTotalBytes;
        size += 4 + entries.size() * 2;

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vsBytes.length);
        desc.put(vsBytes);
        desc.putInt(psBytes.length);
        desc.put(psBytes);

        desc.putInt(colorCount);
        for (int i = 0; i < colorCount; i++) {
            writeColorTarget(desc, colorTargets.get(i));
        }

        desc.put((byte) (hasDepth ? 1 : 0));
        if (hasDepth) {
            DepthStencilState dss = depthState;
            if (flipY && (loc.contains("/item_cutout") || loc.contains("/item_translucent"))
                    && dss.depthTest() == CompareOp.NEVER_PASS) {
                dss = new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, dss.writeDepth());
            }
            writeDepthState(desc, dss);
        }

        boolean cull = info.cull();
        if (loc.contains("animate_sprite") || flipY) {
            cull = false;
        }
        desc.putInt(info.primitiveTopology().ordinal());
        desc.put((byte) (cull ? 1 : 0));
        desc.putInt(info.polygonMode().ordinal());

        desc.putInt(inputElements.size());
        for (int[] element : inputElements) {
            for (int v : element) {
                desc.putInt(v);
            }
        }

        desc.putInt(semanticCount);
        for (String sn : semanticNames) {
            byte[] snBytes = sn.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            desc.putInt(snBytes.length);
            desc.put(snBytes);
        }

        desc.putInt(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            byte type = switch (entries.get(i).type()) {
                case UNIFORM_BUFFER -> 0;
                case SAMPLED_IMAGE -> 1;
                case TEXEL_BUFFER -> 2;
            };
            desc.put(type);
            desc.put((byte) i);
        }
        desc.flip();
        return desc;
    }

    private static void writeColorTarget(ByteBuffer desc, @Nullable ColorTargetState state) {
        if (state == null) {
            desc.putInt(-1);
            for (int i = 0; i < 8; i++) {
                desc.put((byte) 0);
            }
            return;
        }
        desc.putInt(state.format().ordinal());
        desc.put((byte) state.writeMask());
        desc.put((byte) (state.blendFunction().isPresent() ? 1 : 0));
        if (state.blendFunction().isPresent()) {
            BlendFunction blend = state.blendFunction().get();
            desc.put((byte) blend.color().sourceFactor().ordinal());
            desc.put((byte) blend.color().destFactor().ordinal());
            desc.put((byte) blend.color().op().ordinal());
            desc.put((byte) blend.alpha().sourceFactor().ordinal());
            desc.put((byte) blend.alpha().destFactor().ordinal());
            desc.put((byte) blend.alpha().op().ordinal());
        } else {
            for (int i = 0; i < 6; i++) {
                desc.put((byte) 0);
            }
        }
    }

    private static void writeDepthState(ByteBuffer desc, DepthStencilState state) {
        desc.putInt(GpuFormat.D32_FLOAT.ordinal());
        desc.put((byte) (state.writeDepth() ? 1 : 0));
        desc.put((byte) state.depthTest().ordinal());
    }

    private static String parseAdapterName(String probe) {
        if (probe == null || probe.isBlank()) {
            return "D3D12 adapter";
        }
        int sep = probe.indexOf(" (");
        return sep < 0 ? probe : probe.substring(0, sep);
    }

    private static DeviceInfo buildDeviceInfo(String adapterName, long timestampFrequency) {
        float timestampPeriod = timestampFrequency > 0 ? 1.0f / (float) timestampFrequency : 1.0f;
        return new DeviceInfo(
            adapterName,  // name
            "D3D12",      // vendorName
            "D3D12 driver",  // driverInfo
            true,         // isZZeroToOne: D3D12 NDC depth is 0..1
            "DX12",       // backendName
            timestampPeriod,
            new DeviceLimits(16, 256, 16384, Long.MAX_VALUE, 4096, 8, 4096),
            new DeviceFeatures(true, false, true, false, false, true, true, false),
            Set.of(),
            new HintsAndWorkarounds(false, false, false, false),
            DeviceType.DISCRETE  // heuristic; refine via DXGI adapter info
        );
    }
}
