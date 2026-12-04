package com.framegen.mixin;

import com.framegen.capture.FrameCaptureManager;
import com.framegen.config.FrameGenConfig;
import com.framegen.core.CameraMatrixTracker;
import com.framegen.core.EntitySceneExtractor;
import com.framegen.core.EntityVelocityTracker;
import com.framegen.core.FramePacer;
import com.mojang.blaze3d.pipeline.RenderTarget;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    private static final Logger LOGGER = LoggerFactory.getLogger("FrameGenCalibration");
    private static long framegen$calibrationCounter = 0;

    @Unique
    private long framegen$lastMatrixUpdateNanoTime = 0L;

    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private GameRenderState gameRenderState;
    @Shadow private RenderTarget mainRenderTarget;

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"
            )
    )
    private void framegen$onBeforeClearDepth(CallbackInfo ci) {
        if (this.mainRenderTarget != null && this.minecraft != null && this.minecraft.gui != null && this.minecraft.gui.screen() != null) {
            // When a GUI screen is open (Menu Background Blur active, FrameGen paused),
            // sanitize mainRenderTarget alpha to 1.0 using the cached FBO so unrendered horizon/sky fog
            // never propagates transparent alpha into Menu Background Blur passes.
            FramePacer.getInstance().sanitizeRenderTargetAlpha(this.mainRenderTarget);
        }

        if (this.minecraft != null && FramePacer.getInstance().hasPendingBaseFrame()) {
            // Split-Frame Interleaving: flush Base(N-1) after World(N) finishes and before capturing Frame N.
            FramePacer.getInstance().presentPendingBaseFrame(this.minecraft.windowSurface(), true);
        }

        if (this.mainRenderTarget != null && this.gameRenderState != null && this.gameRenderState.levelRenderState != null) {
            CameraRenderState cameraState = this.gameRenderState.levelRenderState.cameraRenderState;
            if (cameraState != null && cameraState.initialized && cameraState.viewRotationMatrix != null && cameraState.projectionMatrix != null) {
                FrameGenConfig config = FrameGenConfig.getInstance();
                FrameCaptureManager captureManager = FrameCaptureManager.getInstance();
                captureManager.setCapturedPostHandThisFrame(false);

                if (!config.isEnabled()) {
                    this.framegen$lastMatrixUpdateNanoTime = 0L;
                    captureManager.reset();
                    CameraMatrixTracker.getInstance().reset();
                    EntityVelocityTracker.getInstance().reset();
                    FramePacer.getInstance().onRenderTick(this.mainRenderTarget, CameraMatrixTracker.getInstance(), captureManager);
                    return;
                }

                Vec3 pos = cameraState.pos != null ? cameraState.pos : Vec3.ZERO;
                Matrix4f viewMatrix = new Matrix4f(cameraState.viewRotationMatrix);
                Matrix4f projMatrix = new Matrix4f(cameraState.projectionMatrix);

                // Measure true high-precision nanosecond frame delta instead of integer-millisecond quantized
                // DeltaTracker.getRealtimeDeltaTicks() (which returns 0.0f on sub-ms / high-FPS GPUs like RTX 5070 Ti
                // and previously hit the 0.0001f floor, amplifying angular velocity by 20x-100x and falsely gating synthesis).
                long nowNs = System.nanoTime();
                double deltaSeconds;
                if (this.framegen$lastMatrixUpdateNanoTime > 0L) {
                    long elapsedNs = nowNs - this.framegen$lastMatrixUpdateNanoTime;
                    deltaSeconds = Math.max(0.0005, Math.min(0.25, elapsedNs / 1_000_000_000.0));
                } else {
                    deltaSeconds = 1.0 / 60.0;
                }
                this.framegen$lastMatrixUpdateNanoTime = nowNs;

                CameraMatrixTracker.getInstance().updateMatrices(viewMatrix, projMatrix, pos.x, pos.y, pos.z, deltaSeconds);

                // Phase 2: Harvest dynamic entity poses using true sub-tick partialTick (getGameTimeDeltaPartialTick(false))
                DeltaTracker deltaTracker = this.minecraft != null ? this.minecraft.getDeltaTracker() : null;
                if (config.isEntityMotionVectorsEnabled() && this.minecraft != null) {
                    float partialTick = deltaTracker != null ? Math.max(0.0f, Math.min(1.0f, deltaTracker.getGameTimeDeltaPartialTick(false))) : 1.0f;
                    EntitySceneExtractor.extractEntities(this.minecraft, partialTick, EntityVelocityTracker.getInstance());
                } else {
                    EntityVelocityTracker.getInstance().reset();
                }

                if (config.isDebugCalibrationLog() && (framegen$calibrationCounter++ % 120 == 0)) {
                    float m22 = projMatrix.m22();
                    float m32 = projMatrix.m32();
                    float distNearStd = m32 / (1.0f + m22);
                    float distNearRev = m32 / ((1.0f - 2.0f * 1.0f) + m22);
                    float distMidStd = m32 / (0.5f + m22);
                    float distMidRev = m32 / ((1.0f - 2.0f * 0.5f) + m22);
                    LOGGER.info("[Reverse-Z Calibration] Proj m22={}, m32={}. [z=d]: d=1.0->{}, d=0.5->{} | [z=1-2d]: d=1.0->{}, d=0.5->{}",
                            m22, m32, distNearStd, distMidStd, distNearRev, distMidRev);
                }

                boolean captured = captureManager.captureCurrentFrame(this.mainRenderTarget);
                captureManager.setCapturedThisFrame(captured);

                if (captured) {
                    FramePacer.getInstance().onRenderTick(this.mainRenderTarget, CameraMatrixTracker.getInstance(), captureManager);
                }
            }
        }
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V",
                    shift = At.Shift.AFTER
            )
    )
    private void framegen$onAfterRender3dHud(CallbackInfo ci) {
        if (this.mainRenderTarget != null) {
            FrameGenConfig config = FrameGenConfig.getInstance();
            FrameCaptureManager captureManager = FrameCaptureManager.getInstance();
            // Capture post-hand buffer only when 3D viewmodel interpolation + optical flow are active AND preset allows it
            // (PERF skips the 24-tap hand search + extra full-screen texture copy unless viewmodelInterpInPerfMode is set).
            boolean allowHandInPreset = config.getOpticalFlowQualityMode() >= 2 || config.isViewmodelInterpInPerfMode();
            if (config.isEnabled()
                    && config.isViewmodelMotionInterpolationEnabled()
                    && config.isOpticalFlowEnabled()
                    && allowHandInPreset
                    && captureManager.isCapturedThisFrame()
                    && !FramePacer.getInstance().isLastFrameGated()) {
                captureManager.capturePostHandFrame(this.mainRenderTarget);
            }
        }
    }
}
