package app.morphe.extension.mapsautomotive.bridge;

import android.os.Bundle;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Capability matrix and per-capability Runtime Circuit Breaker for GlMapBridge v2.
 *
 * Crash-safety rules:
 * - Any {@link ReflectiveOperationException} or {@link LinkageError} trips the capability's
 *   circuit immediately on the first occurrence (prevents repeated reflection failures).
 * - Other runtime {@link Throwable}s trip the circuit after {@value #ERROR_THRESHOLD} failures
 *   within {@value #ERROR_WINDOW_MS} ms.
 * - Tripping a circuit disables only that capability ({@value #MODE_DISABLED_CIRCUIT_OPEN}),
 *   notifies listeners to emit a {@code "capabilities"} Bridge event, and reports non-fatal
 *   telemetry via {@link GlMapsCrashReporter}.
 */
final class BridgeCapabilityRegistry {
    static final String MODE_NATIVE = "NATIVE";
    static final String MODE_FALLBACK_INTENT = "FALLBACK_INTENT";
    static final String MODE_DISABLED_SCHEMA_DRIFT = "DISABLED_SCHEMA_DRIFT";
    static final String MODE_DISABLED_CIRCUIT_OPEN = "DISABLED_CIRCUIT_OPEN";
    static final String MODE_UNIMPLEMENTED = "UNIMPLEMENTED";

    // v1 capability keys (frozen)
    static final String CAP_ROUTE_SYNC = "routeSync";
    static final String CAP_SEARCH_NEARBY = "searchNearby";
    static final String CAP_AVOID_TOLLS = "avoidTolls";
    static final String CAP_SEARCH_ALONG_ROUTE = "searchAlongRoute";
    static final String CAP_ADD_WAYPOINT = "addWaypoint";

    // v2 capability keys
    static final String CAP_NAV_TELEMETRY = "navTelemetry";
    static final String CAP_ROUTE_POLYLINE_READ = "routePolylineRead";
    static final String CAP_ALT_ROUTES = "altRoutes";
    static final String CAP_EV_TELEMETRY = "evTelemetry";
    static final String CAP_PLACE_DETAILS_READ = "placeDetailsRead";
    static final String CAP_NATIVE_SEARCH_LIST_READ = "nativeSearchListRead";
    static final String CAP_NATIVE_NAVIGATE = "nativeNavigate";
    static final String CAP_REMOVE_WAYPOINT = "removeWaypoint";
    static final String CAP_CANCEL_NAVIGATION = "cancelNavigation";
    static final String CAP_OPEN_NATIVE_SEARCH = "openNativeSearch";
    static final String CAP_SELECT_NATIVE_SEARCH_RESULT = "selectNativeSearchResult";
    static final String CAP_ROUTE_OPTIONS_FULL = "routeOptionsFull";
    static final String CAP_SELECT_ALTERNATE_ROUTE = "selectAlternateRoute";
    static final String CAP_VOICE_GUIDANCE_CONTROL = "voiceGuidanceControl";
    static final String CAP_MAP_CAMERA_CONTROL = "mapCameraControl";
    static final String CAP_SAVED_PLACES_READ = "savedPlacesRead";

    static final String[] ALL_CAPABILITIES = new String[]{
            CAP_ROUTE_SYNC,
            CAP_SEARCH_NEARBY,
            CAP_AVOID_TOLLS,
            CAP_SEARCH_ALONG_ROUTE,
            CAP_ADD_WAYPOINT,
            CAP_NAV_TELEMETRY,
            CAP_ROUTE_POLYLINE_READ,
            CAP_ALT_ROUTES,
            CAP_EV_TELEMETRY,
            CAP_PLACE_DETAILS_READ,
            CAP_NATIVE_SEARCH_LIST_READ,
            CAP_NATIVE_NAVIGATE,
            CAP_REMOVE_WAYPOINT,
            CAP_CANCEL_NAVIGATION,
            CAP_OPEN_NATIVE_SEARCH,
            CAP_SELECT_NATIVE_SEARCH_RESULT,
            CAP_ROUTE_OPTIONS_FULL,
            CAP_SELECT_ALTERNATE_ROUTE,
            CAP_VOICE_GUIDANCE_CONTROL,
            CAP_MAP_CAMERA_CONTROL,
            CAP_SAVED_PLACES_READ
    };

    static final int ERROR_THRESHOLD = 3;
    static final long ERROR_WINDOW_MS = 60_000L;

    interface Clock {
        long nowMs();
    }

    interface ChangeListener {
        void onCapabilityChanged(String capability, String newMode, String reasonCode);
    }

    private static final class Entry {
        boolean enabled;
        String mode;
        String reasonCode = "";
        int totalErrorCount;
        final Deque<Long> recentErrorTimestamps = new ArrayDeque<>();

        Entry(boolean enabled, String mode) {
            this.enabled = enabled;
            this.mode = mode;
        }
    }

    private final Object lock = new Object();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private volatile Clock clock = System::currentTimeMillis;
    private volatile ChangeListener listener;

    BridgeCapabilityRegistry() {
        refreshFromSymbols();
    }

    void setClockForTest(Clock testClock) {
        this.clock = testClock != null ? testClock : System::currentTimeMillis;
    }

    void setChangeListener(ChangeListener changeListener) {
        this.listener = changeListener;
    }

    void refreshFromSymbols() {
        synchronized (lock) {
            entries.clear();
            for (String cap : ALL_CAPABILITIES) {
                boolean enabled = BridgeSymbols.isFeatureEnabled(cap);
                String mode = enabled
                        ? BridgeSymbols.getFeatureMode(cap, MODE_NATIVE)
                        : MODE_DISABLED_SCHEMA_DRIFT;
                Entry e = new Entry(enabled, mode);
                if (!enabled) {
                    String reason = BridgeSymbols.getFeatureReason(cap);
                    e.reasonCode = reason.isEmpty() ? "SCHEMA_DRIFT" : reason;
                }
                entries.put(cap, e);
            }
        }
    }

    void setCapabilityForTest(String cap, boolean enabled, String mode, String reasonCode) {
        synchronized (lock) {
            Entry e = entries.get(cap);
            if (e == null) {
                e = new Entry(enabled, mode);
                entries.put(cap, e);
            } else {
                e.enabled = enabled;
                e.mode = mode;
            }
            e.reasonCode = reasonCode != null ? reasonCode : "";
            e.recentErrorTimestamps.clear();
        }
    }

    boolean isEnabled(String cap) {
        synchronized (lock) {
            Entry e = entries.get(cap);
            return e != null && e.enabled;
        }
    }

    String getMode(String cap) {
        synchronized (lock) {
            Entry e = entries.get(cap);
            return e != null ? e.mode : MODE_UNIMPLEMENTED;
        }
    }

    /**
     * Records a failure on a capability. Returns true if the circuit breaker tripped on this call.
     */
    boolean recordFailure(String cap, Throwable error) {
        if (cap == null || cap.isEmpty()) {
            return false;
        }
        boolean structuralFailure = isStructuralReflectionError(error);
        boolean transientTimeout = !structuralFailure && isTransientTimeoutError(error);
        boolean tripped = false;
        String tripReason = null;
        int recentCount;

        synchronized (lock) {
            Entry e = entries.get(cap);
            if (e == null) {
                return false;
            }
            e.totalErrorCount++;
            if (!e.enabled) {
                return false;
            }
            long now = clock.nowMs();
            while (!e.recentErrorTimestamps.isEmpty()
                    && (now - e.recentErrorTimestamps.peekFirst()) > ERROR_WINDOW_MS) {
                e.recentErrorTimestamps.pollFirst();
            }
            e.recentErrorTimestamps.addLast(now);
            recentCount = e.recentErrorTimestamps.size();

            if (structuralFailure || recentCount >= ERROR_THRESHOLD) {
                e.enabled = false;
                e.mode = MODE_DISABLED_CIRCUIT_OPEN;
                tripReason = structuralFailure
                        ? "CIRCUIT_OPEN_REFLECTION_" + safeSimpleName(error)
                        : "CIRCUIT_OPEN_REPEATED_ERROR";
                e.reasonCode = tripReason;
                tripped = true;
            }
        }

        // Suppress first-time transient TimeoutException (e.g. main-thread startup contention) to avoid
        // false-positive GL_MAPS_CRASH_REPORT broadcasts; still report repeated timeouts or real trips.
        if (!transientTimeout || tripped || recentCount >= 2) {
            GlMapsCrashReporter.reportNonFatal(tripped ? ("circuit_trip:" + cap) : cap, error);
        }

        if (tripped) {
            ChangeListener cb = listener;
            if (cb != null) {
                try {
                    cb.onCapabilityChanged(cap, MODE_DISABLED_CIRCUIT_OPEN, tripReason);
                } catch (Throwable ignored) {
                }
            }
        }
        return tripped;
    }

    static boolean isStructuralReflectionError(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 5) {
            if (cur instanceof ReflectiveOperationException || cur instanceof LinkageError) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    static boolean isTransientTimeoutError(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 5) {
            if (cur instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    Map<String, Boolean> snapshotEnabledMap() {
        synchronized (lock) {
            Map<String, Boolean> out = new LinkedHashMap<>(entries.size());
            for (Map.Entry<String, Entry> entry : entries.entrySet()) {
                out.put(entry.getKey(), entry.getValue().enabled);
            }
            return Collections.unmodifiableMap(out);
        }
    }

    Map<String, String> snapshotModeMap() {
        synchronized (lock) {
            Map<String, String> out = new LinkedHashMap<>(entries.size());
            for (Map.Entry<String, Entry> entry : entries.entrySet()) {
                out.put(entry.getKey(), entry.getValue().mode);
            }
            return Collections.unmodifiableMap(out);
        }
    }

    Bundle toCapabilitiesBundle() {
        Bundle b = new Bundle();
        synchronized (lock) {
            for (Map.Entry<String, Entry> entry : entries.entrySet()) {
                b.putBoolean(entry.getKey(), entry.getValue().enabled);
            }
        }
        return b;
    }

    Bundle toCapabilityModesBundle() {
        Bundle b = new Bundle();
        synchronized (lock) {
            for (Map.Entry<String, Entry> entry : entries.entrySet()) {
                b.putString(entry.getKey(), entry.getValue().mode);
            }
        }
        return b;
    }

    Bundle toDiagnosticsBundle() {
        Bundle b = new Bundle();
        Bundle errorCounts = new Bundle();
        Bundle reasons = new Bundle();
        synchronized (lock) {
            for (Map.Entry<String, Entry> entry : entries.entrySet()) {
                errorCounts.putInt(entry.getKey(), entry.getValue().totalErrorCount);
                if (!entry.getValue().reasonCode.isEmpty()) {
                    reasons.putString(entry.getKey(), entry.getValue().reasonCode);
                }
            }
        }
        b.putBundle("capabilities", toCapabilitiesBundle());
        b.putBundle("capabilityModes", toCapabilityModesBundle());
        b.putBundle("errorCounts", errorCounts);
        b.putBundle("reasons", reasons);
        b.putInt("bridgeSchemaRevision", BridgeSymbols.BRIDGE_SCHEMA_REVISION);
        return b;
    }

    private static String safeSimpleName(Throwable t) {
        if (t == null) return "Unknown";
        try {
            return t.getClass().getSimpleName();
        } catch (Throwable ignored) {
            return "Unknown";
        }
    }
}
