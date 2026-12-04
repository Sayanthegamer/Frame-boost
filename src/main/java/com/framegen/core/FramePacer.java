package com.framegen.core;

import com.framegen.capture.FrameCaptureManager;
import com.framegen.config.FrameGenConfig;
import com.framegen.shader.ReprojectionShaderPass;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class FramePacer {
    private static final Logger LOGGER = LoggerFactory.getLogger("FramePacer");
    private static FramePacer INSTANCE;

    private final ReprojectionShaderPass shaderPass = new ReprojectionShaderPass();

    private long lastFrameNanoTime = 0;
    private long lastFrameDurationNanos = 0;
    private volatile long lastPacingSleepNanos = 0;
    private double baseFps = 0.0;
    private double unpacedWorkFps = 0.0;
    private double effectiveFps = 0.0;
    private double reprojectionTimeMs = 0.0;
    private boolean lastFrameGated = false;
    private long renderStartNanoTime = 0;
    private volatile double cpuWorkTimeMs = 0.0;
    private volatile long lastIntermediatePresentNanoTime = 0;
    private long probeFrameCounter = 0;

    private volatile boolean intermediateSynthesisSuccess = false;
    private volatile boolean lastSynthesisSuccess = false;
    private volatile boolean pendingBaseFrame = false;
    private volatile boolean vsyncKnown = false;
    private volatile boolean vsyncCappedHint = false;
    private volatile boolean fpsCappedHint = false;
    private volatile boolean vulkanBackendDetected = false;
    private volatile long lastBasePresentNanoTime = 0;
    private volatile double lastIntermToBaseMs = 0.0;
    private volatile double lastBaseToIntermMs = 0.0;

    public FramePacer() {
    }

    public static synchronized FramePacer getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new FramePacer();
        }
        return INSTANCE;
    }

    public boolean isIntermediateSynthesisSuccess() {
        return intermediateSynthesisSuccess;
    }

    public boolean isLastSynthesisSuccess() {
        return lastSynthesisSuccess;
    }

    public synchronized void recordRenderStart() {
        this.renderStartNanoTime = System.nanoTime();
    }

    public synchronized void recordRenderEnd() {
        if (this.renderStartNanoTime > 0) {
            long duration = System.nanoTime() - this.renderStartNanoTime;
            this.cpuWorkTimeMs = duration / 1_000_000.0;
        }
    }

    public synchronized void recordCpuWorkTime(double cpuWorkTimeMs) {
        this.cpuWorkTimeMs = cpuWorkTimeMs;
    }

    public double getCpuWorkTimeMs() {
        return cpuWorkTimeMs;
    }

    public synchronized void reset() {
        this.intermediateSynthesisSuccess = false;
        this.lastSynthesisSuccess = false;
        this.lastFrameNanoTime = 0;
        this.lastFrameDurationNanos = 0;
        this.lastPacingSleepNanos = 0;
        this.baseFps = 0.0;
        this.unpacedWorkFps = 0.0;
        this.effectiveFps = 0.0;
        this.reprojectionTimeMs = 0.0;
        this.lastFrameGated = false;
        this.renderStartNanoTime = 0;
        this.cpuWorkTimeMs = 0.0;
        this.lastIntermediatePresentNanoTime = 0;
        this.pendingBaseFrame = false;
        this.vsyncKnown = false;
        this.vsyncCappedHint = false;
        this.fpsCappedHint = false;
        this.vulkanBackendDetected = false;
        this.lastBasePresentNanoTime = 0;
        this.lastIntermToBaseMs = 0.0;
        this.lastBaseToIntermMs = 0.0;
    }

    public synchronized void recordBaseFrame(long frameDurationNanos) {
        if (frameDurationNanos > 0) {
            this.lastFrameDurationNanos = frameDurationNanos;
            double fps = 1_000_000_000.0 / (double) frameDurationNanos;
            // Exponential moving average for smooth display
            if (this.baseFps == 0.0) {
                this.baseFps = fps;
            } else {
                this.baseFps = (this.baseFps * 0.9) + (fps * 0.1);
            }

            // Compute un-paced work duration by subtracting the previous frame's intentional cadence sleep
            // so paceIntermediatePresentation never feeds its own wait time back into computeTargetHalfIntervalNanos()
            // (preventing the T_loop(n+1) = T_work + 0.5 * T_loop(n) -> 2 * T_work harmonic collapse).
            long prevSleep = this.lastPacingSleepNanos;
            this.lastPacingSleepNanos = 0L;
            long unpacedNanos = Math.max(frameDurationNanos / 2L, frameDurationNanos - prevSleep);
            double workFps = 1_000_000_000.0 / (double) Math.max(1L, unpacedNanos);
            if (this.unpacedWorkFps == 0.0) {
                this.unpacedWorkFps = workFps;
            } else {
                this.unpacedWorkFps = (this.unpacedWorkFps * 0.85) + (workFps * 0.15);
            }

            this.effectiveFps = this.lastFrameGated ? this.baseFps : (this.baseFps * 2.0);

            if (++this.probeFrameCounter % 120 == 0) {
                String timeStr = reprojectionTimeMs < 0.01
                        ? String.format(Locale.ROOT, "%.3f ms", reprojectionTimeMs)
                        : String.format(Locale.ROOT, "%.2f ms", reprojectionTimeMs);
                float angularVel = CameraMatrixTracker.getInstance().getAngularVelocityDegPerSec();
                int movingEntities = EntityVelocityTracker.getInstance().getActiveMovingEntityCount();
                String flowPreset = FrameGenConfig.getInstance().getOpticalFlowPresetLabel();
                LOGGER.info(String.format(Locale.ROOT,
                        "[FrameGen Telemetry Probe] Base: %.1f FPS | Eff: %.1f Hz | CPU work: %.2f ms | Reproject: %s | Flow: %s | Omega: %.1f deg/s | EntMV: %d | Gated: %b | SynthOk: %b",
                        baseFps, effectiveFps, cpuWorkTimeMs, timeStr, flowPreset, angularVel, movingEntities, lastFrameGated, lastSynthesisSuccess));
            }
        }
    }

    public synchronized void recordReprojectionTime(long reprojectionDurationNanos) {
        this.reprojectionTimeMs = (double) reprojectionDurationNanos / 1_000_000.0;
    }

    public void sanitizeRenderTargetAlpha(RenderTarget target) {
        if (target != null && target.getColorTexture() != null && target.width > 0 && target.height > 0) {
            shaderPass.sanitizeAlpha(target.getColorTexture(), target.width, target.height);
        }
    }

    public void sanitizeWindowBackbufferAlpha() {
        shaderPass.sanitizeDefaultFramebufferAlpha();
    }

    public void onRenderTick(
            RenderTarget mainTarget,
            CameraMatrixTracker matrixTracker,
            FrameCaptureManager captureManager
    ) {
        this.lastSynthesisSuccess = this.intermediateSynthesisSuccess;
        this.intermediateSynthesisSuccess = false;
        this.lastIntermediatePresentNanoTime = 0;
        long currentNanoTime = System.nanoTime();
        if (lastFrameNanoTime != 0) {
            recordBaseFrame(currentNanoTime - lastFrameNanoTime);
        }
        lastFrameNanoTime = currentNanoTime;

        FrameGenConfig config = FrameGenConfig.getInstance();
        if (!config.isEnabled() || !captureManager.hasPreviousFrame() || mainTarget == null) {
            this.effectiveFps = this.baseFps;
            return;
        }

        boolean isGated = config.isVelocityGatingEnabled() && matrixTracker.isVelocityGated(
                config.getMaxAngularVelocityThreshold(),
                config.getMaxTranslationVelocityThreshold(),
                config.getMaxAbsoluteAngleThreshold(),
                config.getMaxFrameDurationThresholdMs()
        );
        this.lastFrameGated = isGated;

        if (isGated) {
            this.intermediateSynthesisSuccess = false;
            this.effectiveFps = this.baseFps;
            return;
        }

        long startReprojection = System.nanoTime();

        try {
            TextureTarget currentFBO = captureManager.getCurrentFrameFBO();
            TextureTarget previousFBO = captureManager.getPreviousFrameFBO();
            TextureTarget intermediateFBO = captureManager.getIntermediateFrameFBO();
            TextureTarget entityMaskFBO = captureManager.getEntityMaskFBO();

            if (currentFBO != null && previousFBO != null && intermediateFBO != null) {
                if (config.isDebugSkipRender()) {
                    LOGGER.info("[DebugSkipRender] Skipping shaderPass.render to test if GL state pollution causes black screen.");
                    return;
                }

                // Phase 2: Compute and rasterize per-entity 3D motion vector quads into entityMaskFBO
                if (entityMaskFBO != null && entityMaskFBO.getColorTexture() != null) {
                    List<EntityVelocityTracker.EntityVelocityQuad> velocityQuads = config.isEntityMotionVectorsEnabled()
                            ? EntityVelocityTracker.getInstance().computeVelocityQuads(matrixTracker, config.getEntityVelocityMaxUv())
                            : Collections.emptyList();
                    shaderPass.renderEntityVelocityMask(
                            entityMaskFBO.getColorTexture(),
                            mainTarget.width,
                            mainTarget.height,
                            velocityQuads
                    );
                }

                boolean success = shaderPass.render(
                        currentFBO.getColorTexture(),
                        previousFBO.getColorTexture(),
                        currentFBO.getDepthTexture(),
                        previousFBO.getDepthTexture(),
                        entityMaskFBO != null ? entityMaskFBO.getColorTexture() : null,
                        intermediateFBO.getColorTexture(),
                        matrixTracker.getMidToPrevMatrix(),
                        matrixTracker.getMidToCurrMatrix(),
                        matrixTracker.getMidToPrevSkyMatrix(),
                        matrixTracker.getMidToCurrSkyMatrix(),
                        mainTarget.width,
                        mainTarget.height,
                        config.getInterpolationFactor(),
                        config.getDepthDilationRadius(),
                        config.isDebugLadderTintEnabled(),
                        config.isOpticalFlowEnabled(),
                        config.getOpticalFlowQualityMode(),
                        config.getOpticalFlowSearchRadius(),
                        config.getEntityVelocityMaxUv(),
                        matrixTracker.isForwardZProjection()
                );
                this.intermediateSynthesisSuccess = success;
                this.effectiveFps = success ? (this.baseFps * 2.0) : this.baseFps;
            }
        } catch (Throwable t) {
            LOGGER.error("Error during FramePacer intermediate frame synthesis pass", t);
        } finally {
            long endReprojection = System.nanoTime();
            recordReprojectionTime(endReprojection - startReprojection);
        }
    }

    public boolean presentIntermediateFrame(GpuSurface windowSurface, RenderTarget mainTarget) {
        this.lastIntermediatePresentNanoTime = 0;
        FrameGenConfig config = FrameGenConfig.getInstance();
        FrameCaptureManager captureManager = FrameCaptureManager.getInstance();

        if (!config.isEnabled() || !captureManager.hasPreviousFrame() || !this.intermediateSynthesisSuccess || windowSurface == null) {
            return false;
        }

        boolean splitRequested = config.getPacingMode() == 1;
        boolean deferBase = false;
        if (splitRequested && mainTarget != null && mainTarget.getColorTexture() != null) {
            deferBase = captureManager.capturePendingBaseFrame(mainTarget);
        }

        boolean wasAcquiredOnEntry = windowSurface.isAcquired();
        if (!wasAcquiredOnEntry) {
            try {
                windowSurface.acquireNextTexture();
            } catch (Throwable ignored) {
            }
            if (!windowSurface.isAcquired()) {
                if (deferBase) {
                    captureManager.setPendingBaseFrameReady(false);
                    this.pendingBaseFrame = false;
                }
                return false;
            }
        }

        TextureTarget intermediateFBO = captureManager.getIntermediateFrameFBO();
        TextureTarget currentFBO = captureManager.getCurrentFrameFBO();
        TextureTarget previousFBO = captureManager.getPreviousFrameFBO();
        TextureTarget currPostHandFBO = captureManager.getCurrentPostHandFBO();
        TextureTarget prevPostHandFBO = captureManager.getPreviousPostHandFBO();
        TextureTarget hudFBO = captureManager.getHudCompositeFBO();

        if (intermediateFBO == null || intermediateFBO.getColorTextureView() == null) {
            if (deferBase) {
                captureManager.setPendingBaseFrameReady(false);
                this.pendingBaseFrame = false;
            }
            return false;
        }

        try {
            TextureTarget targetToPresent = intermediateFBO;

            // Phase 3 & 4: Composite T=0.5 3D First-Person Hand and static 2D GUI over intermediate world frame
            boolean allowHandInPreset = config.getOpticalFlowQualityMode() >= 2 || config.isViewmodelInterpInPerfMode();
            if (hudFBO != null && mainTarget != null && currentFBO != null &&
                    mainTarget.getColorTexture() != null && currentFBO.getColorTexture() != null) {
                boolean useHandInterp = config.isViewmodelMotionInterpolationEnabled()
                        && config.isOpticalFlowEnabled()
                        && allowHandInPreset
                        && captureManager.isCapturedPostHandThisFrame()
                        && captureManager.hasPreviousPostHandFrame()
                        && currPostHandFBO != null && prevPostHandFBO != null && previousFBO != null;

                boolean hudOk = shaderPass.compositeHud(
                        intermediateFBO.getColorTexture(),
                        mainTarget.getColorTexture(),
                        currentFBO.getColorTexture(),
                        useHandInterp ? currPostHandFBO.getColorTexture() : null,
                        useHandInterp ? prevPostHandFBO.getColorTexture() : null,
                        useHandInterp ? previousFBO.getColorTexture() : null,
                        hudFBO.getColorTexture(),
                        mainTarget.width,
                        mainTarget.height,
                        useHandInterp,
                        config.getInterpolationFactor()
                );
                if (hudOk) {
                    targetToPresent = hudFBO;
                }
            }

            // Call windowSurface.blitFromTexture(encoder, ...) so FrontendGpuSurface sets hasBlittedTexture = true
            // and GlCommandEncoder.presentTexture executes blitFrameBuffers immediately on OpenGL, while skipping
            // encoder.submit() on GlTexture so GlCommandEncoder's 2-slot fence ring (MAX_SUBMITS_IN_FLIGHT = 2)
            // never stalls mid-frame.
            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            windowSurface.blitFromTexture(encoder, targetToPresent.getColorTextureView());
            if (!(targetToPresent.getColorTexture() instanceof GlTexture)) {
                encoder.submit();
            }
            windowSurface.present();
            long presentNow = System.nanoTime();
            this.lastIntermediatePresentNanoTime = presentNow;
            if (this.lastBasePresentNanoTime > 0L) {
                this.lastBaseToIntermMs = (presentNow - this.lastBasePresentNanoTime) / 1_000_000.0;
            }
            if (deferBase) {
                // Split-Frame Interleaving: leave windowSurface unacquired so Minecraft skips its end-of-frame
                // Base present and submits it midway through frame N+1 instead, eliminating CPU sleep stalls.
                this.pendingBaseFrame = true;
            } else {
                this.pendingBaseFrame = false;
                captureManager.setPendingBaseFrameReady(false);
                if (wasAcquiredOnEntry) {
                    windowSurface.acquireNextTexture();
                }
            }

            return true;
        } catch (Throwable t) {
            if (deferBase) {
                captureManager.setPendingBaseFrameReady(false);
                this.pendingBaseFrame = false;
            }
            LOGGER.error("Error presenting intermediate frame to display surface", t);
            return false;
        }
    }

    /**
     * Split-Frame Interleaving: flushes the deferred Base(N) frame onto windowSurface midway through
     * frame N+1 without sleep/spin waits, interleaving Interm(N) and Base(N) naturally across GPU work.
     */
    public boolean presentPendingBaseFrame(GpuSurface windowSurface, boolean reacquireAfter) {
        FrameCaptureManager captureManager = FrameCaptureManager.getInstance();
        if (!this.pendingBaseFrame && !captureManager.isPendingBaseFrameReady()) {
            return false;
        }

        TextureTarget pendingFbo = captureManager.getPendingBaseFBO();
        if (windowSurface == null || pendingFbo == null || pendingFbo.getColorTextureView() == null) {
            this.pendingBaseFrame = false;
            captureManager.setPendingBaseFrameReady(false);
            return false;
        }

        boolean wasAcquired = windowSurface.isAcquired();
        if (!wasAcquired) {
            try {
                windowSurface.acquireNextTexture();
            } catch (Throwable ignored) {
            }
            if (!windowSurface.isAcquired()) {
                this.pendingBaseFrame = false;
                captureManager.setPendingBaseFrameReady(false);
                return false;
            }
        }

        try {
            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            windowSurface.blitFromTexture(encoder, pendingFbo.getColorTextureView());
            if (!(pendingFbo.getColorTexture() instanceof GlTexture)) {
                encoder.submit();
            }
            shaderPass.sanitizeDefaultFramebufferAlpha();
            windowSurface.present();
            long presentNow = System.nanoTime();
            this.lastBasePresentNanoTime = presentNow;
            if (this.lastIntermediatePresentNanoTime > 0L) {
                this.lastIntermToBaseMs = (presentNow - this.lastIntermediatePresentNanoTime) / 1_000_000.0;
            }
            if (reacquireAfter) {
                windowSurface.acquireNextTexture();
            }
            return true;
        } catch (Throwable t) {
            LOGGER.error("Error presenting split-frame pending base frame", t);
            return false;
        } finally {
            this.pendingBaseFrame = false;
            captureManager.setPendingBaseFrameReady(false);
        }
    }

    public void recordBasePresentTime(long nanoTime) {
        this.lastBasePresentNanoTime = nanoTime;
    }

    public String getTelemetryString(boolean isEnabled) {
        if (!isEnabled) {
            return "§6[FrameGen 2x]§r Status: §cDISABLED§r";
        }
        String timeStr = reprojectionTimeMs < 0.01
                ? String.format(Locale.ROOT, "%.3f ms", reprojectionTimeMs)
                : String.format(Locale.ROOT, "%.2f ms", reprojectionTimeMs);
        String statusStr = lastFrameGated ? "§eGATED (SNAP)§r" : "§aACTIVE§r";
        float angularVel = CameraMatrixTracker.getInstance().getAngularVelocityDegPerSec();
        int movingEntities = EntityVelocityTracker.getInstance().getActiveMovingEntityCount();
        FrameGenConfig config = FrameGenConfig.getInstance();
        String flowPreset = config.getOpticalFlowPresetLabel();
        String paceMode = config.getPacingModeLabel();

        String swapStr;
        if (!vsyncKnown) {
            swapStr = "§b1 (FIFO)§r";
        } else if (vsyncCappedHint) {
            swapStr = "§e1 (FIFO) [VSYNC CAP]§r";
        } else {
            swapStr = "§a0 (IMMED)§r";
        }

        StringBuilder hints = new StringBuilder();
        if (vulkanBackendDetected) {
            hints.append(" §c[VULKAN UNSUPPORTED]§r");
        }
        if (fpsCappedHint) {
            hints.append(" §e[FPS CAP]§r");
        }

        return String.format(
                Locale.ROOT,
                "§6[FrameGen 2x]§r Base: §a%.0f§r / §b%.0f Hz§r (CPU work: §e%.1fms§r) | Reproject (CPU): §e%s§r | Flow: §b%s§r | Pace: §b%s§r | Swap: %s | Omega: §b%.0f°/s§r | EntMV: §d%d§r | Status: %s%s",
                baseFps,
                effectiveFps,
                cpuWorkTimeMs,
                timeStr,
                flowPreset,
                paceMode,
                swapStr,
                angularVel,
                movingEntities,
                statusStr,
                hints.toString()
        );
    }

    public boolean isLastFrameGated() {
        return lastFrameGated;
    }

    public void setLastFrameGated(boolean lastFrameGated) {
        this.lastFrameGated = lastFrameGated;
        if (lastFrameGated) {
            this.effectiveFps = this.baseFps;
        }
    }

    public double getBaseFps() {
        return baseFps;
    }

    public double getEffectiveFps() {
        return effectiveFps;
    }

    public double getReprojectionTimeMs() {
        return reprojectionTimeMs;
    }

    public ReprojectionShaderPass getShaderPass() {
        return shaderPass;
    }

    public long getLastIntermediatePresentNanoTime() {
        return lastIntermediatePresentNanoTime;
    }

    public long getProbeFrameCounter() {
        return probeFrameCounter;
    }

    public boolean isPendingBaseFrame() {
        return pendingBaseFrame;
    }

    public boolean hasPendingBaseFrame() {
        return pendingBaseFrame;
    }

    public void setPendingBaseFrame(boolean pendingBaseFrame) {
        this.pendingBaseFrame = pendingBaseFrame;
    }

    public boolean isVsyncCappedHint() {
        return vsyncCappedHint;
    }

    public void setVsyncCappedHint(boolean vsyncCappedHint) {
        this.vsyncKnown = true;
        this.vsyncCappedHint = vsyncCappedHint;
    }

    public boolean isFpsCappedHint() {
        return fpsCappedHint;
    }

    public void setFpsCappedHint(boolean fpsCappedHint) {
        this.fpsCappedHint = fpsCappedHint;
    }

    public boolean isVulkanBackendDetected() {
        return vulkanBackendDetected;
    }

    public void setVulkanBackendDetected(boolean vulkanBackendDetected) {
        this.vulkanBackendDetected = vulkanBackendDetected;
    }

    public double getLastIntermToBaseMs() {
        return lastIntermToBaseMs;
    }

    public double getLastBaseToIntermMs() {
        return lastBaseToIntermMs;
    }

    public synchronized long computeTargetHalfIntervalNanos() {
        double refFps = this.unpacedWorkFps > 1.0 ? this.unpacedWorkFps : this.baseFps;
        if (refFps > 1.0) {
            // Half-step interval: (1 second / refFps) * 0.5 in nanoseconds
            return (long) (500_000_000.0 / refFps);
        }
        // Fallback default for 60Hz display (16.666 ms half-step)
        return 16_666_666L;
    }

    public synchronized long computeRemainingWaitNanos(long elapsedNanos, long targetHalfIntervalNanos) {
        if (this.lastFrameGated) {
            return 0L;
        }
        long remaining = targetHalfIntervalNanos - elapsedNanos;
        return Math.max(0L, remaining);
    }

    public void performHybridWait(long waitNanos) {
        if (waitNanos <= 0) {
            return;
        }
        long targetEnd = System.nanoTime() + waitNanos;
        // Reserve a 1.0 ms spin margin so Windows timer resolution quantums (~4-15 ms on LockSupport.parkNanos)
        // stay bounded when SLEEP pacing is explicitly selected, without pegging a core for 3.5 ms per frame.
        long coarseNanos = waitNanos - 1_000_000L;
        if (coarseNanos > 0) {
            java.util.concurrent.locks.LockSupport.parkNanos(coarseNanos);
        }
        // Fine-grained busy spin for terminal precision
        while (System.nanoTime() < targetEnd) {
            Thread.onSpinWait();
        }
    }

    public void paceIntermediatePresentation(long intermPresentNanoTime) {
        if (FrameGenConfig.getInstance().getPacingMode() != 2 || intermPresentNanoTime <= 0 || this.lastFrameGated) {
            this.lastPacingSleepNanos = 0L;
            return;
        }
        long now = System.nanoTime();
        long elapsedSincePresent = now - intermPresentNanoTime;
        long targetHalfInterval = computeTargetHalfIntervalNanos();
        long remainingWait = computeRemainingWaitNanos(elapsedSincePresent, targetHalfInterval);
        if (remainingWait > 0) {
            long waitStart = System.nanoTime();
            performHybridWait(remainingWait);
            this.lastPacingSleepNanos = Math.max(0L, System.nanoTime() - waitStart);
        } else {
            this.lastPacingSleepNanos = 0L;
        }
    }
}
