package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.xgdt.dx12.config.Dx12Config;
import java.nio.ByteBuffer;
import java.util.OptionalDouble;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.lwjgl.sdl.SDLVideo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Direct3D 12 {@link GpuBackend} implementation for Minecraft 26.3.
 *
 * <p>The game creates the SDL window through {@link #createWindow} (no OpenGL/Vulkan flags
 * needed for D3D12) and then asks for a device. The returned device is the game's own
 * {@link FrontendGpuDevice} wrapping our {@link Dx12Device} backend.
 */
@Environment(EnvType.CLIENT)
public class Dx12Backend implements GpuBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    @Override
    public String getName() {
        return "DX12";
    }

    @Override
    public void loadLibrary() throws BackendCreationException {
        if (!Dx12Native.isLoaded()) {
            throw new BackendCreationException("dx12_mc.dll could not be loaded",
                BackendCreationException.Reason.PLATFORM_ERROR);
        }
    }

    @Override
    public void unloadLibrary() {
    }

    @Override
    public long createWindow(String title, int width, int height, long flags) {
        return SDLVideo.SDL_CreateWindow(title, width, height, flags);
    }

    @Override
    public GpuDevice createDevice(GpuDebugOptions debugOptions) throws BackendCreationException {
        Dx12Device device = null;
        try {
            device = new Dx12Device();
            selfTestJavaResources(device);
            pushUpscaleParams();
            pushFrameGenParams();
            pushNgxConfig();
            pushDlssConfig();
            pushXessConfig();
            return new FrontendGpuDevice(device);
        } catch (Throwable t) {
            LOGGER.error("[dx12] D3D12 initialization failed", t);
            if (device != null) {
                try {
                    device.close();
                } catch (Throwable ignored) {
                }
            }
            throw new BackendCreationException("DX12 initialization failed: " + t,
                BackendCreationException.Reason.PLATFORM_ERROR);
        }
    }

    /**
     * 把配置中的上采样参数推送到原生 blit 管线。
     * 设备创建后调用一次；视频设置里改动时也可直接调用。
     */
    public static void pushUpscaleParams() {
        Dx12Config cfg = Dx12Config.getInstance();
        Dx12Native.dx12SetUpscaleParams(cfg.getUpscaleMode(), cfg.getUpscaleSharpness() / 100.0f);
    }

    /**
     * 把配置中的帧生成参数推送到原生渲染线程。
     * 设备创建后调用一次；视频设置里改动时也可直接调用。
     */
    public static void pushFrameGenParams() {
        Dx12Config cfg = Dx12Config.getInstance();
        // DLSS-G 开启时关闭自研插帧：两套帧生成同时 Present 会互相抢 back buffer。
        int mode = cfg.isCustomFrameGenActive() ? 1 : 0;
        Dx12Native.dx12SetFrameGenParams(mode, cfg.getFrameGenStrength() / 100.0f);
    }

    /**
     * 把 DLSS 超分/帧生成配置推送到原生侧。
     *
     * @return DLSS 超分是否可用（无 NVIDIA 显卡/驱动不支持时为 false）
     */
    public static boolean pushDlssConfig() {
        Dx12Config cfg = Dx12Config.getInstance();
        boolean srAvailable;
        boolean fgAvailable = false;
        try {
            srAvailable = Dx12Native.dx12SetDlssConfig(
                cfg.getDlssSr() == 1, cfg.getDlssQuality(), cfg.getDlssPreset(),
                cfg.getDlssFg() == 1, cfg.getDlssFgFrames());
            fgAvailable = Dx12Native.dx12DlssIsFgAvailable();
        } catch (Throwable t) {
            LOGGER.warn("[dx12] DLSS config push failed: {}", t.toString());
            srAvailable = false;
        }
        DlssFrameCapture.setSrAvailable(srAvailable);
        DlssFrameCapture.setFgAvailable(fgAvailable);
        // DLSS-G 开关会改变自研插帧是否生效，同步一次。
        pushFrameGenParams();
        // 配置变化会让时间历史失效（质量档/预设/尺寸都可能变化）。
        try {
            Dx12Native.dx12DlssReset();
        } catch (Throwable ignored) {
        }
        LOGGER.info("[dx12] DLSS config: sr={} quality={} preset={} fg={} frames={} srAvailable={} fgAvailable={}",
            cfg.getDlssSr(), cfg.getDlssQuality(), cfg.getDlssPreset(),
            cfg.getDlssFg(), cfg.getDlssFgFrames(), srAvailable, fgAvailable);
        return srAvailable;
    }

    /**
     * 把 XeSS 超分配置推送到原生侧。
     *
     * @return XeSS 是否可用（libxess.dll 缺失或设备不支持 SM 6.4 时为 false）
     */
    public static boolean pushXessConfig() {
        Dx12Config cfg = Dx12Config.getInstance();
        boolean available;
        try {
            available = Dx12Native.dx12SetXessConfig(
                cfg.getXessSr() == 1, cfg.getXessQuality());
        } catch (Throwable t) {
            LOGGER.warn("[dx12] XeSS config push failed: {}", t.toString());
            available = false;
        }
        DlssFrameCapture.setXessAvailable(available);
        // 超分后端切换会改变 jitter 与历史状态，统一重置一次。
        try {
            Dx12Native.dx12DlssReset();
        } catch (Throwable ignored) {
        }
        LOGGER.info("[dx12] XeSS config: sr={} quality={} available={}",
            cfg.getXessSr(), cfg.getXessQuality(), available);
        return available;
    }

    /** 读取原生侧 XeSS 状态（一行文案），供视频设置界面显示。 */
    public static String getXessStatus() {
        return Dx12Native.dx12GetXessStatus();
    }

    /**
     * 把配置中的 NGX（DLSS）App ID / Project ID 推送到原生侧。
     * 两者都为空时原生侧只写一条日志，DLSS 通道保持关闭。
     * 数据目录取 {@code <user.dir>/dx12mod}：与 dx12_mc.dll 同目录，NGX 从这里
     * 找 nvngx_dlss.dll，并写日志/临时文件。
     */
    public static void pushNgxConfig() {
        Dx12Config cfg = Dx12Config.getInstance();
        String appDataPath = java.nio.file.Path.of(System.getProperty("user.dir"), "dx12mod")
            .toAbsolutePath().toString();
        Dx12Native.dx12SetNgxConfig(cfg.getNgxAppId(), cfg.getNgxProjectId(), appDataPath);
        // 原生侧的 stderr（dbgLog）不会进启动器日志，这里把 NGX 状态转成 Java 日志，
        // 否则初始化成功与否、失败码是多少在 latest.log 里完全看不到。
        LOGGER.info("[dx12] {}", getNgxStatus());
    }

    /** 读取原生侧 NGX 状态（一行文案），供视频设置界面显示。 */
    public static String getNgxStatus() {
        return Dx12Native.dx12GetNgxStatus();
    }

    /**
     * Exercise every P2 resource method through the real JNI path so a broken
     * native binding fails loudly here instead of during vanilla initRenderer.
     */
    private static void selfTestJavaResources(Dx12Device device) {
        // texture: RGBA8_UNORM, 64x64, TEXTURE_BINDING|RENDER_ATTACHMENT
        GpuTexture texture = device.createTexture("dx12-selftest",
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
            GpuFormat.RGBA8_UNORM, 64, 64, 1, 1);
        // sampler: REPEAT/REPEAT, NEAREST/NEAREST, aniso=1
        GpuSampler sampler = device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT,
            FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.of(16.0));
        // buffer: MAP_WRITE, map -> write -> unmap
        GpuBuffer buffer = device.createBuffer(() -> "dx12-selftest",
            GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_DST, 1024);
        try (GpuBufferSlice.MappedView view = buffer.map(0, 1024, false, true)) {
            ByteBuffer data = view.data();
            data.put(0, (byte) 0x5A);
            data.put(1023, (byte) 0x5A);
            if ((data.get(0) & 0xFF) != 0x5A || (data.get(1023) & 0xFF) != 0x5A) {
                throw new IllegalStateException("buffer map write/read mismatch");
            }
        }
        // view over the texture
        device.createTextureView(texture, 0, texture.getMipLevels()).close();
        buffer.close();
        sampler.close();
        texture.close();
        LOGGER.info("[dx12] Java resource self-test OK (texture/buffer/sampler/view via JNI)");
    }
}
