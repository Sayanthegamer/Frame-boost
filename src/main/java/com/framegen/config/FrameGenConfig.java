package com.framegen.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class FrameGenConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("FrameGenConfig");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path DEFAULT_PATH = Paths.get("config", "framegen.json");
    private static final int CURRENT_SCHEMA_VERSION = 3;

    private static FrameGenConfig INSTANCE;

    private int configSchemaVersion = CURRENT_SCHEMA_VERSION;
    private boolean enabled = true;
    private float interpolationFactor = 0.5f;
    private boolean debugOverlayEnabled = true;
    private float depthDilationRadius = 1.0f;
    private boolean velocityGatingEnabled = true;
    private float maxAngularVelocityThreshold = 720.0f; // degrees / second
    private float maxTranslationVelocityThreshold = 50.0f; // blocks / second
    private float maxAbsoluteAngleThreshold = 15.0f; // degrees hard snap ceiling
    private float maxFrameDurationThresholdMs = 50.0f; // ms hard lag spike ceiling (20 FPS)
    private boolean opticalFlowEnabled = true;
    private int opticalFlowQualityMode = 1; // 0 = OFF, 1 = PERFORMANCE (4-tap MX330 optimized), 2 = QUALITY (12-tap Ultra)
    private float opticalFlowSearchRadius = 3.0f; // pixels search radius for non-rigid motion
    private boolean entityMotionVectorsEnabled = true;
    private float entityVelocityMaxUv = 0.125f; // max UV displacement encoded into RG8 entity velocity buffer
    private boolean viewmodelMotionInterpolationEnabled = true; // Phase 3: 2x T=0.5 first-person hand & swing interpolation
    private boolean viewmodelInterpInPerfMode = false; // Skip expensive PostHand copy & 9-tap search in PERF mode
    private boolean debugSkipRender = false;
    private boolean debugLogGlDrift = false;
    private boolean debugLadderTintEnabled = false;
    private boolean debugCalibrationLog = false;
    private boolean cadencePacingEnabled = false;
    private boolean splitFrameInterleavingEnabled = true;

    public FrameGenConfig() {
    }

    public static synchronized FrameGenConfig getInstance() {
        if (INSTANCE == null) {
            INSTANCE = load(DEFAULT_PATH);
        }
        return INSTANCE;
    }

    public static FrameGenConfig load(Path path) {
        if (Files.exists(path)) {
            try (BufferedReader reader = Files.newBufferedReader(path)) {
                JsonObject jsonObject = JsonParser.parseReader(reader).getAsJsonObject();
                int schemaVersion = jsonObject.has("configSchemaVersion")
                        ? jsonObject.get("configSchemaVersion").getAsInt()
                        : 1;
                FrameGenConfig config = GSON.fromJson(jsonObject, FrameGenConfig.class);
                if (config != null) {
                    config.configSchemaVersion = schemaVersion;
                    boolean migrated = false;
                    if (config.configSchemaVersion < CURRENT_SCHEMA_VERSION) {
                        // ADR-0006: Replace blocking render-thread sleep default with zero-sleep split-frame interleaving
                        config.cadencePacingEnabled = false;
                        config.splitFrameInterleavingEnabled = true;
                        config.configSchemaVersion = CURRENT_SCHEMA_VERSION;
                        migrated = true;
                    }
                    config.validate();
                    if (migrated) {
                        save(config, path);
                    }
                    return config;
                }
            } catch (Exception e) {
                LOGGER.error("Failed to load framegen config from {}, falling back to defaults", path, e);
            }
        }
        FrameGenConfig defaultConfig = new FrameGenConfig();
        save(defaultConfig, path);
        return defaultConfig;
    }

    public static void save(FrameGenConfig config, Path path) {
        if (config == null) return;
        config.validate();
        try {
            if (path.getParent() != null && !Files.exists(path.getParent())) {
                Files.createDirectories(path.getParent());
            }
            try (BufferedWriter writer = Files.newBufferedWriter(path)) {
                GSON.toJson(config, writer);
            }
        } catch (IOException e) {
            LOGGER.error("Failed to save framegen config to {}", path, e);
        }
    }

    public void save() {
        save(this, DEFAULT_PATH);
    }

    public void validate() {
        if (this.interpolationFactor < 0.0f) {
            this.interpolationFactor = 0.0f;
        } else if (this.interpolationFactor > 1.0f) {
            this.interpolationFactor = 1.0f;
        }

        if (this.depthDilationRadius < 0.0f) {
            this.depthDilationRadius = 0.0f;
        } else if (this.depthDilationRadius > 5.0f) {
            this.depthDilationRadius = 5.0f;
        }

        if (this.maxAngularVelocityThreshold < 10.0f) {
            this.maxAngularVelocityThreshold = 10.0f;
        } else if (this.maxAngularVelocityThreshold > 7200.0f) {
            this.maxAngularVelocityThreshold = 7200.0f;
        }

        if (this.maxTranslationVelocityThreshold < 1.0f) {
            this.maxTranslationVelocityThreshold = 1.0f;
        } else if (this.maxTranslationVelocityThreshold > 500.0f) {
            this.maxTranslationVelocityThreshold = 500.0f;
        }

        if (this.maxAbsoluteAngleThreshold < 1.0f) {
            this.maxAbsoluteAngleThreshold = 1.0f;
        } else if (this.maxAbsoluteAngleThreshold > 90.0f) {
            this.maxAbsoluteAngleThreshold = 90.0f;
        }

        if (this.maxFrameDurationThresholdMs < 10.0f) {
            this.maxFrameDurationThresholdMs = 10.0f;
        } else if (this.maxFrameDurationThresholdMs > 500.0f) {
            this.maxFrameDurationThresholdMs = 500.0f;
        }

        if (this.opticalFlowQualityMode < 0) {
            this.opticalFlowQualityMode = 0;
        } else if (this.opticalFlowQualityMode > 2) {
            this.opticalFlowQualityMode = 2;
        }

        if (this.opticalFlowSearchRadius < 0.0f) {
            this.opticalFlowSearchRadius = 0.0f;
        } else if (this.opticalFlowSearchRadius > 8.0f) {
            this.opticalFlowSearchRadius = 8.0f;
        }

        if (this.entityVelocityMaxUv < 0.01f) {
            this.entityVelocityMaxUv = 0.01f;
        } else if (this.entityVelocityMaxUv > 0.5f) {
            this.entityVelocityMaxUv = 0.5f;
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean toggleEnabled() {
        this.enabled = !this.enabled;
        return this.enabled;
    }

    public boolean toggleCadencePacing() {
        this.cadencePacingEnabled = !this.cadencePacingEnabled;
        if (this.cadencePacingEnabled) {
            this.splitFrameInterleavingEnabled = false;
        }
        return this.cadencePacingEnabled;
    }

    /**
     * Cycles presentation pacing mode:
     * 1 (SPLIT-FRAME zero-sleep interleaving) -> 0 (UNPACED immediate) -> 2 (SLEEP legacy wait) -> 1 (SPLIT-FRAME).
     */
    public int cyclePacingMode() {
        int current = getPacingMode();
        if (current == 1) {
            this.splitFrameInterleavingEnabled = false;
            this.cadencePacingEnabled = false;
            return 0;
        } else if (current == 0) {
            this.splitFrameInterleavingEnabled = false;
            this.cadencePacingEnabled = true;
            return 2;
        } else {
            this.splitFrameInterleavingEnabled = true;
            this.cadencePacingEnabled = false;
            return 1;
        }
    }

    public int getPacingMode() {
        if (this.splitFrameInterleavingEnabled) {
            return 1;
        }
        return this.cadencePacingEnabled ? 2 : 0;
    }

    public String getPacingModeLabel() {
        return switch (getPacingMode()) {
            case 1 -> "SPLIT";
            case 2 -> "SLEEP";
            default -> "UNPACED";
        };
    }

    /**
     * Cycles opticalFlowQualityMode: 1 (PERFORMANCE) -> 2 (QUALITY) -> 0 (OFF) -> 1 (PERFORMANCE).
     */
    public int cycleOpticalFlowQualityMode() {
        if (!this.opticalFlowEnabled || this.opticalFlowQualityMode == 0) {
            this.opticalFlowEnabled = true;
            this.opticalFlowQualityMode = 1;
        } else if (this.opticalFlowQualityMode == 1) {
            this.opticalFlowQualityMode = 2;
        } else {
            this.opticalFlowQualityMode = 0;
            this.opticalFlowEnabled = false;
        }
        return this.opticalFlowQualityMode;
    }

    public String getOpticalFlowPresetLabel() {
        if (!this.opticalFlowEnabled || this.opticalFlowQualityMode == 0) {
            return "OFF";
        }
        return this.opticalFlowQualityMode == 1 ? "PERF" : "QUAL";
    }

    public float getInterpolationFactor() {
        return interpolationFactor;
    }

    public void setInterpolationFactor(float interpolationFactor) {
        this.interpolationFactor = interpolationFactor;
        validate();
    }

    public boolean isDebugOverlayEnabled() {
        return debugOverlayEnabled;
    }

    public void setDebugOverlayEnabled(boolean debugOverlayEnabled) {
        this.debugOverlayEnabled = debugOverlayEnabled;
    }

    public float getDepthDilationRadius() {
        return depthDilationRadius;
    }

    public void setDepthDilationRadius(float depthDilationRadius) {
        this.depthDilationRadius = depthDilationRadius;
        validate();
    }

    public boolean isVelocityGatingEnabled() {
        return velocityGatingEnabled;
    }

    public void setVelocityGatingEnabled(boolean velocityGatingEnabled) {
        this.velocityGatingEnabled = velocityGatingEnabled;
    }

    public float getMaxAngularVelocityThreshold() {
        return maxAngularVelocityThreshold;
    }

    public void setMaxAngularVelocityThreshold(float maxAngularVelocityThreshold) {
        this.maxAngularVelocityThreshold = maxAngularVelocityThreshold;
        validate();
    }

    public float getMaxTranslationVelocityThreshold() {
        return maxTranslationVelocityThreshold;
    }

    public void setMaxTranslationVelocityThreshold(float maxTranslationVelocityThreshold) {
        this.maxTranslationVelocityThreshold = maxTranslationVelocityThreshold;
        validate();
    }

    public float getMaxAbsoluteAngleThreshold() {
        return maxAbsoluteAngleThreshold;
    }

    public void setMaxAbsoluteAngleThreshold(float maxAbsoluteAngleThreshold) {
        this.maxAbsoluteAngleThreshold = maxAbsoluteAngleThreshold;
        validate();
    }

    public float getMaxFrameDurationThresholdMs() {
        return maxFrameDurationThresholdMs;
    }

    public void setMaxFrameDurationThresholdMs(float maxFrameDurationThresholdMs) {
        this.maxFrameDurationThresholdMs = maxFrameDurationThresholdMs;
        validate();
    }

    public boolean isOpticalFlowEnabled() {
        return opticalFlowEnabled;
    }

    public void setOpticalFlowEnabled(boolean opticalFlowEnabled) {
        this.opticalFlowEnabled = opticalFlowEnabled;
    }

    public int getOpticalFlowQualityMode() {
        return opticalFlowQualityMode;
    }

    public void setOpticalFlowQualityMode(int opticalFlowQualityMode) {
        this.opticalFlowQualityMode = opticalFlowQualityMode;
        validate();
    }

    public float getOpticalFlowSearchRadius() {
        return opticalFlowSearchRadius;
    }

    public void setOpticalFlowSearchRadius(float opticalFlowSearchRadius) {
        this.opticalFlowSearchRadius = opticalFlowSearchRadius;
        validate();
    }

    public boolean isEntityMotionVectorsEnabled() {
        return entityMotionVectorsEnabled;
    }

    public void setEntityMotionVectorsEnabled(boolean entityMotionVectorsEnabled) {
        this.entityMotionVectorsEnabled = entityMotionVectorsEnabled;
    }

    public float getEntityVelocityMaxUv() {
        return entityVelocityMaxUv;
    }

    public void setEntityVelocityMaxUv(float entityVelocityMaxUv) {
        this.entityVelocityMaxUv = entityVelocityMaxUv;
        validate();
    }

    public boolean isViewmodelMotionInterpolationEnabled() {
        return viewmodelMotionInterpolationEnabled;
    }

    public void setViewmodelMotionInterpolationEnabled(boolean viewmodelMotionInterpolationEnabled) {
        this.viewmodelMotionInterpolationEnabled = viewmodelMotionInterpolationEnabled;
    }

    public boolean isViewmodelInterpInPerfMode() {
        return viewmodelInterpInPerfMode;
    }

    public void setViewmodelInterpInPerfMode(boolean viewmodelInterpInPerfMode) {
        this.viewmodelInterpInPerfMode = viewmodelInterpInPerfMode;
    }

    public boolean isDebugSkipRender() {
        return debugSkipRender;
    }

    public void setDebugSkipRender(boolean debugSkipRender) {
        this.debugSkipRender = debugSkipRender;
    }

    public boolean isDebugLogGlDrift() {
        return debugLogGlDrift;
    }

    public void setDebugLogGlDrift(boolean debugLogGlDrift) {
        this.debugLogGlDrift = debugLogGlDrift;
    }

    public boolean isDebugLadderTintEnabled() {
        return debugLadderTintEnabled;
    }

    public void setDebugLadderTintEnabled(boolean debugLadderTintEnabled) {
        this.debugLadderTintEnabled = debugLadderTintEnabled;
    }

    public boolean isDebugCalibrationLog() {
        return debugCalibrationLog;
    }

    public void setDebugCalibrationLog(boolean debugCalibrationLog) {
        this.debugCalibrationLog = debugCalibrationLog;
    }

    public boolean isCadencePacingEnabled() {
        return cadencePacingEnabled;
    }

    public void setCadencePacingEnabled(boolean cadencePacingEnabled) {
        this.cadencePacingEnabled = cadencePacingEnabled;
    }

    public boolean isSplitFrameInterleavingEnabled() {
        return splitFrameInterleavingEnabled;
    }

    public void setSplitFrameInterleavingEnabled(boolean splitFrameInterleavingEnabled) {
        this.splitFrameInterleavingEnabled = splitFrameInterleavingEnabled;
    }

    public int getConfigSchemaVersion() {
        return configSchemaVersion;
    }
}
