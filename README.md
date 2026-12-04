# Frame Boost

2x frame generation mod for Minecraft Java Edition (26.3, Fabric, OpenGL 3.3+).

[![Build Status](https://github.com/Sayanthegamer/Frame-boost/actions/workflows/build.yml/badge.svg)](https://github.com/Sayanthegamer/Frame-boost/actions/workflows/build.yml)
[![Minecraft](https://img.shields.io/badge/Minecraft-26.3-brightgreen.svg)](https://www.minecraft.net/)
[![Fabric](https://img.shields.io/badge/ModLoader-Fabric-blue.svg)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-25%2B-orange.svg)](https://openjdk.org/)
[![License](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

Frame Boost (`v1.2.1`) synthesizes an intermediate frame at `T = 0.5` between rendered Minecraft frames using GLSL fragment shaders. It reprojects the 3D world from the Reverse-Z depth buffer, applies optical flow for non-rigid motion (water, particles, fire), tracks moving entities in 3D, and separates the first-person hand and 2D HUD so overlays stay sharp.

Works across NVIDIA (including MX-series laptop GPUs), AMD, Intel, and Apple Silicon GPUs without vendor frame-gen hardware.

## How It Works

1. **Reverse-Z World Reprojection:** Uses 5-tap cross depth dilation and CPU-side projection direction detection (`uIsForwardZ`) to avoid sky bleed on thin blocks (leaves, fences, grass) while keeping refinement loops single-tap.
2. **Optical Flow (`F9`):** Symmetric flow estimation at `T = 0.5` for animated textures and particles, skipping static terrain and dominated candidates to save memory bandwidth.
3. **Per-Entity Motion Vectors:** Reads active entities directly from `ClientLevel`, subtracts camera motion, and applies Reverse-Z depth occlusion culling so background entities do not smear over foreground geometry.
4. **3-Layer Hand & HUD Compositing:** Isolates the 3D viewmodel from 2D GUI elements (`hud_composite.fsh`), with a top-20% early-out. In `PERF` mode, full-screen `PostHand` copies and 9-tap hand search are skipped by default (`viewmodelInterpInPerfMode = false`) to reduce GPU bandwidth usage.
5. **Presentation Pacing (`F10`):** Supports `SPLIT` (split-frame interleaving), `UNPACED` (immediate dual swap), and `SLEEP` (half-interval wait).
6. **F3 Telemetry:** Shows base FPS, effective Hz, CPU render time, shader reprojection time, `Flow`, `Pace`, `Swap`, angular velocity (`Omega`), entity count (`EntMV`), and cap/backend warnings (`[VSYNC CAP]`, `[FPS CAP]`, `[VULKAN UNSUPPORTED]`).

## Controls

| Key | Action | Notes |
| :--- | :--- | :--- |
| `F8` | Toggle Frame Generation | Enable/disable 2x frame generation at runtime |
| `F9` | Cycle Optical Flow | `PERF` (4-tap fast) / `QUAL` (12-tap + 3D hand interpolation) / `OFF` |
| `F10` | Cycle Pacing Mode | `SPLIT` / `UNPACED` / `SLEEP` |
| `F3` | Debug Overlay | Displays `[FrameGen 2x]` stats and bottleneck warnings |

## Recommended Settings

- **Renderer:** OpenGL (Vulkan is not supported)
- **Video Settings:** Set **VSync** to `OFF` and **Max Framerate** to `Unlimited`
- **Presets:** For MX 330 or high-FPS setups, **`F9: PERF` + `F10: UNPACED`** gives the highest frame throughput; use **`F9: QUAL`** if you have extra GPU headroom and want full 3D hand interpolation.

## Config

Saved at `.minecraft/config/framegen.json` (schema v3; v1/v2 configs migrate automatically):

```json
{
  "configSchemaVersion": 3,
  "enabled": true,
  "interpolationFactor": 0.5,
  "debugOverlayEnabled": true,
  "depthDilationRadius": 1.0,
  "velocityGatingEnabled": true,
  "maxAngularVelocityThreshold": 720.0,
  "maxTranslationVelocityThreshold": 50.0,
  "maxAbsoluteAngleThreshold": 15.0,
  "maxFrameDurationThresholdMs": 50.0,
  "opticalFlowEnabled": true,
  "opticalFlowQualityMode": 1,
  "opticalFlowSearchRadius": 3.0,
  "entityMotionVectorsEnabled": true,
  "entityVelocityMaxUv": 0.125,
  "viewmodelMotionInterpolationEnabled": true,
  "viewmodelInterpInPerfMode": false,
  "debugLadderTintEnabled": false,
  "cadencePacingEnabled": false,
  "splitFrameInterleavingEnabled": true
}
```

## Building

Requires **Java 25+** and **Minecraft 26.3** (Fabric):

```powershell
.\gradlew.bat clean check test build --no-daemon --warning-mode all
```

Output JAR: `build/libs/framegen-1.2.1.jar`.
