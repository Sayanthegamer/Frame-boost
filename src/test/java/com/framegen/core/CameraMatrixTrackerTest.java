package com.framegen.core;

import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class CameraMatrixTrackerTest {

    private CameraMatrixTracker tracker;
    private Matrix4f proj;

    @BeforeEach
    void setUp() {
        tracker = new CameraMatrixTracker();
        proj = new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 0.05f, 1000.0f);
    }

    @Test
    void testInitialState() {
        assertThat(tracker.hasPreviousFrame()).isFalse();
    }

    @Test
    void testInitialStateIsVelocityGated() {
        assertThat(tracker.isVelocityGated(720.0f, 50.0f)).isTrue();
    }

    @Test
    void testFirstFrameRegistration() {
        Matrix4f view = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0);

        assertThat(tracker.hasPreviousFrame()).isFalse();
        assertThat(tracker.getCurrentViewMatrix()).isEqualTo(view);
        assertThat(tracker.getCurrentProjectionMatrix()).isEqualTo(proj);
    }

    @Test
    void testSecondFrameEnablesReprojection() {
        // Minecraft uses camera-relative rotation matrices (centered at origin)
        Matrix4f rotView1 = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(rotView1, proj, 0.0, 0.0, 0.0);

        Matrix4f rotView2 = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        // Camera translates right by +1 unit in world space
        tracker.updateMatrices(rotView2, proj, 1.0, 0.0, 0.0);

        assertThat(tracker.hasPreviousFrame()).isTrue();
        assertThat(tracker.getPreviousViewMatrix()).isEqualTo(rotView1);
        assertThat(tracker.getCurrentViewMatrix()).isEqualTo(rotView2);

        Matrix4f reproject = tracker.getReprojectionMatrix();
        assertThat(reproject).isNotNull();

        // In current frame (camera at x=1), a world point at (0, 0, -5) is at camera-relative (-1, 0, -5)
        Vector4f cam2RelPoint = new Vector4f(-1.0f, 0.0f, -5.0f, 1.0f);
        Vector4f currClip = new Vector4f();
        new Matrix4f(proj).mul(rotView2).transform(cam2RelPoint, currClip);
        Vector4f currNDC = new Vector4f(currClip.x / currClip.w, currClip.y / currClip.w, currClip.z / currClip.w, 1.0f);

        // Point is to the left in current frame's screen space
        assertThat(currNDC.x).isLessThan(0.0f);

        // Reproject current NDC into previous frame
        Vector4f reprojectedClip = new Vector4f();
        reproject.transform(currNDC, reprojectedClip);
        float reprojectedNDCX = reprojectedClip.x / reprojectedClip.w;

        // In previous frame (camera at x=0), the point at (0, 0, -5) was directly in front (ndcX = 0)
        assertThat(reprojectedNDCX).isCloseTo(0.0f, within(1e-4f));
    }

    @Test
    void testMatrixInterpolationHalfway() {
        Matrix4f view1 = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view1, proj, 0.0, 0.0, 0.0);

        Matrix4f view2 = new Matrix4f().lookAt(2, 0, 0, 2, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view2, proj, 2.0, 0.0, 0.0);

        Matrix4f interpVP = tracker.getInterpolatedViewProjection(0.5f);
        assertThat(interpVP).isNotNull();

        // Intermediate camera at t=0.5 should be at (1, 0, 0)
        // A point at (1, 0, -5) in world space should project to center (ndcX = 0)
        Vector4f worldPointAtX1 = new Vector4f(1.0f, 0.0f, -5.0f, 1.0f);
        Vector4f interpClip = new Vector4f();
        interpVP.transform(worldPointAtX1, interpClip);
        float interpNDCX = interpClip.x / interpClip.w;

        assertThat(interpNDCX).isCloseTo(0.0f, within(1e-3f));
    }

    @Test
    void testReset() {
        Matrix4f view = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0);
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0);
        assertThat(tracker.hasPreviousFrame()).isTrue();

        tracker.reset();
        assertThat(tracker.hasPreviousFrame()).isFalse();
    }

    @Test
    void testAngularVelocityCalculationZeroWhenStationary() {
        Matrix4f view = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);

        assertThat(tracker.getAngularDeltaDegrees()).isCloseTo(0.0f, within(1e-3f));
        assertThat(tracker.getAngularVelocityDegPerSec()).isCloseTo(0.0f, within(1e-3f));
        assertThat(tracker.getTranslationDelta()).isCloseTo(0.0f, within(1e-3f));
        assertThat(tracker.getTranslationVelocityBlocksPerSec()).isCloseTo(0.0f, within(1e-3f));
        assertThat(tracker.isVelocityGated(720.0f, 50.0f)).isFalse();
    }

    @Test
    void testAngularVelocity90DegreeSnapTriggersGating() {
        Matrix4f view1 = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0); // Looking forward (-Z)
        Matrix4f view2 = new Matrix4f().lookAt(0, 0, 0, 1, 0, 0, 0, 1, 0);  // Looking right (+X)

        tracker.updateMatrices(view1, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);
        tracker.updateMatrices(view2, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);

        assertThat(tracker.getAngularDeltaDegrees()).isCloseTo(90.0f, within(1e-2f));
        assertThat(tracker.getAngularVelocityDegPerSec()).isGreaterThan(5000.0f);
        assertThat(tracker.isVelocityGated(720.0f, 50.0f)).isTrue();
    }

    @Test
    void testAngularVelocityBelowThresholdDoesNotGate() {
        Matrix4f view1 = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        // Rotate 2 degrees yaw in 1/60s (120 deg/sec)
        float rad2 = (float) Math.toRadians(2.0);
        Matrix4f view2 = new Matrix4f().lookAt(0, 0, 0, (float) Math.sin(rad2), 0, -(float) Math.cos(rad2), 0, 1, 0);

        tracker.updateMatrices(view1, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);
        tracker.updateMatrices(view2, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);

        assertThat(tracker.getAngularDeltaDegrees()).isCloseTo(2.0f, within(1e-2f));
        assertThat(tracker.getAngularVelocityDegPerSec()).isCloseTo(120.0f, within(5.0f));
        assertThat(tracker.isVelocityGated(720.0f, 50.0f)).isFalse();
    }

    @Test
    void testTranslationVelocityTriggersGating() {
        Matrix4f view = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);
        // Teleport 20 blocks in 1/60s (1200 blocks/sec)
        tracker.updateMatrices(view, proj, 20.0, 0.0, 0.0, 1.0 / 60.0);

        assertThat(tracker.getTranslationDelta()).isCloseTo(20.0f, within(1e-3f));
        assertThat(tracker.getTranslationVelocityBlocksPerSec()).isGreaterThan(1000.0f);
        assertThat(tracker.isVelocityGated(720.0f, 50.0f)).isTrue();
    }

    @Test
    void testLagSpikeTriggersGatingEvenWithLowAngularRate() {
        Matrix4f view1 = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        // Rotate 20 degrees yaw during a 200ms lag spike (angular rate = 100 deg/sec < 720 deg/sec threshold)
        float rad20 = (float) Math.toRadians(20.0);
        Matrix4f view2 = new Matrix4f().lookAt(0, 0, 0, (float) Math.sin(rad20), 0, -(float) Math.cos(rad20), 0, 1, 0);

        tracker.updateMatrices(view1, proj, 0.0, 0.0, 0.0, 0.200);
        tracker.updateMatrices(view2, proj, 0.0, 0.0, 0.0, 0.200);

        assertThat(tracker.getAngularDeltaDegrees()).isCloseTo(20.0f, within(1e-2f));
        assertThat(tracker.getAngularVelocityDegPerSec()).isCloseTo(100.0f, within(5.0f));
        // Multi-condition gating catches the 200ms frame duration ceiling (> 50ms) and absolute angle ceiling (> 15 deg)
        assertThat(tracker.isVelocityGated(720.0f, 50.0f, 15.0f, 50.0f)).isTrue();
    }

    @Test
    void testStationaryCameraDoesNotGateOnServerTickLagSpike() {
        Matrix4f view = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);
        // Stationary camera during a 65ms server tick spike (~15 FPS)
        tracker.updateMatrices(view, proj, 0.0, 0.0, 0.0, 0.065);

        assertThat(tracker.getAngularDeltaDegrees()).isCloseTo(0.0f, within(1e-3f));
        assertThat(tracker.isVelocityGated(720.0f, 50.0f, 15.0f, 50.0f)).isFalse();
    }

    @Test
    void testViewmodelPoseStackUpdateWithBobbing() {
        Matrix4f vmPose1 = new Matrix4f().translation(0.2f, -0.2f, -0.4f);
        // Bob hand upward and sway slightly
        Matrix4f vmPose2 = new Matrix4f().translation(0.22f, -0.18f, -0.4f).rotateZ(0.05f);

        tracker.updateMatrices(new Matrix4f(), proj, 0.0, 0.0, 0.0, 1.0 / 60.0);
        tracker.updateViewmodelPose(vmPose1, proj);

        tracker.updateMatrices(new Matrix4f(), proj, 0.0, 0.0, 0.0, 1.0 / 60.0);
        tracker.updateViewmodelPose(vmPose2, proj);

        Matrix4f vmReproj = tracker.getViewmodelReprojectionMatrix();
        assertThat(vmReproj).isNotNull();
        assertThat(vmReproj.isFinite()).isTrue();
    }

    @Test
    void testMidpointReprojectionMatrices() {
        // Contract: initial/reset state returns identity
        assertThat(tracker.getMidToPrevMatrix()).isEqualTo(new Matrix4f().identity());
        assertThat(tracker.getMidToCurrMatrix()).isEqualTo(new Matrix4f().identity());
        assertThat(tracker.getMidToPrevSkyMatrix()).isEqualTo(new Matrix4f().identity());
        assertThat(tracker.getMidToCurrSkyMatrix()).isEqualTo(new Matrix4f().identity());

        // Register Frame 1: P_prev = (0, 0, 0), yaw = 0 deg
        Matrix4f view1 = new Matrix4f().rotation(new org.joml.Quaternionf());
        tracker.updateMatrices(view1, proj, 0.0, 0.0, 0.0, 1.0 / 60.0);

        // Still only 1 frame
        assertThat(tracker.getMidToPrevMatrix()).isEqualTo(new Matrix4f().identity());

        // Register Frame 2: P_curr = (2, 0, 0), yaw = 10 deg
        org.joml.Quaternionf qCurr = new org.joml.Quaternionf().rotateY((float) Math.toRadians(10.0));
        Matrix4f view2 = new Matrix4f().rotation(qCurr);
        tracker.updateMatrices(view2, proj, 2.0, 0.0, 0.0, 1.0 / 60.0);

        Matrix4f midToPrev = tracker.getMidToPrevMatrix();
        Matrix4f midToCurr = tracker.getMidToCurrMatrix();
        Matrix4f midToPrevSky = tracker.getMidToPrevSkyMatrix();
        Matrix4f midToCurrSky = tracker.getMidToCurrSkyMatrix();

        assertThat(midToPrev).isNotNull();
        assertThat(midToCurr).isNotNull();
        assertThat(midToPrevSky).isNotNull();
        assertThat(midToCurrSky).isNotNull();

        assertThat(midToPrev.isFinite()).isTrue();
        assertThat(midToCurr.isFinite()).isTrue();
        assertThat(midToPrevSky.isFinite()).isTrue();
        assertThat(midToCurrSky.isFinite()).isTrue();

        // End-to-end check on world point (0, 0, -10):
        // Midpoint camera pose: (1, 0, 0), yaw = 5 deg. Camera-relative point is (-1, 0, -10).
        org.joml.Quaternionf qMid = new org.joml.Quaternionf().slerp(qCurr, 0.5f, new org.joml.Quaternionf());
        Matrix4f midRot = new Matrix4f().rotation(qMid);
        Matrix4f midVP = new Matrix4f(proj).mul(midRot);

        Vector4f midClip = new Vector4f();
        midVP.transform(new Vector4f(-1.0f, 0.0f, -10.0f, 1.0f), midClip);
        Vector4f midNDC = new Vector4f(midClip.x / midClip.w, midClip.y / midClip.w, midClip.z / midClip.w, 1.0f);

        // Reproject to Frame 1 via tracker's MidToPrev
        Vector4f reprojectedPrevClip = new Vector4f();
        midToPrev.transform(midNDC, reprojectedPrevClip);
        float reprojectedPrevX = reprojectedPrevClip.x / reprojectedPrevClip.w;

        // In Frame 1 (camera at 0, 0, 0), world point (0, 0, -10) is center (x = 0)
        assertThat(reprojectedPrevX).isCloseTo(0.0f, within(1e-3f));

        // Reset check
        tracker.reset();
        assertThat(tracker.getMidToPrevMatrix()).isEqualTo(new Matrix4f().identity());
        assertThat(tracker.getMidToCurrMatrix()).isEqualTo(new Matrix4f().identity());
    }

    @Test
    void testForwardZVsReverseZProjectionDetection() {
        // Standard Forward-Z perspective matrix has negative m32
        assertThat(CameraMatrixTracker.isForwardZProjection(proj)).isTrue();

        // Blaze3D Reverse-Z (GL_ZERO_TO_ONE, near=0.05) has positive m32
        Matrix4f revZ = new Matrix4f().zero();
        revZ.m00(1.0f);
        revZ.m11(1.0f);
        revZ.m22(0.0f);
        revZ.m32(0.05f);
        revZ.m23(-1.0f);
        assertThat(CameraMatrixTracker.isForwardZProjection(revZ)).isFalse();
    }

    @Test
    void testHighFpsMousePollingSpikeDoesNotFalselyGateWhileSustainedFastSpinDoes() {
        Matrix4f view0 = new Matrix4f().lookAt(0, 0, 0, 0, 0, -1, 0, 1, 0);
        tracker.updateMatrices(view0, proj, 0.0, 0.0, 0.0, 0.004); // 250 FPS

        // Frame 1: quiet 4ms frame
        tracker.updateMatrices(view0, proj, 0.0, 0.0, 0.0, 0.004);
        assertThat(tracker.isVelocityGated(720.0f, 50.0f, 15.0f, 50.0f)).isFalse();

        // Frame 2: single 3.5-degree mouse poll lands inside a 4ms frame (instantaneous 875 deg/s > 720)
        float rad3_5 = (float) Math.toRadians(3.5);
        Matrix4f viewSpike = new Matrix4f().lookAt(0, 0, 0, (float) Math.sin(rad3_5), 0, -(float) Math.cos(rad3_5), 0, 1, 0);
        tracker.updateMatrices(viewSpike, proj, 0.0, 0.0, 0.0, 0.004);
        assertThat(tracker.isVelocityGated(720.0f, 50.0f, 15.0f, 50.0f)).isFalse();

        // Sustained fast rotation (>900 deg/s across several consecutive 4ms frames) MUST still gate
        double angle = rad3_5;
        for (int i = 0; i < 6; i++) {
            angle += Math.toRadians(4.0);
            Matrix4f viewFast = new Matrix4f().lookAt(0, 0, 0, (float) Math.sin(angle), 0, -(float) Math.cos(angle), 0, 1, 0);
            tracker.updateMatrices(viewFast, proj, 0.0, 0.0, 0.0, 0.004);
        }
        assertThat(tracker.isVelocityGated(720.0f, 50.0f, 15.0f, 50.0f)).isTrue();
    }
}
