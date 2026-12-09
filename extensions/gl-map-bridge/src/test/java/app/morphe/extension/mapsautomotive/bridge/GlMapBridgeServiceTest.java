package app.morphe.extension.mapsautomotive.bridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class GlMapBridgeServiceTest {
    @Before
    public void setUp() {
        GlMapBridgeService.resetStateForTest();
    }

    @Test
    public void validSearchIsNotReadyUntilTheMapsResultsHookExists() {
        assertEquals("NOT_READY", GlMapBridgeService.searchStatus(1, 1, "สถานีชาร์จ", 1));
        assertEquals("NOT_READY", GlMapBridgeService.searchStatus(1, 2, "สถานีชาร์จ", 5));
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

        GlMapBridgeService.PlacePoint bad = new GlMapBridgeService.PlacePoint("Invalid", Double.NaN, 100.5);
        assertNull(GlMapBridgeService.publishNavigationState(
                "ActiveGuidance", "r-bad", false, Collections.singletonList(bad)));
    }
}
