package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telephony.PhoneNumberUtils;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unified Tier 1 (Dagger App Singletons via {@code fkt}) + Tier 2 (Activity Root {@code frw})
 * runtime bridge for Google Maps Automotive 26.10.120003.E.
 *
 * Every reflection call is wrapped safely so errors never propagate into Google Maps.
 * Main-thread UI operations use {@link Handler} with a strict {@value #MAIN_THREAD_TIMEOUT_MS} ms timeout.
 */
class MapsRuntimeBridge implements CommandRouter.CommandBackend {
    private static final String TAG = "GlMapBridgeRuntime";
    private static final long MAIN_THREAD_TIMEOUT_MS = 2_000L;
    private static final long DIRECTIONS_TIMEOUT_MS = 6_000L;
    private static final long DEFAULT_UI_SEARCH_WAIT_TIMEOUT_MS = 3_000L;

    interface NativeSearchUiTrigger {
        boolean open(Application app, Object frw, String query, boolean alongRoute) throws Exception;
    }

    private static volatile WeakReference<Object> activeFrwRef = new WeakReference<>(null);
    private static volatile Object cachedFkt;
    private static volatile Object lastCarNavUiState;

    private static final Object REFLECTION_MISSING = new Object();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> FIELD_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> NO_ARG_METHOD_CACHE =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> ARG_METHOD_CACHE =
            new ConcurrentHashMap<>();

    private volatile WeakReference<Object> lastPolylineUibRef = new WeakReference<>(null);
    private volatile List<PolylineUtils.LatLon> lastPolylinePoints = Collections.emptyList();
    private volatile String lastPolylineEncoded = "";

    private final BridgeCapabilityRegistry capabilities;
    private final BridgeStateStore stateStore;
    private final MapsRouteOptionsController.Backend routeOptionsBackend;
    private final MapsSearchEngine.Backend searchBackend;
    private final AtomicReference<CompletableFuture<BridgeStateStore.SearchUiSnapshot>> pendingUiSearchFuture =
            new AtomicReference<>();
    private final AtomicBoolean recentMainThreadTimeout = new AtomicBoolean(false);
    private volatile long uiSearchWaitTimeoutMs = DEFAULT_UI_SEARCH_WAIT_TIMEOUT_MS;
    private volatile NativeSearchUiTrigger nativeSearchUiTrigger = this::triggerNativeSearchUiDefault;

    MapsRuntimeBridge(
            BridgeCapabilityRegistry capabilities,
            BridgeStateStore stateStore,
            MapsRouteOptionsController.Backend routeOptionsBackend,
            MapsSearchEngine.Backend searchBackend
    ) {
        this.capabilities = capabilities;
        this.stateStore = stateStore;
        this.routeOptionsBackend = routeOptionsBackend;
        this.searchBackend = searchBackend;
    }

    static void onActivityControllerCreated(Object frw) {
        if (frw != null) {
            activeFrwRef = new WeakReference<>(frw);
        }
    }

    static void setLastCarNavUiState(Object jdb) {
        lastCarNavUiState = jdb;
    }

    static Object getLastCarNavUiState() {
        return lastCarNavUiState;
    }

    static void resetStaticForTest() {
        activeFrwRef = new WeakReference<>(null);
        cachedFkt = null;
        lastCarNavUiState = null;
    }

    void setUiSearchWaitTimeoutMsForTest(long timeoutMs) {
        this.uiSearchWaitTimeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_UI_SEARCH_WAIT_TIMEOUT_MS;
    }

    void setNativeSearchUiTriggerForTest(NativeSearchUiTrigger trigger) {
        this.nativeSearchUiTrigger = trigger != null ? trigger : this::triggerNativeSearchUiDefault;
    }

    boolean hasPendingUiSearch() {
        CompletableFuture<BridgeStateStore.SearchUiSnapshot> pending = pendingUiSearchFuture.get();
        return pending != null && !pending.isDone();
    }

    @Override
    public boolean isActivityReady() {
        return activeFrwRef.get() != null;
    }

    boolean consumeRecentMainThreadTimeout() {
        return recentMainThreadTimeout.getAndSet(false);
    }

    boolean peekRecentMainThreadTimeout() {
        return recentMainThreadTimeout.get();
    }

    void markMainThreadTimeout() {
        recentMainThreadTimeout.set(true);
    }

    // =========================================================================
    // Tier 1 Readers: Nav Telemetry (AC-1), EV Telemetry, Route Options, Voice
    // =========================================================================

    Object getLiveCarNavUiState(Application app) {
        try {
            Object fkt = getFkt(app);
            if (fkt != null) {
                Object jdk = getSingleton(app, fkt, BridgeSymbols.get("fkt.jdk", "tu"));
                if (jdk != null) {
                    Object stateFlow = resolveField(jdk.getClass(), "e").get(jdk);
                    if (stateFlow != null) {
                        Object current = resolveMethod(stateFlow.getClass(), "d").invoke(stateFlow);
                        if (current != null) return current;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return lastCarNavUiState;
    }

    BridgeStateStore.NavSnapshot readNavSnapshot(Application app, Object jdbOrNull, long nowMs) {
        return readNavSnapshot(app, jdbOrNull, nowMs, true);
    }

    BridgeStateStore.NavSnapshot readNavSnapshot(Application app, Object jdbOrNull, long nowMs, boolean includePolyline) {
        Object jdb = jdbOrNull != null ? jdbOrNull : getLiveCarNavUiState(app);
        if (jdb == null) {
            return null;
        }
        try {
            Class<?> jdbClass = jdb.getClass();
            Object navStateObj = resolveField(jdbClass, BridgeSymbols.get("jdb.navState", "c")).get(jdb);
            if (navStateObj == null) {
                return null;
            }
            String rawState = navStateObj.toString();
            boolean isRerouting = resolveField(jdbClass, BridgeSymbols.get("jdb.isRerouting", "l")).getBoolean(jdb);

            Object routeDesc = resolveField(jdbClass, BridgeSymbols.get("jdb.routeDesc", "e")).get(jdb);
            String routeId = extractRouteId(routeDesc);

            Object rawDests = resolveField(jdbClass, BridgeSymbols.get("jdb.destinations", "b")).get(jdb);
            List<WaypointDetail> places = extractWaypointDetails(rawDests);
            String status = mapNavStatus(rawState, isRerouting, !places.isEmpty());

            String destName = "";
            String destAlias = "";
            double destLat = 0.0;
            double destLon = 0.0;
            String[] wpNames = new String[0];
            double[] wpLats = new double[0];
            double[] wpLons = new double[0];

            if (!places.isEmpty() && ("ACTIVE".equals(status) || "REROUTING".equals(status) || "APPROACHING".equals(status))) {
                WaypointDetail finalDest = places.get(places.size() - 1);
                destName = finalDest.name;
                destAlias = BridgeStateStore.inferDestAlias(finalDest.name, finalDest.query);
                destLat = finalDest.lat;
                destLon = finalDest.lon;
                int wpCount = Math.max(0, places.size() - 1);
                wpNames = new String[wpCount];
                wpLats = new double[wpCount];
                wpLons = new double[wpCount];
                for (int i = 0; i < wpCount; i++) {
                    WaypointDetail wp = places.get(i);
                    wpNames[i] = wp.name;
                    wpLats[i] = wp.lat;
                    wpLons[i] = wp.lon;
                }
            }

            int remainingDistM = readIntegerField(jdb, BridgeSymbols.get("jdb.metersRemaining", "f"), -1);
            int remainingDurSec = readDurationSecondsField(jdb, BridgeSymbols.get("jdb.etaDuration", "h"), -1);
            int remainingToNextM = readIntegerField(jdb, BridgeSymbols.get("jdb.metersToNextStop", "i"), -1);
            int remainingToNextSec = readDurationSecondsField(jdb, BridgeSymbols.get("jdb.durationToNextStop", "k"), -1);

            Object wjl = resolveOptionalFieldValue(jdb, BridgeSymbols.get("jdb.guiderState", "d"));
            Object wvn = resolveOptionalFieldValue(jdb, BridgeSymbols.get("jdb.navSession", "m"));
            if (wjl == null && wvn != null) {
                wjl = invokeNoArgSafely(wvn, "d");
            }

            String currentRoad = "";
            String maneuverType = "UNKNOWN";
            String maneuverText = "";
            String nextRoad = "";
            int distToManeuverM = -1;
            List<PolylineUtils.LatLon> polyPoints = Collections.emptyList();
            String polyEncoded = "";

            if (wjl != null) {
                if (remainingDistM < 0) {
                    remainingDistM = readIntField(wjl, "l", -1);
                }
                if (remainingToNextM < 0) {
                    remainingToNextM = readIntField(wjl, "m", -1);
                }
                if (remainingDurSec < 0) {
                    Object nar = resolveOptionalFieldValue(wjl, "n");
                    if (nar != null) {
                        remainingDurSec = readDurationSeconds(invokeNoArgSafely(nar, "a"), -1);
                    }
                }
                if (remainingToNextSec < 0) {
                    Object narNext = resolveOptionalFieldValue(wjl, "o");
                    if (narNext != null) {
                        remainingToNextSec = readDurationSeconds(invokeNoArgSafely(narNext, "a"), -1);
                    }
                }

                Object roadObj = invokeNoArgSafely(wjl, "i");
                if (roadObj instanceof String) {
                    currentRoad = ((String) roadObj).trim();
                }

                distToManeuverM = readIntField(wjl, "h", -1);
                Object nby = resolveOptionalFieldValue(wjl, "c");
                if (nby != null) {
                    Object manEnum = resolveOptionalFieldValue(nby, "c");
                    if (manEnum != null) {
                        maneuverType = manEnum.toString();
                    }
                    Object spokenObj = resolveOptionalFieldValue(nby, "o");
                    Object spannedObj = resolveOptionalFieldValue(nby, "n");
                    if (spokenObj instanceof String && !((String) spokenObj).trim().isEmpty()) {
                        maneuverText = ((String) spokenObj).trim();
                    } else if (spannedObj != null) {
                        maneuverText = spannedObj.toString().trim();
                    }
                    Object nextRoadObj = resolveOptionalFieldValue(nby, "h");
                    if (nextRoadObj instanceof String) {
                        nextRoad = ((String) nextRoadObj).trim();
                    }
                }

                if (includePolyline && capabilities.isEnabled(BridgeCapabilityRegistry.CAP_ROUTE_POLYLINE_READ)) {
                    Object uib = readRemainingPolylineContainer(wjl);
                    if (uib != null) {
                        if (uib == lastPolylineUibRef.get()) {
                            polyPoints = lastPolylinePoints;
                            polyEncoded = lastPolylineEncoded;
                        } else {
                            polyPoints = extractRemainingPolylineFromContainer(uib);
                            if (!polyPoints.isEmpty()) {
                                polyEncoded = PolylineUtils.encodePolyline(polyPoints, PolylineUtils.MAX_ENCODED_POINTS);
                            }
                            lastPolylineUibRef = new WeakReference<>(uib);
                            lastPolylinePoints = polyPoints;
                            lastPolylineEncoded = polyEncoded;
                        }
                    }
                }
            }

            // Current vehicle position & road fallback from wvn.a (oca) or nza.c()
            double currentLat = Double.NaN;
            double currentLon = Double.NaN;
            float currentBearing = -1f;
            Object oca = wvn != null ? resolveOptionalFieldValue(wvn, "a") : null;
            if (oca == null && app != null) {
                Object fkt = getFkt(app);
                Object nza = fkt != null ? getSingleton(app, fkt, BridgeSymbols.get("fkt.nza", "ik")) : null;
                oca = nza != null ? invokeNoArgSafely(nza, "c") : null;
            }
            if (oca != null) {
                double lat = readDoubleField(oca, "c", Double.NaN);
                double lon = readDoubleField(oca, "d", Double.NaN);
                if (GlMapBridgeService.isValidWgs84(lat, lon)) {
                    currentLat = lat;
                    currentLon = lon;
                }
                if (currentRoad.isEmpty() && wvn != null) {
                    Object fallbackRoad = resolveOptionalFieldValue(wvn, "b");
                    if (fallbackRoad instanceof String) {
                        currentRoad = ((String) fallbackRoad).trim();
                    }
                }
            }

            // Alternate routes from wvn.j() + active index ((nak) wvn.c()).b
            String[] altIds = new String[0];
            String[] altSummaries = new String[0];
            int[] altDur = new int[0];
            int[] altDist = new int[0];
            boolean[] altTolls = new boolean[0];
            int[] altDelta = new int[0];
            int selectedIdx = -1;

            if (wvn != null && capabilities.isEnabled(BridgeCapabilityRegistry.CAP_ALT_ROUTES)) {
                Object activeNbn = invokeNoArgSafely(wvn, "c");
                if (activeNbn != null) {
                    selectedIdx = readIntField(activeNbn, "b", -1);
                }
                Object rawAlts = invokeNoArgSafely(wvn, "j");
                if (rawAlts instanceof Object[]) {
                    Object[] arr = (Object[]) rawAlts;
                    int count = Math.min(arr.length, 4);
                    altIds = new String[count];
                    altSummaries = new String[count];
                    altDur = new int[count];
                    altDist = new int[count];
                    altTolls = new boolean[count];
                    altDelta = new int[count];
                    int baseDur = remainingDurSec;
                    for (int i = 0; i < count; i++) {
                        Object rwjl = arr[i];
                        if (rwjl == null) {
                            altIds[i] = "";
                            altSummaries[i] = "";
                            altDur[i] = -1;
                            altDist[i] = -1;
                            continue;
                        }
                        Object rNbm = resolveOptionalFieldValue(rwjl, "b");
                        altIds[i] = extractRouteId(rNbm);
                        altSummaries[i] = extractRouteSummary(rNbm);
                        altDist[i] = readIntField(rwjl, "l", -1);
                        Object rNar = resolveOptionalFieldValue(rwjl, "n");
                        int rDur = rNar != null ? readDurationSeconds(invokeNoArgSafely(rNar, "a"), -1) : -1;
                        altDur[i] = rDur;
                        altDelta[i] = (rDur >= 0 && baseDur >= 0) ? (rDur - baseDur) : 0;
                    }
                }
            }

            long etaEpochMs = (remainingDurSec >= 0) ? (nowMs + (remainingDurSec * 1000L)) : 0L;

            return new BridgeStateStore.NavSnapshot(
                    status,
                    routeId,
                    destName,
                    destAlias,
                    destLat,
                    destLon,
                    wpNames,
                    wpLats,
                    wpLons,
                    remainingDistM,
                    remainingDurSec,
                    etaEpochMs,
                    nowMs,
                    remainingToNextM,
                    remainingToNextSec,
                    currentLat,
                    currentLon,
                    currentBearing,
                    polyEncoded,
                    polyPoints,
                    currentRoad,
                    -1,
                    maneuverType,
                    maneuverText,
                    nextRoad,
                    distToManeuverM,
                    altIds,
                    altSummaries,
                    altDur,
                    altDist,
                    altTolls,
                    altDelta,
                    selectedIdx,
                    nowMs
            );
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_NAV_TELEMETRY, t);
            return null;
        }
    }

    BridgeStateStore.EvSnapshot readEvSnapshot(
            Application app,
            Object jdbOrNull,
            BridgeStateStore.NavSnapshot navSnap,
            long nowMs
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_EV_TELEMETRY)) {
            return null;
        }
        try {
            Object fkt = getFkt(app);
            float currentSocPct = -1f;
            float arrivalSocPct = -1f;
            float arrivalRangeKm = -1f;
            boolean rangeLearnerReady = false;
            String socSource = "UNAVAILABLE";

            // 1. Live current battery from fkt.nO (fuu.a().c -> aeqa.d.c / aeqa.e.c)
            if (fkt != null) {
                Object fuu = getSingleton(app, fkt, BridgeSymbols.get("fkt.fuu", "nO"));
                if (fuu != null) {
                    Object aepy = invokeNoArgSafely(fuu, "a");
                    Object aeqa = aepy != null ? resolveOptionalFieldValue(aepy, "c") : null;
                    if (aeqa != null) {
                        Object curWhObj = resolveOptionalFieldValue(aeqa, "d");
                        Object capWhObj = resolveOptionalFieldValue(aeqa, "e");
                        int curWh = curWhObj != null ? readIntField(curWhObj, "c", -1) : -1;
                        int capWh = capWhObj != null ? readIntField(capWhObj, "c", -1) : -1;
                        if (curWh >= 0 && capWh > 0) {
                            currentSocPct = Math.max(0f, Math.min(100f, (curWh * 100f) / capWh));
                            socSource = "MAPS_NATIVE";
                        }
                    }
                }
            }

            // 2. Maps arrival SOC from quv.b(nbm.ae, destIndex, null)
            Object jdb = jdbOrNull != null ? jdbOrNull : getLiveCarNavUiState(app);
            List<String> chargerNames = new ArrayList<>();
            List<Double> chargerLats = new ArrayList<>();
            List<Double> chargerLons = new ArrayList<>();
            List<Integer> chargerMins = new ArrayList<>();
            List<Integer> chargerKw = new ArrayList<>();
            List<String> chargerConn = new ArrayList<>();

            if (jdb != null && navSnap != null && navSnap.isActive()) {
                Object routeDesc = resolveOptionalFieldValue(jdb, BridgeSymbols.get("jdb.routeDesc", "e"));
                Object allv = routeDesc != null ? resolveOptionalFieldValue(routeDesc, "ae") : null;
                Object rawDests = resolveOptionalFieldValue(jdb, BridgeSymbols.get("jdb.destinations", "b"));
                List<WaypointDetail> places = extractWaypointDetails(rawDests);

                if (allv != null) {
                    int stopCount = readIntMethod(allv, "g", 0);
                    if (fkt != null && stopCount > 0) {
                        Object quv = getSingleton(app, fkt, BridgeSymbols.get("fkt.quv", "zW"));
                        if (quv != null) {
                            try {
                                Class<?> allvClass = app.getClassLoader().loadClass("allv");
                                Method quvB = resolveMethod(quv.getClass(), "b", allvClass, int.class, Integer.class);
                                Object qut = quvB.invoke(quv, allv, stopCount - 1, null);
                                if (qut != null) {
                                    Object qus = resolveOptionalFieldValue(qut, "b");
                                    if (qus != null) {
                                        int dispPct = readIntField(qus, "f", -1);
                                        if (dispPct >= 0 && dispPct <= 100) {
                                            arrivalSocPct = (float) dispPct;
                                            socSource = "MAPS_NATIVE";
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }

                    // Extract charging stops along route
                    Method allvGetStop = null;
                    Method nbmIsCharger = null;
                    try {
                        allvGetStop = resolveMethod(allv.getClass(), "h", int.class);
                        Class<?> aiyvClass = app.getClassLoader().loadClass("aiyv");
                        nbmIsCharger = resolveMethod(routeDesc.getClass(), "ap", aiyvClass);
                    } catch (Throwable ignored) {
                    }
                    if (allvGetStop != null && nbmIsCharger != null) {
                        for (int i = 0; i < stopCount; i++) {
                            try {
                                Object nbd = allvGetStop.invoke(allv, i);
                                Object aiyv = nbd != null ? resolveOptionalFieldValue(nbd, "e") : null;
                                if (aiyv != null && Boolean.TRUE.equals(nbmIsCharger.invoke(null, aiyv))) {
                                    int chargeSec = readIntField(aiyv, "c", -1);
                                    WaypointDetail wp = (i < places.size()) ? places.get(i) : null;
                                    chargerNames.add(wp != null ? wp.name : "Charging Stop");
                                    chargerLats.add(wp != null ? wp.lat : 0.0);
                                    chargerLons.add(wp != null ? wp.lon : 0.0);
                                    chargerMins.add(chargeSec > 0 ? Math.max(1, Math.round(chargeSec / 60f)) : -1);
                                    chargerKw.add(-1);
                                    chargerConn.add("");
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                }
            }

            // 3. Single Source of Truth (v0.2.4): arrivalSocPct comes directly from Maps' qus.f
            // (shaped by BydDisplayCurve + arrival_band). Keep rangeLearnerReady=false for wire compatibility.

            boolean available = (currentSocPct >= 0f || arrivalSocPct >= 0f || !chargerNames.isEmpty());
            boolean lowBatteryWarning = (arrivalSocPct >= 0f && arrivalSocPct < 15f);

            int cn = chargerNames.size();
            double[] cLats = new double[cn];
            double[] cLons = new double[cn];
            int[] cMins = new int[cn];
            int[] cKw = new int[cn];
            for (int i = 0; i < cn; i++) {
                cLats[i] = chargerLats.get(i);
                cLons[i] = chargerLons.get(i);
                cMins[i] = chargerMins.get(i);
                cKw[i] = chargerKw.get(i);
            }

            return new BridgeStateStore.EvSnapshot(
                    available,
                    socSource,
                    currentSocPct,
                    arrivalSocPct,
                    arrivalRangeKm,
                    rangeLearnerReady,
                    lowBatteryWarning,
                    chargerNames.toArray(new String[0]),
                    cLats,
                    cLons,
                    cMins,
                    cKw,
                    chargerConn.toArray(new String[0]),
                    nowMs
            );
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_EV_TELEMETRY, t);
            return null;
        }
    }

    BridgeStateStore.VoiceSnapshot readVoiceGuidance(Application app, long nowMs) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_VOICE_GUIDANCE_CONTROL)) {
            return null;
        }
        try {
            Object fkt = getFkt(app);
            if (fkt == null) return null;
            Object xlt = getSingleton(app, fkt, BridgeSymbols.get("fkt.xlt", "po"));
            if (xlt == null) return null;
            Object xlu = invokeNoArgSafely(xlt, "b");
            if (xlu == null) {
                xlu = invokeNoArgSafely(xlt, "c");
            }
            String mode = mapXluToMode(xlu);
            return new BridgeStateStore.VoiceSnapshot(mode, nowMs);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_VOICE_GUIDANCE_CONTROL, t);
            return null;
        }
    }

    // =========================================================================
    // Tier 2 Readers: Place Details Card (kfv/kdo) & Visible Search List (jgo)
    // =========================================================================

    BridgeStateStore.PlaceSnapshot readPlaceDetailsSnapshot(Application app, long nowMs) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ)) {
            return null;
        }
        final Object frw = activeFrwRef.get();
        if (frw == null) {
            return null;
        }
        try {
            return runOnMainThread(() -> {
                Object top = getTopOverlay(frw);
                if (top == null) {
                    return BridgeStateStore.PlaceSnapshot.hidden(nowMs);
                }
                Object ikq = extractIkqFromPlaceOverlay(top);
                if (ikq == null) {
                    return BridgeStateStore.PlaceSnapshot.hidden(nowMs);
                }
                return buildPlaceSnapshotFromIkq(ikq, nowMs);
            });
        } catch (Throwable t) {
            if (BridgeCapabilityRegistry.isTransientTimeoutError(t)) {
                recentMainThreadTimeout.set(true);
            }
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ, t);
            return null;
        }
    }

    BridgeStateStore.SearchUiSnapshot readVisibleSearchListSnapshot(
            BridgeStateStore.NavSnapshot navSnap,
            long nowMs
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_NATIVE_SEARCH_LIST_READ)) {
            return null;
        }
        final Object frw = activeFrwRef.get();
        if (frw == null) {
            return null;
        }
        try {
            return runOnMainThread(() -> {
                Object jgo = getActiveSearchOverlay(frw);
                return syncSearchUiFromJgo(jgo, navSnap, nowMs, false);
            });
        } catch (Throwable t) {
            if (BridgeCapabilityRegistry.isTransientTimeoutError(t)) {
                recentMainThreadTimeout.set(true);
            }
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_NATIVE_SEARCH_LIST_READ, t);
            return null;
        }
    }

    void handleOverlayStackChanged(Object mgx, Object mht, Object ibl) {
        if (mgx == null || mht == null || ibl == null) return;
        String eventType = (ibl instanceof Enum<?>) ? ((Enum<?>) ibl).name() : String.valueOf(ibl);
        String overlayName = mht.getClass().getSimpleName();
        long nowMs = System.currentTimeMillis();

        if (capabilities.isEnabled(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ)) {
            try {
                boolean isPlaceOverlay = "kfv".equals(overlayName) || "kdo".equals(overlayName);
                if (isPlaceOverlay) {
                    BridgeStateStore.PlaceSnapshot placeSnap = null;
                    if ("PUSH".equals(eventType) || "SHOW".equals(eventType)) {
                        Object ikq = extractIkqFromPlaceOverlay(mht);
                        placeSnap = ikq != null
                                ? buildPlaceSnapshotFromIkq(ikq, nowMs)
                                : BridgeStateStore.PlaceSnapshot.hidden(nowMs);
                    } else if ("POP".equals(eventType)) {
                        Object newTop = invokeNoArgSafely(mgx, "a");
                        Object newIkq = newTop != null ? extractIkqFromPlaceOverlay(newTop) : null;
                        placeSnap = newIkq != null
                                ? buildPlaceSnapshotFromIkq(newIkq, nowMs)
                                : BridgeStateStore.PlaceSnapshot.hidden(nowMs);
                    } else if ("HIDE".equals(eventType)) {
                        placeSnap = BridgeStateStore.PlaceSnapshot.hidden(nowMs);
                    }
                    if (placeSnap != null && stateStore.updatePlace(placeSnap)) {
                        GlMapBridgeService.emitBridgeEvent(BridgeStateStore.TOPIC_PLACE, placeSnap.toBundle());
                    }
                } else if ("PUSH".equals(eventType) || "SHOW".equals(eventType)) {
                    BridgeStateStore.PlaceSnapshot prevPlace = stateStore.getLatestPlace();
                    if (prevPlace != null && prevPlace.visible) {
                        BridgeStateStore.PlaceSnapshot hidden = BridgeStateStore.PlaceSnapshot.hidden(nowMs);
                        if (stateStore.updatePlace(hidden)) {
                            GlMapBridgeService.emitBridgeEvent(BridgeStateStore.TOPIC_PLACE, hidden.toBundle());
                        }
                    }
                }
            } catch (Throwable t) {
                capabilities.recordFailure(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ, t);
            }
        }

        if (capabilities.isEnabled(BridgeCapabilityRegistry.CAP_NATIVE_SEARCH_LIST_READ)
                && "jgo".equals(overlayName)) {
            try {
                BridgeStateStore.NavSnapshot navSnap = stateStore.getLatestNav();
                if ("POP".equals(eventType)) {
                    Object frw = activeFrwRef.get();
                    Object remainingJgo = frw != null ? getActiveSearchOverlay(frw) : null;
                    if (remainingJgo == null) {
                        Object top = invokeNoArgSafely(mgx, "a");
                        if (top != null && "jgo".equals(top.getClass().getSimpleName())) {
                            remainingJgo = top;
                        }
                    }
                    syncSearchUiFromJgo(remainingJgo, navSnap, nowMs, true);
                } else if ("PUSH".equals(eventType) || "SHOW".equals(eventType)) {
                    syncSearchUiFromJgo(mht, navSnap, nowMs, true);
                }
            } catch (Throwable t) {
                capabilities.recordFailure(BridgeCapabilityRegistry.CAP_NATIVE_SEARCH_LIST_READ, t);
            }
        }
    }

    void handleSearchResultsUpdated(Object jgo) {
        if (jgo == null || !capabilities.isEnabled(BridgeCapabilityRegistry.CAP_NATIVE_SEARCH_LIST_READ)) {
            return;
        }
        try {
            long nowMs = System.currentTimeMillis();
            BridgeStateStore.NavSnapshot navSnap = stateStore.getLatestNav();
            BridgeStateStore.SearchUiSnapshot snapshot = syncSearchUiFromJgo(jgo, navSnap, nowMs, true);
            if (snapshot != null) {
                CompletableFuture<BridgeStateStore.SearchUiSnapshot> pending =
                        pendingUiSearchFuture.getAndSet(null);
                if (pending != null) {
                    pending.complete(snapshot);
                }
            }
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_NATIVE_SEARCH_LIST_READ, t);
        }
    }

    private BridgeStateStore.SearchUiSnapshot syncSearchUiFromJgo(
            Object jgo,
            BridgeStateStore.NavSnapshot navSnap,
            long nowMs,
            boolean emitEvent
    ) {
        if (jgo == null) {
            BridgeStateStore.SearchUiSnapshot hidden =
                    stateStore.updateSearchUi(false, "", false, Collections.emptyList());
            if (hidden != null && emitEvent) {
                GlMapBridgeService.emitBridgeEvent(BridgeStateStore.TOPIC_SEARCH_UI, hidden.toBundle());
            }
            return hidden != null ? hidden : stateStore.getLatestSearchUi();
        }
        int loadState = readJmhLoadState(jgo);
        List<BridgeStateStore.SearchUiItem> rawItems = extractSearchItemsFromJgo(jgo, navSnap);
        if (loadState == 1 && rawItems.isEmpty()) {
            // Search UI is still loading (CAR_LOADING_SEARCH_RESULTS); jgo.n(jgx) will push once loaded.
            return null;
        }
        boolean isAlong = navSnap != null && navSnap.isActive();
        List<BridgeStateStore.SearchUiItem> enriched = isAlong
                ? BridgeStateStore.enrichAndFilterAlongRoute(
                        rawItems, navSnap.remainingPolylinePoints, false, -1, -1)
                : rawItems;
        String prevQuery = stateStore.getLatestSearchUi() != null ? stateStore.getLatestSearchUi().query : "";
        String query = extractSearchQueryFromJgo(jgo, prevQuery);
        BridgeStateStore.SearchUiSnapshot updated =
                stateStore.updateSearchUi(true, query, isAlong, enriched);
        if (updated != null && emitEvent) {
            GlMapBridgeService.emitBridgeEvent(BridgeStateStore.TOPIC_SEARCH_UI, updated.toBundle());
        }
        return updated != null ? updated : stateStore.getLatestSearchUi();
    }

    private static List<BridgeStateStore.SearchUiItem> extractSearchItemsFromJgo(
            Object jgo,
            BridgeStateStore.NavSnapshot navSnap
    ) {
        Object jmh = resolveOptionalFieldValue(jgo, "o");
        Object jmg = jmh != null ? resolveOptionalFieldValue(jmh, "s") : null;
        Object rawList = jmg != null ? resolveOptionalFieldValue(jmg, "w") : null;
        if (!(rawList instanceof List<?>)) {
            return Collections.emptyList();
        }
        List<?> jkrList = (List<?>) rawList;
        List<BridgeStateStore.SearchUiItem> items = new ArrayList<>(
                Math.min(jkrList.size(), BridgeStateStore.MAX_SEARCH_UI_ITEMS));
        for (Object jkr : jkrList) {
            if (items.size() >= BridgeStateStore.MAX_SEARCH_UI_ITEMS) break;
            BridgeStateStore.SearchUiItem item = jkr == null ? null : extractSearchItemFromJkr(jkr, navSnap);
            if (item == null) break; // Keep exported positions aligned with the visible list.
            items.add(item);
        }
        return items;
    }

    private static int readJmhLoadState(Object jgo) {
        Object jmh = resolveOptionalFieldValue(jgo, "o");
        return jmh != null ? readIntField(jmh, "t", -1) : -1;
    }

    private static String extractSearchQueryFromJgo(Object jgo, String fallback) {
        Object jmh = resolveOptionalFieldValue(jgo, "o");
        if (jmh != null) {
            Object titleObj = invokeNoArgSafely(jmh, "j");
            if (titleObj != null) {
                String title = titleObj.toString().trim();
                if (!title.isEmpty()) return title;
            }
        }
        Object otr = resolveOptionalFieldValue(jgo, "u");
        if (otr != null) {
            String queryI = asTrimmedString(resolveOptionalFieldValue(otr, "i"));
            if (!queryI.isEmpty()) return queryI;
            String queryF = asTrimmedString(resolveOptionalFieldValue(otr, "f"));
            if (!queryF.isEmpty()) return queryF;
        }
        return fallback != null ? fallback : "";
    }

    // =========================================================================
    // Tier 1 Reader: Saved Places (Home / Work / Nicknames / Starred / Lists)
    // =========================================================================

    BridgeStateStore.SavedPlacesSnapshot readSavedPlacesSnapshot(Application app, long nowMs) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_SAVED_PLACES_READ)) {
            return BridgeStateStore.SavedPlacesSnapshot.unavailable("CAPABILITY_DISABLED", nowMs);
        }
        try {
            Object fkt = getFkt(app);
            if (fkt == null) {
                return BridgeStateStore.SavedPlacesSnapshot.unavailable("NOT_READY", nowMs);
            }
            Object pvn = getSingleton(app, fkt, BridgeSymbols.get("fkt.pvn", "kY"));
            if (pvn == null) {
                return BridgeStateStore.SavedPlacesSnapshot.unavailable("NOT_READY", nowMs);
            }
            return readSavedPlacesFromPvn(pvn, app, nowMs);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_SAVED_PLACES_READ, t);
            return BridgeStateStore.SavedPlacesSnapshot.unavailable(t.getClass().getSimpleName(), nowMs);
        }
    }

    static BridgeStateStore.SavedPlacesSnapshot readSavedPlacesFromPvn(Object pvn, Context ctx, long nowMs)
            throws Exception {
        if (pvn == null) {
            return BridgeStateStore.SavedPlacesSnapshot.unavailable("NOT_READY", nowMs);
        }
        boolean signedIn = Boolean.TRUE.equals(resolveMethod(pvn.getClass(), "s").invoke(pvn));
        if (!signedIn) {
            return BridgeStateStore.SavedPlacesSnapshot.notSignedIn(nowMs);
        }

        List<BridgeStateStore.SavedPlaceItem> homes = new ArrayList<>(1);
        List<BridgeStateStore.SavedPlaceItem> works = new ArrayList<>(1);
        List<BridgeStateStore.SavedPlaceItem> nicknames = new ArrayList<>();
        List<BridgeStateStore.SavedPlaceItem> starred = new ArrayList<>();
        List<BridgeStateStore.SavedPlaceItem> savedList = new ArrayList<>();
        java.util.Set<String> seenKeys = new java.util.HashSet<>();

        // 1. Read in-memory Home / Work / Nickname aliases from pvn.f (Collection<pxj>)
        Object rawAliases = resolveOptionalFieldValue(pvn, "f");
        if (rawAliases instanceof Iterable<?>) {
            for (Object pxj : (Iterable<?>) rawAliases) {
                if (pxj == null) continue;
                BridgeStateStore.SavedPlaceItem item = extractSavedPlaceFromPxj(pxj, ctx);
                if (item == null) continue;
                addDeduplicatedSavedPlace(item, homes, works, nicknames, starred, savedList, seenKeys);
            }
        }

        // 2. Read unified personal places (Home / Work / Nicknames / Starred / Saved Lists) from pvn.a.b().c()
        try {
            Object ptnProvider = resolveOptionalFieldValue(pvn, "a");
            Object ptn = ptnProvider != null ? invokeNoArgSafely(ptnProvider, "b") : null;
            Object rawPyoList = ptn != null ? invokeNoArgSafely(ptn, "c") : null;
            if (rawPyoList instanceof Iterable<?>) {
                for (Object pyo : (Iterable<?>) rawPyoList) {
                    if (pyo == null) continue;
                    BridgeStateStore.SavedPlaceItem item = extractSavedPlaceFromPyo(pyo);
                    if (item == null) continue;
                    addDeduplicatedSavedPlace(item, homes, works, nicknames, starred, savedList, seenKeys);
                }
            }
        } catch (Throwable ignored) {
            // Keep pvn.f Home/Work/Nickname results even if ptn is not warmed up yet.
        }

        List<BridgeStateStore.SavedPlaceItem> ordered = new ArrayList<>(
                homes.size() + works.size() + nicknames.size() + starred.size() + savedList.size());
        ordered.addAll(homes);
        ordered.addAll(works);
        ordered.addAll(nicknames);
        ordered.addAll(starred);
        ordered.addAll(savedList);

        BridgeStateStore.SavedPlaceItem homeItem = homes.isEmpty() ? null : homes.get(0);
        BridgeStateStore.SavedPlaceItem workItem = works.isEmpty() ? null : works.get(0);
        return new BridgeStateStore.SavedPlacesSnapshot(
                true,
                true,
                "",
                ordered,
                homeItem,
                workItem,
                nowMs
        );
    }

    private static void addDeduplicatedSavedPlace(
            BridgeStateStore.SavedPlaceItem item,
            List<BridgeStateStore.SavedPlaceItem> homes,
            List<BridgeStateStore.SavedPlaceItem> works,
            List<BridgeStateStore.SavedPlaceItem> nicknames,
            List<BridgeStateStore.SavedPlaceItem> starred,
            List<BridgeStateStore.SavedPlaceItem> savedList,
            java.util.Set<String> seenKeys
    ) {
        if ("home".equals(item.label)) {
            if (!homes.isEmpty()) return;
            homes.add(item);
            seenKeys.add(savedPlaceDedupKey(item));
            return;
        }
        if ("work".equals(item.label)) {
            if (!works.isEmpty()) return;
            works.add(item);
            seenKeys.add(savedPlaceDedupKey(item));
            return;
        }
        String key = savedPlaceDedupKey(item);
        if (!seenKeys.add(key)) return;
        if ("nickname".equals(item.label)) {
            nicknames.add(item);
        } else if ("starred".equals(item.label)) {
            starred.add(item);
        } else {
            savedList.add(item);
        }
    }

    private static String savedPlaceDedupKey(BridgeStateStore.SavedPlaceItem item) {
        if (!item.placeId.isEmpty()) {
            return "pid:" + item.placeId;
        }
        long latE5 = Math.round(item.lat * 100_000.0);
        long lonE5 = Math.round(item.lon * 100_000.0);
        return "geo:" + latE5 + "," + lonE5 + ":" + item.name.toLowerCase(Locale.US);
    }

    private static BridgeStateStore.SavedPlaceItem extractSavedPlaceFromPxj(Object pxj, Context ctx) {
        Object ajfk = resolveOptionalFieldValue(pxj, "b");
        String label = mapAliasEnumToLabel(ajfk);
        if (label == null) return null;
        Object uhg = resolveOptionalFieldValue(pxj, "f");
        double[] coords = extractUhgCoords(uhg);
        if (coords == null) return null;

        String address = asTrimmedString(resolveOptionalFieldValue(pxj, "e"));
        String nickname = asTrimmedString(resolveOptionalFieldValue(pxj, "g"));
        String name = "";
        if ("nickname".equals(label) && !nickname.isEmpty()) {
            name = nickname;
        } else if (ctx != null) {
            try {
                Method fMethod = resolveMethod(pxj.getClass(), "f", Context.class);
                Object res = fMethod.invoke(pxj, ctx);
                if (res instanceof String) {
                    name = ((String) res).trim();
                }
            } catch (Throwable ignored) {
            }
        }
        if (name.isEmpty()) {
            if ("home".equals(label)) name = "Home";
            else if ("work".equals(label)) name = "Work";
            else name = !nickname.isEmpty() ? nickname : address;
        }
        String placeId = extractUgzPlaceId(resolveOptionalFieldValue(pxj, "d"));
        return new BridgeStateStore.SavedPlaceItem(name, address, label, coords[0], coords[1], placeId, "");
    }

    private static BridgeStateStore.SavedPlaceItem extractSavedPlaceFromPyo(Object pyo) {
        Object uhg = resolveOptionalFieldValue(pyo, "c");
        double[] coords = extractUhgCoords(uhg);
        if (coords == null) return null;

        Object ajfk = resolveOptionalFieldValue(pyo, "g");
        String aliasLabel = mapAliasEnumToLabel(ajfk);
        boolean isStarred = readBooleanField(pyo, "f", false);
        Object savedListsObj = resolveOptionalFieldValue(pyo, "m");
        boolean hasSavedList = (savedListsObj instanceof java.util.Collection<?>)
                && !((java.util.Collection<?>) savedListsObj).isEmpty();
        Object savedItemsObj = resolveOptionalFieldValue(pyo, "i");
        boolean hasSavedItems = (savedItemsObj instanceof java.util.Collection<?>)
                && !((java.util.Collection<?>) savedItemsObj).isEmpty();

        String label;
        if (aliasLabel != null) {
            label = aliasLabel;
        } else if (isStarred) {
            label = "starred";
        } else if (hasSavedList || hasSavedItems) {
            label = "saved";
        } else {
            return null;
        }

        String primary = asTrimmedString(resolveOptionalFieldValue(pyo, "d"));
        String secondary = asTrimmedString(resolveOptionalFieldValue(pyo, "e"));
        String nickname = asTrimmedString(resolveOptionalFieldValue(pyo, "j"));
        String name;
        String address;
        if ("home".equals(label)) {
            name = "Home";
            address = !primary.isEmpty() ? primary : secondary;
        } else if ("work".equals(label)) {
            name = "Work";
            address = !primary.isEmpty() ? primary : secondary;
        } else if ("nickname".equals(label)) {
            name = !nickname.isEmpty() ? nickname : primary;
            address = !secondary.isEmpty() ? secondary : (!primary.equals(name) ? primary : "");
        } else {
            name = !primary.isEmpty() ? primary : secondary;
            address = !secondary.isEmpty() && !secondary.equals(name) ? secondary : "";
        }
        if (name.isEmpty()) return null;

        String placeId = extractUgzPlaceId(resolveOptionalFieldValue(pyo, "a"));
        String listName = extractFirstListName(savedListsObj);
        return new BridgeStateStore.SavedPlaceItem(name, address, label, coords[0], coords[1], placeId, listName);
    }

    private static String mapAliasEnumToLabel(Object ajfk) {
        if (ajfk == null) return null;
        if (ajfk instanceof Enum<?>) {
            String enumName = ((Enum<?>) ajfk).name();
            if ("HOME".equals(enumName)) return "home";
            if ("WORK".equals(enumName)) return "work";
            if ("NICKNAME".equals(enumName)) return "nickname";
        }
        int code = readIntField(ajfk, "h", -1);
        if (code == 0) return "home";
        if (code == 1) return "work";
        if (code == 3) return "nickname";
        return null;
    }

    private static double[] extractUhgCoords(Object uhg) {
        if (uhg == null) return null;
        try {
            double lat = resolveField(uhg.getClass(), "a").getDouble(uhg);
            double lon = resolveField(uhg.getClass(), "b").getDouble(uhg);
            if (GlMapBridgeService.isValidWgs84(lat, lon)) {
                return new double[]{lat, lon};
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String extractUgzPlaceId(Object ugz) {
        if (ugz == null) return "";
        try {
            long c = resolveField(ugz.getClass(), "c").getLong(ugz);
            if (c == 0L) return "";
            String s = ugz.toString();
            return s != null ? s.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String extractFirstListName(Object savedListsObj) {
        if (!(savedListsObj instanceof Iterable<?>)) return "";
        for (Object entry : (Iterable<?>) savedListsObj) {
            if (entry == null) continue;
            // qaj or wrapper object may expose title via e() or field
            Object title = invokeNoArgSafely(entry, "e");
            if (title instanceof String && !((String) title).trim().isEmpty()) {
                return ((String) title).trim();
            }
            Object listRef = invokeNoArgSafely(entry, "c");
            if (listRef != null) {
                Object listTitle = invokeNoArgSafely(listRef, "e");
                if (listTitle instanceof String && !((String) listTitle).trim().isEmpty()) {
                    return ((String) listTitle).trim();
                }
            }
        }
        return "";
    }

    private static boolean readBooleanField(Object obj, String fieldName, boolean fallback) {
        if (obj == null) return fallback;
        try {
            return resolveField(obj.getClass(), fieldName).getBoolean(obj);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private Object findPxjForAlias(Application app, String aliasUpper) {
        if (app == null || (!"HOME".equals(aliasUpper) && !"WORK".equals(aliasUpper))) {
            return null;
        }
        try {
            Object fkt = getFkt(app);
            Object pvn = fkt != null ? getSingleton(app, fkt, BridgeSymbols.get("fkt.pvn", "kY")) : null;
            if (pvn == null) return null;
            Object rawAliases = resolveOptionalFieldValue(pvn, "f");
            if (!(rawAliases instanceof Iterable<?>)) return null;
            String want = aliasUpper.toLowerCase(Locale.US);
            for (Object pxj : (Iterable<?>) rawAliases) {
                if (pxj == null) continue;
                String lbl = mapAliasEnumToLabel(resolveOptionalFieldValue(pxj, "b"));
                if (want.equals(lbl)) {
                    return pxj;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Object createIkqFromPxj(Application app, Object pxj, String fallbackLabel) {
        if (app == null || pxj == null) return null;
        try {
            ClassLoader cl = app.getClassLoader();
            Class<?> pxjClass = cl.loadClass("pxj");
            Class<?> ikqClass = cl.loadClass("ikq");
            String label = fallbackLabel != null ? fallbackLabel : "";
            try {
                Method fMethod = resolveMethod(pxjClass, "f", Context.class);
                Object res = fMethod.invoke(pxj, app);
                if (res instanceof String && !((String) res).trim().isEmpty()) {
                    label = ((String) res).trim();
                }
            } catch (Throwable ignored) {
            }
            Method makeDest = resolveMethod(ikqClass, "a", pxjClass, String.class);
            return makeDest.invoke(null, pxj, label);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static BridgeStateStore.SavedPlaceItem findSavedPlaceItem(
            BridgeStateStore.SavedPlacesSnapshot snap,
            String aliasUpper,
            String nameQuery
    ) {
        if (snap == null || !snap.available || !snap.signedIn) return null;
        if ("HOME".equals(aliasUpper)) {
            if (!snap.hasHome) return null;
            return new BridgeStateStore.SavedPlaceItem(
                    snap.homeName, snap.homeAddress, "home", snap.homeLat, snap.homeLon, snap.homePlaceId, "");
        }
        if ("WORK".equals(aliasUpper)) {
            if (!snap.hasWork) return null;
            return new BridgeStateStore.SavedPlaceItem(
                    snap.workName, snap.workAddress, "work", snap.workLat, snap.workLon, snap.workPlaceId, "");
        }
        String q = nameQuery != null ? nameQuery.trim().toLowerCase(Locale.US) : "";
        if (q.isEmpty()) return null;
        String labelFilter = ("STARRED".equals(aliasUpper) || "NICKNAME".equals(aliasUpper))
                ? aliasUpper.toLowerCase(Locale.US)
                : "";
        BridgeStateStore.SavedPlaceItem containsMatch = null;
        for (BridgeStateStore.SavedPlaceItem item : snap.items) {
            if (!labelFilter.isEmpty() && !labelFilter.equals(item.label)) continue;
            String n = item.name.toLowerCase(Locale.US);
            String a = item.address.toLowerCase(Locale.US);
            if (n.equals(q)) return item;
            if (containsMatch == null && (n.contains(q) || a.contains(q))) {
                containsMatch = item;
            }
        }
        return containsMatch;
    }

    // =========================================================================
    // CommandBackend Implementation (11 Native Commands)
    // =========================================================================

    @Override
    public BridgeStateStore.SavedPlacesSnapshot getSavedPlaces(
            Application app,
            String query,
            String label,
            int limit
    ) {
        BridgeStateStore.SavedPlacesSnapshot snap = readSavedPlacesSnapshot(app, System.currentTimeMillis());
        if (snap == null) {
            return BridgeStateStore.SavedPlacesSnapshot.unavailable("PERSONAL_PLACES_UNAVAILABLE", System.currentTimeMillis());
        }
        return snap.filter(query, label, limit);
    }

    @Override
    public CommandRouter.CommandOutcome navigate(
            Application app,
            long commandId,
            double lat,
            double lon,
            String name,
            String placeId,
            String alias
    ) {
        double targetLat = lat;
        double targetLon = lon;
        String targetName = name;
        String targetPlaceId = placeId;
        String aliasUpper = alias != null ? alias.trim().toUpperCase(Locale.US) : "";
        Object resolvedPxj = null;

        if (!GlMapBridgeService.isValidWgs84(targetLat, targetLon)
                && (targetPlaceId == null || targetPlaceId.isEmpty())
                && !aliasUpper.isEmpty()) {
            BridgeStateStore.SavedPlacesSnapshot savedSnap = readSavedPlacesSnapshot(app, System.currentTimeMillis());
            if (savedSnap == null || !savedSnap.available) {
                return new CommandRouter.CommandOutcome(
                        commandId, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_EXECUTION_FAILED,
                        savedSnap != null && !savedSnap.reasonCode.isEmpty()
                                ? savedSnap.reasonCode
                                : "PERSONAL_PLACES_UNAVAILABLE",
                        null);
            }
            if (!savedSnap.signedIn) {
                return new CommandRouter.CommandOutcome(
                        commandId, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_EXECUTION_FAILED,
                        "NOT_SIGNED_IN", null);
            }
            BridgeStateStore.SavedPlaceItem matched = findSavedPlaceItem(savedSnap, aliasUpper, targetName);
            if (matched == null) {
                String notFoundCode = "HOME".equals(aliasUpper)
                        ? "HOME_NOT_SET"
                        : ("WORK".equals(aliasUpper) ? "WORK_NOT_SET" : "SAVED_PLACE_NOT_FOUND");
                return new CommandRouter.CommandOutcome(
                        commandId, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_EXECUTION_FAILED,
                        notFoundCode, null);
            }
            targetLat = matched.lat;
            targetLon = matched.lon;
            if (targetName == null || targetName.isEmpty()) {
                targetName = matched.name;
            }
            targetPlaceId = matched.placeId;
            if ("HOME".equals(aliasUpper) || "WORK".equals(aliasUpper)) {
                resolvedPxj = findPxjForAlias(app, aliasUpper);
            }
        }

        try {
            Object ikq = resolvedPxj != null
                    ? createIkqFromPxj(app, resolvedPxj, targetName)
                    : null;
            if (ikq == null) {
                ikq = createIkq(app, targetLat, targetLon, targetName, targetPlaceId);
            }
            if (ikq != null && startOrUpdateGuidance(
                    app, Collections.singletonList(ikq), "PLACE_DETAILS", "INTENT_NAVIGATE_VOICE", null, null)) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_OK, "NATIVE", null);
            }
        } catch (TimeoutException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_NAVIGATE,
                    CommandRouter.STATUS_EXECUTION_FAILED, "NAVIGATION_RESULT_UNCONFIRMED", null);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_NATIVE_NAVIGATE, t);
        }

        // Safe Intent fallback when native guidance fetch fails or Maps not fully warmed up
        if (app != null) {
            try {
                String uriStr = null;
                if (GlMapBridgeService.isValidWgs84(targetLat, targetLon)) {
                    uriStr = String.format(Locale.US, "google.navigation:q=%.6f,%.6f", targetLat, targetLon);
                } else if ("HOME".equals(aliasUpper)) {
                    uriStr = "google.navigation:place=home";
                } else if ("WORK".equals(aliasUpper)) {
                    uriStr = "google.navigation:place=work";
                }
                if (uriStr != null) {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
                    intent.setPackage(app.getPackageName());
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    app.startActivity(intent);
                    return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_OK, "FALLBACK_INTENT", null);
                }
            } catch (Throwable ignored) {
            }
        }
        return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_EXECUTION_FAILED, "NAVIGATE_FAILED", null);
    }

    static final class StopInsertionPlan {
        final String canonicalPosition;
        final int insertIndex;
        final List<Object> updatedDests;

        StopInsertionPlan(String canonicalPosition, int insertIndex, List<Object> updatedDests) {
            this.canonicalPosition = canonicalPosition;
            this.insertIndex = insertIndex;
            this.updatedDests = updatedDests;
        }
    }

    static StopInsertionPlan buildStopInsertionPlan(
            List<?> currentDests,
            Object newStop,
            String position,
            int requestedInsertIndex
    ) {
        int size = currentDests != null ? currentDests.size() : 0;
        String pos = position != null ? position.trim().toUpperCase(Locale.US) : "";
        final String canonicalPosition;
        final int idx;
        if (requestedInsertIndex >= 0) {
            idx = Math.max(0, Math.min(requestedInsertIndex, size));
            canonicalPosition = "AT_INDEX";
        } else if ("AFTER_FINAL".equals(pos) || "FINAL".equals(pos) || "APPEND_FINAL".equals(pos)) {
            idx = size;
            canonicalPosition = "AFTER_FINAL";
        } else if ("END".equals(pos) || "BEFORE_FINAL".equals(pos)) {
            idx = Math.max(0, size - 1);
            canonicalPosition = "END";
        } else {
            idx = 0;
            canonicalPosition = "NEXT";
        }
        List<Object> updatedDests = new ArrayList<>(size + 1);
        if (currentDests != null) {
            updatedDests.addAll(currentDests);
        }
        updatedDests.add(idx, newStop);
        return new StopInsertionPlan(canonicalPosition, idx, updatedDests);
    }

    @Override
    public boolean hasLiveActiveRoute(Application app) {
        try {
            Object jdb = getLiveCarNavUiState(app);
            return diagnoseRouteForEdit(app, jdb) == null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public CommandRouter.CommandOutcome addStop(
            Application app,
            long commandId,
            double lat,
            double lon,
            String name,
            String placeId,
            String position
    ) {
        return addStop(app, commandId, lat, lon, name, placeId, "", position, -1);
    }

    @Override
    public CommandRouter.CommandOutcome addStop(
            Application app,
            long commandId,
            double lat,
            double lon,
            String name,
            String placeId,
            String alias,
            String position
    ) {
        return addStop(app, commandId, lat, lon, name, placeId, alias, position, -1);
    }

    @Override
    public CommandRouter.CommandOutcome addStop(
            Application app,
            long commandId,
            double lat,
            double lon,
            String name,
            String placeId,
            String alias,
            String position,
            int insertIndex
    ) {
        double targetLat = lat;
        double targetLon = lon;
        String targetName = name;
        String targetPlaceId = placeId;
        String aliasUpper = alias != null ? alias.trim().toUpperCase(Locale.US) : "";
        Object resolvedPxj = null;

        if (!GlMapBridgeService.isValidWgs84(targetLat, targetLon)
                && (targetPlaceId == null || targetPlaceId.isEmpty())
                && !aliasUpper.isEmpty()) {
            BridgeStateStore.SavedPlacesSnapshot savedSnap = readSavedPlacesSnapshot(app, System.currentTimeMillis());
            if (savedSnap == null || !savedSnap.available) {
                return new CommandRouter.CommandOutcome(
                        commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_EXECUTION_FAILED,
                        savedSnap != null && !savedSnap.reasonCode.isEmpty()
                                ? savedSnap.reasonCode
                                : "PERSONAL_PLACES_UNAVAILABLE",
                        null);
            }
            if (!savedSnap.signedIn) {
                return new CommandRouter.CommandOutcome(
                        commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_EXECUTION_FAILED,
                        "NOT_SIGNED_IN", null);
            }
            BridgeStateStore.SavedPlaceItem matched = findSavedPlaceItem(savedSnap, aliasUpper, targetName);
            if (matched == null) {
                String notFoundCode = "HOME".equals(aliasUpper)
                        ? "HOME_NOT_SET"
                        : ("WORK".equals(aliasUpper) ? "WORK_NOT_SET" : "SAVED_PLACE_NOT_FOUND");
                return new CommandRouter.CommandOutcome(
                        commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_EXECUTION_FAILED,
                        notFoundCode, null);
            }
            targetLat = matched.lat;
            targetLon = matched.lon;
            if (targetName == null || targetName.isEmpty()) {
                targetName = matched.name;
            }
            targetPlaceId = matched.placeId;
            if ("HOME".equals(aliasUpper) || "WORK".equals(aliasUpper)) {
                resolvedPxj = findPxjForAlias(app, aliasUpper);
            }
        }

        try {
            Object jdb = getLiveCarNavUiState(app);
            if (jdb == null) {
                jdb = lastCarNavUiState;
            }
            String routeDiag = diagnoseRouteForEdit(app, jdb);
            if (routeDiag != null) {
                logDiag("addStop rejected NO_ACTIVE_ROUTE reason=" + routeDiag
                        + " hasLastJdb=" + (lastCarNavUiState != null));
                return new CommandRouter.CommandOutcome(
                        commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_NO_ACTIVE_ROUTE, routeDiag, null);
            }
            Object rawDests = resolveField(jdb.getClass(), BridgeSymbols.get("jdb.destinations", "b")).get(jdb);
            if (!(rawDests instanceof List<?>) || ((List<?>) rawDests).isEmpty()) {
                logDiag("addStop rejected NO_ACTIVE_ROUTE reason=NO_CURRENT_DESTS");
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_NO_ACTIVE_ROUTE, "NO_CURRENT_DESTS", null);
            }
            Object newStopIkq = resolvedPxj != null
                    ? createIkqFromPxj(app, resolvedPxj, targetName)
                    : null;
            if (newStopIkq == null) {
                newStopIkq = createIkq(app, targetLat, targetLon, targetName, targetPlaceId);
            }
            if (newStopIkq == null) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_EXECUTION_FAILED, "IKQ_BUILD_FAILED", null);
            }
            List<Object> currentDests = new ArrayList<>((List<?>) rawDests);
            StopInsertionPlan plan = buildStopInsertionPlan(currentDests, newStopIkq, position, insertIndex);

            Object routeDesc = resolveField(jdb.getClass(), BridgeSymbols.get("jdb.routeDesc", "e")).get(jdb);
            String routeId = extractRouteId(routeDesc);
            if (routeId.isEmpty()) {
                logDiag("addStop proceeding with empty routeId (currentDests=" + currentDests.size()
                        + ", insertIndex=" + plan.insertIndex + ")");
            }
            if (startOrUpdateGuidance(app, plan.updatedDests, "PLACE_DETAILS", "STOPS_MANAGEMENT_ADD_STOP", routeId, currentDests)) {
                Bundle result = BridgeStateStore.safeNewBundle();
                if (result != null) {
                    result.putString("position", plan.canonicalPosition);
                    result.putInt("insertIndex", plan.insertIndex);
                    result.putInt("totalStops", plan.updatedDests.size());
                }
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_OK, "NATIVE", result);
            }
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_EXECUTION_FAILED, "ADD_STOP_FAILED", null);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_ADD_WAYPOINT, t);
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    @Override
    public CommandRouter.CommandOutcome removeStop(Application app, long commandId, int waypointIndex) {
        try {
            Object fkt = getFkt(app);
            if (fkt == null) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_REMOVE_STOP, CommandRouter.STATUS_EXECUTION_FAILED, "NO_FKT", null);
            }
            Object wmr = getSingleton(app, fkt, BridgeSymbols.get("fkt.wmr", "uA"));
            if (wmr == null) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_REMOVE_STOP, CommandRouter.STATUS_EXECUTION_FAILED, "NO_WMR", null);
            }
            Object jdb = getLiveCarNavUiState(app);
            if (!hasActiveGuidance(jdb)) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_REMOVE_STOP, CommandRouter.STATUS_NO_ACTIVE_ROUTE, "NOT_NAVIGATING", null);
            }
            Object rawDests = resolveField(jdb.getClass(), BridgeSymbols.get("jdb.destinations", "b")).get(jdb);
            if (!(rawDests instanceof List<?>) || waypointIndex < 0 || waypointIndex >= ((List<?>) rawDests).size() - 1) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_REMOVE_STOP, CommandRouter.STATUS_INDEX_OUT_OF_RANGE, "WAYPOINT_INDEX_INVALID", null);
            }
            Object waypoint = ((List<?>) rawDests).get(waypointIndex);
            Object stop = resolveField(waypoint.getClass(), "e").get(waypoint);
            Method remove = resolveMethod(wmr.getClass(), "c", app.getClassLoader().loadClass("ncl"));
            boolean removed = awaitNativeResult(remove.invoke(wmr, stop));
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_REMOVE_STOP,
                    removed ? CommandRouter.STATUS_OK : CommandRouter.STATUS_EXECUTION_FAILED,
                    removed ? "NATIVE" : "REMOVE_REJECTED", null);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_REMOVE_WAYPOINT, t);
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_REMOVE_STOP, CommandRouter.STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    @Override
    public CommandRouter.CommandOutcome cancelNavigation(Application app, long commandId) {
        try {
            Object fkt = getFkt(app);
            if (fkt == null) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_CANCEL_NAVIGATION, CommandRouter.STATUS_EXECUTION_FAILED, "NO_FKT", null);
            }
            final Object jez = getSingleton(app, fkt, BridgeSymbols.get("fkt.jez", "wv"));
            if (jez == null) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_CANCEL_NAVIGATION, CommandRouter.STATUS_EXECUTION_FAILED, "NO_JEZ", null);
            }
            Boolean ok = runOnMainThread(() -> {
                if (!Boolean.TRUE.equals(resolveMethod(jez.getClass(), "o").invoke(jez))) return Boolean.FALSE;
                resolveMethod(jez.getClass(), "n").invoke(jez);
                return Boolean.TRUE;
            });
            if (Boolean.TRUE.equals(ok)) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_CANCEL_NAVIGATION, CommandRouter.STATUS_OK, "NATIVE", null);
            }
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_CANCEL_NAVIGATION, CommandRouter.STATUS_NO_ACTIVE_ROUTE, "NOT_NAVIGATING", null);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_CANCEL_NAVIGATION, t);
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_CANCEL_NAVIGATION, CommandRouter.STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    private boolean triggerNativeSearchUiDefault(
            Application app,
            Object frw,
            String query,
            boolean alongRoute
    ) throws Exception {
        if (frw == null || app == null) {
            return false;
        }
        Boolean opened = runOnMainThread(() -> {
            Object otr = buildOtr(app.getClassLoader(), query);
            if (otr == null) return Boolean.FALSE;
            Object ikx = resolveField(frw.getClass(), BridgeSymbols.get("frw.ikx", "r")).get(frw);
            if (ikx == null) return Boolean.FALSE;
            Class<?> otrClass = app.getClassLoader().loadClass("otr");
            Class<?> jwmClass = app.getClassLoader().loadClass("jwm");

            if (alongRoute) {
                Object isj = resolveOptionalFieldValue(ikx, BridgeSymbols.get("ikx.navController", "z"));
                if (isj == null) {
                    Object gan = resolveOptionalFieldValue(frw, BridgeSymbols.get("frw.gan", "j"));
                    Object pgdF = gan != null ? resolveOptionalFieldValue(gan, "f") : null;
                    isj = pgdF != null ? resolveOptionalFieldValue(pgdF, "a") : null;
                }
                if (isj != null) {
                    Object jwmEnum = findEnumConstant(jwmClass, "ADD_STOP_CATEGORICAL");
                    Method m = resolveMethod(isj.getClass(), "a", otrClass, jwmClass, boolean.class, boolean.class);
                    m.invoke(isj, otr, jwmEnum, Boolean.FALSE, Boolean.FALSE);
                    return Boolean.TRUE;
                }
            } else {
                Object ilh = resolveOptionalFieldValue(ikx, BridgeSymbols.get("ikx.freeNavController", "G"));
                if (ilh != null) {
                    Object jwmEnum = findEnumConstant(jwmClass, "INTENT_SEARCH_VOICE");
                    Method m = resolveMethod(ilh.getClass(), "a", otrClass, jwmClass, boolean.class, boolean.class);
                    m.invoke(ilh, otr, jwmEnum, Boolean.FALSE, Boolean.FALSE);
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        });
        return Boolean.TRUE.equals(opened);
    }

    @Override
    public CommandRouter.CommandOutcome openNativeSearch(
            Application app,
            long commandId,
            String query,
            boolean alongRoute,
            boolean aheadOnly,
            int maxDetourM,
            int maxDetourSec,
            String categoryPreset,
            boolean bringToFront
    ) {
        boolean nativeUiTriggered = false;
        final Object frw = activeFrwRef.get();
        CompletableFuture<BridgeStateStore.SearchUiSnapshot> uiWaiter = new CompletableFuture<>();
        CompletableFuture<BridgeStateStore.SearchUiSnapshot> prevWaiter =
                pendingUiSearchFuture.getAndSet(uiWaiter);
        if (prevWaiter != null) {
            prevWaiter.cancel(false);
        }

        // 1. Trigger Native Maps Automotive Search UI (jgo) when Maps Activity is ready
        try {
            nativeUiTriggered = nativeSearchUiTrigger.open(app, frw, query, alongRoute);
        } catch (Throwable t) {
            capabilities.recordFailure(
                    alongRoute ? BridgeCapabilityRegistry.CAP_SEARCH_ALONG_ROUTE : BridgeCapabilityRegistry.CAP_OPEN_NATIVE_SEARCH,
                    t
            );
        }
        if (!nativeUiTriggered) {
            pendingUiSearchFuture.compareAndSet(uiWaiter, null);
        }

        // 2. Also execute Path A++ headless SAR / nearby search so Gemini gets filtered detour results
        //    (detourDistanceM, detourSec, distanceAlongRouteM, isAheadOnRoute) immediately for AC-2.
        BridgeStateStore.NavSnapshot navSnap = stateStore.getLatestNav();
        GlMapBridgeService.PlacePoint fallbackLoc = (navSnap != null && navSnap.isActive())
                ? new GlMapBridgeService.PlacePoint(navSnap.destName, navSnap.destLat, navSnap.destLon)
                : null;
        Object liveJdb = getLiveCarNavUiState(app);

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> statusRef = new AtomicReference<>("ERROR");
        final AtomicReference<List<BridgeStateStore.SearchUiItem>> itemsRef = new AtomicReference<>(Collections.emptyList());

        MapsSearchEngine.SearchHandle search = searchBackend.executeRich(
                app,
                query,
                10,
                fallbackLoc,
                liveJdb,
                alongRoute,
                new MapsSearchEngine.RichCallback() {
                    @Override
                    public void onResults(String status, List<BridgeStateStore.SearchUiItem> results) {
                        statusRef.set(status);
                        itemsRef.set(results != null ? results : Collections.emptyList());
                        latch.countDown();
                    }

                    @Override
                    public void onCancelled() {
                        statusRef.set("CANCELLED");
                        latch.countDown();
                    }
                }
        );

        try {
            if (!latch.await(10_000L, TimeUnit.MILLISECONDS)) {
                if (search != null) search.cancel();
                statusRef.set("TIMEOUT");
            }
        } catch (InterruptedException e) {
            if (search != null) search.cancel();
            pendingUiSearchFuture.compareAndSet(uiWaiter, null);
            Thread.currentThread().interrupt();
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_OPEN_NATIVE_SEARCH,
                    CommandRouter.STATUS_EXECUTION_FAILED, "INTERRUPTED", null);
        }

        List<BridgeStateStore.SearchUiItem> rawItems = itemsRef.get();
        List<PolylineUtils.LatLon> poly = navSnap != null ? navSnap.remainingPolylinePoints : Collections.emptyList();
        List<BridgeStateStore.SearchUiItem> filtered = alongRoute
                ? BridgeStateStore.enrichAndFilterAlongRoute(rawItems, poly, aheadOnly, maxDetourM, maxDetourSec)
                : rawItems;

        BridgeStateStore.NavSnapshot currentNav = stateStore.getLatestNav();
        boolean routeChanged = alongRoute && (currentNav == null || !currentNav.isActive()
                || !currentNav.routeId.equals(navSnap != null ? navSnap.routeId : ""));

        BridgeStateStore.SearchUiSnapshot visible = null;
        if (nativeUiTriggered) {
            try {
                visible = uiWaiter.get(uiSearchWaitTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                pendingUiSearchFuture.compareAndSet(uiWaiter, null);
                Thread.currentThread().interrupt();
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_OPEN_NATIVE_SEARCH,
                        CommandRouter.STATUS_EXECUTION_FAILED, "INTERRUPTED", null);
            } catch (TimeoutException | CancellationException | ExecutionException ignored) {
                pendingUiSearchFuture.compareAndSet(uiWaiter, null);
            }
            if (visible == null) {
                BridgeStateStore.SearchUiSnapshot prevVisible = stateStore.getLatestSearchUi();
                visible = readVisibleSearchListSnapshot(currentNav, System.currentTimeMillis());
                if (visible != null && visible != prevVisible) {
                    GlMapBridgeService.emitBridgeEvent(BridgeStateStore.TOPIC_SEARCH_UI, visible.toBundle());
                }
            }
        }

        boolean resultsReady = "OK".equals(statusRef.get()) && !routeChanged;
        if (nativeUiTriggered || resultsReady) {
            Bundle result = BridgeStateStore.safeNewBundle();
            if (result != null) {
                result.putBoolean("nativeUiOpened", nativeUiTriggered);
                if (visible != null && visible.visible) {
                    Bundle searchUiBundle = visible.toBundle();
                    if (searchUiBundle != null) {
                        result.putBundle("searchUi", searchUiBundle);
                    }
                }
                if (resultsReady) {
                    // These candidates have their own order and are never a source of native list indexes.
                    Bundle candidates = new BridgeStateStore.SearchUiSnapshot(
                            false, 0L, query, alongRoute, filtered, System.currentTimeMillis()).toBundle();
                    if (candidates != null) {
                        candidates.putString("distanceMetric", alongRoute ? "OFFSET_FROM_ROUTE" : "UNAVAILABLE");
                        if (alongRoute) candidates.putString("routeId", currentNav.routeId);
                        result.putBundle("candidates", candidates);
                    }
                }
            }
            return new CommandRouter.CommandOutcome(
                    commandId, CommandRouter.CMD_OPEN_NATIVE_SEARCH, CommandRouter.STATUS_OK,
                    nativeUiTriggered ? (resultsReady ? "NATIVE_UI_AND_RESULTS" : "NATIVE_UI_ONLY") : "HEADLESS_RESULTS",
                    result
            );
        }

        // Last-resort geo: Intent fallback for non-SAR when Maps Activity isn't ready
        if (!alongRoute && app != null) {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(query)));
                intent.setPackage(app.getPackageName());
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(intent);
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_OPEN_NATIVE_SEARCH, CommandRouter.STATUS_OK, "FALLBACK_INTENT", null);
            } catch (Throwable ignored) {
            }
        }
        return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_OPEN_NATIVE_SEARCH, CommandRouter.STATUS_EXECUTION_FAILED, statusRef.get(), null);
    }

    @Override
    public CommandRouter.CommandOutcome selectSearchResult(
            Application app,
            long commandId,
            int index1Based,
            String action,
            BridgeStateStore.SearchUiItem item
    ) {
        final int idx0 = index1Based - 1;
        // Recheck the actual row on the UI thread before acting on the exported selection.
        final Object frw = activeFrwRef.get();
        if (frw == null) {
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_SEARCH_RESULT, CommandRouter.STATUS_MAPS_NOT_IN_FOREGROUND, "ACTIVITY_NOT_READY", null);
        }
        try {
            Boolean selected = runOnMainThread(() -> {
                Object jgo = getActiveSearchOverlay(frw);
                if (jgo == null) return Boolean.FALSE;
                Object jmh = resolveOptionalFieldValue(jgo, "o");
                Object jmg = jmh != null ? resolveOptionalFieldValue(jmh, "s") : null;
                Object rawList = jmg != null ? resolveOptionalFieldValue(jmg, "w") : null;
                if (!(rawList instanceof List<?>)) return Boolean.FALSE;
                List<?> list = (List<?>) rawList;
                if (idx0 < 0 || idx0 >= list.size()) return Boolean.FALSE;
                Object jkr = list.get(idx0);
                BridgeStateStore.SearchUiItem liveItem = extractSearchItemFromJkr(jkr, null);
                if (liveItem == null || !item.samePlace(liveItem)) return Boolean.FALSE;
                if ("PREVIEW".equals(action)) {
                    Class<?> jkrClass = app.getClassLoader().loadClass("jkr");
                    Method selectM = resolveMethod(jgo.getClass(), "B", jkrClass, int.class);
                    selectM.invoke(jgo, jkr, idx0);
                }
                return Boolean.TRUE;
            });
            if (!Boolean.TRUE.equals(selected)) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_SEARCH_RESULT,
                        CommandRouter.STATUS_STALE_EPOCH, "NATIVE_LIST_CHANGED", null);
            }
            CommandRouter.CommandOutcome outcome;
            if ("ADD_STOP".equals(action)) {
                outcome = addStop(app, commandId, item.lat, item.lon, item.name, item.placeId, "NEXT");
            } else if ("NAVIGATE".equals(action)) {
                outcome = navigate(app, commandId, item.lat, item.lon, item.name, item.placeId, "");
            } else {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_SEARCH_RESULT,
                        CommandRouter.STATUS_OK, "NATIVE_UI_TAP", null);
            }
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_SEARCH_RESULT,
                    outcome.status, outcome.reasonCode, outcome.resultBundle);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_SELECT_NATIVE_SEARCH_RESULT, t);
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_SEARCH_RESULT, CommandRouter.STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    @Override
    public BridgeStateStore.RouteOptionsSnapshot setRouteOptions(
            Application app,
            Boolean avoidTolls,
            Boolean avoidHighways,
            Boolean avoidFerries
    ) {
        return routeOptionsBackend.setRouteOptions(app, avoidTolls, avoidHighways, avoidFerries);
    }

    @Override
    public CommandRouter.CommandOutcome selectAlternateRoute(
            Application app,
            long commandId,
            int routeIndex,
            String routeId
    ) {
        try {
            // 1. Active guidance route switch via wmr.f(routeId)
            if (routeId != null && !routeId.isEmpty()) {
                Object fkt = getFkt(app);
                Object wmr = fkt != null ? getSingleton(app, fkt, BridgeSymbols.get("fkt.wmr", "uA")) : null;
                if (wmr != null) {
                    BridgeStateStore.NavSnapshot live = readNavSnapshot(app, null, System.currentTimeMillis());
                    if (live == null || !live.isActive() || !java.util.Arrays.asList(live.altRouteIds).contains(routeId)) {
                        return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_ALTERNATE_ROUTE,
                                CommandRouter.STATUS_NO_ACTIVE_ROUTE, "ALTERNATE_ROUTE_CHANGED", null);
                    }
                    boolean switched = awaitNativeResult(resolveMethod(wmr.getClass(), "f", String.class).invoke(wmr, routeId));
                    return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_ALTERNATE_ROUTE,
                            switched ? CommandRouter.STATUS_OK : CommandRouter.STATUS_EXECUTION_FAILED,
                            switched ? "NATIVE_GUIDANCE" : "SWITCH_REJECTED", null);
                }
            }

            // 2. Pre-nav preview switch via ((kfv) top).o.k(routeIndex)
            final Object frw = activeFrwRef.get();
            if (frw != null && routeIndex >= 0) {
                Boolean ok = runOnMainThread(() -> {
                    Object top = getTopOverlay(frw);
                    if (top != null && "kfv".equals(top.getClass().getSimpleName())) {
                        Object kah = resolveField(top.getClass(), "o").get(top);
                        if (kah != null) {
                            resolveMethod(kah.getClass(), "k", int.class).invoke(kah, routeIndex);
                            return Boolean.TRUE;
                        }
                    }
                    return Boolean.FALSE;
                });
                if (Boolean.TRUE.equals(ok)) {
                    return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_ALTERNATE_ROUTE, CommandRouter.STATUS_OK, "NATIVE_PREVIEW", null);
                }
            }
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_ALTERNATE_ROUTE, CommandRouter.STATUS_NO_ACTIVE_ROUTE, "SWITCH_UNAVAILABLE", null);
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_SELECT_ALTERNATE_ROUTE, t);
            return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_SELECT_ALTERNATE_ROUTE, CommandRouter.STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    @Override
    public BridgeStateStore.VoiceSnapshot setVoiceGuidance(Application app, String mode) {
        try {
            Object fkt = getFkt(app);
            if (fkt == null) return null;
            Object xlt = getSingleton(app, fkt, BridgeSymbols.get("fkt.xlt", "po"));
            if (xlt == null) return null;
            Class<?> xluClass = app.getClassLoader().loadClass("xlu");
            String enumName = "ALERTS_ONLY".equals(mode) ? "MINIMAL" : mode;
            Object xluVal = findEnumConstant(xluClass, enumName);
            if (xluVal == null) return null;
            Method setM = resolveMethod(xlt.getClass(), "i", xluClass);
            Boolean ok = runOnMainThread(() -> {
                setM.invoke(xlt, xluVal);
                return Boolean.TRUE;
            });
            if (Boolean.TRUE.equals(ok)) {
                return new BridgeStateStore.VoiceSnapshot(mode, System.currentTimeMillis());
            }
            return null;
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_VOICE_GUIDANCE_CONTROL, t);
            return null;
        }
    }

    @Override
    public BridgeStateStore.CameraSnapshot controlMapCamera(Application app, String action, float zoomLevel) {
        final Object frw = activeFrwRef.get();
        if (frw == null) {
            return null;
        }
        try {
            return runOnMainThread(() -> {
                Object gan = resolveField(frw.getClass(), BridgeSymbols.get("frw.gan", "j")).get(frw);
                Object ikx = resolveField(frw.getClass(), BridgeSymbols.get("frw.ikx", "r")).get(frw);
                float zoom = readZoomLevelUnsafe(ikx);
                String camMode = "UNKNOWN";

                if ("RECENTER".equals(action)) {
                    if (gan != null) {
                        resolveMethod(gan.getClass(), "e").invoke(gan);
                        camMode = "FOLLOWING";
                    }
                } else if ("OVERVIEW".equals(action)) {
                    Object pgdF = gan != null ? resolveOptionalFieldValue(gan, "f") : null;
                    Object isj = pgdF != null ? resolveOptionalFieldValue(pgdF, "a") : null;
                    if (isj != null) {
                        Class<?> iqxClass = app.getClassLoader().loadClass("iqx");
                        Constructor<?> ctor = iqxClass.getDeclaredConstructor(Object.class, int.class);
                        ctor.setAccessible(true);
                        Runnable r = (Runnable) ctor.newInstance(isj, 12);
                        r.run();
                        camMode = "OVERVIEW";
                    }
                } else if ("SHOW_ALTERNATES".equals(action)) {
                    Object pgdG = gan != null ? resolveOptionalFieldValue(gan, "g") : null;
                    if (pgdG != null) {
                        resolveMethod(pgdG.getClass(), "j").invoke(pgdG);
                        camMode = "OVERVIEW";
                    }
                } else if ("ZOOM_IN".equals(action) || "ZOOM_OUT".equals(action) || "SET_ZOOM".equals(action)) {
                    Object iif = ikx != null ? resolveOptionalFieldValue(ikx, BridgeSymbols.get("ikx.mapButtons", "k")) : null;
                    Object ija = iif != null ? resolveOptionalFieldValue(iif, "b") : null;
                    if (ija != null) {
                        if ("ZOOM_IN".equals(action)) {
                            resolveMethod(ija.getClass(), "c", float.class).invoke(ija, 1.0f);
                        } else if ("ZOOM_OUT".equals(action)) {
                            resolveMethod(ija.getClass(), "c", float.class).invoke(ija, -1.0f);
                        } else {
                            resolveMethod(ija.getClass(), "d", float.class).invoke(ija, zoomLevel);
                        }
                        zoom = readZoomLevelUnsafe(ikx);
                        camMode = "FREE_PAN";
                    }
                }
                return new BridgeStateStore.CameraSnapshot(camMode, zoom, System.currentTimeMillis());
            });
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL, t);
            return null;
        }
    }

    // =========================================================================
    // Internal Navigation / Directions / Overlay / Placemark Helpers
    // =========================================================================

    static Object buildTurnByTurnOptions(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> detailClass = loader.loadClass("ajbs");
        Object turnByTurn = findEnumConstant(detailClass, "TURN_BY_TURN");
        if (turnByTurn == null) throw new NoSuchFieldException("ajbs.TURN_BY_TURN");

        // Maps inlines the hzo constructor. Call the same hzx constructor used by hzo.a(),
        // with all options defaulted except detail (bit 0) and priority (bit 6).
        Constructor<?> optionsConstructor = loader.loadClass("hzx").getDeclaredConstructor(
                detailClass, loader.loadClass("oca"), loader.loadClass("aepl"), boolean.class,
                loader.loadClass("nde"), boolean.class, int.class, loader.loadClass("hzw"),
                boolean.class, boolean.class, boolean.class, boolean.class, int.class);
        optionsConstructor.setAccessible(true);
        return optionsConstructor.newInstance(
                turnByTurn, null, null, false, null, false, 2, null,
                false, false, false, false, 0x3fbe);
    }

    private boolean startOrUpdateGuidance(
            Application app,
            List<Object> destIkqs,
            String jevName,
            String jwmName,
            String expectedRouteId,
            List<Object> expectedDestinations
    ) throws Throwable {
        Object fkt = getFkt(app);
        if (fkt == null || destIkqs == null || destIkqs.isEmpty()) return false;
        ClassLoader cl = app.getClassLoader();

        Object hzn = getSingleton(app, fkt, BridgeSymbols.get("fkt.hzn", "Av"));
        final Object jez = getSingleton(app, fkt, BridgeSymbols.get("fkt.jez", "wv"));
        if (hzn == null || jez == null) return false;

        Object hzx = buildTurnByTurnOptions(cl);

        Object hza = resolveMethod(hzn.getClass(), "a").invoke(hzn);
        Class<?> aodpClass = cl.loadClass("aodp");
        Class<?> hzxClass = cl.loadClass("hzx");
        Method fetchSuspend = null;
        for (Method m : hza.getClass().getMethods()) {
            if ("a".equals(m.getName()) && m.getParameterTypes().length == 4
                    && m.getParameterTypes()[1] == hzxClass
                    && m.getParameterTypes()[3] == aodpClass) {
                fetchSuspend = m;
                break;
            }
        }
        if (fetchSuspend == null) return false;

        // Dynamically construct j$.time.Duration (or java.time.Duration) matching parameter[2]
        Class<?> durationClass = fetchSuspend.getParameterTypes()[2];
        Object timeoutDuration = durationClass.getMethod("ofSeconds", long.class).invoke(null, 5L);

        Object emptyCoroutineContext = resolveField(cl.loadClass("aosg"), "b").get(null);
        final CompletableFuture<Object> future = new CompletableFuture<>();
        Object continuation = Proxy.newProxyInstance(
                cl,
                new Class<?>[]{aodpClass},
                (proxy, method, args) -> {
                    String mName = method.getName();
                    if ("p".equals(mName)) return emptyCoroutineContext;
                    if ("q".equals(mName)) {
                        future.complete(args != null && args.length > 0 ? args[0] : null);
                        return null;
                    }
                    if ("toString".equals(mName)) return "GlBridgeContinuation";
                    if ("hashCode".equals(mName)) return System.identityHashCode(proxy);
                    if ("equals".equals(mName)) return proxy == (args != null && args.length > 0 ? args[0] : null);
                    return null;
                }
        );

        Object immediate = fetchSuspend.invoke(hza, destIkqs, hzx, timeoutDuration, continuation);
        Object hzs;
        if (immediate != null && immediate.getClass().getSimpleName().equals("hzs")) {
            hzs = immediate;
        } else {
            hzs = future.get(DIRECTIONS_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
        if (hzs == null || !hzs.getClass().getSimpleName().equals("hzs")) {
            return false;
        }

        // Build jew(jev, jwm) and call jez.e(hzs, app, jew) on Main Thread
        Class<?> jevClass = cl.loadClass("jev");
        Class<?> jwmClass = cl.loadClass("jwm");
        Class<?> jewClass = cl.loadClass("jew");
        Class<?> hzsClass = cl.loadClass("hzs");
        Object jevVal = findEnumConstant(jevClass, jevName);
        Object jwmVal = findEnumConstant(jwmClass, jwmName);
        Constructor<?> jewCtor = jewClass.getDeclaredConstructor(jevClass, jwmClass);
        jewCtor.setAccessible(true);
        final Object jew = jewCtor.newInstance(jevVal, jwmVal);
        final Method jezStart = resolveMethod(jez.getClass(), "e", hzsClass, Context.class, jewClass);
        final Object finalHzs = hzs;

        Object started = runOnMainThread(() -> {
            if ((expectedRouteId != null && !expectedRouteId.isEmpty()) || expectedDestinations != null) {
                Object live = getLiveCarNavUiState(app);
                if (!matchesExpectedRouteForUpdate(live, expectedRouteId, expectedDestinations)) {
                    return null;
                }
            }
            return jezStart.invoke(jez, finalHzs, app, jew);
        });
        return awaitNativeResult(started);
    }

    static boolean matchesExpectedRouteForUpdate(
            Object liveJdb,
            String expectedRouteId,
            List<?> expectedDestinations
    ) throws ReflectiveOperationException {
        boolean checkRouteId = expectedRouteId != null && !expectedRouteId.isEmpty();
        boolean checkDests = expectedDestinations != null;
        if (!checkRouteId && !checkDests) return true;
        Object effective = liveJdb != null ? liveJdb : lastCarNavUiState;
        if (!hasActiveGuidance(effective)) return false;
        if (checkRouteId) {
            Object route = resolveField(effective.getClass(), BridgeSymbols.get("jdb.routeDesc", "e")).get(effective);
            String liveRouteId = extractRouteId(route);
            if (!liveRouteId.isEmpty() && !expectedRouteId.equals(liveRouteId)) {
                return false;
            }
        }
        if (checkDests) {
            Object destinations = resolveField(effective.getClass(), BridgeSymbols.get("jdb.destinations", "b")).get(effective);
            if (!expectedDestinations.equals(destinations)) {
                return false;
            }
        }
        return true;
    }

    static String diagnoseRouteForEdit(Application app, Object jdb) throws ReflectiveOperationException {
        Object effective = jdb != null ? jdb : lastCarNavUiState;
        if (effective == null) {
            return "NO_JDB";
        }
        Class<?> cls = effective.getClass();
        Object stateObj = resolveField(cls, BridgeSymbols.get("jdb.navState", "c")).get(effective);
        String rawState = stateObj != null ? stateObj.toString() : "";
        if ("FreeNav".equals(rawState)) {
            return "FREE_NAV";
        }
        if ("ReachedDestination".equals(rawState)) {
            return "REACHED_DESTINATION";
        }
        Object rawDests = resolveField(cls, BridgeSymbols.get("jdb.destinations", "b")).get(effective);
        boolean hasDests = (rawDests instanceof List<?>) && !((List<?>) rawDests).isEmpty();
        if (!hasDests) {
            return "NO_CURRENT_DESTS";
        }
        String status = mapNavStatus(rawState, false, true);
        if ("ACTIVE".equals(status) || "APPROACHING".equals(status) || "REROUTING".equals(status)) {
            return null;
        }
        Boolean jezActive = isJezGuidanceActive(app);
        if (Boolean.TRUE.equals(jezActive)) {
            logDiag("diagnoseRouteForEdit: accepting route via jez.o()=true rawState=" + rawState);
            return null;
        }
        return "NOT_ACTIVE:" + rawState;
    }

    static boolean hasActiveGuidance(Object jdb) throws ReflectiveOperationException {
        Object effective = jdb != null ? jdb : lastCarNavUiState;
        if (effective == null) return false;
        Class<?> cls = effective.getClass();
        Object state = resolveField(cls, BridgeSymbols.get("jdb.navState", "c")).get(effective);
        String rawState = state != null ? state.toString() : "";
        if ("FreeNav".equals(rawState) || "ReachedDestination".equals(rawState)) {
            return false;
        }
        boolean hasDests = false;
        try {
            Object rawDests = resolveField(cls, BridgeSymbols.get("jdb.destinations", "b")).get(effective);
            hasDests = (rawDests instanceof List<?>) && !((List<?>) rawDests).isEmpty();
        } catch (Throwable ignored) {
        }
        String status = mapNavStatus(rawState, false, hasDests);
        return "ACTIVE".equals(status) || "APPROACHING".equals(status) || "REROUTING".equals(status);
    }

    private static Boolean isJezGuidanceActive(Application app) {
        if (app == null) return null;
        try {
            Object fkt = getFkt(app);
            if (fkt == null) return null;
            Object jez = getSingleton(app, fkt, BridgeSymbols.get("fkt.jez", "wv"));
            if (jez == null) return null;
            Method isActive = resolveMethod(jez.getClass(), BridgeSymbols.get("jez.isGuiding", "o"));
            Object res = isActive.invoke(jez);
            if (res instanceof Boolean) {
                return (Boolean) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean awaitNativeResult(Object result) throws Exception {
        if (!(result instanceof Future<?>)) return false;
        return !Boolean.FALSE.equals(((Future<?>) result).get(DIRECTIONS_TIMEOUT_MS, TimeUnit.MILLISECONDS));
    }

    private Object createIkq(Application app, double lat, double lon, String name, String placeId) {
        if (app == null) return null;
        try {
            ClassLoader cl = app.getClassLoader();
            Class<?> ikqClass = cl.loadClass("ikq");
            if (placeId != null && !placeId.isEmpty() && placeId.contains(":")) {
                try {
                    Class<?> ugzClass = cl.loadClass("ugz");
                    Method parseUgz = null;
                    for (Method m : ugzClass.getMethods()) {
                        if (m.getParameterTypes().length == 1
                                && m.getParameterTypes()[0] == String.class
                                && m.getReturnType() == ugzClass) {
                            parseUgz = m;
                            break;
                        }
                    }
                    if (parseUgz != null) {
                        Object ugz = parseUgz.invoke(null, placeId);
                        if (ugz != null) {
                            Method fromUgz = resolveMethod(ikqClass, "c", ugzClass, String.class);
                            Object ikq = fromUgz.invoke(null, ugz, name != null ? name : "");
                            if (ikq != null) return ikq;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (GlMapBridgeService.isValidWgs84(lat, lon)) {
                Class<?> uhgClass = cl.loadClass("uhg");
                Constructor<?> uhgCtor = uhgClass.getDeclaredConstructor(double.class, double.class);
                uhgCtor.setAccessible(true);
                Object uhg = uhgCtor.newInstance(lat, lon);
                Method fromLatLng = resolveMethod(ikqClass, "e", uhgClass);
                Object ikq = fromLatLng.invoke(null, uhg);
                if (ikq != null && name != null && !name.isEmpty()) {
                    try {
                        resolveField(ikqClass, "b").set(ikq, name);
                    } catch (Throwable ignored) {
                    }
                }
                return ikq;
            }
        } catch (Throwable t) {
            logDiag("createIkq failed: " + t.getClass().getSimpleName());
        }
        return null;
    }

    private static Object buildOtr(ClassLoader cl, String query) {
        try {
            Class<?> otrClass = cl.loadClass("otr");
            Object otq = resolveMethod(otrClass, "a").invoke(null);
            if (otq == null) return null;
            Class<?> otqClass = otq.getClass();
            resolveField(otqClass, "b").set(otq, query);
            resolveMethod(otqClass, "c", String.class).invoke(otq, query);
            try {
                Class<?> akpsClass = cl.loadClass("akps");
                Object hA = resolveField(akpsClass, "hA").get(null);
                resolveField(otqClass, "h").set(otq, hA);
            } catch (Throwable ignored) {
            }
            return resolveMethod(otqClass, "a").invoke(otq);
        } catch (Throwable t) {
            logDiag("buildOtr failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private static Object getTopOverlay(Object frw) {
        try {
            Object ikx = resolveField(frw.getClass(), BridgeSymbols.get("frw.ikx", "r")).get(frw);
            Object mgx = ikx != null ? resolveField(ikx.getClass(), BridgeSymbols.get("ikx.overlayStack", "D")).get(ikx) : null;
            return mgx != null ? resolveMethod(mgx.getClass(), "a").invoke(mgx) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getActiveSearchOverlay(Object frw) {
        try {
            Object gan = resolveField(frw.getClass(), BridgeSymbols.get("frw.gan", "j")).get(frw);
            if (gan != null) {
                Object pgd = resolveMethod(gan.getClass(), "m").invoke(gan);
                Object cand = pgd != null ? resolveOptionalFieldValue(pgd, "a") : null;
                if (cand != null && "jgo".equals(cand.getClass().getSimpleName())) {
                    return cand;
                }
            }
            Object top = getTopOverlay(frw);
            if (top != null && "jgo".equals(top.getClass().getSimpleName())) {
                return top;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object extractIkqFromPlaceOverlay(Object top) {
        String simple = top.getClass().getSimpleName();
        try {
            if ("kfv".equals(simple)) {
                Object kah = resolveField(top.getClass(), "o").get(top);
                Object flow = kah != null ? resolveMethod(kah.getClass(), "c").invoke(kah) : null;
                Object ikj = flow != null ? resolveMethod(flow.getClass(), "d").invoke(flow) : null;
                return ikj != null ? resolveMethod(ikj.getClass(), "e").invoke(ikj) : null;
            }
            if ("kdo".equals(simple)) {
                return resolveField(top.getClass(), "l").get(top);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static BridgeStateStore.PlaceSnapshot buildPlaceSnapshotFromIkq(Object ikq, long nowMs) {
        try {
            Object fnv = resolveOptionalFieldValue(ikq, "d");
            String name = asTrimmedString(resolveOptionalFieldValue(ikq, "b"));
            String address = asTrimmedString(resolveOptionalFieldValue(ikq, "c"));
            double lat = 0.0;
            double lon = 0.0;
            Object uhg = invokeNoArgSafely(ikq, "j");
            if (uhg != null) {
                lat = readDoubleField(uhg, "a", 0.0);
                lon = readDoubleField(uhg, "b", 0.0);
            }

            String placeId = "";
            String phone = "";
            int openNow = -1;
            String hoursSummary = "";
            float rating = -1f;
            int reviewCount = -1;
            String price = "";
            int evTotal = -1;
            int evAvail = -1;
            int evMaxKw = -1;
            String[] evSummaries = new String[0];

            if (fnv != null) {
                if (name.isEmpty()) {
                    name = extractFnvName(fnv);
                }
                if (address.isEmpty()) {
                    address = extractFnvAddress(fnv);
                }
                placeId = extractFnvPlaceId(fnv);
                phone = extractFnvPhone(fnv);
                HoursInfo hours = extractFnvHours(fnv);
                openNow = hours.openNow;
                hoursSummary = hours.summary;
                rating = extractFnvRating(fnv);
                reviewCount = extractFnvReviewCount(fnv);
                price = extractFnvPrice(fnv);
                EvPortInfo ev = extractFnvEvPorts(fnv);
                evTotal = ev.total;
                evAvail = ev.available;
                evMaxKw = ev.maxKw;
                evSummaries = ev.summaries;
            }

            return new BridgeStateStore.PlaceSnapshot(
                    true,
                    placeId,
                    name,
                    address,
                    "",
                    lat,
                    lon,
                    phone,
                    openNow,
                    hoursSummary,
                    rating,
                    reviewCount,
                    price,
                    -1,
                    -1,
                    evTotal,
                    evAvail,
                    evMaxKw,
                    evSummaries,
                    nowMs
            );
        } catch (Throwable ignored) {
            return BridgeStateStore.PlaceSnapshot.hidden(nowMs);
        }
    }

    private static BridgeStateStore.SearchUiItem extractSearchItemFromJkr(
            Object jkr,
            BridgeStateStore.NavSnapshot navSnap
    ) {
        try {
            Object ikq = invokeNoArgSafely(jkr, "g");
            Object xnq = invokeNoArgSafely(jkr, "q");
            if (ikq == null) return null;

            Object uhg = invokeNoArgSafely(ikq, "j");
            if (uhg == null) return null;
            double lat = readDoubleField(uhg, "a", Double.NaN);
            double lon = readDoubleField(uhg, "b", Double.NaN);
            if (!GlMapBridgeService.isValidWgs84(lat, lon)) return null;

            String name = asTrimmedString(resolveOptionalFieldValue(ikq, "b"));
            String addr = asTrimmedString(resolveOptionalFieldValue(ikq, "c"));
            int xnqDetourSec = -1;
            if (xnq != null) {
                if (name.isEmpty()) name = asTrimmedString(invokeNoArgSafely(xnq, "l"));
                if (addr.isEmpty()) addr = asTrimmedString(invokeNoArgSafely(xnq, "m"));
                xnqDetourSec = readDurationSeconds(invokeNoArgSafely(xnq, "j"), -1);
            }
            int distM = (navSnap != null && GlMapBridgeService.isValidWgs84(navSnap.currentLat, navSnap.currentLon))
                    ? (int) Math.round(PolylineUtils.haversineMeters(navSnap.currentLat, navSnap.currentLon, lat, lon))
                    : -1;
            Object fnv = resolveOptionalFieldValue(ikq, "d");
            BridgeStateStore.SearchUiItem item = buildSearchUiItemFromFnv(fnv, name, addr, lat, lon, distM, xnqDetourSec);
            if (item.rating < 0f && xnq != null) {
                Object xnqRating = invokeNoArgSafely(xnq, "k");
                if (xnqRating instanceof Float) {
                    float f = (Float) xnqRating;
                    if (!Float.isNaN(f) && f > 0f && f <= 5f) {
                        return new BridgeStateStore.SearchUiItem(
                                item.placeId, item.name, item.address, item.lat, item.lon,
                                item.distanceM, item.distanceAlongRouteM, item.detourDistanceM,
                                item.detourSec, item.isAheadOnRoute, item.detourSource,
                                f, item.openNow, item.isEvCharger, item.evMaxKw,
                                item.evAvailableStalls, item.phone, item.reviewCount, item.price
                        );
                    }
                }
            }
            return item;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Shared rich Placemark (fnv) extractor used by both Path A++ SAR and Native Search List (jgo).
     */
    static BridgeStateStore.SearchUiItem buildSearchUiItemFromFnv(
            Object fnv,
            String fallbackName,
            String fallbackAddress,
            double lat,
            double lon,
            int distanceM,
            int fallbackDetourSec
    ) {
        String name = fallbackName != null ? fallbackName : "";
        String address = fallbackAddress != null ? fallbackAddress : "";
        String placeId = "";
        String phone = "";
        float rating = -1f;
        int reviewCount = -1;
        String price = "";
        int openNow = -1;
        int detourSec = fallbackDetourSec;
        boolean isEv = false;
        int evMaxKw = -1;
        int evAvail = -1;

        if (fnv != null) {
            if (name.isEmpty()) name = extractFnvName(fnv);
            if (address.isEmpty()) address = extractFnvAddress(fnv);
            placeId = extractFnvPlaceId(fnv);
            phone = extractFnvPhone(fnv);
            rating = extractFnvRating(fnv);
            reviewCount = extractFnvReviewCount(fnv);
            price = extractFnvPrice(fnv);
            HoursInfo h = extractFnvHours(fnv);
            openNow = h.openNow;

            if (detourSec < 0) {
                Object hasDetour = invokeNoArgSafely(fnv, "Z");
                if (Boolean.TRUE.equals(hasDetour)) {
                    detourSec = readDurationSeconds(invokeNoArgSafely(fnv, "D"), -1);
                }
            }
            EvPortInfo ev = extractFnvEvPorts(fnv);
            if (ev.total > 0 || ev.maxKw > 0) {
                isEv = true;
                evMaxKw = ev.maxKw;
                evAvail = ev.available;
            }
        }
        String detourSource = detourSec >= 0 ? "MAPS_NATIVE" : "";
        return new BridgeStateStore.SearchUiItem(
                placeId,
                name,
                address,
                lat,
                lon,
                distanceM,
                -1,
                -1,
                detourSec,
                true,
                detourSource,
                rating,
                openNow,
                isEv,
                evMaxKw,
                evAvail,
                phone,
                reviewCount,
                price
        );
    }

    private static String extractFnvName(Object fnv) {
        try {
            Method q = resolveMethod(fnv.getClass(), "Q", boolean.class);
            String s = asTrimmedString(q.invoke(fnv, Boolean.TRUE));
            if (!s.isEmpty()) return s;
        } catch (Throwable ignored) {
        }
        String g = asTrimmedString(invokeNoArgSafely(fnv, "G"));
        if (!g.isEmpty()) return g;
        return asTrimmedString(invokeNoArgSafely(fnv, "R"));
    }

    private static String extractFnvAddress(Object fnv) {
        String s = asTrimmedString(invokeNoArgSafely(fnv, "S"));
        if (!s.isEmpty()) return s;
        return asTrimmedString(invokeNoArgSafely(fnv, "T"));
    }

    private static String extractFnvPlaceId(Object fnv) {
        Object ugz = invokeNoArgSafely(fnv, "i");
        if (ugz == null) return "";
        return asTrimmedString(invokeNoArgSafely(ugz, "m"));
    }

    private static String extractFnvPhone(Object fnv) {
        // 1. Prefer E.164 phone from fnv.z().c (aera list where aeqz.d == 3 and starts with '+')
        try {
            Object zObj = invokeNoArgSafely(fnv, "z");
            Object listObj = zObj != null ? resolveOptionalFieldValue(zObj, "c") : null;
            if (listObj instanceof List<?>) {
                String fallbackE = "";
                for (Object aera : (List<?>) listObj) {
                    if (aera == null) continue;
                    String eStr = asTrimmedString(resolveOptionalFieldValue(aera, "e"));
                    if (fallbackE.isEmpty() && !eStr.isEmpty()) {
                        fallbackE = eStr;
                    }
                    Object dList = resolveOptionalFieldValue(aera, "d");
                    if (dList instanceof List<?>) {
                        for (Object aeqz : (List<?>) dList) {
                            if (aeqz == null) continue;
                            int type = readIntField(aeqz, "d", -1);
                            String num = asTrimmedString(resolveOptionalFieldValue(aeqz, "c"));
                            if (type == 3 && num.startsWith("+")) {
                                try {
                                    return PhoneNumberUtils.stripSeparators(num);
                                } catch (Throwable ignored) {
                                    return num.replaceAll("[\\s\\-()]", "");
                                }
                            }
                        }
                    }
                }
                if (!fallbackE.isEmpty()) return fallbackE;
            }
        } catch (Throwable ignored) {
        }
        // 2. Fallback display phone fnv.N()
        return asTrimmedString(invokeNoArgSafely(fnv, "N"));
    }

    private static final class HoursInfo {
        final int openNow;
        final String summary;

        HoursInfo(int openNow, String summary) {
            this.openNow = openNow;
            this.summary = summary != null ? summary : "";
        }
    }

    private static HoursInfo extractFnvHours(Object fnv) {
        try {
            Object ajlt = invokeNoArgSafely(fnv, "y");
            if (ajlt == null) return new HoursInfo(-1, "");
            Object ajlw = resolveOptionalFieldValue(ajlt, "c");
            if (ajlw == null) {
                ajlw = resolveOptionalFieldValue(ajlt, "d");
            }
            if (ajlw == null) return new HoursInfo(-1, "");
            String text = asTrimmedString(resolveOptionalFieldValue(ajlw, "b"));
            int statusEnum = readIntField(ajlw, "c", -1);
            int openNow = -1;
            if (statusEnum == 1 || statusEnum == 2) {
                openNow = 1;
            } else if (statusEnum == 3 || statusEnum == 4) {
                openNow = 0;
            }
            return new HoursInfo(openNow, text);
        } catch (Throwable ignored) {
            return new HoursInfo(-1, "");
        }
    }

    private static float extractFnvRating(Object fnv) {
        try {
            Object val = invokeNoArgSafely(fnv, "a");
            if (val instanceof Float) {
                float f = (Float) val;
                return (!Float.isNaN(f) && f > 0f && f <= 5f) ? f : -1f;
            }
        } catch (Throwable ignored) {
        }
        return -1f;
    }

    private static int extractFnvReviewCount(Object fnv) {
        try {
            Object val = invokeNoArgSafely(fnv, "b");
            if (val instanceof Integer) {
                int c = (Integer) val;
                return c >= 0 ? c : -1;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static String extractFnvPrice(Object fnv) {
        String jPrice = asTrimmedString(invokeNoArgSafely(fnv, "J"));
        if (!jPrice.isEmpty()) return jPrice;
        return asTrimmedString(invokeNoArgSafely(fnv, "H"));
    }

    private static final class EvPortInfo {
        final int total;
        final int available;
        final int maxKw;
        final String[] summaries;

        EvPortInfo(int total, int available, int maxKw, String[] summaries) {
            this.total = total;
            this.available = available;
            this.maxKw = maxKw;
            this.summaries = summaries != null ? summaries : new String[0];
        }
    }

    private static EvPortInfo extractFnvEvPorts(Object fnv) {
        try {
            Object airc = invokeNoArgSafely(fnv, "t");
            if (airc == null) return new EvPortInfo(-1, -1, -1, new String[0]);
            Object dList = resolveOptionalFieldValue(airc, "d");
            if (!(dList instanceof List<?>) || ((List<?>) dList).isEmpty()) {
                return new EvPortInfo(-1, -1, -1, new String[0]);
            }
            Object aiuw = ((List<?>) dList).get(0);
            Object cList = aiuw != null ? resolveOptionalFieldValue(aiuw, "c") : null;
            if (!(cList instanceof List<?>) || ((List<?>) cList).isEmpty()) {
                return new EvPortInfo(-1, -1, -1, new String[0]);
            }

            ClassLoader cl = fnv.getClass().getClassLoader();
            Method mpvHz = null;
            try {
                Class<?> mpvClass = cl.loadClass("mpv");
                Class<?> aiquClass = cl.loadClass("aiqu");
                Class<?> nbmClass = cl.loadClass("nbm");
                mpvHz = resolveMethod(mpvClass, "hz", aiquClass, nbmClass);
            } catch (Throwable ignored) {
            }

            int total = 0;
            int avail = 0;
            int maxKw = -1;
            boolean hasAny = false;
            List<String> summaries = new ArrayList<>();

            for (Object aiqu : (List<?>) cList) {
                if (aiqu == null) continue;
                if (mpvHz != null) {
                    Object kil = mpvHz.invoke(null, aiqu, null);
                    if (kil != null) {
                        hasAny = true;
                        String conn = asTrimmedString(resolveOptionalFieldValue(kil, "b"));
                        int kw = readIntField(kil, "d", -1);
                        int tCount = readIntField(kil, "e", 0);
                        int aCount = readIntField(kil, "f", 0);
                        total += Math.max(0, tCount);
                        avail += Math.max(0, aCount);
                        if (kw > maxKw) maxKw = kw;
                        StringBuilder sb = new StringBuilder();
                        sb.append(conn.isEmpty() ? "EV" : conn);
                        if (kw > 0) sb.append(" ").append(kw).append("kW");
                        if (tCount > 0) sb.append(" (").append(aCount).append("/").append(tCount).append(")");
                        summaries.add(sb.toString());
                    }
                }
            }
            if (!hasAny) return new EvPortInfo(-1, -1, -1, new String[0]);
            return new EvPortInfo(total, avail, maxKw, summaries.toArray(new String[0]));
        } catch (Throwable ignored) {
            return new EvPortInfo(-1, -1, -1, new String[0]);
        }
    }

    private static Object readRemainingPolylineContainer(Object wjl) {
        try {
            Method fMethod = resolveMethod(wjl.getClass(), "f", float.class);
            return fMethod.invoke(wjl, -1.0f);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<PolylineUtils.LatLon> extractRemainingPolyline(Object wjl) {
        Object uib = readRemainingPolylineContainer(wjl);
        return uib != null ? extractRemainingPolylineFromContainer(uib) : Collections.emptyList();
    }

    private static List<PolylineUtils.LatLon> extractRemainingPolylineFromContainer(Object uib) {
        try {
            if (uib == null) return Collections.emptyList();
            int count = readIntMethod(uib, "a", 0);
            if (count <= 0) return Collections.emptyList();
            Method getVertex = resolveMethod(uib.getClass(), "b", int.class);
            // Sample directly if very dense so we don't allocate thousands of temporary objects
            int step = Math.max(1, count / PolylineUtils.MAX_ENCODED_POINTS);
            List<PolylineUtils.LatLon> pts = new ArrayList<>(Math.min(count, PolylineUtils.MAX_ENCODED_POINTS + 2));
            for (int i = 0; i < count; i += step) {
                Object uhn = getVertex.invoke(uib, i);
                PolylineUtils.LatLon ll = extractUhnLatLon(uhn);
                if (ll != null) pts.add(ll);
            }
            if ((count - 1) % step != 0) {
                Object lastUhn = getVertex.invoke(uib, count - 1);
                PolylineUtils.LatLon ll = extractUhnLatLon(lastUhn);
                if (ll != null) pts.add(ll);
            }
            return pts;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static PolylineUtils.LatLon extractUhnLatLon(Object uhn) {
        if (uhn == null) return null;
        try {
            Object latObj = invokeNoArgSafely(uhn, "b");
            Object lonObj = invokeNoArgSafely(uhn, "d");
            if (latObj instanceof Double && lonObj instanceof Double) {
                double lat = (Double) latObj;
                double lon = (Double) lonObj;
                if (GlMapBridgeService.isValidWgs84(lat, lon)) {
                    return new PolylineUtils.LatLon(lat, lon);
                }
            }
            // Fallback static conversion from raw Mercator ints uhn.a / uhn.b
            int rawA = readIntField(uhn, "a", 0);
            int rawB = readIntField(uhn, "b", 0);
            Method cM = resolveMethod(uhn.getClass(), "c", int.class);
            Method eM = resolveMethod(uhn.getClass(), "e", int.class);
            double lat = (Double) cM.invoke(null, rawB);
            double lon = (Double) eM.invoke(null, rawA);
            if (GlMapBridgeService.isValidWgs84(lat, lon)) {
                return new PolylineUtils.LatLon(lat, lon);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static float readZoomLevelUnsafe(Object ikx) {
        try {
            Object iif = ikx != null ? resolveOptionalFieldValue(ikx, BridgeSymbols.get("ikx.mapButtons", "k")) : null;
            Object ija = iif != null ? resolveOptionalFieldValue(iif, "b") : null;
            Object val = ija != null ? invokeNoArgSafely(ija, "a") : null;
            if (val instanceof Float) return (Float) val;
        } catch (Throwable ignored) {
        }
        return -1f;
    }

    private static final class WaypointDetail {
        final String name;
        final String query;
        final double lat;
        final double lon;

        WaypointDetail(String name, String query, double lat, double lon) {
            this.name = name != null ? name : "";
            this.query = query != null ? query : "";
            this.lat = lat;
            this.lon = lon;
        }
    }

    private static List<WaypointDetail> extractWaypointDetails(Object rawList) {
        if (!(rawList instanceof List<?>)) return Collections.emptyList();
        List<?> items = (List<?>) rawList;
        List<WaypointDetail> out = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item == null) continue;
            try {
                Object uhg = invokeNoArgSafely(item, "j");
                if (uhg == null) continue;
                double lat = readDoubleField(uhg, "a", Double.NaN);
                double lon = readDoubleField(uhg, "b", Double.NaN);
                if (!GlMapBridgeService.isValidWgs84(lat, lon)) continue;
                String title = asTrimmedString(resolveOptionalFieldValue(item, "b"));
                String subtitle = asTrimmedString(resolveOptionalFieldValue(item, "c"));
                String query = asTrimmedString(resolveOptionalFieldValue(item, "a"));
                String effectiveName = !title.isEmpty() ? title : (!subtitle.isEmpty() ? subtitle : query);
                out.add(new WaypointDetail(effectiveName, query, lat, lon));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String extractRouteId(Object nbm) {
        if (nbm == null) return "";
        return asTrimmedString(resolveOptionalFieldValue(nbm, "ad"));
    }

    private static String extractRouteSummary(Object nbm) {
        if (nbm == null) return "";
        String s = asTrimmedString(resolveOptionalFieldValue(nbm, "u"));
        if (!s.isEmpty()) return s;
        s = asTrimmedString(resolveOptionalFieldValue(nbm, "v"));
        if (!s.isEmpty()) return s;
        return asTrimmedString(resolveOptionalFieldValue(nbm, "o"));
    }

    static String mapNavStatus(String rawState, boolean isRerouting) {
        return mapNavStatus(rawState, isRerouting, false);
    }

    static String mapNavStatus(String rawState, boolean isRerouting, boolean hasDestinations) {
        if ("FreeNav".equals(rawState)) return "IDLE";
        if ("ReachedDestination".equals(rawState)) return "ENDED";
        if ("ApproachingDestination".equals(rawState)) return isRerouting ? "REROUTING" : "APPROACHING";
        if ("ActiveGuidance".equals(rawState)
                || "PassedDestination".equals(rawState)
                || "TooFarAwayFromDestination".equals(rawState)) {
            return isRerouting ? "REROUTING" : "ACTIVE";
        }
        if (hasDestinations && rawState != null && !rawState.trim().isEmpty()) {
            return isRerouting ? "REROUTING" : "ACTIVE";
        }
        if (hasDestinations && (rawState == null || rawState.trim().isEmpty())) {
            return isRerouting ? "REROUTING" : "ACTIVE";
        }
        return "IDLE";
    }

    private static String mapXluToMode(Object xlu) {
        if (xlu == null) return "UNKNOWN";
        String n = xlu.toString();
        if ("UNMUTED".equals(n)) return "UNMUTED";
        if ("MINIMAL".equals(n)) return "ALERTS_ONLY";
        if ("MUTED".equals(n)) return "MUTED";
        return "UNKNOWN";
    }

    private static Object getFkt(Application app) {
        Object cached = cachedFkt;
        if (cached != null) return cached;
        if (app == null) return null;
        try {
            Method getAlnf = resolveMethod(app.getClass(), BridgeSymbols.get("app.getAlnf", "l"));
            Object alnf = getAlnf.invoke(app);
            Method getFkt = resolveMethod(alnf.getClass(), BridgeSymbols.get("alnf.getFkt", "kZ"));
            Object fkt = getFkt.invoke(alnf);
            cachedFkt = fkt;
            return fkt;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getSingleton(Application app, Object fkt, String fieldName) {
        if (app == null || fkt == null || fieldName == null) return null;
        try {
            Object provider = resolveField(fkt.getClass(), fieldName).get(fkt);
            if (provider == null) return null;
            Method getM = resolveMethod(provider.getClass(), BridgeSymbols.get("aoaq.get", "b"));
            return getM.invoke(provider);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static <T> T runOnMainThread(final Callable<T> task) throws Exception {
        Looper mainLooper = Looper.getMainLooper();
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            return task.call();
        }
        Handler handler = new Handler(mainLooper);
        FutureTask<T> pending = new FutureTask<>(task);
        if (!handler.post(pending)) {
            throw new IllegalStateException("Main handler post rejected");
        }
        try {
            return pending.get(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | InterruptedException e) {
            handler.removeCallbacks(pending);
            pending.cancel(false);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw e;
        }
    }

    private static Object findEnumConstant(Class<?> enumClass, String name) {
        if (enumClass == null || name == null) return null;
        try {
            Method valuesM = enumClass.getMethod("values");
            Object[] constants = (Object[]) valuesM.invoke(null);
            if (constants != null) {
                for (Object c : constants) {
                    if (c instanceof Enum<?> && name.equals(((Enum<?>) c).name())) {
                        return c;
                    }
                    if (c != null && name.equals(c.toString())) {
                        return c;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            return resolveField(enumClass, name).get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object resolveOptionalFieldValue(Object target, String fieldName) {
        if (target == null || fieldName == null) return null;
        try {
            return resolveField(target.getClass(), fieldName).get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeNoArgSafely(Object target, String methodName) {
        if (target == null || methodName == null) return null;
        try {
            return resolveMethod(target.getClass(), methodName).invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readIntegerField(Object target, String fieldName, int def) {
        Object val = resolveOptionalFieldValue(target, fieldName);
        return val instanceof Integer ? (Integer) val : def;
    }

    private static int readIntField(Object target, String fieldName, int def) {
        try {
            return resolveField(target.getClass(), fieldName).getInt(target);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static double readDoubleField(Object target, String fieldName, double def) {
        try {
            return resolveField(target.getClass(), fieldName).getDouble(target);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int readIntMethod(Object target, String methodName, int def) {
        Object val = invokeNoArgSafely(target, methodName);
        return val instanceof Integer ? (Integer) val : def;
    }

    private static int readDurationSecondsField(Object target, String fieldName, int def) {
        return readDurationSeconds(resolveOptionalFieldValue(target, fieldName), def);
    }

    private static int readDurationSeconds(Object durationObj, int def) {
        if (durationObj == null) return def;
        Object sec = invokeNoArgSafely(durationObj, "getSeconds");
        if (sec instanceof Long) {
            long s = (Long) sec;
            if (s < 0) return def;
            return s > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) s;
        }
        return def;
    }

    private static String asTrimmedString(Object value) {
        return value instanceof String ? ((String) value).trim() : "";
    }

    private static Field resolveField(Class<?> cls, String name) throws NoSuchFieldException {
        ConcurrentHashMap<String, Object> classMap = FIELD_CACHE.get(cls);
        if (classMap == null) {
            classMap = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, Object> existing = FIELD_CACHE.putIfAbsent(cls, classMap);
            if (existing != null) classMap = existing;
        }
        Object cached = classMap.get(name);
        if (cached != null) {
            if (cached == REFLECTION_MISSING) {
                throw new NoSuchFieldException(cls.getName() + "." + name);
            }
            return (Field) cached;
        }
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                classMap.put(name, f);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        classMap.put(name, REFLECTION_MISSING);
        throw new NoSuchFieldException(cls.getName() + "." + name);
    }

    private static Method resolveMethod(Class<?> cls, String name, Class<?>... params) throws NoSuchMethodException {
        boolean noArgs = params == null || params.length == 0;
        ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> rootCache =
                noArgs ? NO_ARG_METHOD_CACHE : ARG_METHOD_CACHE;
        ConcurrentHashMap<String, Object> classMap = rootCache.get(cls);
        if (classMap == null) {
            classMap = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, Object> existing = rootCache.putIfAbsent(cls, classMap);
            if (existing != null) classMap = existing;
        }
        String key;
        if (noArgs) {
            key = name;
        } else {
            StringBuilder sb = new StringBuilder(name).append('(');
            for (int i = 0; i < params.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(params[i] != null ? params[i].getName() : "null");
            }
            key = sb.append(')').toString();
        }
        Object cached = classMap.get(key);
        if (cached != null) {
            if (cached == REFLECTION_MISSING) {
                throw new NoSuchMethodException(cls.getName() + "." + name);
            }
            return (Method) cached;
        }
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                classMap.put(key, m);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        classMap.put(key, REFLECTION_MISSING);
        throw new NoSuchMethodException(cls.getName() + "." + name);
    }

    private static void logDiag(String message) {
        try {
            Log.d(TAG, message);
        } catch (Throwable ignored) {
        }
    }
}
