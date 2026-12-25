package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;

import com.gl.mapbridge.IGlMapBridgeCallback;
import com.gl.mapbridge.IGlMapBridgeService;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * GL Launcher Binder v1 + v2 endpoint (Full Two-Way Bridge for Google Maps Automotive).
 *
 * Backward-compatible with v1 clients (transaction codes 1..5 / callback 1..2 frozen):
 * - v1: routeSync, searchNearby (Path A qgc), avoidTolls (ndt+qxo)
 * - v2: Live Nav Telemetry + EV Arrival SOC/Chargers (AC-1), True Search Along Active Blue Route
 *       with Detour Filter (AC-2), Place Details Card (with phone/hours/EV ports), Visible Native
 *       Search List (1..N + listEpoch), 10 Native Commands, Capability Negotiation & Circuit Breaker.
 */
public final class GlMapBridgeService extends Service {
    private static final int VERSION_V1 = 1;
    static final int SERVER_MAX_VERSION = 2;
    private static final String LAUNCHER_PACKAGE = "com.gl.launcher";
    // Verified against the GL Launcher v1.2.3.2 release APK. Development signers are excluded.
    private static final String LAUNCHER_SHA256 =
            "219ca207f340b2ef2081deaca6231a83953f204e8ffb5addc991eee3e09b6ecc";
    private static final long PROCESS_EPOCH = new SecureRandom().nextLong() >>> 1 | 1L;

    private static final String[] EMPTY_STRINGS = new String[0];
    private static final double[] EMPTY_DOUBLES = new double[0];

    private static final Object STATE_LOCK = new Object();
    private static final AtomicLong SEQUENCE_GEN = new AtomicLong(0L);
    private static final AtomicReference<NavUpdate> PENDING_NAV_UPDATE = new AtomicReference<>();
    private static final AtomicBoolean NAV_UPDATE_SCHEDULED = new AtomicBoolean();
    private static final AtomicLong LAST_TELEMETRY_RUN_MS = new AtomicLong(0L);
    private static final long MIN_TELEMETRY_INTERVAL_MS = 500L;
    private static volatile DestinationSnapshot currentDestination;
    private static volatile Application appRef;
    private static volatile String cachedMapsVersionName = "unknown";
    private static boolean capabilitiesInitialized;
    private static Session activeSession;
    private static ActiveSearch activeSearch;

    private static final BridgeCapabilityRegistry CAPABILITY_REGISTRY = new BridgeCapabilityRegistry();
    private static final BridgeStateStore STATE_STORE = new BridgeStateStore();

    private static volatile MapsSearchEngine.Backend searchBackend = new MapsSearchEngine.ReflectionBackend();
    private static volatile MapsRouteOptionsController.Backend routeOptionsBackend =
            new MapsRouteOptionsController.ReflectionBackend();
    private static volatile MapsRuntimeBridge runtimeBridge =
            new MapsRuntimeBridge(CAPABILITY_REGISTRY, STATE_STORE, routeOptionsBackend, searchBackend);
    private static volatile CommandRouter.CommandBackend commandBackend = runtimeBridge;
    private static final int HANDSHAKE_REFRESH_MAX_RETRIES = 2;
    private static final long[] DEFAULT_HANDSHAKE_RETRY_DELAYS_MS = new long[]{1_500L, 3_000L};
    private static volatile long[] handshakeRefreshRetryDelaysMs = DEFAULT_HANDSHAKE_RETRY_DELAYS_MS;
    private static volatile long searchTimeoutMs = 12_000L;

