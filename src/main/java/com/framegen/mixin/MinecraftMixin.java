package com.framegen.mixin;

import com.framegen.core.FramePacer;
import com.mojang.renderpearl.api.device.GpuSurface;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {

    @Shadow @Final private GpuSurface windowSurface;
    @Shadow @Final private net.minecraft.client.renderer.GameRenderer gameRenderer;
    @Shadow private int frames;
    @org.spongepowered.asm.mixin.Unique
    private Boolean framegen$cachedVulkanBackend;

    @Inject(
            method = "renderFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;render()V"
            )
    )
    private void framegen$onBeforeGameRendererRender(boolean renderLevel, CallbackInfo ci) {
        FramePacer pacer = FramePacer.getInstance();
        pacer.recordRenderStart();

        Minecraft mc = (Minecraft) (Object) this;
        boolean guiScreenOpen = mc.gui != null && mc.gui.screen() != null;
        if (mc.options != null) {
            pacer.setVsyncCappedHint(Boolean.TRUE.equals(mc.options.enableVsync().get()));
            Integer fpsLimit = mc.options.framerateLimit().get();
            pacer.setFpsCappedHint(fpsLimit != null && fpsLimit > 0 && fpsLimit < 260);
        }
        if (this.framegen$cachedVulkanBackend == null) {
            String backendDesc = com.mojang.blaze3d.systems.RenderSystem.getBackendDescription();
            if (backendDesc != null && !backendDesc.isEmpty()) {
                this.framegen$cachedVulkanBackend = backendDesc.toLowerCase(java.util.Locale.ROOT).contains("vulkan");
            }
        }
        pacer.setVulkanBackendDetected(Boolean.TRUE.equals(this.framegen$cachedVulkanBackend));

        if (pacer.hasPendingBaseFrame() && (!renderLevel || guiScreenOpen || mc.level == null
                || !com.framegen.config.FrameGenConfig.getInstance().isEnabled())) {
            pacer.presentPendingBaseFrame(this.windowSurface, true);
        }
    }

    @Inject(
            method = "renderFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;render()V",
                    shift = At.Shift.AFTER
            )
    )
    private void framegen$onAfterGameRendererRender(boolean renderLevel, CallbackInfo ci) {
        FramePacer.getInstance().recordRenderEnd();
        com.framegen.capture.FrameCaptureManager captureManager = com.framegen.capture.FrameCaptureManager.getInstance();
        com.mojang.blaze3d.pipeline.RenderTarget mainTarget = this.gameRenderer != null ? this.gameRenderer.mainRenderTarget() : null;
        try {
            Minecraft mc = (Minecraft) (Object) this;
            FramePacer pacer = FramePacer.getInstance();
            boolean guiScreenOpen = mc.gui != null && mc.gui.screen() != null;
            if (captureManager.isCapturedThisFrame() && !guiScreenOpen) {
                if (pacer.presentIntermediateFrame(this.windowSurface, mainTarget)) {
                    this.frames++;
                    if (com.framegen.config.FrameGenConfig.getInstance().getPacingMode() == 1
                            && pacer.getProbeFrameCounter() % 120 == 0) {
                        LOGGER.info(String.format(java.util.Locale.ROOT,
                                "[Cadence Probe] Split-Frame Interleaving | Interm->Base: %.2f ms | Base->Interm: %.2f ms",
                                pacer.getLastIntermToBaseMs(), pacer.getLastBaseToIntermMs()));
                    }
                }
                captureManager.advanceFrame();
            } else if (guiScreenOpen) {
                if (pacer.hasPendingBaseFrame()) {
                    pacer.presentPendingBaseFrame(this.windowSurface, true);
                }
                captureManager.reset();
            }
        } finally {
            captureManager.setCapturedThisFrame(false);
        }
    }

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("FrameGenCadence");

    @Inject(
            method = "renderFrame",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V"
            )
    )
    private void framegen$onBeforeBasePresent(boolean renderLevel, CallbackInfo ci) {
        if (this.windowSurface == null || !this.windowSurface.isAcquired()) {
            return;
        }
        FramePacer pacer = FramePacer.getInstance();
        // Ensure default framebuffer (FBO 0) has alpha=1.0 before base frame presentation
        pacer.sanitizeWindowBackbufferAlpha();

        long intermTime = pacer.getLastIntermediatePresentNanoTime();
        if (intermTime > 0) {
            // Explicit SLEEP pacing holds intermediate frame on screen for half-interval; no-op in SPLIT/UNPACED modes
            pacer.paceIntermediatePresentation(intermTime);

            long deltaNs = System.nanoTime() - intermTime;
            double deltaMs = deltaNs / 1_000_000.0;
            if (pacer.getProbeFrameCounter() % 120 == 0) {
                double targetSpacing = pacer.getBaseFps() > 0 ? (1000.0 / (2.0 * pacer.getBaseFps())) : 16.67;
                LOGGER.info(String.format(java.util.Locale.ROOT,
                        "[Cadence Probe] Intermediate present -> Base present delta: %.3f ms (Target half-step spacing: %.2f ms)",
                        deltaMs, targetSpacing));
            }
        }
        pacer.recordBasePresentTime(System.nanoTime());
    }
}
