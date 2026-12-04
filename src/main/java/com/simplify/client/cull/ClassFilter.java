package com.simplify.client.cull;

import com.simplify.SimplifyConfig;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Config-driven class name blacklists with a per-class cache, so the check is a single map lookup.
 * Entries may be exact names or prefixes ending with '*'. Render thread only.
 */
public final class ClassFilter {
    private static final Map<Class<?>, Boolean> TILE_CACHE = new IdentityHashMap<>();
    private static final Map<Class<?>, Boolean> PARTICLE_CACHE = new IdentityHashMap<>();
    private static final Map<Class<?>, Boolean> IMPOSTOR_CACHE = new IdentityHashMap<>();
    private static List<String> impostorRules = new ArrayList<>();
    private static List<String> tileRules = new ArrayList<>();
    private static List<String> particleRules = new ArrayList<>();

    public static void reload() {
        tileRules = normalize(SimplifyConfig.TILE_ENTITIES.neverCull);
        particleRules = normalize(SimplifyConfig.PARTICLES.neverTouch);
        impostorRules = normalize(SimplifyConfig.ENTITIES.impostorNever);
        TILE_CACHE.clear();
        PARTICLE_CACHE.clear();
        IMPOSTOR_CACHE.clear();
    }

    public static boolean isTileExempt(Class<?> cls) {
        Boolean v = TILE_CACHE.get(cls);
        if (v == null) {
            v = matches(cls.getName(), tileRules);
            TILE_CACHE.put(cls, v);
        }
        return v;
    }

    public static boolean isImpostorExempt(Class<?> cls) {
        if (impostorRules.isEmpty()) {
            return false;
        }
        Boolean v = IMPOSTOR_CACHE.get(cls);
        if (v == null) {
            v = matches(cls.getName(), impostorRules);
            IMPOSTOR_CACHE.put(cls, v);
        }
        return v;
    }

    public static boolean isParticleExempt(Class<?> cls) {
        if (particleRules.isEmpty()) {
            return false;
        }
        Boolean v = PARTICLE_CACHE.get(cls);
        if (v == null) {
            v = matches(cls.getName(), particleRules);
            PARTICLE_CACHE.put(cls, v);
        }
        return v;
    }

    private static boolean matches(String name, List<String> rules) {
        for (String r : rules) {
            if (r.endsWith("*") ? name.startsWith(r.substring(0, r.length() - 1)) : name.equals(r)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> normalize(String[] arr) {
        List<String> out = new ArrayList<>();
        if (arr != null) {
            for (String s : arr) {
                if (s != null && !s.trim().isEmpty()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    private ClassFilter() {
    }
}
