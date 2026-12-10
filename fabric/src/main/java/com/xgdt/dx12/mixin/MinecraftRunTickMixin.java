package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs deferred GPU readback callbacks (screenshots etc.) once the previous
 * frame's fence has completed, before keybinds (F2) are handled.
 */
@Mixin(Minecraft.class)
public class MinecraftRunTickMixin {
    @Inject(method = "runTick", at = @At("HEAD"))
    private void dx12$flushDeferred(boolean advanceGameTime, CallbackInfo ci) {
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder != null) {
            encoder.flushDeferredCallbacks();
        }
    }
}
