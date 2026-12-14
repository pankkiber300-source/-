package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import java.util.List;
import java.util.function.LongSupplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * A D3D12 graphics pipeline. The normal variant is created eagerly; the
 * Y-flipped variant (used for offscreen GUI atlas passes) is created lazily
 * from the same shader data.
 */
@Environment(EnvType.CLIENT)
public final class Dx12CompiledRenderPipeline implements BackendRenderPipeline {
    private final String name;
    private final long handle;
    private final LongSupplier flipYFactory;
    private final List<Dx12BindGroupEntry> bindings;
    private final int[] vertexStrides;
    private final boolean hasDepthState;
    private long flipYHandle;
    private boolean flipYTried;
    private boolean closed;

    public Dx12CompiledRenderPipeline(String name, long handle, LongSupplier flipYFactory,
        List<Dx12BindGroupEntry> bindings, int[] vertexStrides, boolean hasDepthState) {
        this.name = name;
        this.handle = handle;
        this.flipYFactory = flipYFactory;
        this.bindings = bindings;
        this.vertexStrides = vertexStrides;
        this.hasDepthState = hasDepthState;
    }

    public String name() {
        return this.name;
    }

    /** Native handle for the requested variant, or 0 if it could not be created. */
    public long handleFor(boolean flipY) {
        if (!flipY) {
            return this.handle;
        }
        if (!this.flipYTried) {
            this.flipYTried = true;
            this.flipYHandle = this.flipYFactory.getAsLong();
        }
        return this.flipYHandle;
    }

    public boolean isValid() {
        return this.handle != 0 && !this.closed;
    }

    public List<Dx12BindGroupEntry> buildBindings() {
        return this.bindings;
    }

    public boolean hasDepthState() {
        return this.hasDepthState;
    }

    /** Vertex stride for a slot, or 0 if the slot is not used by this pipeline. */
    public int vertexStride(int slot) {
        return slot >= 0 && slot < this.vertexStrides.length ? this.vertexStrides[slot] : 0;
    }

    @Override
    public boolean isClosed() {
        return this.closed;
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.handle != 0) {
            Dx12Native.dx12DestroyPipeline(this.handle);
        }
        if (this.flipYHandle != 0) {
            Dx12Native.dx12DestroyPipeline(this.flipYHandle);
        }
    }
}
