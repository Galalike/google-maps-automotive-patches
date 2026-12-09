package app.morphe.extension.mapsautomotive.bridge;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class GlMapBridgeServiceTest {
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
}
