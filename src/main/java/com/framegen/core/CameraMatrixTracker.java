package com.framegen.core;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3d;

public class CameraMatrixTracker {

    private final Matrix4f currentViewMatrix = new Matrix4f();
    private final Matrix4f currentProjectionMatrix = new Matrix4f();
    private final Matrix4f currentViewProjectionMatrix = new Matrix4f();
    private final Matrix4f currentInvViewProjectionMatrix = new Matrix4f();

    private final Matrix4f previousViewMatrix = new Matrix4f();
    private final Matrix4f previousProjectionMatrix = new Matrix4f();
    private final Matrix4f previousViewProjectionMatrix = new Matrix4f();

    private final Matrix4f reprojectionMatrix = new Matrix4f();
    private final Matrix4f viewmodelReprojectionMatrix = new Matrix4f();
    private final Matrix4f midToPrevMatrix = new Matrix4f();
    private final Matrix4f midToCurrMatrix = new Matrix4f();
    private final Matrix4f midToPrevSkyMatrix = new Matrix4f();
    private final Matrix4f midToCurrSkyMatrix = new Matrix4f();
    private final Matrix4f currentViewmodelMatrix = new Matrix4f();
    private final Matrix4f previousViewmodelMatrix = new Matrix4f();

    private double currentCamX, currentCamY, currentCamZ;
    private double previousCamX, previousCamY, previousCamZ;

    private float angularDeltaDegrees = 0.0f;
    private float translationDelta = 0.0f;
    private float angularVelocityDegPerSec = 0.0f;
    private float smoothedAngularVelocityDegPerSec = 0.0f;
    private float translationVelocityBlocksPerSec = 0.0f;
    private float lastFrameDurationSeconds = 0.016666f;
    private boolean forwardZProjection = false;

    private boolean hasPreviousFrame = false;
    private boolean initialized = false;

    private static CameraMatrixTracker INSTANCE;

    public CameraMatrixTracker() {
    }

    public static synchronized CameraMatrixTracker getInstance() {
        if (INSTANCE == null) {
            INSTANCE = new CameraMatrixTracker();
        }
        return INSTANCE;
    }

    public synchronized void updateMatrices(Matrix4f viewMatrix, Matrix4f projectionMatrix, double camX, double camY, double camZ) {
        updateMatrices(viewMatrix, projectionMatrix, camX, camY, camZ, 1.0 / 60.0);
    }

