package com.simplify.client.cull;

import com.simplify.SimplifyConfig;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * User entity blacklists (entities.neverLod / entities.neverCull). A rule matches an entity if it matches the
 * entity's class or any of its superclasses, so one base-class entry (e.g. Ice and Fire's EntityDragonBase) covers
 * every subtype. '*' is a wildcard. Results are cached per class. Client thread only.
 */
public final class EntityRules {
    private static final Map<Class<?>, Boolean> NO_LOD = new IdentityHashMap<>();
    private static final Map<Class<?>, Boolean> NO_CULL = new IdentityHashMap<>();
    private static List<Pattern> noLodRules = new ArrayList<>();
    private static List<Pattern> noCullRules = new ArrayList<>();

    // server thread: its own cache (the maps above are client-thread only)
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, Boolean> NO_THROTTLE = new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile List<Pattern> noThrottleRules = new ArrayList<>();

    /** Server: mobs that always tick at full rate (server.alwaysTick). */
    public static boolean neverThrottle(Class<?> cls) {
        List<Pattern> rules = noThrottleRules;
        if (rules.isEmpty()) {
            return false;
        }
        Boolean v = NO_THROTTLE.get(cls);
        if (v == null) {
            v = false;
            outer:
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Pattern p : rules) {
                    if (p.matcher(c.getName()).matches()) {
                        v = true;
                        break outer;
                    }
                }
            }
            NO_THROTTLE.put(cls, v);
        }
        return v;
    }

    public static void reload() {
        noThrottleRules = compile(SimplifyConfig.SERVER.alwaysTick);
        NO_THROTTLE.clear();
        noLodRules = compile(SimplifyConfig.ENTITIES.neverLod);
        noCullRules = compile(SimplifyConfig.ENTITIES.neverCull);
        NO_LOD.clear();
        NO_CULL.clear();
    }

    public static boolean neverLod(Class<?> cls) {
        return lookup(cls, NO_LOD, noLodRules);
    }

    public static boolean neverCull(Class<?> cls) {
        return lookup(cls, NO_CULL, noCullRules);
    }

    /** The rule entry text that matches this class (for messages), or null. */
    public static String matchingEntry(Class<?> cls, String[] entries) {
        for (String e : entries) {
            if (e == null || e.trim().isEmpty()) {
                continue;
            }
            Pattern p = toPattern(e.trim());
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                if (p.matcher(c.getName()).matches()) {
                    return e.trim();
                }
            }
        }
        return null;
    }

    private static boolean lookup(Class<?> cls, Map<Class<?>, Boolean> cache, List<Pattern> rules) {
        if (rules.isEmpty()) {
            return false;
        }
        Boolean v = cache.get(cls);
        if (v == null) {
            v = false;
            outer:
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                String name = c.getName();
                for (Pattern p : rules) {
                    if (p.matcher(name).matches()) {
                        v = true;
                        break outer;
                    }
                }
            }
            cache.put(cls, v);
        }
        return v;
    }

    private static List<Pattern> compile(String[] entries) {
        List<Pattern> out = new ArrayList<>();
        if (entries != null) {
            for (String e : entries) {
                if (e != null && !e.trim().isEmpty()) {
                    out.add(toPattern(e.trim()));
                }
            }
        }
        return out;
    }

    /** "*Dragon*" -> .*Dragon.*  (everything else literal). */
    private static Pattern toPattern(String glob) {
        String[] parts = glob.split("\\*", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append(".*");
            }
            if (!parts[i].isEmpty()) {
                sb.append(Pattern.quote(parts[i]));
            }
        }
        return Pattern.compile(sb.toString());
    }

    private EntityRules() {
    }
}
