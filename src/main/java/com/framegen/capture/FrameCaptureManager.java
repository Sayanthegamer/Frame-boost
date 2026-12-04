package com.framegen.capture;

import com.framegen.core.FramePacer;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL43;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class FrameCaptureManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("FrameCaptureManager");

    private static FrameCaptureManager INSTANCE;

    private TextureTarget currentFrameFBO;
    private TextureTarget previousFrameFBO;
    private TextureTarget currentPostHandFBO;
    private TextureTarget previousPostHandFBO;
    private TextureTarget intermediateFrameFBO;
    private TextureTarget hudCompositeFBO;
    private TextureTarget entityMaskFBO;
    private TextureTarget pendingBaseFBO;

    private int width = 0;
    private int height = 0;
    private long frameIndex = 0;
    private boolean hasPreviousFrame = false;
    private boolean hasPreviousPostHandFrame = false;
    private boolean ready = false;
    private volatile boolean capturedThisFrame = false;
    private volatile boolean capturedPostHandThisFrame = false;
    private volatile boolean pendingBaseFrameReady = false;

    public FrameCaptureManager() {
    }

    public static synchronized FrameCaptureManager getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new FrameCaptureManager();
        }
        return INSTANCE;
    }

    public synchronized void ensureDimensions(int targetWidth, int targetHeight) {
        if (targetWidth <= 0 || targetHeight <= 0) {
            return;
        }

        if (this.width != targetWidth || this.height != targetHeight || currentFrameFBO == null) {
            this.width = targetWidth;
            this.height = targetHeight;
            this.ready = true;
            this.hasPreviousFrame = false;
            this.hasPreviousPostHandFrame = false;
            this.pendingBaseFrameReady = false;

            try {
                if (RenderSystem.isOnRenderThread() && RenderSystem.tryGetDevice() != null) {
                    recreateBuffers();
                }
            } catch (Throwable t) {
                LOGGER.warn("Deferred buffer creation (running outside active GL render thread): {}", t.getMessage());
            }
        }
    }

    private GpuTexture lastDepthTexture;

    private void recreateBuffers() {
        destroyBuffers();
        this.hasPreviousFrame = false;
        this.hasPreviousPostHandFrame = false;
        this.pendingBaseFrameReady = false;

        try {
            currentFrameFBO = new TextureTarget("framegen_current", width, height, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
            previousFrameFBO = new TextureTarget("framegen_previous", width, height, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
            currentPostHandFBO = new TextureTarget("framegen_post_hand_current", width, height, GpuFormat.RGBA8_UNORM, null);
            previousPostHandFBO = new TextureTarget("framegen_post_hand_previous", width, height, GpuFormat.RGBA8_UNORM, null);
            intermediateFrameFBO = new TextureTarget("framegen_intermediate", width, height, GpuFormat.RGBA8_UNORM, null);
            hudCompositeFBO = new TextureTarget("framegen_hud_composite", width, height, GpuFormat.RGBA8_UNORM, null);
            entityMaskFBO = new TextureTarget("framegen_entity_mask", width, height, GpuFormat.RGBA8_UNORM, null);
            pendingBaseFBO = new TextureTarget("framegen_pending_base", width, height, GpuFormat.RGBA8_UNORM, null);
            if (RenderSystem.isOnRenderThread() && RenderSystem.tryGetDevice() != null && entityMaskFBO.getColorTexture() != null) {
                CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
                encoder.clearColorTexture(entityMaskFBO.getColorTexture(), new org.joml.Vector4f(0.5f, 0.5f, 0.0f, 0.0f));
                encoder.submit();
            }
        } catch (Throwable t) {
            LOGGER.error("Failed to allocate FrameCaptureManager RenderTargets", t);
        }
    }

    /**
     * Performs a direct GPU-to-GPU texture copy via GL43.glCopyImageSubData when OpenGL 4.3 / GL_ARB_copy_image
     * is available, avoiding mid-frame CommandEncoder.submit() calls that exhaust Renderpearl's 2-slot
     * MAX_SUBMITS_IN_FLIGHT fence ring. Falls back safely to CommandEncoder.copyTextureToTexture on OpenGL < 4.3.
     */
    private boolean fastCopyTexture2D(GpuTexture src, GpuTexture dst, int copyWidth, int copyHeight) {
        if (src instanceof GlTexture srcGl && dst instanceof GlTexture dstGl) {
            int srcId = srcGl.glId();
            int dstId = dstGl.glId();
            if (srcId != 0 && dstId != 0) {
                try {
                    var caps = GL.getCapabilities();
                    if (caps != null && (caps.OpenGL43 || caps.GL_ARB_copy_image)) {
                        GL43.glCopyImageSubData(
                                srcId, GL11.GL_TEXTURE_2D, 0, 0, 0, 0,
                                dstId, GL11.GL_TEXTURE_2D, 0, 0, 0, 0,
                                copyWidth, copyHeight, 1
                        );
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        encoder.copyTextureToTexture(src, dst, 0, 0, 0, 0, 0, copyWidth, copyHeight);
        return true;
    }

    public synchronized boolean captureCurrentFrame(RenderTarget sourceTarget) {
        if (sourceTarget == null || sourceTarget.width <= 0 || sourceTarget.height <= 0) {
            return false;
        }

        ensureDimensions(sourceTarget.width, sourceTarget.height);

        try {
            if (currentFrameFBO != null && sourceTarget.getColorTexture() != null && currentFrameFBO.getColorTexture() != null) {
                fastCopyTexture2D(sourceTarget.getColorTexture(), currentFrameFBO.getColorTexture(), width, height);

                if (sourceTarget.getDepthTexture() != null && currentFrameFBO.getDepthTexture() != null) {
                    fastCopyTexture2D(sourceTarget.getDepthTexture(), currentFrameFBO.getDepthTexture(), width, height);
                }

                this.lastDepthTexture = currentFrameFBO.getDepthTexture();
                return true;
            }
        } catch (Throwable t) {
            LOGGER.error("Error capturing current frame textures", t);
        }
        return false;
    }

    /**
     * Phase 3: Captures mainRenderTarget immediately after GameRenderer.render3dHud() (3D World + 3D Hand,
     * prior to 2D GUI and screen vignette), enabling exact 3D viewmodel isolation and T=0.5 hand interpolation.
     */
    public synchronized boolean capturePostHandFrame(RenderTarget sourceTarget) {
        if (sourceTarget == null || sourceTarget.width <= 0 || sourceTarget.height <= 0) {
            return false;
        }

        ensureDimensions(sourceTarget.width, sourceTarget.height);

        try {
            if (currentPostHandFBO != null && sourceTarget.getColorTexture() != null && currentPostHandFBO.getColorTexture() != null) {
                fastCopyTexture2D(sourceTarget.getColorTexture(), currentPostHandFBO.getColorTexture(), width, height);
                this.capturedPostHandThisFrame = true;
                return true;
            }
        } catch (Throwable t) {
            LOGGER.error("Error capturing post-hand frame texture", t);
        }
        return false;
    }

    /**
     * Split-Frame Interleaving: snapshots the finished Base frame (3D world + HUD) so FramePacer
     * can present it at the start of frame N+1 instead of immediately after Interm(N).
     */
    public synchronized boolean capturePendingBaseFrame(RenderTarget sourceTarget) {
        if (sourceTarget == null || sourceTarget.width <= 0 || sourceTarget.height <= 0) {
            return false;
        }

        ensureDimensions(sourceTarget.width, sourceTarget.height);

        try {
            if (pendingBaseFBO != null && sourceTarget.getColorTexture() != null && pendingBaseFBO.getColorTexture() != null) {
                fastCopyTexture2D(sourceTarget.getColorTexture(), pendingBaseFBO.getColorTexture(), width, height);
                this.pendingBaseFrameReady = true;
                return true;
            }
        } catch (Throwable t) {
            LOGGER.error("Error capturing pending base frame texture", t);
        }
        return false;
    }

    public synchronized void advanceFrame() {
        if (ready) {
            // Swap previous and current world buffers
            if (currentFrameFBO != null && previousFrameFBO != null) {
                TextureTarget temp = previousFrameFBO;
                previousFrameFBO = currentFrameFBO;
                currentFrameFBO = temp;
            }
            // Swap previous and current post-hand buffers, or invalidate history when capture was skipped
            if (capturedPostHandThisFrame) {
                if (currentPostHandFBO != null && previousPostHandFBO != null) {
                    TextureTarget tempHand = previousPostHandFBO;
                    previousPostHandFBO = currentPostHandFBO;
                    currentPostHandFBO = tempHand;
                }
                hasPreviousPostHandFrame = true;
            } else {
                hasPreviousPostHandFrame = false;
            }
            capturedPostHandThisFrame = false;
            hasPreviousFrame = true;
            frameIndex++;
        }
    }

    public boolean isCapturedThisFrame() {
        return capturedThisFrame;
    }

    public void setCapturedThisFrame(boolean capturedThisFrame) {
        this.capturedThisFrame = capturedThisFrame;
    }

    public boolean isCapturedPostHandThisFrame() {
        return capturedPostHandThisFrame;
    }

    public void setCapturedPostHandThisFrame(boolean capturedPostHandThisFrame) {
        this.capturedPostHandThisFrame = capturedPostHandThisFrame;
    }

    public boolean hasPreviousPostHandFrame() {
        return hasPreviousPostHandFrame;
    }

    public synchronized void reset() {
        hasPreviousFrame = false;
        hasPreviousPostHandFrame = false;
        frameIndex = 0;
        capturedThisFrame = false;
        capturedPostHandThisFrame = false;
        pendingBaseFrameReady = false;
    }

    public synchronized void destroy() {
        destroyBuffers();
        width = 0;
        height = 0;
        ready = false;
        hasPreviousFrame = false;
        hasPreviousPostHandFrame = false;
        pendingBaseFrameReady = false;
        frameIndex = 0;
    }

    private void destroyBuffers() {
        try {
            FramePacer.getInstance().getShaderPass().invalidateFboCache();
        } catch (Throwable ignored) {
        }
        if (currentFrameFBO != null) {
            try { currentFrameFBO.destroyBuffers(); } catch (Throwable ignored) {}
            currentFrameFBO = null;
        }
        if (previousFrameFBO != null) {
            try { previousFrameFBO.destroyBuffers(); } catch (Throwable ignored) {}
            previousFrameFBO = null;
        }
        if (currentPostHandFBO != null) {
            try { currentPostHandFBO.destroyBuffers(); } catch (Throwable ignored) {}
            currentPostHandFBO = null;
        }
        if (previousPostHandFBO != null) {
            try { previousPostHandFBO.destroyBuffers(); } catch (Throwable ignored) {}
            previousPostHandFBO = null;
        }
        if (intermediateFrameFBO != null) {
            try { intermediateFrameFBO.destroyBuffers(); } catch (Throwable ignored) {}
            intermediateFrameFBO = null;
        }
        if (hudCompositeFBO != null) {
            try { hudCompositeFBO.destroyBuffers(); } catch (Throwable ignored) {}
            hudCompositeFBO = null;
        }
        if (entityMaskFBO != null) {
            try { entityMaskFBO.destroyBuffers(); } catch (Throwable ignored) {}
            entityMaskFBO = null;
        }
        if (pendingBaseFBO != null) {
            try { pendingBaseFBO.destroyBuffers(); } catch (Throwable ignored) {}
            pendingBaseFBO = null;
        }
        pendingBaseFrameReady = false;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public boolean isReady() {
        return ready;
    }

    public boolean hasPreviousFrame() {
        return hasPreviousFrame;
    }

    public long getFrameIndex() {
        return frameIndex;
    }

    public TextureTarget getCurrentFrameFBO() {
        return currentFrameFBO;
    }

    public TextureTarget getPreviousFrameFBO() {
        return previousFrameFBO;
    }

    public TextureTarget getCurrentPostHandFBO() {
        return currentPostHandFBO;
    }

    public TextureTarget getPreviousPostHandFBO() {
        return previousPostHandFBO;
    }

    public TextureTarget getIntermediateFrameFBO() {
        return intermediateFrameFBO;
    }

    public TextureTarget getHudCompositeFBO() {
        return hudCompositeFBO;
    }

    public TextureTarget getEntityMaskFBO() {
        return entityMaskFBO;
    }

    public TextureTarget getPendingBaseFBO() {
        return pendingBaseFBO;
    }

    public boolean isPendingBaseFrameReady() {
        return pendingBaseFrameReady;
    }

    public void setPendingBaseFrameReady(boolean pendingBaseFrameReady) {
        this.pendingBaseFrameReady = pendingBaseFrameReady;
    }

    public GpuTexture getLastDepthTexture() {
        return lastDepthTexture;
    }
}
