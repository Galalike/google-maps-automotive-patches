package app.morphe.extension.mapsautomotive.bridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import com.gl.mapbridge.IGlMapBridgeCallback;
import com.gl.mapbridge.IGlMapBridgeService;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class GlMapBridgeV2Test {
    private Thread.UncaughtExceptionHandler originalDefaultHandler;

    @Before
    public void setUp() {
        originalDefaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        GlMapsCrashReporter.resetForTest(originalDefaultHandler);
        GlMapBridgeService.resetStateForTest();
    }

    @After
    public void tearDown() {
        GlMapsCrashReporter.resetForTest(originalDefaultHandler);
        GlMapBridgeService.resetStateForTest();
    }

    // ---- 1. AIDL Binary Backward Compatibility & Negotiation ----

    @Test
    public void aidlTransactionCodesRemainFrozenForV1AndAppendedForV2() throws Exception {
        Class<?> svcStub = IGlMapBridgeService.Stub.class;
        assertEquals(1, readStaticInt(svcStub, "TRANSACTION_handshake"));
        assertEquals(2, readStaticInt(svcStub, "TRANSACTION_requestSearch"));
        assertEquals(3, readStaticInt(svcStub, "TRANSACTION_cancelSearch"));
        assertEquals(4, readStaticInt(svcStub, "TRANSACTION_unregisterCallback"));
        assertEquals(5, readStaticInt(svcStub, "TRANSACTION_setAvoidTolls"));
        assertEquals(6, readStaticInt(svcStub, "TRANSACTION_getStateSnapshot"));
        assertEquals(7, readStaticInt(svcStub, "TRANSACTION_executeCommand"));
        assertEquals(8, readStaticInt(svcStub, "TRANSACTION_setEventSubscriptions"));
        assertEquals(9, readStaticInt(svcStub, "TRANSACTION_getDiagnostics"));

        Class<?> cbStub = IGlMapBridgeCallback.Stub.class;
        assertEquals(1, readStaticInt(cbStub, "TRANSACTION_onSearchResult"));
        assertEquals(2, readStaticInt(cbStub, "TRANSACTION_onDestinationChanged"));
        assertEquals(3, readStaticInt(cbStub, "TRANSACTION_onBridgeEvent"));
        assertEquals(4, readStaticInt(cbStub, "TRANSACTION_onCommandResult"));
    }

    @Test
    public void negotiatesProtocolVersionSafelyAndProtectsV1Clients() {
        assertEquals(-1, GlMapBridgeService.negotiateProtocolVersion(0));
        assertEquals(1, GlMapBridgeService.negotiateProtocolVersion(1));
        assertEquals(2, GlMapBridgeService.negotiateProtocolVersion(2));
        assertEquals(2, GlMapBridgeService.negotiateProtocolVersion(5));

        GlMapBridgeService.Session v1Session = new GlMapBridgeService.Session(1000, "n1", 1, null);
        assertFalse(v1Session.isSubscribedTo(BridgeStateStore.TOPIC_NAV));
        assertFalse(v1Session.isSubscribedTo(BridgeStateStore.TOPIC_CAPABILITIES));

        GlMapBridgeService.Session v2Session = new GlMapBridgeService.Session(1000, "n2", 2, null);
        assertTrue(v2Session.isSubscribedTo(BridgeStateStore.TOPIC_NAV));
        assertTrue(v2Session.isSubscribedTo(BridgeStateStore.TOPIC_EV));
        assertTrue(v2Session.isSubscribedTo(BridgeStateStore.TOPIC_PLACE));
        assertTrue(v2Session.isSubscribedTo(BridgeStateStore.TOPIC_SEARCH_UI));
    }

    // ---- 2. AC-1: Live Nav Telemetry, Throttling, Dest Alias & EV/Place Schema ----

    @Test
    public void navStateThrottlingHonorsAc1InstantStructuralAnd100mDeltaRules() {
        BridgeStateStore store = new BridgeStateStore();
        AtomicLong now = new AtomicLong(10_000L);
        store.setClockForTest(now::get);

        assertEquals("HOME", BridgeStateStore.inferDestAlias("บ้าน", ""));
        assertEquals("HOME", BridgeStateStore.inferDestAlias("Home", ""));
        assertEquals("WORK", BridgeStateStore.inferDestAlias("ที่ทำงาน", ""));
        assertEquals("", BridgeStateStore.inferDestAlias("สยามพารากอน", ""));

        // Initial ACTIVE nav -> immediate emit WITH polyline
        BridgeStateStore.NavSnapshot s1 = makeNav("ACTIVE", "r-home", "บ้าน", "HOME", 3500, 420, now.get());
        BridgeStateStore.NavUpdateDecision d1 = store.updateNav(s1);
        assertTrue(d1.shouldEmit);
        assertTrue(d1.includePolyline);

        // Small 30m tick after 400ms -> throttled, but latestNav is fresh on demand
        now.addAndGet(400L);
        BridgeStateStore.NavSnapshot s2 = makeNav("ACTIVE", "r-home", "บ้าน", "HOME", 3470, 415, now.get());
        BridgeStateStore.NavUpdateDecision d2 = store.updateNav(s2);
        assertFalse(d2.shouldEmit);
        assertEquals(3470, store.getLatestNav().remainingDistanceM);

        // >= 100m drop (3500 -> 3400m) even before 1500ms -> instant emit without resending polyline
        now.addAndGet(200L);
        BridgeStateStore.NavSnapshot s3 = makeNav("ACTIVE", "r-home", "บ้าน", "HOME", 3400, 410, now.get());
        BridgeStateStore.NavUpdateDecision d3 = store.updateNav(s3);
        assertTrue(d3.shouldEmit);
        assertFalse(d3.includePolyline);
        assertEquals(3400, d3.snapshot.remainingDistanceM);

        // Smaller 20m drop after telemetryIntervalMs (1500ms) -> emits on interval
        now.addAndGet(1_500L);
        BridgeStateStore.NavSnapshot s4 = makeNav("ACTIVE", "r-home", "บ้าน", "HOME", 3380, 408, now.get());
        BridgeStateStore.NavUpdateDecision d4 = store.updateNav(s4);
        assertTrue(d4.shouldEmit);
        assertFalse(d4.includePolyline);

        // Verify all required Bundle keys via MapBundleWriter
        MapBundleWriter writer = new MapBundleWriter();
        s3.populate(writer, true);
        assertEquals("ACTIVE", writer.map.get("status"));
        assertEquals("บ้าน", writer.map.get("destName"));
        assertEquals("HOME", writer.map.get("destAlias"));
        assertEquals(3400, writer.map.get("remainingDistanceM"));
        assertEquals(410, writer.map.get("remainingDurationSec"));
        assertEquals("poly_encoded", writer.map.get("remainingPolylineEncoded"));
    }

    @Test
    public void evAndPlaceSnapshotsPopulateAllSpecFields() {
        BridgeStateStore.EvSnapshot ev = new BridgeStateStore.EvSnapshot(
                true, "BYD_RANGE_LEARNER", 72f, 58f, 220f, true, false,
                new String[]{"PTT EV Station"}, new double[]{13.75}, new double[]{100.55},
                new int[]{18}, new int[]{120}, new String[]{"CCS2"}, 12345L
        );
        MapBundleWriter evW = new MapBundleWriter();
        ev.populate(evW);
        assertEquals(Boolean.TRUE, evW.map.get("available"));
        assertEquals("BYD_RANGE_LEARNER", evW.map.get("socSource"));
        assertEquals(58f, evW.map.get("arrivalSocPct"));
        assertEquals(220f, evW.map.get("arrivalRangeKm"));
        assertArrayEquals(new String[]{"PTT EV Station"}, (String[]) evW.map.get("chargerNames"));

        BridgeStateStore.PlaceSnapshot place = new BridgeStateStore.PlaceSnapshot(
                true, "0x30e299:0x1234", "7-Eleven สุขุมวิท", "123 ถ.สุขุมวิท", "Convenience store",
                13.7367, 100.5605, "+6621234567", 1, "เปิด 24 ชั่วโมง", 4.5f, 128,
                320, 45, 4, 2, 120, new String[]{"CCS2 120kW (2/4)"}, 12345L
        );
        MapBundleWriter plW = new MapBundleWriter();
        place.populate(plW);
        assertEquals(Boolean.TRUE, plW.map.get("visible"));
        assertEquals("+6621234567", plW.map.get("phone"));
        assertEquals("เปิด 24 ชั่วโมง", plW.map.get("hoursSummary"));
        assertEquals(4.5f, plW.map.get("rating"));
        assertEquals(2, plW.map.get("evAvailableStalls"));
    }

    // ---- 3. AC-2: Polyline Utils & True Search Along Active Blue Route Detour Filter ----

    @Test
    public void polylineEncodeDecodeAndDownsampleWorkAccurately() {
        List<PolylineUtils.LatLon> dense = new ArrayList<>();
        for (int i = 0; i < 450; i++) {
            dense.add(new PolylineUtils.LatLon(13.7000 + i * 0.0001, 100.5000 + i * 0.0001));
        }
        String encoded = PolylineUtils.encodePolyline(dense, 200);
        assertFalse(encoded.isEmpty());
        List<PolylineUtils.LatLon> decoded = PolylineUtils.decodePolyline(encoded);
        assertEquals(200, decoded.size());
        assertEquals(13.7000, decoded.get(0).lat, 1e-4);
        assertEquals(13.7449, decoded.get(decoded.size() - 1).lat, 1e-4);
    }

    @Test
    public void alongRouteFilterKeepsAheadCloseShopsAndDropsBehindOrFarShops() {
        // Straight north blue route from (13.7000, 100.5000) to (13.7300, 100.5000) (~3.34 km)
        List<PolylineUtils.LatLon> route = Arrays.asList(
                new PolylineUtils.LatLon(13.7000, 100.5000),
                new PolylineUtils.LatLon(13.7150, 100.5000),
                new PolylineUtils.LatLon(13.7300, 100.5000)
        );

        // 1. 7-Eleven ~150m east of route, ~1.1km ahead -> KEEP
        BridgeStateStore.SearchUiItem closeAhead = new BridgeStateStore.SearchUiItem(
                "p1", "7-Eleven", "", 13.7100, 100.5014,
                1120, -1, -1, 45, true, "", 4.4f, 1, false, -1, -1, ""
        );
        // 2. CJ More ~1200m east of route, ahead -> DROP (> maxDetourM 500m)
        BridgeStateStore.SearchUiItem farOffRoute = new BridgeStateStore.SearchUiItem(
                "p2", "CJ More Far", "", 13.7120, 100.5112,
                1800, -1, -1, 180, true, "", 4.1f, 1, false, -1, -1, ""
        );
        // 3. 7-Eleven Behind vehicle (south of 13.7000 by ~300m) -> DROP (aheadOnly=true)
        BridgeStateStore.SearchUiItem behindVehicle = new BridgeStateStore.SearchUiItem(
                "p3", "7-Eleven Passed", "", 13.6970, 100.5002,
                330, -1, -1, 60, true, "", 4.2f, 1, false, -1, -1, ""
        );

        List<BridgeStateStore.SearchUiItem> filtered = BridgeStateStore.enrichAndFilterAlongRoute(
                Arrays.asList(closeAhead, farOffRoute, behindVehicle),
                route,
                true,
                500,
                120
        );

        assertEquals(1, filtered.size());
        BridgeStateStore.SearchUiItem kept = filtered.get(0);
        assertEquals("7-Eleven", kept.name);
        assertTrue(kept.isAheadOnRoute);
        assertTrue("Expected ~150m detour, got " + kept.detourDistanceM,
                kept.detourDistanceM >= 100 && kept.detourDistanceM <= 200);
        assertTrue("Expected ~1100m along route, got " + kept.distanceAlongRouteM,
                kept.distanceAlongRouteM >= 950 && kept.distanceAlongRouteM <= 1250);
        assertEquals(45, kept.detourSec);

        // Verify SearchUiSnapshot monotonic listEpoch
        BridgeStateStore store = new BridgeStateStore();
        BridgeStateStore.SearchUiSnapshot s1 = store.updateSearchUi(true, "7-Eleven", true, filtered);
        assertNotNull(s1);
        assertEquals(1L, s1.listEpoch);
        assertNull("Duplicate list must not bump epoch", store.updateSearchUi(true, "7-Eleven", true, filtered));
        BridgeStateStore.SearchUiSnapshot s2 = store.updateSearchUi(false, "", false, Collections.emptyList());
        assertNotNull(s2);
        assertFalse(s2.visible);
        assertEquals(2L, s2.listEpoch);
    }

    // ---- 4. CommandRouter (All 10 Commands + Guards) ----

    @Test
    public void commandRouterEnforcesRouteGuardsListEpochAndPartialRouteOptions() {
        BridgeCapabilityRegistry caps = new BridgeCapabilityRegistry();
        BridgeStateStore store = new BridgeStateStore();
        CommandRouter router = new CommandRouter(caps, store, null); // synchronous executor for test
        FakeCommandBackend backend = new FakeCommandBackend();
        List<CommandRouter.CommandOutcome> asyncOutcomes = new ArrayList<>();

        // ADD_STOP / REMOVE_STOP / CANCEL_NAVIGATION / SAR rejected while IDLE
        assertEquals(CommandRouter.STATUS_NO_ACTIVE_ROUTE,
                router.dispatch(null, 1, "ADD_STOP", MapArgs.of("lat", 13.75, "lon", 100.55), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_NO_ACTIVE_ROUTE,
                router.dispatch(null, 2, "REMOVE_STOP", MapArgs.of("waypointIndex", 0), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_NO_ACTIVE_ROUTE,
                router.dispatch(null, 3, "CANCEL_NAVIGATION", MapArgs.empty(), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_NO_ACTIVE_ROUTE,
                router.dispatch(null, 4, "OPEN_NATIVE_SEARCH", MapArgs.of("query", "7-Eleven", "alongRoute", true), backend, asyncOutcomes::add).status);

        // Activate navigation with 1 waypoint
        store.updateNav(new BridgeStateStore.NavSnapshot(
                "ACTIVE", "r1", "บ้าน", "HOME", 13.80, 100.60,
                new String[]{"ปั๊ม ปตท."}, new double[]{13.75}, new double[]{100.55},
                3400, 400, 0L, 0L, 1200, 150, 13.72, 100.52, -1f, "", Collections.emptyList(),
                "สุขุมวิท", -1, "STRAIGHT", "", "", 500,
                new String[]{"r1", "r2"}, new String[]{"ทางด่วน", "พื้นราบ"},
                new int[]{400, 520}, new int[]{3400, 3800}, new boolean[]{true, false}, new int[]{0, 120},
                0, 1000L
        ));

        // ADD_STOP succeeds
        CommandRouter.CommandOutcome addAck = router.dispatch(
                null, 5, "ADD_STOP",
                MapArgs.of("lat", 13.74, "lon", 100.54, "name", "7-Eleven"),
                backend, asyncOutcomes::add
        );
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC, addAck.status);
        assertEquals(1, asyncOutcomes.size());
        assertEquals(CommandRouter.STATUS_OK, asyncOutcomes.get(0).status);

        // REMOVE_STOP out of range vs valid by name
        assertEquals(CommandRouter.STATUS_INDEX_OUT_OF_RANGE,
                router.dispatch(null, 6, "REMOVE_STOP", MapArgs.of("waypointIndex", 5), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC,
                router.dispatch(null, 7, "REMOVE_STOP", MapArgs.of("waypointName", "ปตท"), backend, asyncOutcomes::add).status);
        assertEquals(0, backend.lastRemovedIndex);

        // SELECT_SEARCH_RESULT checks visible list, stale epoch, and 1-based index
        assertEquals(CommandRouter.STATUS_NO_VISIBLE_LIST,
                router.dispatch(null, 8, "SELECT_SEARCH_RESULT", MapArgs.of("index", 1), backend, asyncOutcomes::add).status);
        BridgeStateStore.SearchUiSnapshot listSnap = store.updateSearchUi(true, "7-Eleven", true, Arrays.asList(
                new BridgeStateStore.SearchUiItem("p1", "7-Eleven สาขา 1", "", 13.73, 100.53, 300, 300, 120, 30, true, "MAPS_NATIVE", 4.5f, 1, false, -1, -1, ""),
                new BridgeStateStore.SearchUiItem("p2", "CJ More สาขา 2", "", 13.74, 100.54, 600, 600, 200, 60, true, "MAPS_NATIVE", 4.2f, 1, false, -1, -1, "")
        ));
        assertEquals(CommandRouter.STATUS_STALE_EPOCH,
                router.dispatch(null, 9, "SELECT_SEARCH_RESULT",
                        MapArgs.of("index", 1, "expectedListEpoch", listSnap.listEpoch + 99), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_INDEX_OUT_OF_RANGE,
                router.dispatch(null, 10, "SELECT_SEARCH_RESULT",
                        MapArgs.of("index", 3, "expectedListEpoch", listSnap.listEpoch), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC,
                router.dispatch(null, 11, "SELECT_SEARCH_RESULT",
                        MapArgs.of("index", 2, "expectedListEpoch", listSnap.listEpoch, "action", "ADD_STOP"),
                        backend, asyncOutcomes::add).status);
        assertEquals("CJ More สาขา 2", backend.lastSelectedItemName);
        assertEquals("ADD_STOP", backend.lastSelectAction);

        // SET_ROUTE_OPTIONS partial update does not overwrite unspecified keys
        CommandRouter.CommandOutcome optOut = router.dispatch(
                null, 12, "SET_ROUTE_OPTIONS", MapArgs.of("avoidHighways", true), backend, asyncOutcomes::add
        );
        assertEquals(CommandRouter.STATUS_OK, optOut.status);
        assertNull(backend.lastAvoidTolls);
        assertEquals(Boolean.TRUE, backend.lastAvoidHighways);
        assertNull(backend.lastAvoidFerries);

        // SET_VOICE_GUIDANCE normalizes MINIMAL -> ALERTS_ONLY and rejects invalid
        assertEquals(CommandRouter.STATUS_INVALID_ARGS,
                router.dispatch(null, 13, "SET_VOICE_GUIDANCE", MapArgs.of("mode", "LOUD"), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_OK,
                router.dispatch(null, 14, "SET_VOICE_GUIDANCE", MapArgs.of("mode", "MINIMAL"), backend, asyncOutcomes::add).status);
        assertEquals("ALERTS_ONLY", backend.lastVoiceMode);

        // MAP_CAMERA checks activity readiness
        backend.activityReady = false;
        assertEquals(CommandRouter.STATUS_MAPS_NOT_IN_FOREGROUND,
                router.dispatch(null, 15, "MAP_CAMERA", MapArgs.of("action", "RECENTER"), backend, asyncOutcomes::add).status);
        backend.activityReady = true;
        assertEquals(CommandRouter.STATUS_OK,
                router.dispatch(null, 16, "MAP_CAMERA", MapArgs.of("action", "OVERVIEW"), backend, asyncOutcomes::add).status);
        assertEquals("OVERVIEW", backend.lastCameraAction);

        // SELECT_ALTERNATE_ROUTE
        assertEquals(CommandRouter.STATUS_INDEX_OUT_OF_RANGE,
                router.dispatch(null, 17, "SELECT_ALTERNATE_ROUTE", MapArgs.of("routeIndex", 5), backend, asyncOutcomes::add).status);
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC,
                router.dispatch(null, 18, "SELECT_ALTERNATE_ROUTE", MapArgs.of("routeIndex", 1), backend, asyncOutcomes::add).status);
        assertEquals("r2", backend.lastAltRouteId);

        // Disabled capability rejected cleanly without calling backend
        caps.setCapabilityForTest(BridgeCapabilityRegistry.CAP_CANCEL_NAVIGATION, false,
                BridgeCapabilityRegistry.MODE_DISABLED_SCHEMA_DRIFT, "SCHEMA_DRIFT");
        assertEquals(CommandRouter.STATUS_UNSUPPORTED_CAPABILITY,
                router.dispatch(null, 19, "CANCEL_NAVIGATION", MapArgs.empty(), backend, asyncOutcomes::add).status);
    }

    @Test
    public void buildOptionsMapSupportsPartialTollsHighwaysAndFerries() {
        EnumMap<?, Integer> partial = MapsRouteOptionsController.buildOptionsMap(
                FakeNdlFull.class,
                FakeNdlFull.d, null,
                FakeNdlFull.c, Boolean.TRUE,
                FakeNdlFull.f, Boolean.FALSE
        );
        assertEquals(2, partial.size());
        assertFalse(partial.containsKey(FakeNdlFull.d));
        assertEquals(Integer.valueOf(1), partial.get(FakeNdlFull.c));
        assertEquals(Integer.valueOf(0), partial.get(FakeNdlFull.f));
    }

    // ---- 5. Circuit Breaker & Fail-Soft Symbols ----

    @Test
    public void circuitBreakerTripsImmediatelyOnReflectionErrorAndAfter3TransientErrors() {
        AtomicLong now = new AtomicLong(50_000L);
        BridgeCapabilityRegistry reg = new BridgeCapabilityRegistry();
        reg.setClockForTest(now::get);

        AtomicInteger nonFatalReports = new AtomicInteger(0);
        GlMapsCrashReporter.setBroadcasterForTest(p -> nonFatalReports.incrementAndGet());

        AtomicReference<String> changedCap = new AtomicReference<>();
        AtomicReference<String> changedMode = new AtomicReference<>();
        reg.setChangeListener((cap, mode, reason) -> {
            changedCap.set(cap);
            changedMode.set(mode);
        });

        // 1. Structural reflection error trips immediately on 1st failure
        assertTrue(reg.isEnabled(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ));
        boolean tripped1 = reg.recordFailure(
                BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ,
                new NoSuchFieldException("kfv.o")
        );
        assertTrue(tripped1);
        assertFalse(reg.isEnabled(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ));
        assertEquals(BridgeCapabilityRegistry.MODE_DISABLED_CIRCUIT_OPEN,
                reg.getMode(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ));
        assertEquals(BridgeCapabilityRegistry.CAP_PLACE_DETAILS_READ, changedCap.get());
        assertEquals(BridgeCapabilityRegistry.MODE_DISABLED_CIRCUIT_OPEN, changedMode.get());
        assertTrue(nonFatalReports.get() >= 1);

        // 2. Transient runtime errors trip only on 3rd error within 60s
        assertFalse(reg.recordFailure(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL, new RuntimeException("e1")));
        assertTrue(reg.isEnabled(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL));
        now.addAndGet(10_000L);
        assertFalse(reg.recordFailure(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL, new RuntimeException("e2")));
        assertTrue(reg.isEnabled(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL));
        now.addAndGet(10_000L);
        assertTrue(reg.recordFailure(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL, new RuntimeException("e3")));
        assertFalse(reg.isEnabled(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL));
    }

    @Test
    public void failSoftSymbolsDisableOnlyDriftedFeature() {
        Properties props = new Properties();
        props.setProperty("feature.routeSync.enabled", "true");
        props.setProperty("feature.searchAlongRoute.enabled", "true");
        props.setProperty("feature.mapCameraControl.enabled", "false");
        props.setProperty("feature.mapCameraControl.reason", "SCHEMA_DRIFT");
        BridgeSymbols.loadFromPropertiesForTest(props);

        BridgeCapabilityRegistry reg = new BridgeCapabilityRegistry();
        assertFalse(reg.isEnabled(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL));
        assertEquals(BridgeCapabilityRegistry.MODE_DISABLED_SCHEMA_DRIFT,
                reg.getMode(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL));
        assertTrue(reg.isEnabled(BridgeCapabilityRegistry.CAP_ROUTE_SYNC));
        assertTrue(reg.isEnabled(BridgeCapabilityRegistry.CAP_SEARCH_ALONG_ROUTE));
    }

    @Test
    public void missingPatchCapabilityMetadataIsDisabled() {
        BridgeSymbols.loadFromPropertiesForTest(new Properties());
        BridgeCapabilityRegistry registry = new BridgeCapabilityRegistry();
        for (String capability : BridgeCapabilityRegistry.ALL_CAPABILITIES) {
            assertFalse(capability, registry.isEnabled(capability));
        }
    }

    @Test
    public void lateNavSnapshotCannotRestoreOlderRoute() {
        BridgeStateStore store = new BridgeStateStore();
        store.updateNav(makeNav("ACTIVE", "new", "Home", "HOME", 3400, 450, 2000L));
        BridgeStateStore.NavUpdateDecision older = store.updateNav(
                makeNav("ACTIVE", "old", "Work", "WORK", 5000, 600, 1000L));
        assertFalse(older.shouldEmit);
        assertEquals("new", store.getLatestNav().routeId);
        assertEquals(3400, store.getLatestNav().remainingDistanceM);
    }

    @Test
    public void detourFilterRejectsUnknownMeasurementsWhenLimitIsSpecified() {
        BridgeStateStore.SearchUiItem unknown = new BridgeStateStore.SearchUiItem(
                "p", "Shop", "", 13.75, 100.55, -1, -1, -1, -1, false, "", -1, -1, false, -1, -1, "");
        List<BridgeStateStore.SearchUiItem> items = Collections.singletonList(unknown);
        assertTrue(BridgeStateStore.enrichAndFilterAlongRoute(items, Collections.emptyList(), false, 500, -1).isEmpty());
        assertTrue(BridgeStateStore.enrichAndFilterAlongRoute(items, Collections.emptyList(), false, -1, 120).isEmpty());
    }

    // ---- Test Fixtures ----

    private enum FakeNdlFull {
        a, b, c, d, e, f
    }

    private static int readStaticInt(Class<?> cls, String fieldName) throws Exception {
        Field f = cls.getDeclaredField(fieldName);
        f.setAccessible(true);
        return f.getInt(null);
    }

    private static BridgeStateStore.NavSnapshot makeNav(
            String status, String routeId, String destName, String alias,
            int remainingM, int remainingSec, long nowMs
    ) {
        return new BridgeStateStore.NavSnapshot(
                status, routeId, destName, alias, 13.75, 100.55,
                new String[0], new double[0], new double[0],
                remainingM, remainingSec, nowMs + remainingSec * 1000L, nowMs,
                remainingM, remainingSec, 13.72, 100.52, 0f,
                "poly_encoded", Collections.emptyList(),
                "ถ.สุขุมวิท", -1, "STRAIGHT", "ตรงไป", "ถ.อโศก", 300,
                new String[0], new String[0], new int[0], new int[0], new boolean[0], new int[0],
                0, nowMs
        );
    }

    private static final class MapBundleWriter implements BridgeStateStore.BundleWriter {
        final Map<String, Object> map = new HashMap<>();

        @Override public void putBoolean(String k, boolean v) { map.put(k, v); }
        @Override public void putInt(String k, int v) { map.put(k, v); }
        @Override public void putLong(String k, long v) { map.put(k, v); }
        @Override public void putFloat(String k, float v) { map.put(k, v); }
        @Override public void putDouble(String k, double v) { map.put(k, v); }
        @Override public void putString(String k, String v) { map.put(k, v); }
        @Override public void putStringArray(String k, String[] v) { map.put(k, v); }
        @Override public void putDoubleArray(String k, double[] v) { map.put(k, v); }
        @Override public void putIntArray(String k, int[] v) { map.put(k, v); }
        @Override public void putFloatArray(String k, float[] v) { map.put(k, v); }
        @Override public void putBooleanArray(String k, boolean[] v) { map.put(k, v); }
    }

    private static final class MapArgs implements CommandRouter.ArgsReader {
        private final Map<String, Object> m;

        MapArgs(Map<String, Object> m) {
            this.m = m;
        }

        static MapArgs empty() {
            return new MapArgs(Collections.emptyMap());
        }

        static MapArgs of(Object... kv) {
            Map<String, Object> map = new HashMap<>();
            for (int i = 0; i < kv.length; i += 2) {
                map.put((String) kv[i], kv[i + 1]);
            }
            return new MapArgs(map);
        }

        @Override public boolean containsKey(String k) { return m.containsKey(k); }
        @Override public String getString(String k, String d) { return m.get(k) instanceof String ? (String) m.get(k) : d; }
        @Override public boolean getBoolean(String k, boolean d) { return m.get(k) instanceof Boolean ? (Boolean) m.get(k) : d; }
        @Override public int getInt(String k, int d) { return m.get(k) instanceof Number ? ((Number) m.get(k)).intValue() : d; }
        @Override public long getLong(String k, long d) { return m.get(k) instanceof Number ? ((Number) m.get(k)).longValue() : d; }
        @Override public float getFloat(String k, float d) { return m.get(k) instanceof Number ? ((Number) m.get(k)).floatValue() : d; }
        @Override public double getDouble(String k, double d) { return m.get(k) instanceof Number ? ((Number) m.get(k)).doubleValue() : d; }
    }

    private static final class FakeCommandBackend implements CommandRouter.CommandBackend {
        boolean activityReady = true;
        int lastRemovedIndex = -1;
        String lastSelectedItemName = "";
        String lastSelectAction = "";
        Boolean lastAvoidTolls;
        Boolean lastAvoidHighways;
        Boolean lastAvoidFerries;
        String lastVoiceMode = "";
        String lastCameraAction = "";
        String lastAltRouteId = "";

        @Override
        public CommandRouter.CommandOutcome navigate(Application app, long id, double lat, double lon, String name, String placeId, String alias) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_OK, "NATIVE", null);
        }

        @Override
        public CommandRouter.CommandOutcome addStop(Application app, long id, double lat, double lon, String name, String placeId, String pos) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_OK, "NATIVE", null);
        }

        @Override
        public CommandRouter.CommandOutcome removeStop(Application app, long id, int idx) {
            lastRemovedIndex = idx;
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_REMOVE_STOP, CommandRouter.STATUS_OK, "NATIVE", null);
        }

        @Override
        public CommandRouter.CommandOutcome cancelNavigation(Application app, long id) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_CANCEL_NAVIGATION, CommandRouter.STATUS_OK, "NATIVE", null);
        }

        @Override
        public CommandRouter.CommandOutcome openNativeSearch(Application app, long id, String q, boolean sar, boolean ahead, int maxM, int maxS, String preset, boolean front) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_OPEN_NATIVE_SEARCH, CommandRouter.STATUS_OK, "NATIVE", null);
        }

        @Override
        public CommandRouter.CommandOutcome selectSearchResult(Application app, long id, int idx, String action, BridgeStateStore.SearchUiItem item) {
            lastSelectedItemName = item.name;
            lastSelectAction = action;
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_SELECT_SEARCH_RESULT, CommandRouter.STATUS_OK, "NATIVE", null);
        }

        @Override
        public BridgeStateStore.RouteOptionsSnapshot setRouteOptions(Application app, Boolean tolls, Boolean hw, Boolean ferries) {
            lastAvoidTolls = tolls;
            lastAvoidHighways = hw;
            lastAvoidFerries = ferries;
            return new BridgeStateStore.RouteOptionsSnapshot(
                    Boolean.TRUE.equals(tolls), Boolean.TRUE.equals(hw), Boolean.TRUE.equals(ferries), 1000L
            );
        }

        @Override
        public CommandRouter.CommandOutcome selectAlternateRoute(Application app, long id, int idx, String rid) {
            lastAltRouteId = rid;
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_SELECT_ALTERNATE_ROUTE, CommandRouter.STATUS_OK, "NATIVE", null);
        }

        @Override
        public BridgeStateStore.VoiceSnapshot setVoiceGuidance(Application app, String mode) {
            lastVoiceMode = mode;
            return new BridgeStateStore.VoiceSnapshot(mode, 1000L);
        }

        @Override
        public BridgeStateStore.CameraSnapshot controlMapCamera(Application app, String action, float zoom) {
            lastCameraAction = action;
            return new BridgeStateStore.CameraSnapshot("OVERVIEW", 15f, 1000L);
        }

        @Override
        public boolean isActivityReady() {
            return activityReady;
        }
    }
}
