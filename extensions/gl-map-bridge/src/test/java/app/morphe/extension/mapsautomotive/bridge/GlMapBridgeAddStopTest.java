package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for ADD_STOP arbitrary insertion positions and NO_ACTIVE_ROUTE false-positive fixes.
 */
public class GlMapBridgeAddStopTest {

    @After
    public void tearDown() {
        MapsRuntimeBridge.setLastCarNavUiState(null);
        GlMapBridgeService.resetStateForTest();
    }

    @Test
    public void buildStopInsertionPlan_allPositionsOnMultiStopRoute() {
        List<String> current = Arrays.asList("W0", "W1", "FINAL");

        MapsRuntimeBridge.StopInsertionPlan nextPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "NEXT", -1);
        assertEquals("NEXT", nextPlan.canonicalPosition);
        assertEquals(0, nextPlan.insertIndex);
        assertEquals(Arrays.asList("NEW", "W0", "W1", "FINAL"), nextPlan.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan autoPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AUTO", -1);
        assertEquals("NEXT", autoPlan.canonicalPosition);
        assertEquals(0, autoPlan.insertIndex);
        assertEquals(Arrays.asList("NEW", "W0", "W1", "FINAL"), autoPlan.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan endPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "END", -1);
        assertEquals("END", endPlan.canonicalPosition);
        assertEquals(2, endPlan.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "NEW", "FINAL"), endPlan.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan beforeFinalPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "BEFORE_FINAL", -1);
        assertEquals("END", beforeFinalPlan.canonicalPosition);
        assertEquals(2, beforeFinalPlan.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "NEW", "FINAL"), beforeFinalPlan.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan afterFinalPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AFTER_FINAL", -1);
        assertEquals("AFTER_FINAL", afterFinalPlan.canonicalPosition);
        assertEquals(3, afterFinalPlan.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "FINAL", "NEW"), afterFinalPlan.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan finalAliasPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "FINAL", -1);
        assertEquals("AFTER_FINAL", finalAliasPlan.canonicalPosition);
        assertEquals(3, finalAliasPlan.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "FINAL", "NEW"), finalAliasPlan.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan appendFinalAliasPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "APPEND_FINAL", -1);
        assertEquals("AFTER_FINAL", appendFinalAliasPlan.canonicalPosition);
        assertEquals(3, appendFinalAliasPlan.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "FINAL", "NEW"), appendFinalAliasPlan.updatedDests);
    }

    @Test
    public void buildStopInsertionPlan_atIndexZeroMiddleEndAndClamped() {
        List<String> current = Arrays.asList("W0", "W1", "FINAL");

        MapsRuntimeBridge.StopInsertionPlan at0 =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AT_INDEX", 0);
        assertEquals("AT_INDEX", at0.canonicalPosition);
        assertEquals(0, at0.insertIndex);
        assertEquals(Arrays.asList("NEW", "W0", "W1", "FINAL"), at0.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan at1 =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AT_INDEX", 1);
        assertEquals("AT_INDEX", at1.canonicalPosition);
        assertEquals(1, at1.insertIndex);
        assertEquals(Arrays.asList("W0", "NEW", "W1", "FINAL"), at1.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan at2 =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AT_INDEX", 2);
        assertEquals("AT_INDEX", at2.canonicalPosition);
        assertEquals(2, at2.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "NEW", "FINAL"), at2.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan at3 =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AT_INDEX", 3);
        assertEquals("AT_INDEX", at3.canonicalPosition);
        assertEquals(3, at3.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "FINAL", "NEW"), at3.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan clamped =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AT_INDEX", 99);
        assertEquals("AT_INDEX", clamped.canonicalPosition);
        assertEquals(3, clamped.insertIndex);
        assertEquals(Arrays.asList("W0", "W1", "FINAL", "NEW"), clamped.updatedDests);

        // insertIndex >= 0 works even if position is omitted / AUTO
        MapsRuntimeBridge.StopInsertionPlan implicitIndex =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AUTO", 1);
        assertEquals("AT_INDEX", implicitIndex.canonicalPosition);
        assertEquals(1, implicitIndex.insertIndex);
        assertEquals(Arrays.asList("W0", "NEW", "W1", "FINAL"), implicitIndex.updatedDests);
    }

    @Test
    public void buildStopInsertionPlan_singleDestinationRoute() {
        List<String> current = Collections.singletonList("FINAL");

        MapsRuntimeBridge.StopInsertionPlan endPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "END", -1);
        assertEquals(0, endPlan.insertIndex);
        assertEquals(Arrays.asList("NEW", "FINAL"), endPlan.updatedDests);

        MapsRuntimeBridge.StopInsertionPlan afterFinalPlan =
                MapsRuntimeBridge.buildStopInsertionPlan(current, "NEW", "AFTER_FINAL", -1);
        assertEquals(1, afterFinalPlan.insertIndex);
        assertEquals(Arrays.asList("FINAL", "NEW"), afterFinalPlan.updatedDests);
    }

    @Test
    public void diagnoseRouteForEdit_andActiveGuidance_handleNonStandardNavStatesAndDiagnostics() throws Exception {
        assertEquals("NO_JDB", MapsRuntimeBridge.diagnoseRouteForEdit(null, null));

        FakeJdb freeNav = new FakeJdb("FreeNav", Collections.singletonList("D1"), new FakeRouteDesc("r1"));
        assertEquals("FREE_NAV", MapsRuntimeBridge.diagnoseRouteForEdit(null, freeNav));
        assertFalse(MapsRuntimeBridge.hasActiveGuidance(freeNav));

        FakeJdb reached = new FakeJdb("ReachedDestination", Collections.singletonList("D1"), new FakeRouteDesc("r1"));
        assertEquals("REACHED_DESTINATION", MapsRuntimeBridge.diagnoseRouteForEdit(null, reached));
        assertFalse(MapsRuntimeBridge.hasActiveGuidance(reached));

        FakeJdb emptyDests = new FakeJdb("ActiveGuidance", Collections.emptyList(), new FakeRouteDesc("r1"));
        assertEquals("NO_CURRENT_DESTS", MapsRuntimeBridge.diagnoseRouteForEdit(null, emptyDests));

        // Non-standard navState (e.g. during multi-stop overview / reroute) with real destinations must be accepted
        FakeJdb multiStopOverview = new FakeJdb("RouteOverview", Arrays.asList("W0", "FINAL"), new FakeRouteDesc(""));
        assertNull(MapsRuntimeBridge.diagnoseRouteForEdit(null, multiStopOverview));
        assertTrue(MapsRuntimeBridge.hasActiveGuidance(multiStopOverview));
        assertEquals("ACTIVE", MapsRuntimeBridge.mapNavStatus("RouteOverview", false, true));
        assertEquals("REROUTING", MapsRuntimeBridge.mapNavStatus("RouteOverview", true, true));

        // Fallback to lastCarNavUiState when live jdb is null
        MapsRuntimeBridge.setLastCarNavUiState(multiStopOverview);
        assertNull(MapsRuntimeBridge.diagnoseRouteForEdit(null, null));
        assertTrue(MapsRuntimeBridge.hasActiveGuidance(null));
    }

    @Test
    public void matchesExpectedRouteForUpdate_allowsEmptyRouteIdWhenDestinationsMatch() throws Exception {
        List<String> dests = Arrays.asList("W0", "FINAL");
        FakeJdb liveEmptyRouteId = new FakeJdb("ActiveGuidance", dests, new FakeRouteDesc(""));
        assertTrue(MapsRuntimeBridge.matchesExpectedRouteForUpdate(liveEmptyRouteId, "", dests));
        assertTrue(MapsRuntimeBridge.matchesExpectedRouteForUpdate(liveEmptyRouteId, "route-1", dests));

        FakeJdb liveWithRouteId = new FakeJdb("ActiveGuidance", dests, new FakeRouteDesc("route-1"));
        assertTrue(MapsRuntimeBridge.matchesExpectedRouteForUpdate(liveWithRouteId, "", dests));
        assertTrue(MapsRuntimeBridge.matchesExpectedRouteForUpdate(liveWithRouteId, "route-1", dests));
        assertFalse(MapsRuntimeBridge.matchesExpectedRouteForUpdate(liveWithRouteId, "route-2", dests));
        assertFalse(MapsRuntimeBridge.matchesExpectedRouteForUpdate(
                liveWithRouteId, "route-1", Collections.singletonList("FINAL")));

        // Fallback to lastCarNavUiState when liveJdb is null must not NPE
        MapsRuntimeBridge.setLastCarNavUiState(liveWithRouteId);
        assertTrue(MapsRuntimeBridge.matchesExpectedRouteForUpdate(null, "route-1", dests));
        assertFalse(MapsRuntimeBridge.matchesExpectedRouteForUpdate(null, "route-2", dests));
    }

    @Test
    public void commandRouter_addStopForwardsPositionAndInsertIndex_andHonorsLiveActiveRoute() {
        BridgeCapabilityRegistry caps = new BridgeCapabilityRegistry();
        BridgeStateStore store = new BridgeStateStore();
        CommandRouter router = new CommandRouter(caps, store, new DirectExecutor());
        RecordingBackend backend = new RecordingBackend();
        List<CommandRouter.CommandOutcome> outcomes = new ArrayList<>();

        // When stateStore is IDLE and backend has no live route -> NO_ACTIVE_ROUTE
        backend.liveActiveRoute = false;
        CommandRouter.CommandOutcome idleAck = router.dispatch(
                null, 1L, "ADD_STOP",
                MapArgs.of("lat", 13.75, "lon", 100.55, "name", "Stop A"),
                backend, outcomes::add);
        assertEquals(CommandRouter.STATUS_NO_ACTIVE_ROUTE, idleAck.status);

        // When stateStore is IDLE but backend reports live active route -> accepted & forwarded
        backend.liveActiveRoute = true;
        CommandRouter.CommandOutcome atIndexAck = router.dispatch(
                null, 2L, "ADD_STOP",
                MapArgs.of("lat", 13.75, "lon", 100.55, "name", "Stop B", "position", "AT_INDEX", "insertIndex", 1),
                backend, outcomes::add);
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC, atIndexAck.status);
        assertEquals("AT_INDEX", backend.lastPosition);
        assertEquals(1, backend.lastInsertIndex);
        assertEquals(1, outcomes.size());
        assertEquals(CommandRouter.STATUS_OK, outcomes.get(0).status);

        // AFTER_FINAL forwarded with default insertIndex -1
        CommandRouter.CommandOutcome afterFinalAck = router.dispatch(
                null, 3L, "ADD_STOP",
                MapArgs.of("lat", 13.76, "lon", 100.56, "name", "Stop C", "position", "AFTER_FINAL"),
                backend, outcomes::add);
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC, afterFinalAck.status);
        assertEquals("AFTER_FINAL", backend.lastPosition);
        assertEquals(-1, backend.lastInsertIndex);

        // AT_INDEX without insertIndex -> INVALID_ARGS
        CommandRouter.CommandOutcome missingIdx = router.dispatch(
                null, 4L, "ADD_STOP",
                MapArgs.of("lat", 13.76, "lon", 100.56, "name", "Stop D", "position", "AT_INDEX"),
                backend, outcomes::add);
        assertEquals(CommandRouter.STATUS_INVALID_ARGS, missingIdx.status);
        assertEquals("INVALID_INSERT_INDEX", missingIdx.reasonCode);

        // Negative insertIndex -> INVALID_ARGS
        CommandRouter.CommandOutcome negIdx = router.dispatch(
                null, 5L, "ADD_STOP",
                MapArgs.of("lat", 13.76, "lon", 100.56, "name", "Stop E", "insertIndex", -2),
                backend, outcomes::add);
        assertEquals(CommandRouter.STATUS_INVALID_ARGS, negIdx.status);
        assertEquals("INVALID_INSERT_INDEX", negIdx.reasonCode);
    }

    @Test
    public void publishNavigationState_acceptsNonStandardNavStateWithDestinations() {
        GlMapBridgeService.resetStateForTest();
        List<GlMapBridgeService.PlacePoint> dests = Arrays.asList(
                new GlMapBridgeService.PlacePoint("Stop 1", 13.75, 100.50),
                new GlMapBridgeService.PlacePoint("Final", 13.80, 100.55)
        );
        GlMapBridgeService.DestinationSnapshot snap =
                GlMapBridgeService.publishNavigationState("RouteOverview", "", false, dests);
        assertNotNull(snap);
        assertEquals("ACTIVE", snap.status);
        assertEquals("Final", snap.destName);
        assertEquals(1, snap.wpNames.length);
    }

    static final class FakeRouteDesc {
        final String ad;

        FakeRouteDesc(String routeId) {
            this.ad = routeId;
        }
    }

    static final class FakeJdb {
        final String c;
        final List<?> b;
        final FakeRouteDesc e;
        final boolean l = false;

        FakeJdb(String navState, List<?> destinations, FakeRouteDesc routeDesc) {
            this.c = navState;
            this.b = destinations;
            this.e = routeDesc;
        }
    }

    private static final class RecordingBackend implements CommandRouter.CommandBackend {
        boolean liveActiveRoute;
        String lastPosition;
        int lastInsertIndex = Integer.MIN_VALUE;

        @Override public boolean hasLiveActiveRoute(Application app) { return liveActiveRoute; }
        @Override public CommandRouter.CommandOutcome navigate(Application app, long id, double lat, double lon, String name, String placeId, String alias) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_OK, "NATIVE", null);
        }
        @Override public CommandRouter.CommandOutcome addStop(Application app, long id, double lat, double lon, String name, String placeId, String position) {
            return addStop(app, id, lat, lon, name, placeId, "", position, -1);
        }
        @Override public CommandRouter.CommandOutcome addStop(Application app, long id, double lat, double lon, String name, String placeId, String alias, String position, int insertIndex) {
            this.lastPosition = position;
            this.lastInsertIndex = insertIndex;
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_OK, "NATIVE", null);
        }
        @Override public CommandRouter.CommandOutcome removeStop(Application app, long id, int idx) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_REMOVE_STOP, CommandRouter.STATUS_OK, "NATIVE", null);
        }
        @Override public CommandRouter.CommandOutcome cancelNavigation(Application app, long id) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_CANCEL_NAVIGATION, CommandRouter.STATUS_OK, "NATIVE", null);
        }
        @Override public CommandRouter.CommandOutcome openNativeSearch(Application app, long id, String q, boolean ar, boolean ao, int dm, int ds, String cat, boolean btf) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_OPEN_NATIVE_SEARCH, CommandRouter.STATUS_OK, "NATIVE", null);
        }
        @Override public CommandRouter.CommandOutcome selectSearchResult(Application app, long id, int idx, String act, BridgeStateStore.SearchUiItem item) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_SELECT_SEARCH_RESULT, CommandRouter.STATUS_OK, "NATIVE", null);
        }
        @Override public BridgeStateStore.RouteOptionsSnapshot setRouteOptions(Application app, Boolean t, Boolean h, Boolean f) { return null; }
        @Override public CommandRouter.CommandOutcome selectAlternateRoute(Application app, long id, int idx, String rid) {
            return new CommandRouter.CommandOutcome(id, CommandRouter.CMD_SELECT_ALTERNATE_ROUTE, CommandRouter.STATUS_OK, "NATIVE", null);
        }
        @Override public BridgeStateStore.VoiceSnapshot setVoiceGuidance(Application app, String mode) { return null; }
        @Override public BridgeStateStore.CameraSnapshot controlMapCamera(Application app, String action, float zoomLevel) { return null; }
        @Override public boolean isActivityReady() { return true; }
    }

    private static final class MapArgs implements CommandRouter.ArgsReader {
        private final Map<String, Object> map;

        private MapArgs(Map<String, Object> map) { this.map = map; }

        static MapArgs of(Object... kv) {
            Map<String, Object> m = new HashMap<>();
            for (int i = 0; i + 1 < kv.length; i += 2) {
                m.put(String.valueOf(kv[i]), kv[i + 1]);
            }
            return new MapArgs(m);
        }

        @Override public boolean containsKey(String key) { return map.containsKey(key); }
        @Override public String getString(String key, String def) { Object v = map.get(key); return v != null ? String.valueOf(v) : def; }
        @Override public boolean getBoolean(String key, boolean def) { Object v = map.get(key); return v instanceof Boolean ? (Boolean) v : def; }
        @Override public int getInt(String key, int def) { Object v = map.get(key); return v instanceof Number ? ((Number) v).intValue() : def; }
        @Override public long getLong(String key, long def) { Object v = map.get(key); return v instanceof Number ? ((Number) v).longValue() : def; }
        @Override public float getFloat(String key, float def) { Object v = map.get(key); return v instanceof Number ? ((Number) v).floatValue() : def; }
        @Override public double getDouble(String key, double def) { Object v = map.get(key); return v instanceof Number ? ((Number) v).doubleValue() : def; }
    }

    private static final class DirectExecutor extends AbstractExecutorService {
        @Override public void shutdown() {}
        @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        @Override public void execute(Runnable command) { command.run(); }
    }
}
