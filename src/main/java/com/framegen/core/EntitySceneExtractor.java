package com.framegen.core;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * High-speed scene extractor that harvests rendered dynamic entities and their
 * sub-tick interpolated 3D world positions from Minecraft's active ClientLevel.
 * Uses direct typed calls for live Minecraft instances and MethodHandle accessors for headless mocks.
 */
public final class EntitySceneExtractor {
    private static final Logger LOGGER = LoggerFactory.getLogger("EntitySceneExtractor");

    private static volatile boolean reflectionInitialized = false;
    private static volatile boolean reflectionAvailable = true;

    private static MethodHandle mcLevelGetter;
    private static MethodHandle mcGetCameraEntityHandle;
    private static MethodHandle mcCameraEntityGetter;
    private static MethodHandle mcPlayerGetter;
    private static MethodHandle entitiesForRenderingHandle;

    private static MethodHandle entityGetIdHandle;
    private static MethodHandle entityGetXHandle;
    private static MethodHandle entityGetYHandle;
    private static MethodHandle entityGetZHandle;
    private static MethodHandle entityGetBbWidthHandle;
    private static MethodHandle entityGetBbHeightHandle;
    private static MethodHandle entityXoGetter;
    private static MethodHandle entityYoGetter;
    private static MethodHandle entityZoGetter;

    private EntitySceneExtractor() {
    }

    public static void extractEntities(Object minecraftInstance, float partialTick, EntityVelocityTracker tracker) {
        if (minecraftInstance == null || tracker == null) {
            return;
        }

        tracker.beginFrame();

        float clampedPartial = Math.max(0.0f, Math.min(1.0f, partialTick));

        if (minecraftInstance instanceof Minecraft mc) {
            extractEntitiesDirect(mc, clampedPartial, tracker);
            return;
        }

        if (!reflectionAvailable) {
            return;
        }

        try {
            if (!reflectionInitialized) {
                initializeReflection(minecraftInstance.getClass());
            }
            if (!reflectionAvailable || mcLevelGetter == null || entitiesForRenderingHandle == null) {
                return;
            }

            Object clientLevel = mcLevelGetter.invoke(minecraftInstance);
            if (clientLevel == null) {
                return;
            }

            Object cameraEntity = null;
            if (mcGetCameraEntityHandle != null) {
                cameraEntity = mcGetCameraEntityHandle.invoke(minecraftInstance);
            }
            if (cameraEntity == null && mcCameraEntityGetter != null) {
                cameraEntity = mcCameraEntityGetter.invoke(minecraftInstance);
            }
            if (cameraEntity == null && mcPlayerGetter != null) {
                cameraEntity = mcPlayerGetter.invoke(minecraftInstance);
            }

            if (cameraEntity != null && entityGetIdHandle == null) {
                initializeEntityAccessors(cameraEntity.getClass());
            }

            int cameraEntityId = -1;
            if (cameraEntity != null && entityGetIdHandle != null) {
                cameraEntityId = (int) entityGetIdHandle.invoke(cameraEntity);
            }

            Object iterableObj = entitiesForRenderingHandle.invoke(clientLevel);
            if (!(iterableObj instanceof Iterable<?> entities)) {
                return;
            }

            for (Object entity : entities) {
                if (entity == null) {
                    continue;
                }
                if (entityGetIdHandle == null) {
                    initializeEntityAccessors(entity.getClass());
                    if (entityGetIdHandle == null) {
                        break;
                    }
                    if (cameraEntity != null && cameraEntityId == -1) {
                        cameraEntityId = (int) entityGetIdHandle.invoke(cameraEntity);
                    }
                }

                int id = (int) entityGetIdHandle.invoke(entity);
                if (id == cameraEntityId) {
                    // Exclude the first-person camera player entity from world entity velocity quads
                    continue;
                }

                double currX = (double) entityGetXHandle.invoke(entity);
                double currY = (double) entityGetYHandle.invoke(entity);
                double currZ = (double) entityGetZHandle.invoke(entity);

                double renderX = currX;
                double renderY = currY;
                double renderZ = currZ;

                if (entityXoGetter != null && entityYoGetter != null && entityZoGetter != null) {
                    double xo = (double) entityXoGetter.invoke(entity);
                    double yo = (double) entityYoGetter.invoke(entity);
                    double zo = (double) entityZoGetter.invoke(entity);
                    renderX = xo + (currX - xo) * clampedPartial;
                    renderY = yo + (currY - yo) * clampedPartial;
                    renderZ = zo + (currZ - zo) * clampedPartial;
                }

                float width = entityGetBbWidthHandle != null ? (float) entityGetBbWidthHandle.invoke(entity) : 0.6f;
                float height = entityGetBbHeightHandle != null ? (float) entityGetBbHeightHandle.invoke(entity) : 1.8f;

                tracker.recordEntityPose(id, renderX, renderY, renderZ, width, height);
            }
        } catch (Throwable t) {
            LOGGER.debug("EntitySceneExtractor fallback (unable to read entity list this frame): {}", t.getMessage());
        }
    }