    private static final ExecutorService DISPATCH_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "GlMapBridgeDispatch");
        t.setDaemon(true);
        return t;
    });

    private static final ScheduledExecutorService SEARCH_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "GlMapBridgeSearch");
        t.setDaemon(true);
        return t;
    });

    private static final ScheduledExecutorService TELEMETRY_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "GlMapBridgeTelemetry");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService COMMAND_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "GlMapBridgeCommand");
        t.setDaemon(true);
        return t;
    });

    private static final CommandRouter COMMAND_ROUTER =
            new CommandRouter(CAPABILITY_REGISTRY, STATE_STORE, COMMAND_EXECUTOR);

    // Cached reflection handles for v1 CarNavUiState (jdb) fast-path
    private static volatile Field jdbDestinationsField;
    private static volatile Field jdbNavStateField;
    private static volatile Field jdbRouteDescField;
    private static volatile Field jdbIsReroutingField;
    private static volatile Field nbmRouteIdField;
    private static volatile Field ikqTitleField;
    private static volatile Field ikqSubtitleField;
    private static volatile Field ikqQueryField;
    private static volatile Method ikqLatLngMethod;
    private static volatile Field uhgLatField;
    private static volatile Field uhgLonField;

    static {
        CAPABILITY_REGISTRY.setChangeListener((cap, newMode, reasonCode) -> {
            try {
                Bundle payload = new Bundle();
                payload.putInt("schemaVersion", BridgeStateStore.SCHEMA_VERSION);
                payload.putLong("updatedAtMs", System.currentTimeMillis());
                payload.putBundle("capabilities", CAPABILITY_REGISTRY.toCapabilitiesBundle());
                payload.putBundle("capabilityModes", CAPABILITY_REGISTRY.toCapabilityModesBundle());
                payload.putString("changedCapability", cap);
                payload.putString("reasonCode", reasonCode != null ? reasonCode : "");
                emitBridgeEvent(BridgeStateStore.TOPIC_CAPABILITIES, payload);
            } catch (Throwable ignored) {
            }
        });
    }

    static final class PlacePoint {
        final String name;
        final double lat;
        final double lon;

        PlacePoint(String name, double lat, double lon) {
            this.name = name != null ? name : "";
            this.lat = lat;
            this.lon = lon;
        }
    }

    static final class DestinationSnapshot {
        final String routeId;
        final long sequence;
        final String status;
        final String destName;
        final double destLat;
        final double destLon;
        final String[] wpNames;
        final double[] wpLats;
        final double[] wpLons;

        DestinationSnapshot(
                String routeId,
                long sequence,
                String status,
                String destName,
                double destLat,
                double destLon,
                String[] wpNames,
                double[] wpLats,
                double[] wpLons
        ) {
            this.routeId = routeId != null ? routeId : "";
            this.sequence = sequence;
            this.status = status;
            this.destName = destName != null ? destName : "";
            this.destLat = destLat;
            this.destLon = destLon;
            this.wpNames = wpNames != null ? wpNames : EMPTY_STRINGS;
            this.wpLats = wpLats != null ? wpLats : EMPTY_DOUBLES;
            this.wpLons = wpLons != null ? wpLons : EMPTY_DOUBLES;
        }

        boolean sameContent(DestinationSnapshot other) {
            if (other == null) return false;
            return routeId.equals(other.routeId)
                    && status.equals(other.status)
                    && destName.equals(other.destName)
                    && Double.doubleToLongBits(destLat) == Double.doubleToLongBits(other.destLat)
                    && Double.doubleToLongBits(destLon) == Double.doubleToLongBits(other.destLon)
                    && Arrays.equals(wpNames, other.wpNames)
                    && Arrays.equals(wpLats, other.wpLats)
                    && Arrays.equals(wpLons, other.wpLons);
        }
    }

    private static final class ActiveSearch {
        final Session session;
        final long requestId;
        volatile boolean cancelled;
        volatile boolean completed;
        volatile MapsSearchEngine.SearchHandle handle;
        volatile ScheduledFuture<?> timeoutFuture;

        ActiveSearch(Session session, long requestId) {
            this.session = session;
            this.requestId = requestId;
        }
    }

    static final class Session implements IBinder.DeathRecipient {
        final int uid;
        final String nonce;
        final int protocolVersion;
        final IGlMapBridgeCallback callback;
        final IBinder binder;
        volatile Set<String> subscribedTopics;

        Session(int uid, String nonce, IGlMapBridgeCallback callback) {
            this(uid, nonce, VERSION_V1, callback);
        }

        Session(int uid, String nonce, int protocolVersion, IGlMapBridgeCallback callback) {
            this.uid = uid;
            this.nonce = nonce;
            this.protocolVersion = protocolVersion;
            this.callback = callback;
            this.binder = callback != null ? callback.asBinder() : null;
            this.subscribedTopics = defaultTopicsSet();
        }

        boolean isSubscribedTo(String topic) {
            if (protocolVersion < 2) return false;
            if (BridgeStateStore.TOPIC_CAPABILITIES.equals(topic)) return true;
            Set<String> set = subscribedTopics;
            return set == null || set.isEmpty() || set.contains(topic);
        }

        @Override
        public void binderDied() {
            MapsSearchEngine.SearchHandle toCancel = null;
            synchronized (STATE_LOCK) {
                if (activeSession == this) {
                    activeSession = null;
                    toCancel = cancelActiveSearchLocked(null);
                }
            }
            cancelHandleSafely(toCancel);
        }
    }

    private static Set<String> defaultTopicsSet() {
        Set<String> s = new HashSet<>(Arrays.asList(BridgeStateStore.ALL_STATE_TOPICS));
        s.add(BridgeStateStore.TOPIC_CAPABILITIES);
        return Collections.unmodifiableSet(s);
    }

    /**
     * Hook target invoked at the end of CarNavUiState (jdb) constructor.
     * Never throws so it cannot disrupt Google Maps navigation.
     */
    public static void onCarNavUiState(Object carNavUiState) {
        if (carNavUiState == null) return;
        try {
            MapsRuntimeBridge.setLastCarNavUiState(carNavUiState);

            Class<?> jdbClass = carNavUiState.getClass();
            Field navStateField = jdbNavStateField;
            if (navStateField == null) {
                navStateField = resolveField(jdbClass, BridgeSymbols.get("jdb.navState", "c"));
                jdbNavStateField = navStateField;
            }
            Object navState = navStateField.get(carNavUiState);
            if (navState == null) {
                return;
            }
            String navStateName = navState.toString();

            Field reroutingField = jdbIsReroutingField;
            if (reroutingField == null) {
                reroutingField = resolveField(jdbClass, BridgeSymbols.get("jdb.isRerouting", "l"));
                jdbIsReroutingField = reroutingField;
            }
            boolean isRerouting = reroutingField.getBoolean(carNavUiState);

            Field routeDescField = jdbRouteDescField;
            if (routeDescField == null) {
                routeDescField = resolveField(jdbClass, BridgeSymbols.get("jdb.routeDesc", "e"));
                jdbRouteDescField = routeDescField;
            }
            Object routeDesc = routeDescField.get(carNavUiState);
            String routeId = extractRouteId(routeDesc);

            Field destsField = jdbDestinationsField;
            if (destsField == null) {
                destsField = resolveField(jdbClass, BridgeSymbols.get("jdb.destinations", "b"));
                jdbDestinationsField = destsField;
            }
            Object rawList = destsField.get(carNavUiState);
            List<PlacePoint> places = extractPlaces(rawList);

            if (CAPABILITY_REGISTRY.isEnabled(BridgeCapabilityRegistry.CAP_ROUTE_SYNC)) {
                publishNavigationState(navStateName, routeId, isRerouting, places);
            }

            synchronized (STATE_LOCK) {
                if (activeSession == null || activeSession.protocolVersion < 2) return;
            }
            if (appRef != null && CAPABILITY_REGISTRY.isEnabled(BridgeCapabilityRegistry.CAP_NAV_TELEMETRY)) {
                PENDING_NAV_UPDATE.set(new NavUpdate(carNavUiState, System.currentTimeMillis()));
                scheduleTelemetry();
            }
        } catch (Throwable t) {
            CAPABILITY_REGISTRY.recordFailure(BridgeCapabilityRegistry.CAP_ROUTE_SYNC, t);
        }
    }

    private static final class NavUpdate {
        final Object state;
        final long timestampMs;

        NavUpdate(Object state, long timestampMs) {
            this.state = state;
            this.timestampMs = timestampMs;
        }
    }

    private static boolean isSessionSubscribedTo(String topic) {
        Session session;
        synchronized (STATE_LOCK) {
            session = activeSession;
        }
        return session != null && session.isSubscribedTo(topic);
    }

    private static void scheduleTelemetry() {
        boolean wantsNav = isSessionSubscribedTo(BridgeStateStore.TOPIC_NAV);
        boolean wantsEv = isSessionSubscribedTo(BridgeStateStore.TOPIC_EV);
        if (!wantsNav && !wantsEv) {
            PENDING_NAV_UPDATE.set(null);
            return;
        }
        if (!NAV_UPDATE_SCHEDULED.compareAndSet(false, true)) return;
        long minIntervalMs = Math.max(MIN_TELEMETRY_INTERVAL_MS, STATE_STORE.getTelemetryIntervalMs());
        long elapsedMs = System.currentTimeMillis() - LAST_TELEMETRY_RUN_MS.get();
        long delayMs = elapsedMs >= minIntervalMs ? 0L : (minIntervalMs - elapsedMs);
        TELEMETRY_EXECUTOR.schedule(() -> {
            try {
                LAST_TELEMETRY_RUN_MS.set(System.currentTimeMillis());
                NavUpdate pending = PENDING_NAV_UPDATE.getAndSet(null);
                if (pending == null || !CAPABILITY_REGISTRY.isEnabled(BridgeCapabilityRegistry.CAP_NAV_TELEMETRY)) return;
                boolean navSub = isSessionSubscribedTo(BridgeStateStore.TOPIC_NAV);
                boolean evSub = isSessionSubscribedTo(BridgeStateStore.TOPIC_EV);
                if (!navSub && !evSub) return;
                Application app = appRef;
                BridgeStateStore.NavSnapshot snapshot =
                        runtimeBridge.readNavSnapshot(app, pending.state, pending.timestampMs, navSub);
                if (snapshot == null) return;
                BridgeStateStore.NavUpdateDecision decision = STATE_STORE.updateNav(snapshot);
                if (decision.shouldEmit) {
                    if (navSub) {
                        emitBridgeEvent(BridgeStateStore.TOPIC_NAV, decision.snapshot.toBundle(decision.includePolyline));
                    }
                    if (evSub) {
                        BridgeStateStore.EvSnapshot ev =
                                runtimeBridge.readEvSnapshot(app, pending.state, snapshot, pending.timestampMs);
                        if (ev != null && STATE_STORE.updateEv(ev)) {
                            emitBridgeEvent(BridgeStateStore.TOPIC_EV, ev.toBundle());
                        }
                    }
                }
            } catch (Throwable t) {
                CAPABILITY_REGISTRY.recordFailure(BridgeCapabilityRegistry.CAP_NAV_TELEMETRY, t);
            } finally {
                NAV_UPDATE_SCHEDULED.set(false);
                if (PENDING_NAV_UPDATE.get() != null) scheduleTelemetry();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Hook target invoked at the end of Maps Activity root controller ({@code frw}) constructor.
     * Captures a {@link java.lang.ref.WeakReference} without leaking Activity instances.
     * Never throws.
     */
    public static void onActivityControllerCreated(Object frw) {
        try {
            MapsRuntimeBridge.onActivityControllerCreated(frw);
        } catch (Throwable t) {
            GlMapsCrashReporter.reportNonFatal("activityHook", t);
        }
    }

    /**
     * Hook target invoked on {@code mgx.r(mht, ibl)} for overlay stack PUSH/POP/SHOW/HIDE events.
     * Never throws.
     */
    public static void onOverlayStackChanged(Object mgx, Object mht, Object ibl) {
        if (mgx == null || mht == null || ibl == null) return;
        try {
            if (!hasActiveV2Session()) return;
            runtimeBridge.handleOverlayStackChanged(mgx, mht, ibl);
        } catch (Throwable t) {
            GlMapsCrashReporter.reportNonFatal("overlayStackHook", t);
        }
    }

    /**
     * Hook target invoked at the end of {@code jgo.n(jgx)} when visible search results finish updating.
     * Never throws.
     */
    public static void onSearchResultsUpdated(Object jgo) {
        if (jgo == null) return;
        try {
            if (!hasActiveV2Session() && !runtimeBridge.hasPendingUiSearch()) return;
            runtimeBridge.handleSearchResultsUpdated(jgo);
        } catch (Throwable t) {
            GlMapsCrashReporter.reportNonFatal("searchResultsHook", t);
        }
    }

    static boolean hasActiveV2Session() {
        synchronized (STATE_LOCK) {
            return activeSession != null && activeSession.protocolVersion >= 2;
        }
    }

    static DestinationSnapshot publishNavigationState(
            String navStateName,
            String routeId,
            boolean isRerouting,
            List<PlacePoint> destinations
    ) {
        if (navStateName == null) return null;

        final DestinationSnapshot emitted;
        final Session targetSession;
        synchronized (STATE_LOCK) {
            DestinationSnapshot prev = currentDestination;
            String prevStatus = prev != null ? prev.status : "IDLE";
            String fallbackRouteId = prev != null ? prev.routeId : "";
            String effectiveRouteId = (routeId != null && !routeId.trim().isEmpty())
                    ? routeId.trim()
                    : fallbackRouteId;

            DestinationSnapshot candidate;
            if ("FreeNav".equals(navStateName)) {
                if ("ACTIVE".equals(prevStatus) || "REROUTING".equals(prevStatus)) {
                    candidate = new DestinationSnapshot(
                            fallbackRouteId, 0L, "CANCELLED",
                            "", 0.0, 0.0, EMPTY_STRINGS, EMPTY_DOUBLES, EMPTY_DOUBLES
                    );
                } else {
                    return null;
                }
            } else if ("ReachedDestination".equals(navStateName)) {
                candidate = new DestinationSnapshot(
                        effectiveRouteId, 0L, "ENDED",
                        "", 0.0, 0.0, EMPTY_STRINGS, EMPTY_DOUBLES, EMPTY_DOUBLES
                );
            } else if (destinations != null && !destinations.isEmpty()) {
                PlacePoint finalDest = destinations.get(destinations.size() - 1);
                if (finalDest == null || !isValidWgs84(finalDest.lat, finalDest.lon)) {
                    return null;
                }

                List<PlacePoint> validWaypoints = new ArrayList<>();
                for (int i = 0; i < destinations.size() - 1; i++) {
                    PlacePoint wp = destinations.get(i);
                    if (wp != null && isValidWgs84(wp.lat, wp.lon)) {
                        validWaypoints.add(wp);
                    }
                }
                String[] wpNames = new String[validWaypoints.size()];
                double[] wpLats = new double[validWaypoints.size()];
                double[] wpLons = new double[validWaypoints.size()];
                for (int i = 0; i < validWaypoints.size(); i++) {
                    PlacePoint wp = validWaypoints.get(i);
                    wpNames[i] = wp.name;
                    wpLats[i] = wp.lat;
                    wpLons[i] = wp.lon;
                }

                String status = isRerouting ? "REROUTING" : "ACTIVE";
                candidate = new DestinationSnapshot(
                        effectiveRouteId, 0L, status,
                        finalDest.name, finalDest.lat, finalDest.lon,
                        wpNames, wpLats, wpLons
                );
            } else {
                return null;
            }

            if (candidate.sameContent(prev)) {
                return null;
            }

            long seq = SEQUENCE_GEN.incrementAndGet();
            emitted = new DestinationSnapshot(
                    candidate.routeId, seq, candidate.status,
                    candidate.destName, candidate.destLat, candidate.destLon,
                    candidate.wpNames, candidate.wpLats, candidate.wpLons
            );
            currentDestination = emitted;
            targetSession = activeSession;
        }

        GlMapsCrashReporter.recordAction("routeSync");
        if (targetSession != null) {
            dispatchDestinationAsync(targetSession, emitted);
        }
        return emitted;
    }

    interface BridgeEventObserverForTest {
        void onBridgeEventEmitted(String topic, Bundle payload);
    }

    private static volatile BridgeEventObserverForTest testEventObserver;

    static void emitBridgeEvent(final String topic, final Bundle payload) {
        if (topic == null) return;
        final BridgeEventObserverForTest observer = testEventObserver;
        if (observer != null) {
            try {
                observer.onBridgeEventEmitted(topic, payload);
            } catch (Throwable ignored) {
            }
        }
        if (payload == null) return;
        final Session targetSession;
        synchronized (STATE_LOCK) {
            targetSession = activeSession;
        }
        if (targetSession == null || targetSession.callback == null || !targetSession.isSubscribedTo(topic)) {
            return;
        }
        final long seq = SEQUENCE_GEN.incrementAndGet();
        DISPATCH_EXECUTOR.execute(() -> {
            try {
                targetSession.callback.onBridgeEvent(
                        targetSession.protocolVersion,
                        targetSession.nonce,
                        PROCESS_EPOCH,
                        seq,
                        topic,
                        payload
                );
            } catch (Throwable ignored) {
            }
        });
    }

    private static void emitCommandState(CommandRouter.CommandOutcome outcome) {
        if (!CommandRouter.STATUS_OK.equals(outcome.status) || outcome.resultBundle == null) return;
        switch (outcome.command) {
            case CommandRouter.CMD_SET_ROUTE_OPTIONS:
                emitBridgeEvent(BridgeStateStore.TOPIC_ROUTE_OPTIONS, outcome.resultBundle);
                break;
            case CommandRouter.CMD_SET_VOICE_GUIDANCE:
                emitBridgeEvent(BridgeStateStore.TOPIC_VOICE, outcome.resultBundle);
                break;
            case CommandRouter.CMD_MAP_CAMERA:
                emitBridgeEvent(BridgeStateStore.TOPIC_CAMERA, outcome.resultBundle);
                break;
            default:
                break;
        }
    }

    private static void dispatchCommandResultAsync(
            final Session session,
            final CommandRouter.CommandOutcome outcome
    ) {
        if (session == null || session.callback == null || session.protocolVersion < 2 || outcome == null) {
            return;
        }
        DISPATCH_EXECUTOR.execute(() -> {
            try {
                session.callback.onCommandResult(
                        session.protocolVersion,
                        session.nonce,
                        outcome.commandId,
                        outcome.command,
                        outcome.status,
                        outcome.reasonCode,
                        outcome.resultBundle
                );
            } catch (Throwable ignored) {
            }
        });
    }

    // ---- Test helpers ----

    static DestinationSnapshot getCurrentDestinationForTest() {
        return currentDestination;
    }

    static BridgeCapabilityRegistry getCapabilityRegistryForTest() {
        return CAPABILITY_REGISTRY;
    }

    static BridgeStateStore getStateStoreForTest() {
        return STATE_STORE;
    }

    static MapsRuntimeBridge getRuntimeBridgeForTest() {
        return runtimeBridge;
    }

    static void resetStateForTest() {
        MapsSearchEngine.SearchHandle toCancel;
        synchronized (STATE_LOCK) {
            currentDestination = null;
            activeSession = null;
            toCancel = cancelActiveSearchLocked(null);
            SEQUENCE_GEN.set(0L);
            capabilitiesInitialized = false;
            PENDING_NAV_UPDATE.set(null);
        }
        cancelHandleSafely(toCancel);
        BridgeSymbols.resetForTest();
        CAPABILITY_REGISTRY.refreshFromSymbols();
        STATE_STORE.reset();
        testEventObserver = null;
        MapsRuntimeBridge.resetStaticForTest();
        searchBackend = new MapsSearchEngine.ReflectionBackend();
        routeOptionsBackend = new MapsRouteOptionsController.ReflectionBackend();
        runtimeBridge = new MapsRuntimeBridge(CAPABILITY_REGISTRY, STATE_STORE, routeOptionsBackend, searchBackend);
        commandBackend = runtimeBridge;
        handshakeRefreshRetryDelaysMs = DEFAULT_HANDSHAKE_RETRY_DELAYS_MS;
        searchTimeoutMs = 12_000L;
    }

    static void setRuntimeBridgeForTest(MapsRuntimeBridge bridge) {
        runtimeBridge = bridge != null ? bridge
                : new MapsRuntimeBridge(CAPABILITY_REGISTRY, STATE_STORE, routeOptionsBackend, searchBackend);
        commandBackend = runtimeBridge;
    }

    static void setHandshakeRefreshRetryDelaysForTest(long... delaysMs) {
        handshakeRefreshRetryDelaysMs = (delaysMs != null && delaysMs.length > 0)
                ? delaysMs
                : DEFAULT_HANDSHAKE_RETRY_DELAYS_MS;
    }

    static void setSearchBackendForTest(MapsSearchEngine.Backend backend, long timeoutMs) {
        searchBackend = backend != null ? backend : new MapsSearchEngine.ReflectionBackend();
        runtimeBridge = new MapsRuntimeBridge(CAPABILITY_REGISTRY, STATE_STORE, routeOptionsBackend, searchBackend);
        commandBackend = runtimeBridge;
        searchTimeoutMs = timeoutMs > 0 ? timeoutMs : 12_000L;
    }

    static void setRouteOptionsBackendForTest(MapsRouteOptionsController.Backend backend) {
        routeOptionsBackend = backend != null ? backend : new MapsRouteOptionsController.ReflectionBackend();
        runtimeBridge = new MapsRuntimeBridge(CAPABILITY_REGISTRY, STATE_STORE, routeOptionsBackend, searchBackend);
        commandBackend = runtimeBridge;
    }

    static void setCommandBackendForTest(CommandRouter.CommandBackend backend) {
        commandBackend = backend != null ? backend : runtimeBridge;
    }

    static void setActiveSessionForTest(Session session) {
        synchronized (STATE_LOCK) {
            activeSession = session;
        }
    }

    static void setBridgeEventObserverForTest(BridgeEventObserverForTest observer) {
        testEventObserver = observer;
    }

    static boolean setAvoidTollsForSession(Application app, boolean avoidTolls) {
        try {
            return routeOptionsBackend.setAvoidTolls(app, avoidTolls);
        } catch (Throwable t) {
            CAPABILITY_REGISTRY.recordFailure(BridgeCapabilityRegistry.CAP_AVOID_TOLLS, t);
            return false;
        }
    }

    static void startSearchForSession(
            final Application app,
            final Session session,
            final long requestId,
            final int version,
            final String query,
            final int limit
    ) {
        if (session == null || session.callback == null) return;
        String validation = validateSearchRequest(version, requestId, query, limit);
        if (validation != null) {
            dispatchSearchResultAsync(session, requestId, validation, Collections.emptyList(), limit);
            return;
        }

        final String trimmedQuery = query.trim();
        final ActiveSearch task = new ActiveSearch(session, requestId);
        final MapsSearchEngine.SearchHandle previousHandle;
        final PlacePoint fallbackLocation;

        synchronized (STATE_LOCK) {
            previousHandle = cancelActiveSearchLocked(null);
            activeSearch = task;
            DestinationSnapshot snap = currentDestination;
            if (snap != null
                    && ("ACTIVE".equals(snap.status) || "REROUTING".equals(snap.status))
                    && MapsSearchEngine.isUsableLocation(snap.destLat, snap.destLon)) {
                fallbackLocation = new PlacePoint(snap.destName, snap.destLat, snap.destLon);
            } else {
                fallbackLocation = null;
            }
        }
        cancelHandleSafely(previousHandle);

        task.timeoutFuture = SEARCH_EXECUTOR.schedule(() -> {
            MapsSearchEngine.SearchHandle timedOutHandle = null;
            boolean emitTimeout = false;
            synchronized (STATE_LOCK) {
                if (activeSearch == task && !task.completed && !task.cancelled) {
                    task.completed = true;
                    activeSearch = null;
                    timedOutHandle = task.handle;
                    emitTimeout = true;
                }
            }
            cancelHandleSafely(timedOutHandle);
            if (emitTimeout) {
                dispatchSearchResultAsync(session, requestId, "ERROR", Collections.emptyList(), limit);
            }
        }, searchTimeoutMs, TimeUnit.MILLISECONDS);

        SEARCH_EXECUTOR.execute(() -> {
            if (task.cancelled || task.completed) {
                return;
            }
            try {
                MapsSearchEngine.Callback cb = new MapsSearchEngine.Callback() {
                    @Override
                    public void onResults(String status, List<PlacePoint> results) {
                        boolean shouldEmit = false;
                        ScheduledFuture<?> timeout = null;
                        synchronized (STATE_LOCK) {
                            if (activeSearch == task && !task.completed && !task.cancelled) {
                                task.completed = true;
                                activeSearch = null;
                                timeout = task.timeoutFuture;
                                shouldEmit = true;
                            }
                        }
                        if (timeout != null) {
                            timeout.cancel(false);
                        }
                        if (shouldEmit) {
                            dispatchSearchResultAsync(session, requestId, status, results, limit);
                        }
                    }

                    @Override
                    public void onCancelled() {
                        ScheduledFuture<?> timeout = null;
                        synchronized (STATE_LOCK) {
                            if (activeSearch == task) {
                                task.cancelled = true;
                                activeSearch = null;
                                timeout = task.timeoutFuture;
                            }
                        }
                        if (timeout != null) {
                            timeout.cancel(false);
                        }
                    }
                };

                MapsSearchEngine.SearchHandle handle = searchBackend.execute(
                        app, trimmedQuery, limit, fallbackLocation, cb
                );
                task.handle = handle;
                if (task.cancelled && handle != null) {
                    cancelHandleSafely(handle);
                }
            } catch (Throwable t) {
                CAPABILITY_REGISTRY.recordFailure(BridgeCapabilityRegistry.CAP_SEARCH_NEARBY, t);
                boolean shouldEmit = false;
                ScheduledFuture<?> timeout = null;
                synchronized (STATE_LOCK) {
                    if (activeSearch == task && !task.completed && !task.cancelled) {
                        task.completed = true;
                        activeSearch = null;
                        timeout = task.timeoutFuture;
                        shouldEmit = true;
                    }
                }
                if (timeout != null) {
                    timeout.cancel(false);
                }
                if (shouldEmit) {
                    dispatchSearchResultAsync(session, requestId, "ERROR", Collections.emptyList(), limit);
                }
            }
        });
    }

    static boolean cancelSearchForSession(Session session, long requestId) {
        MapsSearchEngine.SearchHandle toCancel;
        synchronized (STATE_LOCK) {
            if (activeSearch == null
                    || activeSearch.session != session
                    || activeSearch.requestId != requestId) {
                return false;
            }
            toCancel = cancelActiveSearchLocked(requestId);
        }
        cancelHandleSafely(toCancel);
        return true;
    }

    private static MapsSearchEngine.SearchHandle cancelActiveSearchLocked(Long onlyIfRequestId) {
        ActiveSearch cur = activeSearch;
        if (cur == null) return null;
        if (onlyIfRequestId != null && cur.requestId != onlyIfRequestId.longValue()) {
            return null;
        }
        cur.cancelled = true;
        activeSearch = null;
        if (cur.timeoutFuture != null) {
            cur.timeoutFuture.cancel(false);
        }
        return cur.handle;
    }

    private static void cancelHandleSafely(MapsSearchEngine.SearchHandle handle) {
        if (handle == null) return;
        try {
            handle.cancel();
        } catch (Throwable ignored) {
        }
    }

    private static void dispatchSearchResultAsync(
            final Session session,
            final long requestId,
            final String rawStatus,
            final List<PlacePoint> rawResults,
            final int limit
    ) {
        final String status;
        final String[] names;
        final double[] lats;
        final double[] lons;

        if ("OK".equals(rawStatus) && rawResults != null && !rawResults.isEmpty()) {
            int max = Math.max(1, Math.min(limit, 5));
            List<PlacePoint> valid = new ArrayList<>(Math.min(rawResults.size(), max));
            for (PlacePoint p : rawResults) {
                if (valid.size() >= max) break;
                if (p != null && isValidWgs84(p.lat, p.lon)) {
                    valid.add(p);
                }
            }
            if (valid.isEmpty()) {
                status = "NO_MATCH";
                names = EMPTY_STRINGS;
                lats = EMPTY_DOUBLES;
                lons = EMPTY_DOUBLES;
            } else {
                status = "OK";
                names = new String[valid.size()];
                lats = new double[valid.size()];
                lons = new double[valid.size()];
                for (int i = 0; i < valid.size(); i++) {
                    PlacePoint p = valid.get(i);
                    names[i] = p.name;
                    lats[i] = p.lat;
                    lons[i] = p.lon;
                }
            }
        } else {
            status = rawStatus != null ? rawStatus : "ERROR";
            names = EMPTY_STRINGS;
            lats = EMPTY_DOUBLES;
            lons = EMPTY_DOUBLES;
        }

        DISPATCH_EXECUTOR.execute(() -> {
            try {
                session.callback.onSearchResult(
                        VERSION_V1,
                        session.nonce,
                        requestId,
                        status,
                        names,
                        lats,
                        lons
                );
            } catch (Throwable ignored) {
            }
        });
    }

    private static void dispatchDestinationAsync(final Session session, final DestinationSnapshot snap) {
        DISPATCH_EXECUTOR.execute(() -> {
            try {
                session.callback.onDestinationChanged(
                        VERSION_V1,
                        session.nonce,
                        PROCESS_EPOCH,
                        snap.routeId,
                        snap.sequence,
                        snap.status,
                        snap.destName,
                        snap.destLat,
                        snap.destLon,
                        snap.wpNames,
                        snap.wpLats,
                        snap.wpLons
                );
            } catch (Throwable ignored) {
            }
        });
    }

    private static boolean refreshStateOnDemand(Application app, String[] topics) {
        long nowMs = System.currentTimeMillis();
        Set<String> req = (topics == null || topics.length == 0)
                ? new HashSet<>(Arrays.asList(BridgeStateStore.ALL_STATE_TOPICS))
                : new HashSet<>(Arrays.asList(topics));

        runtimeBridge.consumeRecentMainThreadTimeout();
        boolean uiTopicRequested = req.contains(BridgeStateStore.TOPIC_PLACE)
                || req.contains(BridgeStateStore.TOPIC_SEARCH_UI);

        BridgeStateStore.NavSnapshot latestNav = STATE_STORE.getLatestNav();
        if (req.contains(BridgeStateStore.TOPIC_NAV) || req.contains(BridgeStateStore.TOPIC_EV)
                || req.contains(BridgeStateStore.TOPIC_SEARCH_UI)) {
            BridgeStateStore.NavSnapshot liveNav = CAPABILITY_REGISTRY.isEnabled(BridgeCapabilityRegistry.CAP_NAV_TELEMETRY)
                    ? runtimeBridge.readNavSnapshot(app, null, nowMs) : null;
            if (liveNav != null) {
                BridgeStateStore.NavUpdateDecision decision = STATE_STORE.updateNav(liveNav);
                if (decision.shouldEmit) {
                    emitBridgeEvent(BridgeStateStore.TOPIC_NAV, decision.snapshot.toBundle(decision.includePolyline));
                }
                latestNav = STATE_STORE.getLatestNav();
            }
        }
        if (req.contains(BridgeStateStore.TOPIC_EV)) {
            BridgeStateStore.EvSnapshot liveEv = runtimeBridge.readEvSnapshot(app, null, latestNav, nowMs);
            if (liveEv != null) {
                if (STATE_STORE.updateEv(liveEv)) {
                    emitBridgeEvent(BridgeStateStore.TOPIC_EV, liveEv.toBundle());
                }
            }
        }
        boolean placeTimedOut = false;
        if (req.contains(BridgeStateStore.TOPIC_PLACE)) {
            BridgeStateStore.PlaceSnapshot livePlace = runtimeBridge.readPlaceDetailsSnapshot(app, nowMs);
            placeTimedOut = runtimeBridge.peekRecentMainThreadTimeout();
            if (livePlace != null && STATE_STORE.updatePlace(livePlace)) {
                emitBridgeEvent(BridgeStateStore.TOPIC_PLACE, livePlace.toBundle());
            }
        }
        if (req.contains(BridgeStateStore.TOPIC_SEARCH_UI) && !placeTimedOut) {
            BridgeStateStore.SearchUiSnapshot previous = STATE_STORE.getLatestSearchUi();
            BridgeStateStore.SearchUiSnapshot visible = runtimeBridge.readVisibleSearchListSnapshot(latestNav, nowMs);
            if (visible != null && visible != previous) {
                emitBridgeEvent(BridgeStateStore.TOPIC_SEARCH_UI, visible.toBundle());
            }
        }
        if (req.contains(BridgeStateStore.TOPIC_ROUTE_OPTIONS)) {
            BridgeStateStore.RouteOptionsSnapshot liveOpts = CAPABILITY_REGISTRY.isEnabled(BridgeCapabilityRegistry.CAP_ROUTE_OPTIONS_FULL)
                    ? routeOptionsBackend.readRouteOptions(app) : null;
            if (liveOpts != null && STATE_STORE.updateRouteOptions(liveOpts)) {
                emitBridgeEvent(BridgeStateStore.TOPIC_ROUTE_OPTIONS, liveOpts.toBundle());
            }
        }
        if (req.contains(BridgeStateStore.TOPIC_VOICE)) {
            BridgeStateStore.VoiceSnapshot liveVoice = runtimeBridge.readVoiceGuidance(app, nowMs);
            if (liveVoice != null && STATE_STORE.updateVoice(liveVoice)) {
                emitBridgeEvent(BridgeStateStore.TOPIC_VOICE, liveVoice.toBundle());
            }
        }
        if (req.contains(BridgeStateStore.TOPIC_SAVED_PLACES)
                && CAPABILITY_REGISTRY.isEnabled(BridgeCapabilityRegistry.CAP_SAVED_PLACES_READ)) {
            BridgeStateStore.SavedPlacesSnapshot liveSaved = runtimeBridge.readSavedPlacesSnapshot(app, nowMs);
            if (liveSaved != null && STATE_STORE.updateSavedPlaces(liveSaved)) {
                emitBridgeEvent(BridgeStateStore.TOPIC_SAVED_PLACES, liveSaved.toBundle());
            }
        }
        boolean mainThreadTimedOut = runtimeBridge.consumeRecentMainThreadTimeout();
        boolean coldBootPending = uiTopicRequested && !runtimeBridge.isActivityReady();
        return mainThreadTimedOut || coldBootPending;
    }

    private static boolean isSessionActive(Session session) {
        if (session == null) return false;
        synchronized (STATE_LOCK) {
            return activeSession == session;
        }
    }

    private static void scheduleHandshakeRefreshAsync(
            final Application app,
            final Session session,
            final int attempt
    ) {
        if (!isSessionActive(session)) {
            return;
        }
        TELEMETRY_EXECUTOR.execute(() -> {
            if (!isSessionActive(session)) {
                return;
            }
            boolean needsRetry = false;
            try {
                needsRetry = refreshStateOnDemand(app, BridgeStateStore.ALL_STATE_TOPICS);
            } catch (Throwable ignored) {
            }
            if (needsRetry && attempt < HANDSHAKE_REFRESH_MAX_RETRIES && isSessionActive(session)) {
                long[] delays = handshakeRefreshRetryDelaysMs;
                long delayMs = (delays != null && delays.length > 0)
                        ? delays[Math.min(attempt, delays.length - 1)]
                        : 1_500L;
                SEARCH_EXECUTOR.schedule(
                        () -> scheduleHandshakeRefreshAsync(app, session, attempt + 1),
                        Math.max(0L, delayMs),
                        TimeUnit.MILLISECONDS
                );
            }
        });
    }

    static int negotiateProtocolVersion(int clientVersion) {
        if (clientVersion < VERSION_V1) {
            return -1;
        }
        return Math.min(clientVersion, SERVER_MAX_VERSION);
    }

    private final IGlMapBridgeService.Stub endpoint = new IGlMapBridgeService.Stub() {
        @Override
        public Bundle handshake(int clientVersion, String nonce, IGlMapBridgeCallback callback)
                throws RemoteException {
            int uid = verifyCaller();
            return performHandshake(getApplication(), uid, clientVersion, nonce, callback);
        }

        @Override
        public void requestSearch(int version, String nonce, long requestId, String query, int limit) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("searchPlaces");
            Session current;
            synchronized (STATE_LOCK) {
                current = requireSessionLocked(uid, nonce);
            }
            startSearchForSession(getApplication(), current, requestId, version, query, limit);
        }

        @Override
        public void cancelSearch(String nonce, long requestId) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("cancelSearch");
            Session current;
            synchronized (STATE_LOCK) {
                current = requireSessionLocked(uid, nonce);
            }
            cancelSearchForSession(current, requestId);
        }

        @Override
        public void unregisterCallback(String nonce, IGlMapBridgeCallback callback) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("unregisterCallback");
            MapsSearchEngine.SearchHandle cancelledSearch;
            synchronized (STATE_LOCK) {
                Session current = requireSessionLocked(uid, nonce);
                if (callback == null || current.binder != callback.asBinder()) {
                    throw new SecurityException("Bridge callback mismatch");
                }
                cancelledSearch = clearSessionLocked();
            }
            cancelHandleSafely(cancelledSearch);
        }

        @Override
        public boolean setAvoidTolls(String nonce, boolean avoidTolls) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("setAvoidTolls");
            synchronized (STATE_LOCK) {
                requireSessionLocked(uid, nonce);
            }
            return CAPABILITY_REGISTRY.isEnabled(BridgeCapabilityRegistry.CAP_AVOID_TOLLS)
                    && setAvoidTollsForSession(getApplication(), avoidTolls);
        }

        // ---- v2 methods (transaction codes 6..9) ----

        @Override
        public Bundle getStateSnapshot(String nonce, String[] topics) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("getStateSnapshot");
            synchronized (STATE_LOCK) {
                requireSessionLocked(uid, nonce);
            }
            try {
                refreshStateOnDemand(getApplication(), topics);
            } catch (Throwable t) {
                GlMapsCrashReporter.reportNonFatal("getStateSnapshot", t);
            }
            return STATE_STORE.buildSnapshotBundle(topics);
        }

        @Override
        public Bundle executeCommand(
                int protocolVersion,
                String nonce,
                long commandId,
                String command,
                Bundle args
        ) {
            int uid = verifyCaller();
            final Session session;
            synchronized (STATE_LOCK) {
                session = requireSessionLocked(uid, nonce);
            }
            if (session.protocolVersion < 2 || protocolVersion != session.protocolVersion) {
                return new CommandRouter.CommandOutcome(
                        commandId, command, CommandRouter.STATUS_INVALID_ARGS, "REQUIRES_PROTOCOL_V2", null
                ).toAckBundle();
            }
            try {
                CommandRouter.CommandOutcome ack = COMMAND_ROUTER.dispatch(
                        getApplication(),
                        commandId,
                        command,
                        CommandRouter.wrapBundle(args),
                        commandBackend,
                        outcome -> dispatchCommandResultAsync(session, outcome)
                );
                emitCommandState(ack);
                return ack.toAckBundle();
            } catch (Throwable t) {
                GlMapsCrashReporter.reportNonFatal("executeCommand", t);
                return new CommandRouter.CommandOutcome(
                        commandId, command, CommandRouter.STATUS_EXECUTION_FAILED, "DISPATCH_FAILED", null
                ).toAckBundle();
            }
        }

        @Override
        public void setEventSubscriptions(String nonce, String[] topics, int telemetryIntervalMs) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("setEventSubscriptions");
            Session session;
            synchronized (STATE_LOCK) {
                session = requireSessionLocked(uid, nonce);
            }
            if (topics == null || topics.length == 0) {
                session.subscribedTopics = defaultTopicsSet();
            } else {
                Set<String> next = new HashSet<>();
                for (String t : topics) {
                    if (t != null && !t.trim().isEmpty()) {
                        next.add(t.trim());
                    }
                }
                next.add(BridgeStateStore.TOPIC_CAPABILITIES);
                session.subscribedTopics = Collections.unmodifiableSet(next);
            }
            STATE_STORE.setTelemetryIntervalMs(telemetryIntervalMs);
        }

        @Override
        public Bundle getDiagnostics(String nonce) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("getDiagnostics");
            synchronized (STATE_LOCK) {
                requireSessionLocked(uid, nonce);
            }
            Bundle diag = CAPABILITY_REGISTRY.toDiagnosticsBundle();
            diag.putBoolean("activityReady", commandBackend.isActivityReady());
            diag.putInt("serverMaxVersion", SERVER_MAX_VERSION);
            diag.putString("mapsVersionName", cachedMapsVersionName);
            diag.putLong("sessionEpoch", PROCESS_EPOCH);
            diag.putInt("telemetryIntervalMs", STATE_STORE.getTelemetryIntervalMs());
            return diag;
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        appRef = getApplication();
        synchronized (STATE_LOCK) {
            if (!capabilitiesInitialized) {
                BridgeSymbols.load(this);
                CAPABILITY_REGISTRY.refreshFromSymbols();
                capabilitiesInitialized = true;
            }
        }
        GlMapsCrashReporter.install(this);
        cachedMapsVersionName = resolveMapsVersionName();
    }

    @Override
    public IBinder onBind(Intent intent) {
        appRef = getApplication();
        return endpoint;
    }

    @Override
    public void onDestroy() {
        MapsSearchEngine.SearchHandle cancelledSearch;
        synchronized (STATE_LOCK) {
            cancelledSearch = clearSessionLocked();
        }
        cancelHandleSafely(cancelledSearch);
        super.onDestroy();
    }

    private String resolveMapsVersionName() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (info != null && info.versionName != null && !info.versionName.trim().isEmpty()) {
                return info.versionName.trim();
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static Session requireSessionLocked(int uid, String nonce) {
        if (activeSession == null || activeSession.uid != uid || !activeSession.nonce.equals(nonce)) {
            throw new SecurityException("Bridge session mismatch");
        }
        return activeSession;
    }

    private static MapsSearchEngine.SearchHandle clearSessionLocked() {
        if (activeSession != null) {
            try {
                if (activeSession.binder != null) {
                    activeSession.binder.unlinkToDeath(activeSession, 0);
                }
            } catch (Throwable ignored) {
            }
            activeSession = null;
        }
        return cancelActiveSearchLocked(null);
    }

    @SuppressWarnings("deprecation")
    private int verifyCaller() {
        int uid = Binder.getCallingUid();
        PackageManager manager = getPackageManager();
        String[] packages = manager.getPackagesForUid(uid);
        if (packages == null || packages.length != 1 || !LAUNCHER_PACKAGE.equals(packages[0])) {
            throw new SecurityException("Bridge caller package rejected");
        }
        try {
            PackageInfo info = manager.getPackageInfo(LAUNCHER_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo signingInfo = info.signingInfo;
            if (info.applicationInfo == null || info.applicationInfo.uid != uid ||
                    signingInfo == null || signingInfo.hasMultipleSigners()) {
                throw new SecurityException("Bridge caller identity rejected");
            }
            Signature[] signers = signingInfo.getApkContentsSigners();
            if (signers == null || signers.length != 1) {
                throw new SecurityException("Bridge caller certificate unavailable");
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
            if (!MessageDigest.isEqual(digest, parseSha256(LAUNCHER_SHA256))) {
                throw new SecurityException("Bridge caller certificate rejected");
            }
            return uid;
        } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException e) {
            throw new SecurityException("Cannot verify the Bridge caller", e);
        }
    }

    private static byte[] parseSha256(String hex) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    private static String extractRouteId(Object routeDesc) {
        if (routeDesc == null) return "";
        try {
            Field f = nbmRouteIdField;
            if (f == null) {
                f = resolveField(routeDesc.getClass(), "ad");
                nbmRouteIdField = f;
            }
            Object val = f.get(routeDesc);
            return val instanceof String ? ((String) val).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static List<PlacePoint> extractPlaces(Object rawList) {
        if (!(rawList instanceof List)) {
            return Collections.emptyList();
        }
        List<?> items = (List<?>) rawList;
        if (items.isEmpty()) {
            return Collections.emptyList();
        }
        List<PlacePoint> out = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item == null) continue;
            try {
                Class<?> ikqClass = item.getClass();
                Method latLngMethod = ikqLatLngMethod;
                if (latLngMethod == null) {
                    latLngMethod = ikqClass.getMethod("j");
                    latLngMethod.setAccessible(true);
                    ikqLatLngMethod = latLngMethod;
                }
                Object uhg = latLngMethod.invoke(item);
                if (uhg == null) continue;

                Class<?> uhgClass = uhg.getClass();
                Field latF = uhgLatField;
                Field lonF = uhgLonField;
                if (latF == null || lonF == null) {
                    latF = resolveField(uhgClass, "a");
                    lonF = resolveField(uhgClass, "b");
                    uhgLatField = latF;
                    uhgLonField = lonF;
                }
                double lat = latF.getDouble(uhg);
                double lon = lonF.getDouble(uhg);
                if (!isValidWgs84(lat, lon)) continue;

                String name = extractWaypointName(ikqClass, item);
                out.add(new PlacePoint(name, lat, lon));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String extractWaypointName(Class<?> ikqClass, Object ikq) throws IllegalAccessException, NoSuchFieldException {
        Field titleF = ikqTitleField;
        Field subF = ikqSubtitleField;
        Field queryF = ikqQueryField;
        if (titleF == null || subF == null || queryF == null) {
            titleF = resolveField(ikqClass, "b");
            subF = resolveField(ikqClass, "c");
            queryF = resolveField(ikqClass, "a");
            ikqTitleField = titleF;
            ikqSubtitleField = subF;
            ikqQueryField = queryF;
        }
        String title = asTrimmedString(titleF.get(ikq));
        if (!title.isEmpty()) return title;
        String subtitle = asTrimmedString(subF.get(ikq));
        if (!subtitle.isEmpty()) return subtitle;
        return asTrimmedString(queryF.get(ikq));
    }

    private static String asTrimmedString(Object value) {
        return value instanceof String ? ((String) value).trim() : "";
    }

    private static Field resolveField(Class<?> cls, String name) throws NoSuchFieldException {
        Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    static boolean isValidWgs84(double lat, double lon) {
        return !Double.isNaN(lat) && !Double.isInfinite(lat)
                && !Double.isNaN(lon) && !Double.isInfinite(lon)
                && lat >= -90.0 && lat <= 90.0
                && lon >= -180.0 && lon <= 180.0;
    }

    static Bundle performHandshake(
            Application app,
            int uid,
            int clientVersion,
            String nonce,
            IGlMapBridgeCallback callback
    ) throws RemoteException {
        GlMapsCrashReporter.recordAction("handshake");
        int negotiated = negotiateProtocolVersion(clientVersion);
        if (negotiated < VERSION_V1) {
            return handshakeReply("UNSUPPORTED_VERSION", 0, null, null);
        }
        if (nonce == null || nonce.isEmpty() || nonce.length() > 128 || callback == null) {
            throw new IllegalArgumentException("Invalid bridge session");
        }
        Session next = new Session(uid, nonce, negotiated, callback);
        final DestinationSnapshot snapshot;
        final MapsSearchEngine.SearchHandle cancelledSearch;
        synchronized (STATE_LOCK) {
            if (next.binder != null) {
                next.binder.linkToDeath(next, 0);
            }
            cancelledSearch = clearSessionLocked();
            activeSession = next;
            snapshot = currentDestination;
        }
        cancelHandleSafely(cancelledSearch);
        if (snapshot != null) {
            dispatchDestinationAsync(next, snapshot);
        }
        Bundle initialState = null;
        if (negotiated >= 2) {
            try {
                initialState = STATE_STORE.buildSnapshotBundle(BridgeStateStore.ALL_STATE_TOPICS);
            } catch (Throwable ignored) {
            }
            scheduleHandshakeRefreshAsync(app, next, 0);
        }
        return handshakeReply("OK", negotiated, snapshot, initialState);
    }

    static Bundle handshakeReply(
            String status,
            int negotiatedProtocolVersion,
            DestinationSnapshot snapshot,
            Bundle initialState
    ) {
        Bundle result = BridgeStateStore.safeNewBundle();
        if (result == null) {
            return null;
        }
        result.putInt("version", VERSION_V1);
        result.putInt("protocolVersion", negotiatedProtocolVersion);
        result.putInt("serverMaxVersion", SERVER_MAX_VERSION);
        result.putString("status", status);
        result.putLong("sessionEpoch", PROCESS_EPOCH);
        result.putString("mapsVersionName", cachedMapsVersionName);
        result.putInt("bridgeSchemaRevision", BridgeSymbols.BRIDGE_SCHEMA_REVISION);
        Bundle capabilities = CAPABILITY_REGISTRY.toCapabilitiesBundle();
        if (negotiatedProtocolVersion < 2) {
            // The original transaction set cannot invoke either of these operations.
            capabilities.putBoolean(BridgeCapabilityRegistry.CAP_SEARCH_ALONG_ROUTE, false);
            capabilities.putBoolean(BridgeCapabilityRegistry.CAP_ADD_WAYPOINT, false);
        }
        result.putBundle("capabilities", capabilities);
        result.putBundle("capabilityModes", CAPABILITY_REGISTRY.toCapabilityModesBundle());
        if (snapshot != null && "OK".equals(status)) {
            Bundle dest = new Bundle();
            dest.putString("routeId", snapshot.routeId);
            dest.putLong("sequence", snapshot.sequence);
            dest.putString("status", snapshot.status);
            dest.putString("destName", snapshot.destName);
            dest.putDouble("destLat", snapshot.destLat);
            dest.putDouble("destLon", snapshot.destLon);
            dest.putStringArray("wpNames", snapshot.wpNames);
            dest.putDoubleArray("wpLats", snapshot.wpLats);
            dest.putDoubleArray("wpLons", snapshot.wpLons);
            result.putBundle("currentDestination", dest);
        }
        if (initialState != null && "OK".equals(status)) {
            result.putBundle("initialState", initialState);
        }
        return result;
    }

    static String validateSearchRequest(int version, long requestId, String query, int limit) {
        if (version != VERSION_V1 || requestId <= 0 || limit < 1 || limit > 5 ||
                query == null || query.length() > 160 || query.trim().isEmpty()) {
            return "INVALID_REQUEST";
        }
        return null;
    }

    static String searchStatus(int version, long requestId, String query, int limit) {
        String invalid = validateSearchRequest(version, requestId, query, limit);
        return invalid != null ? invalid : "OK";
    }
}
