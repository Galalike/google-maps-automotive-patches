package app.morphe.extension.mapsautomotive.bridge;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Patch-time resolved symbol table and per-feature availability flags.
 *
 * Loaded once from {@code assets/gl_bridge_symbols.properties} when present (written by
 * {@code GlMapBridgeOverlayPatch}), falling back to verified 26.10.120003.E defaults.
 * When a feature fails schema verification during patching under non-strict mode, its
 * {@code feature.<key>.enabled=false} flag disables only that capability cleanly without
 * crashing Google Maps.
 */
final class BridgeSymbols {
    static final String ASSET_NAME = "gl_bridge_symbols.properties";
    static final int BRIDGE_SCHEMA_REVISION = 3;

    private static final Object LOCK = new Object();
    private static volatile boolean loaded;
    private static volatile Map<String, String> values = defaultSymbols();

    private BridgeSymbols() {
    }

    static void load(Context context) {
        if (loaded) return;
        synchronized (LOCK) {
            if (loaded) return;
            Map<String, String> merged = new HashMap<>(defaultSymbols());
            if (context != null) {
                try {
                    AssetManager assets = context.getAssets();
                    if (assets != null) {
                        try (InputStream is = assets.open(ASSET_NAME)) {
                            Properties props = new Properties();
                            props.load(is);
                            for (String name : props.stringPropertyNames()) {
                                String v = props.getProperty(name);
                                if (v != null) {
                                    merged.put(name.trim(), v.trim());
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // Missing or invalid metadata leaves the overlay capabilities disabled.
                }
            }
            values = Collections.unmodifiableMap(merged);
            loaded = true;
        }
    }

    static void loadFromPropertiesForTest(Properties props) {
        synchronized (LOCK) {
            Map<String, String> merged = new HashMap<>(defaultSymbols());
            if (props != null) {
                for (String name : props.stringPropertyNames()) {
                    String v = props.getProperty(name);
                    if (v != null) {
                        merged.put(name.trim(), v.trim());
                    }
                }
            }
            values = Collections.unmodifiableMap(merged);
            loaded = true;
        }
    }

    static void resetForTest() {
        synchronized (LOCK) {
            values = defaultSymbols();
            loaded = false;
        }
    }

    static String get(String key, String fallback) {
        String v = values.get(key);
        return (v != null && !v.isEmpty()) ? v : fallback;
    }

    static boolean isFeatureEnabled(String capabilityKey) {
        String raw = values.get("feature." + capabilityKey + ".enabled");
        if (raw == null) {
            return !loaded;
        }
        return Boolean.parseBoolean(raw);
    }

    static String getFeatureMode(String capabilityKey, String defaultMode) {
        String raw = values.get("feature." + capabilityKey + ".mode");
        return (raw != null && !raw.isEmpty()) ? raw : defaultMode;
    }

    static String getFeatureReason(String capabilityKey) {
        String raw = values.get("feature." + capabilityKey + ".reason");
        return raw != null ? raw : "";
    }

    private static Map<String, String> defaultSymbols() {
        Map<String, String> m = new HashMap<>();
        // App singleton root
        m.put("app.getAlnf", "l");
        m.put("alnf.getFkt", "kZ");
        m.put("fkt.class", "fkt");
        m.put("aoaq.class", "aoaq");
        m.put("aoaq.get", "b");

        // Dagger singleton fields on fkt (26.10.120003.E)
        m.put("fkt.jdk", "tu");
        m.put("fkt.quv", "zW");
        m.put("fkt.fuu", "nO");
        m.put("fkt.ndt", "wz");
        m.put("fkt.qxo", "W");
        m.put("fkt.xlt", "po");
        m.put("fkt.jez", "wv");
        m.put("fkt.wmr", "uA");
        m.put("fkt.hzn", "Av");
        m.put("fkt.nza", "ik");
        m.put("fkt.pvn", "kY");

        // CarNavUiState (jdb) fields
        m.put("jdb.destinations", "b");
        m.put("jdb.navState", "c");
        m.put("jdb.guiderState", "d");
        m.put("jdb.routeDesc", "e");
        m.put("jdb.metersRemaining", "f");
        m.put("jdb.etaDuration", "h");
        m.put("jdb.metersToNextStop", "i");
        m.put("jdb.durationToNextStop", "k");
        m.put("jdb.isRerouting", "l");
        m.put("jdb.navSession", "m");

        // RouteOptions (ndl / ndt / mvp / qxo)
        m.put("ndl.class", "ndl");
        m.put("ndl.avoidHighways", "c");
        m.put("ndl.avoidTolls", "d");
        m.put("ndl.preferFuelEfficient", "e");
        m.put("ndl.avoidFerries", "f");
        m.put("ndl.preferHov", "q");

        // Activity root controller (frw)
        m.put("frw.class", "frw");
        m.put("frw.ikx", "r");
        m.put("frw.gan", "j");
        m.put("frw.jez", "g");
        m.put("frw.dialer", "K");
        m.put("ikx.overlayStack", "D");
        m.put("ikx.freeNavController", "G");
        m.put("ikx.navController", "z");
        m.put("ikx.mapButtons", "k");

        return Collections.unmodifiableMap(m);
    }
}