    private static void extractEntitiesDirect(Minecraft mc, float clampedPartial, EntityVelocityTracker tracker) {
        ClientLevel level = mc.level;
        if (level == null) {
            return;
        }
        Entity cameraEntity = mc.getCameraEntity();
        if (cameraEntity == null) {
            cameraEntity = mc.player;
        }
        int cameraEntityId = cameraEntity != null ? cameraEntity.getId() : -1;

        for (Entity entity : level.entitiesForRendering()) {
            if (entity == null) {
                continue;
            }
            int id = entity.getId();
            if (id == cameraEntityId) {
                continue;
            }
            double currX = entity.getX();
            double currY = entity.getY();
            double currZ = entity.getZ();
            double renderX = entity.xo + (currX - entity.xo) * clampedPartial;
            double renderY = entity.yo + (currY - entity.yo) * clampedPartial;
            double renderZ = entity.zo + (currZ - entity.zo) * clampedPartial;
            tracker.recordEntityPose(id, renderX, renderY, renderZ, entity.getBbWidth(), entity.getBbHeight());
        }
    }

    private static synchronized void initializeReflection(Class<?> mcClass) {
        if (reflectionInitialized) {
            return;
        }
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            Field levelField = findField(mcClass, "level");
            mcLevelGetter = levelField != null ? lookup.unreflectGetter(levelField) : null;
            mcGetCameraEntityHandle = unreflectNoArgMethod(lookup, mcClass, "getCameraEntity");
            Field camField = findField(mcClass, "cameraEntity");
            mcCameraEntityGetter = camField != null ? lookup.unreflectGetter(camField) : null;
            Field playerField = findField(mcClass, "player");
            mcPlayerGetter = playerField != null ? lookup.unreflectGetter(playerField) : null;
            if (levelField != null) {
                entitiesForRenderingHandle = unreflectNoArgMethod(lookup, levelField.getType(), "entitiesForRendering");
            }
            if (mcLevelGetter == null || entitiesForRenderingHandle == null) {
                reflectionAvailable = false;
            }
        } catch (Throwable t) {
            reflectionAvailable = false;
        } finally {
            reflectionInitialized = true;
        }
    }

    private static synchronized void initializeEntityAccessors(Class<?> entityClass) {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            entityGetIdHandle = unreflectNoArgMethod(lookup, entityClass, "getId");
            entityGetXHandle = unreflectNoArgMethod(lookup, entityClass, "getX");
            entityGetYHandle = unreflectNoArgMethod(lookup, entityClass, "getY");
            entityGetZHandle = unreflectNoArgMethod(lookup, entityClass, "getZ");
            entityGetBbWidthHandle = unreflectNoArgMethod(lookup, entityClass, "getBbWidth");
            entityGetBbHeightHandle = unreflectNoArgMethod(lookup, entityClass, "getBbHeight");
            entityXoGetter = unreflectGetter(lookup, entityClass, "xo");
            entityYoGetter = unreflectGetter(lookup, entityClass, "yo");
            entityZoGetter = unreflectGetter(lookup, entityClass, "zo");
        } catch (Throwable ignored) {
        }
    }

    private static MethodHandle unreflectGetter(MethodHandles.Lookup lookup, Class<?> clazz, String name) throws IllegalAccessException {
        Field f = findField(clazz, name);
        return f != null ? lookup.unreflectGetter(f) : null;
    }

    private static MethodHandle unreflectNoArgMethod(MethodHandles.Lookup lookup, Class<?> clazz, String name) throws IllegalAccessException {
        Method m = findNoArgMethod(clazz, name);
        return m != null ? lookup.unreflect(m) : null;
    }

    private static Field findField(Class<?> clazz, String name) {
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            try {
                Field f = curr.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                curr = curr.getSuperclass();
            }
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> clazz, String name) {
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            try {
                Method m = curr.getDeclaredMethod(name);
                if (m.getParameterCount() == 0) {
                    m.setAccessible(true);
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            }
            curr = curr.getSuperclass();
        }
        return null;
    }
}