    public synchronized void updateMatrices(Matrix4f viewMatrix, Matrix4f projectionMatrix, double camX, double camY, double camZ, double frameDeltaSeconds) {
        this.lastFrameDurationSeconds = (float) frameDeltaSeconds;
        if (initialized) {
            previousViewMatrix.set(currentViewMatrix);
            previousProjectionMatrix.set(currentProjectionMatrix);
            previousViewProjectionMatrix.set(currentViewProjectionMatrix);
            previousCamX = currentCamX;
            previousCamY = currentCamY;
            previousCamZ = currentCamZ;
            hasPreviousFrame = true;
        }

        currentViewMatrix.set(viewMatrix);
        currentProjectionMatrix.set(projectionMatrix);
        this.forwardZProjection = isForwardZProjection(projectionMatrix);
        currentViewProjectionMatrix.set(projectionMatrix).mul(viewMatrix);
        currentInvViewProjectionMatrix.set(currentViewProjectionMatrix).invert();

        if (!currentInvViewProjectionMatrix.isFinite()) {
            currentInvViewProjectionMatrix.identity();
        }

        currentCamX = camX;
        currentCamY = camY;
        currentCamZ = camZ;
        initialized = true;

        if (hasPreviousFrame) {
            double dx = currentCamX - previousCamX;
            double dy = currentCamY - previousCamY;
            double dz = currentCamZ - previousCamZ;
            this.translationDelta = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);

            // Compute camera forward vectors in 64-bit double precision and use atan2(|u x v|, u . v)
            // instead of 32-bit float acos(dot), eliminating float32 ULP noise near dot=1.0 that previously
            // caused false ~0.115 deg angular spikes and false rateGated triggers at high frame rates.
            Vector3d prevForward = new Vector3d(-previousViewMatrix.m02(), -previousViewMatrix.m12(), -previousViewMatrix.m22());
            Vector3d currForward = new Vector3d(-currentViewMatrix.m02(), -currentViewMatrix.m12(), -currentViewMatrix.m22());
            if (prevForward.lengthSquared() > 1e-12) {
                prevForward.normalize();
            }
            if (currForward.lengthSquared() > 1e-12) {
                currForward.normalize();
            }

            Vector3d cross = new Vector3d();
            prevForward.cross(currForward, cross);
            double crossLen = cross.length();
            double dot = Math.max(-1.0, Math.min(1.0, prevForward.dot(currForward)));
            double angleRad = Math.atan2(crossLen, dot);
            this.angularDeltaDegrees = (float) Math.toDegrees(angleRad);

            double safeDt = Math.max(frameDeltaSeconds, 0.0005);
            this.angularVelocityDegPerSec = (float) (this.angularDeltaDegrees / safeDt);
            this.translationVelocityBlocksPerSec = (float) (this.translationDelta / safeDt);

            // Smooth angular velocity over a ~20 ms window so a single USB mouse poll landing inside a
            // short high-FPS frame (e.g., 3-4 ms) never causes false instantaneous rateGated snaps.
            double emaAlpha = Math.min(1.0, safeDt / 0.020);
            this.smoothedAngularVelocityDegPerSec = (float) (this.smoothedAngularVelocityDegPerSec * (1.0 - emaAlpha)
                    + this.angularVelocityDegPerSec * emaAlpha);

            float deltaX = (float) dx;
            float deltaY = (float) dy;
            float deltaZ = (float) dz;

            // Static world terrain reprojection
            Matrix4f camTranslation = new Matrix4f().translation(deltaX, deltaY, deltaZ);
            reprojectionMatrix.set(previousViewProjectionMatrix)
                    .mul(camTranslation)
                    .mul(currentInvViewProjectionMatrix);

            if (!reprojectionMatrix.isFinite()) {
                reprojectionMatrix.identity();
            }

            // Dedicated Viewmodel rotation-only fallback (if pose not explicitly set via updateViewmodelPose)
            viewmodelReprojectionMatrix.set(previousViewProjectionMatrix)
                    .mul(currentInvViewProjectionMatrix);

            if (!viewmodelReprojectionMatrix.isFinite()) {
                viewmodelReprojectionMatrix.identity();
            }

            // Midpoint pose synthesis & dual reprojection matrices
            computeMidpointMatrices(deltaX, deltaY, deltaZ);
        } else {
            this.angularDeltaDegrees = 0.0f;
            this.translationDelta = 0.0f;
            this.angularVelocityDegPerSec = 0.0f;
            this.smoothedAngularVelocityDegPerSec = 0.0f;
            this.translationVelocityBlocksPerSec = 0.0f;
            this.midToPrevMatrix.identity();
            this.midToCurrMatrix.identity();
            this.midToPrevSkyMatrix.identity();
            this.midToCurrSkyMatrix.identity();
        }
    }

    public synchronized void updateViewmodelPose(Matrix4f viewmodelPoseMatrix, Matrix4f projectionMatrix) {
        if (hasPreviousFrame) {
            previousViewmodelMatrix.set(currentViewmodelMatrix);
        }
        currentViewmodelMatrix.set(viewmodelPoseMatrix);

        if (hasPreviousFrame) {
            Matrix4f prevVMVP = new Matrix4f(previousProjectionMatrix).mul(previousViewmodelMatrix);
            Matrix4f currVMVP = new Matrix4f(projectionMatrix).mul(currentViewmodelMatrix);
            Matrix4f currInvVMVP = new Matrix4f(currVMVP).invert();
            if (currInvVMVP.isFinite()) {
                viewmodelReprojectionMatrix.set(prevVMVP).mul(currInvVMVP);
            }
        }
    }

    public synchronized Matrix4f getInterpolatedViewProjection(float t) {
        if (!hasPreviousFrame) {
            return new Matrix4f(currentViewProjectionMatrix);
        }

        // Interpolate View Matrix between previous and current
        Matrix4f interpView = new Matrix4f();
        previousViewMatrix.lerp(currentViewMatrix, t, interpView);

        Matrix4f interpProj = new Matrix4f();
        previousProjectionMatrix.lerp(currentProjectionMatrix, t, interpProj);

        return new Matrix4f(interpProj).mul(interpView);
    }

    public synchronized void reset() {
        hasPreviousFrame = false;
        initialized = false;
        angularDeltaDegrees = 0.0f;
        translationDelta = 0.0f;
        angularVelocityDegPerSec = 0.0f;
        smoothedAngularVelocityDegPerSec = 0.0f;
        translationVelocityBlocksPerSec = 0.0f;
        forwardZProjection = false;
        currentViewMatrix.identity();
        currentProjectionMatrix.identity();
        currentViewProjectionMatrix.identity();
        currentInvViewProjectionMatrix.identity();
        previousViewMatrix.identity();
        previousProjectionMatrix.identity();
        previousViewProjectionMatrix.identity();
        reprojectionMatrix.identity();
        viewmodelReprojectionMatrix.identity();
        midToPrevMatrix.identity();
        midToCurrMatrix.identity();
        midToPrevSkyMatrix.identity();
        midToCurrSkyMatrix.identity();
    }

    public synchronized boolean hasPreviousFrame() {
        return hasPreviousFrame;
    }

    public synchronized float getAngularDeltaDegrees() {
        return angularDeltaDegrees;
    }

    public synchronized float getTranslationDelta() {
        return translationDelta;
    }

    public synchronized float getAngularVelocityDegPerSec() {
        return angularVelocityDegPerSec;
    }

    public synchronized float getTranslationVelocityBlocksPerSec() {
        return translationVelocityBlocksPerSec;
    }

    public synchronized float getLastFrameDurationSeconds() {
        return lastFrameDurationSeconds;
    }

    public synchronized boolean isVelocityGated(float maxAngularVelocityDegPerSec, float maxTranslationVelocityBlocksPerSec) {
        return isVelocityGated(maxAngularVelocityDegPerSec, maxTranslationVelocityBlocksPerSec, 15.0f, 50.0f);
    }

    public synchronized boolean isVelocityGated(
            float maxAngularVelocityDegPerSec,
            float maxTranslationVelocityBlocksPerSec,
            float maxAbsoluteAngleThreshold,
            float maxFrameDurationThresholdMs
    ) {
        if (!hasPreviousFrame) {
            return true;
        }
        // Stationary camera (Omega ~ 0 deg/s, delta ~ 0) never causes camera disocclusion voids,
        // so server tick spikes (>50ms) while standing still must not falsely trigger GATED (SNAP).
        boolean cameraMoved = angularDeltaDegrees > 0.05f || translationDelta > 0.01f;
        if (!cameraMoved) {
            return false;
        }
        boolean rateGated = smoothedAngularVelocityDegPerSec > maxAngularVelocityDegPerSec
                || translationVelocityBlocksPerSec > maxTranslationVelocityBlocksPerSec;
        boolean lagOrSnapGated = angularDeltaDegrees > maxAbsoluteAngleThreshold
                || lastFrameDurationSeconds > (maxFrameDurationThresholdMs / 1000.0f);
        return rateGated || lagOrSnapGated;
    }

    public Matrix4f getCurrentViewMatrix() {
        return new Matrix4f(currentViewMatrix);
    }

    public Matrix4f getCurrentProjectionMatrix() {
        return new Matrix4f(currentProjectionMatrix);
    }

    public Matrix4f getCurrentViewProjectionMatrix() {
        return new Matrix4f(currentViewProjectionMatrix);
    }

    public Matrix4f getCurrentInvViewProjectionMatrix() {
        return new Matrix4f(currentInvViewProjectionMatrix);
    }

    public Matrix4f getPreviousViewMatrix() {
        return new Matrix4f(previousViewMatrix);
    }

    public Matrix4f getPreviousProjectionMatrix() {
        return new Matrix4f(previousProjectionMatrix);
    }

    public Matrix4f getPreviousViewProjectionMatrix() {
        return new Matrix4f(previousViewProjectionMatrix);
    }

    public Matrix4f getReprojectionMatrix() {
        return new Matrix4f(reprojectionMatrix);
    }

    public Matrix4f getViewmodelReprojectionMatrix() {
        return new Matrix4f(viewmodelReprojectionMatrix);
    }

    public double getCurrentCamX() {
        return currentCamX;
    }

    public double getCurrentCamY() {
        return currentCamY;
    }

    public double getCurrentCamZ() {
        return currentCamZ;
    }

    public double getPreviousCamX() {
        return previousCamX;
    }

    public double getPreviousCamY() {
        return previousCamY;
    }

    public double getPreviousCamZ() {
        return previousCamZ;
    }

    private void computeMidpointMatrices(float deltaX, float deltaY, float deltaZ) {
        Quaternionf qPrev = new Quaternionf().setFromNormalized(previousViewMatrix);
        Quaternionf qCurr = new Quaternionf().setFromNormalized(currentViewMatrix);
        Quaternionf qMid = qPrev.slerp(qCurr, 0.5f, new Quaternionf());
        Matrix4f midViewMatrix = new Matrix4f().rotation(qMid);

        Matrix4f midProjMatrix = new Matrix4f(currentProjectionMatrix);
        float m00 = previousProjectionMatrix.m00() + (currentProjectionMatrix.m00() - previousProjectionMatrix.m00()) * 0.5f;
        float m11 = previousProjectionMatrix.m11() + (currentProjectionMatrix.m11() - previousProjectionMatrix.m11()) * 0.5f;
        midProjMatrix.m00(m00);
        midProjMatrix.m11(m11);

        Matrix4f midVP = new Matrix4f(midProjMatrix).mul(midViewMatrix);
        Matrix4f invMidVP = new Matrix4f(midVP).invert();
        if (!invMidVP.isFinite()) {
            invMidVP.identity();
        }

        Matrix4f transToPrev = new Matrix4f().translation(0.5f * deltaX, 0.5f * deltaY, 0.5f * deltaZ);
        midToPrevMatrix.set(previousViewProjectionMatrix).mul(transToPrev).mul(invMidVP);
        if (!midToPrevMatrix.isFinite()) {
            midToPrevMatrix.identity();
        }

        Matrix4f transToCurr = new Matrix4f().translation(-0.5f * deltaX, -0.5f * deltaY, -0.5f * deltaZ);
        midToCurrMatrix.set(currentViewProjectionMatrix).mul(transToCurr).mul(invMidVP);
        if (!midToCurrMatrix.isFinite()) {
            midToCurrMatrix.identity();
        }

        midToPrevSkyMatrix.set(previousViewProjectionMatrix).mul(invMidVP);
        if (!midToPrevSkyMatrix.isFinite()) {
            midToPrevSkyMatrix.identity();
        }

        midToCurrSkyMatrix.set(currentViewProjectionMatrix).mul(invMidVP);
        if (!midToCurrSkyMatrix.isFinite()) {
            midToCurrSkyMatrix.identity();
        }
    }

    /**
     * Detects whether a perspective projection matrix uses Forward-Z (negative m32) vs. Blaze3D Reverse-Z (positive m32).
     */
    public static boolean isForwardZProjection(Matrix4f projectionMatrix) {
        return projectionMatrix != null && projectionMatrix.m32() < 0.0f;
    }

    public synchronized boolean isForwardZProjection() {
        return forwardZProjection;
    }

    public synchronized float getSmoothedAngularVelocityDegPerSec() {
        return smoothedAngularVelocityDegPerSec;
    }

    public synchronized Matrix4f getMidToPrevMatrix() {
        return new Matrix4f(midToPrevMatrix);
    }

    public synchronized Matrix4f getMidToCurrMatrix() {
        return new Matrix4f(midToCurrMatrix);
    }

    public synchronized Matrix4f getMidToPrevSkyMatrix() {
        return new Matrix4f(midToPrevSkyMatrix);
    }

    public synchronized Matrix4f getMidToCurrSkyMatrix() {
        return new Matrix4f(midToCurrSkyMatrix);
    }
}
