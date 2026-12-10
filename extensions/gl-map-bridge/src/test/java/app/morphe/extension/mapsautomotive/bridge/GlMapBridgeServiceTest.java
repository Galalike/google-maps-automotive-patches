package app.morphe.extension.mapsautomotive.bridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;
import android.os.IBinder;

import com.gl.mapbridge.IGlMapBridgeCallback;

import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class GlMapBridgeServiceTest {
    @Before
    public void setUp() {
        GlMapBridgeService.resetStateForTest();
    }

    @Test
    public void validSearchArgumentsAreAccepted() {
        assertEquals("OK", GlMapBridgeService.searchStatus(1, 1, "สถานีชาร์จ", 1));
        assertEquals("OK", GlMapBridgeService.searchStatus(1, 2, "สถานีชาร์จ", 5));
        assertNull(GlMapBridgeService.validateSearchRequest(1, 3, "ปั๊มน้ำมัน", 3));
    }

    @Test
    public void rejectsInvalidSearchArguments() {
        assertEquals("INVALID_REQUEST", GlMapBridgeService.searchStatus(2, 1, "test", 1));
        assertEquals("INVALID_REQUEST", GlMapBridgeService.searchStatus(1, 0, "test", 1));
        assertEquals("INVALID_REQUEST", GlMapBridgeService.searchStatus(1, 1, null, 1));
        assertEquals("INVALID_REQUEST", GlMapBridgeService.searchStatus(1, 1, "  ", 1));
        assertEquals("INVALID_REQUEST", GlMapBridgeService.searchStatus(1, 1, "x".repeat(161), 1));
        assertEquals("INVALID_REQUEST", GlMapBridgeService.searchStatus(1, 1, "test", 0));
        assertEquals("INVALID_REQUEST", GlMapBridgeService.searchStatus(1, 1, "test", 6));
    }

    @Test
    public void separatesFinalDestinationFromIntermediateWaypoints() {
        GlMapBridgeService.PlacePoint stop1 = new GlMapBridgeService.PlacePoint("ปั๊ม ปตท.", 13.7563, 100.5681);
        GlMapBridgeService.PlacePoint stop2 = new GlMapBridgeService.PlacePoint("เซ็นทรัลเวิลด์", 13.7465, 100.5391);
        GlMapBridgeService.PlacePoint finalDest = new GlMapBridgeService.PlacePoint("สยามพารากอน", 13.7462, 100.5347);

        GlMapBridgeService.DestinationSnapshot snap = GlMapBridgeService.publishNavigationState(
                "ActiveGuidance",
                "route-42",
                false,
                Arrays.asList(stop1, stop2, finalDest)
        );
        assertNotNull(snap);
        assertEquals(1L, snap.sequence);
        assertEquals("route-42", snap.routeId);
        assertEquals("ACTIVE", snap.status);
        assertEquals("สยามพารากอน", snap.destName);
        assertEquals(13.7462, snap.destLat, 1e-6);
        assertEquals(100.5347, snap.destLon, 1e-6);
        assertArrayEquals(new String[]{"ปั๊ม ปตท.", "เซ็นทรัลเวิลด์"}, snap.wpNames);
        assertArrayEquals(new double[]{13.7563, 13.7465}, snap.wpLats, 1e-6);
        assertArrayEquals(new double[]{100.5681, 100.5391}, snap.wpLons, 1e-6);
    }

    @Test
    public void deduplicatesIdenticalTicksAndTracksLifecycleTransitions() {
        GlMapBridgeService.PlacePoint dest = new GlMapBridgeService.PlacePoint("เมกาบางนา", 13.6463, 100.6802);

        // Initial FreeNav while IDLE is ignored
        assertNull(GlMapBridgeService.publishNavigationState("FreeNav", "", false, Collections.emptyList()));

        // Start navigation -> ACTIVE (seq 1)
        GlMapBridgeService.DestinationSnapshot s1 = GlMapBridgeService.publishNavigationState(
                "ActiveGuidance", "r1", false, Collections.singletonList(dest));
        assertNotNull(s1);
        assertEquals(1L, s1.sequence);
        assertEquals("ACTIVE", s1.status);

        // Identical 1Hz tick -> deduplicated (null)
        assertNull(GlMapBridgeService.publishNavigationState(
                "ActiveGuidance", "r1", false, Collections.singletonList(dest)));

        // Rerouting -> REROUTING (seq 2)
        GlMapBridgeService.DestinationSnapshot s2 = GlMapBridgeService.publishNavigationState(
                "ActiveGuidance", "r1", true, Collections.singletonList(dest));
        assertNotNull(s2);
        assertEquals(2L, s2.sequence);
        assertEquals("REROUTING", s2.status);

        // Cancel back to FreeNav -> CANCELLED (seq 3), preserving routeId
        GlMapBridgeService.DestinationSnapshot s3 = GlMapBridgeService.publishNavigationState(
                "FreeNav", "", false, Collections.emptyList());
        assertNotNull(s3);
        assertEquals(3L, s3.sequence);
        assertEquals("CANCELLED", s3.status);
        assertEquals("r1", s3.routeId);

        // Second FreeNav while already CANCELLED -> ignored
        assertNull(GlMapBridgeService.publishNavigationState("FreeNav", "", false, Collections.emptyList()));

        // New trip -> ACTIVE (seq 4) -> ReachedDestination -> ENDED (seq 5)
        GlMapBridgeService.DestinationSnapshot s4 = GlMapBridgeService.publishNavigationState(
                "ApproachingDestination", "r2", false, Collections.singletonList(dest));
        assertNotNull(s4);
        assertEquals(4L, s4.sequence);
        assertEquals("ACTIVE", s4.status);

        GlMapBridgeService.DestinationSnapshot s5 = GlMapBridgeService.publishNavigationState(
                "ReachedDestination", "r2", false, Collections.singletonList(dest));
        assertNotNull(s5);
        assertEquals(5L, s5.sequence);
        assertEquals("ENDED", s5.status);
        assertEquals("r2", s5.routeId);
    }

    @Test
    public void rejectsInvalidWgs84Coordinates() {
        assertFalse(GlMapBridgeService.isValidWgs84(Double.NaN, 100.5));
        assertFalse(GlMapBridgeService.isValidWgs84(13.7, Double.POSITIVE_INFINITY));
        assertFalse(GlMapBridgeService.isValidWgs84(91.0, 100.5));
        assertFalse(GlMapBridgeService.isValidWgs84(13.7, -181.0));
        assertTrue(GlMapBridgeService.isValidWgs84(13.7462, 100.5347));
        assertFalse(MapsSearchEngine.isUsableLocation(0.0, 0.0));
        assertTrue(MapsSearchEngine.isUsableLocation(13.7462, 100.5347));

        GlMapBridgeService.PlacePoint bad = new GlMapBridgeService.PlacePoint("Invalid", Double.NaN, 100.5);
        assertNull(GlMapBridgeService.publishNavigationState(
                "ActiveGuidance", "r-bad", false, Collections.singletonList(bad)));
    }

    @Test
    public void extractSearchResultsSkipsAdsAndInvalidCoordsAndRespectsLimit() throws Exception {
        FakeQfw qfw = new FakeQfw(Arrays.asList(
                new FakeQga(true, new FakeFnv("Ad Place", null, null, new FakeUhg(13.7, 100.5))),
                new FakeQga(false, new FakeFnv("  PTT EV Station  ", "fallbackG", "fallbackR", new FakeUhg(13.7563, 100.5681))),
                new FakeQga(false, new FakeFnv("", "Central World", "fallbackR", new FakeUhg(13.7465, 100.5391))),
                new FakeQga(false, new FakeFnv(null, "", "Bad Coords", new FakeUhg(95.0, 100.5))),
                new FakeQga(false, new FakeFnv(null, "  ", "Siam Paragon", new FakeUhg(13.7462, 100.5347))),
                new FakeQga(false, new FakeFnv("Extra Place", null, null, new FakeUhg(13.7000, 100.5000)))
        ));

        Method qfwGet = FakeQfw.class.getMethod("g", int.class);
        Method qgaIsAd = FakeQga.class.getMethod("a");
        Method qgaPlace = FakeQga.class.getMethod("b");
        Method fnvLatLng = FakeFnv.class.getMethod("j");
        Method fnvQ = FakeFnv.class.getMethod("Q", boolean.class);
        Method fnvG = FakeFnv.class.getMethod("G");
        Method fnvR = FakeFnv.class.getMethod("R");
        Field uhgLat = FakeUhg.class.getDeclaredField("a");
        Field uhgLon = FakeUhg.class.getDeclaredField("b");

        List<GlMapBridgeService.PlacePoint> out = MapsSearchEngine.extractSearchResults(
                qfw, qfw.d(), 3, qfwGet, qgaIsAd, qgaPlace, fnvLatLng, fnvQ, fnvG, fnvR, uhgLat, uhgLon
        );

        assertEquals(3, out.size());
        assertEquals("PTT EV Station", out.get(0).name);
        assertEquals(13.7563, out.get(0).lat, 1e-6);
        assertEquals("Central World", out.get(1).name);
        assertEquals("Siam Paragon", out.get(2).name);
    }

    @Test
    public void describeStatusSafelyNeverLeaksArbitraryStrings() {
        assertEquals("null", MapsSearchEngine.describeStatusSafely(null));
        assertEquals("UNAVAILABLE#0", MapsSearchEngine.describeStatusSafely(FakeGrpcStatus.UNAVAILABLE));
        assertEquals("String", MapsSearchEngine.describeStatusSafely("secret user query 13.75,100.56"));
    }

    @Test
    public void searchLifecycleDeliversResultsAndCapsToLimit() throws Exception {
        CapturingCallback cb = new CapturingCallback(1);
        GlMapBridgeService.Session session = new GlMapBridgeService.Session(1000, "nonce-1", cb);

        GlMapBridgeService.setSearchBackendForTest((app, query, limit, fallback, callback) -> {
            assertEquals("สถานีชาร์จ", query);
            assertEquals(2, limit);
            callback.onResults("OK", Arrays.asList(
                    new GlMapBridgeService.PlacePoint("A", 13.71, 100.51),
                    new GlMapBridgeService.PlacePoint("B", 13.72, 100.52),
                    new GlMapBridgeService.PlacePoint("C", 13.73, 100.53)
            ));
            return () -> {};
        }, 5_000L);

        GlMapBridgeService.startSearchForSession(null, session, 77L, 1, "  สถานีชาร์จ  ", 2);
        assertTrue(cb.latch.await(3, TimeUnit.SECONDS));
        SearchEvent ev = cb.lastEvent.get();
        assertNotNull(ev);
        assertEquals("nonce-1", ev.nonce);
        assertEquals(77L, ev.requestId);
        assertEquals("OK", ev.status);
        assertArrayEquals(new String[]{"A", "B"}, ev.names);
        assertArrayEquals(new double[]{13.71, 13.72}, ev.lats, 1e-6);
        assertArrayEquals(new double[]{100.51, 100.52}, ev.lons, 1e-6);
    }

    @Test
    public void cancelSearchCancelsHandleAndSuppressesLateResult() throws Exception {
        CapturingCallback cb = new CapturingCallback(1);
        GlMapBridgeService.Session session = new GlMapBridgeService.Session(1000, "nonce-cancel", cb);
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicReference<MapsSearchEngine.Callback> savedCb = new AtomicReference<>();

        GlMapBridgeService.setSearchBackendForTest((app, query, limit, fallback, callback) -> {
            savedCb.set(callback);
            started.countDown();
            return () -> cancelled.set(true);
        }, 5_000L);

        GlMapBridgeService.startSearchForSession(null, session, 99L, 1, "กาแฟ", 3);
        assertTrue(started.await(3, TimeUnit.SECONDS));
        // Small settle so task.handle is assigned
        Thread.sleep(30);

        assertTrue(GlMapBridgeService.cancelSearchForSession(session, 99L));
        assertTrue(cancelled.get());

        // Late callback from backend must be suppressed
        savedCb.get().onResults("OK", Collections.singletonList(
                new GlMapBridgeService.PlacePoint("Late", 13.75, 100.55)
        ));
        assertFalse(cb.latch.await(150, TimeUnit.MILLISECONDS));
        assertNull(cb.lastEvent.get());
    }

    @Test
    public void timeoutGuardCancelsSearchAndEmitsError() throws Exception {
        CapturingCallback cb = new CapturingCallback(1);
        GlMapBridgeService.Session session = new GlMapBridgeService.Session(1000, "nonce-to", cb);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        GlMapBridgeService.setSearchBackendForTest((app, query, limit, fallback, callback) ->
                () -> cancelled.set(true), 120L);

        GlMapBridgeService.startSearchForSession(null, session, 101L, 1, "ปั๊ม", 5);
        assertTrue(cb.latch.await(3, TimeUnit.SECONDS));
        assertTrue(cancelled.get());
        SearchEvent ev = cb.lastEvent.get();
        assertNotNull(ev);
        assertEquals(101L, ev.requestId);
        assertEquals("ERROR", ev.status);
        assertEquals(0, ev.names.length);
    }

    @Test
    public void backendExceptionEmitsErrorSafely() throws Exception {
        CapturingCallback cb = new CapturingCallback(1);
        GlMapBridgeService.Session session = new GlMapBridgeService.Session(1000, "nonce-err", cb);

        GlMapBridgeService.setSearchBackendForTest((app, query, limit, fallback, callback) -> {
            throw new RuntimeException("boom");
        }, 5_000L);

        GlMapBridgeService.startSearchForSession(null, session, 102L, 1, "ร้านอาหาร", 3);
        assertTrue(cb.latch.await(3, TimeUnit.SECONDS));
        SearchEvent ev = cb.lastEvent.get();
        assertNotNull(ev);
        assertEquals("ERROR", ev.status);
    }

    @Test
    public void buildAvoidTollsMapEncodesOneForTrueAndZeroForFalse() {
        EnumMap<?, Integer> onMap = MapsRouteOptionsController.buildAvoidTollsMap(
                FakeNdl.class, FakeNdl.d, true);
        assertEquals(1, onMap.size());
        assertEquals(Integer.valueOf(1), onMap.get(FakeNdl.d));

        EnumMap<?, Integer> offMap = MapsRouteOptionsController.buildAvoidTollsMap(
                FakeNdl.class, FakeNdl.d, false);
        assertEquals(1, offMap.size());
        assertEquals(Integer.valueOf(0), offMap.get(FakeNdl.d));
    }

    @Test
    public void setAvoidTollsDelegatesAndHandlesErrorsSafely() {
        AtomicReference<Boolean> captured = new AtomicReference<>();
        GlMapBridgeService.setRouteOptionsBackendForTest((app, avoidTolls) -> {
            captured.set(avoidTolls);
            return true;
        });

        assertTrue(GlMapBridgeService.setAvoidTollsForSession(null, true));
        assertEquals(Boolean.TRUE, captured.get());
        assertTrue(GlMapBridgeService.setAvoidTollsForSession(null, false));
        assertEquals(Boolean.FALSE, captured.get());

        GlMapBridgeService.setRouteOptionsBackendForTest((app, avoidTolls) -> {
            throw new RuntimeException("boom");
        });
        assertFalse(GlMapBridgeService.setAvoidTollsForSession(null, true));

        // Default reflection backend with null application returns false safely
        GlMapBridgeService.setRouteOptionsBackendForTest(null);
        assertFalse(GlMapBridgeService.setAvoidTollsForSession(null, false));
    }

    private enum FakeNdl {
        a, b, c, d
    }

    private enum FakeGrpcStatus {
        UNAVAILABLE
    }

    public static final class FakeUhg {
        public final double a;
        public final double b;

        FakeUhg(double a, double b) {
            this.a = a;
            this.b = b;
        }
    }

    public static final class FakeFnv {
        private final String q;
        private final String g;
        private final String r;
        private final FakeUhg uhg;

        FakeFnv(String q, String g, String r, FakeUhg uhg) {
            this.q = q;
            this.g = g;
            this.r = r;
            this.uhg = uhg;
        }

        public FakeUhg j() {
            return uhg;
        }

        public String Q(boolean flag) {
            return q;
        }

        public String G() {
            return g;
        }

        public String R() {
            return r;
        }
    }

    public static final class FakeQga {
        private final boolean ad;
        private final FakeFnv fnv;

        FakeQga(boolean ad, FakeFnv fnv) {
            this.ad = ad;
            this.fnv = fnv;
        }

        public boolean a() {
            return ad;
        }

        public FakeFnv b() {
            return fnv;
        }
    }

    public static final class FakeQfw {
        private final List<FakeQga> items;

        FakeQfw(List<FakeQga> items) {
            this.items = items;
        }

        public int d() {
            return items.size();
        }

        public FakeQga g(int index) {
            return items.get(index);
        }
    }

    private static final class SearchEvent {
        final String nonce;
        final long requestId;
        final String status;
        final String[] names;
        final double[] lats;
        final double[] lons;

        SearchEvent(String nonce, long requestId, String status, String[] names, double[] lats, double[] lons) {
            this.nonce = nonce;
            this.requestId = requestId;
            this.status = status;
            this.names = names;
            this.lats = lats;
            this.lons = lons;
        }
    }

    private static final class CapturingCallback implements IGlMapBridgeCallback {
        final CountDownLatch latch;
        final AtomicReference<SearchEvent> lastEvent = new AtomicReference<>();

        CapturingCallback(int count) {
            this.latch = new CountDownLatch(count);
        }

        @Override
        public void onSearchResult(
                int version,
                String sessionNonce,
                long requestId,
                String status,
                String[] names,
                double[] lats,
                double[] lons
        ) {
            lastEvent.set(new SearchEvent(sessionNonce, requestId, status, names, lats, lons));
            latch.countDown();
        }

        @Override
        public void onDestinationChanged(
                int version,
                String sessionNonce,
                long sessionEpoch,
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
        }

        @Override
        public void onBridgeEvent(
                int protocolVersion,
                String sessionNonce,
                long sessionEpoch,
                long sequence,
                String topic,
                Bundle payload
        ) {
        }

        @Override
        public void onCommandResult(
                int protocolVersion,
                String sessionNonce,
                long commandId,
                String command,
                String status,
                String reasonCode,
                Bundle result
        ) {
        }

        @Override
        public IBinder asBinder() {
            return null;
        }
    }
}
