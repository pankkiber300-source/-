package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.lwjgl.system.MemoryUtil;

/**
 * SPIR-V (already compiled and bound by the game) to HLSL conversion for one pipeline.
 * The game hands us SPIR-V modules whose bindings/locations are already assigned.
 */
@Environment(EnvType.CLIENT)
public final class Dx12ShaderCompiler {
    private Dx12ShaderCompiler() {
    }

    private static ByteBuffer copyOf(ByteBuffer src) {
        ByteBuffer in = src.duplicate();
        ByteBuffer out = MemoryUtil.memAlloc(in.remaining());
        out.put(in);
        out.flip();
        return out;
    }

    /** Raw conversion with no variant-specific rewriting. */
    public static Dx12CompiledShader compileRaw(String name, ByteBuffer vertexSpv, ByteBuffer fragmentSpv)
        throws ShaderCompileException {
        Dx12IntermediaryShaderModule vertex = Dx12IntermediaryShaderModule.createFromSpirv(
            name + ".vsh", copyOf(vertexSpv), false);
        Dx12IntermediaryShaderModule fragment = null;
        try {
            fragment = Dx12IntermediaryShaderModule.createFromSpirv(name + ".fsh", copyOf(fragmentSpv), false);
            return new Dx12CompiledShader(vertex.toHlsl(true), fragment.toHlsl(false));
        } finally {
            vertex.close();
            if (fragment != null) {
                fragment.close();
            }
        }
    }

    /** Applies the Y-flip / lightmap fix-ups for the normal or offscreen (flipY) variant. */
    public static Dx12CompiledShader finish(String name, Dx12CompiledShader raw, boolean flipY) {
        String vertexHlsl = raw.vertexHlsl();
        String fragmentHlsl = raw.fragmentHlsl();
        if (name.contains("animate_sprite") || flipY) {
            vertexHlsl = injectVertexYFlip(vertexHlsl);
        }
        if (name.contains("lightmap") && !flipY) {
            String needle = "void frag_main()\n{";
            if (fragmentHlsl.contains(needle)) {
                fragmentHlsl = fragmentHlsl.replace(needle, needle + "\n    texCoord.y = 1.0f - texCoord.y;");
            }
        }
        return new Dx12CompiledShader(vertexHlsl, fragmentHlsl);
    }

    private static String injectVertexYFlip(String hlsl) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?m)^([ \\t]*gl_Position\\s*=\\s*[^;]+;)$")
            .matcher(hlsl);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        int count = 0;
        while (m.find()) {
            String stmt = m.group(1);
            String indent = stmt.substring(0, stmt.length() - stmt.stripLeading().length());
            sb.append(hlsl, last, m.start());
            sb.append(stmt).append('\n').append(indent).append("gl_Position.y = -gl_Position.y;");
            last = m.end();
            count++;
        }
        if (count == 0) {
            return hlsl;
        }
        sb.append(hlsl.substring(last));
        return sb.toString();
    }
}
