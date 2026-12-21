package app.morphe.extension.mapsautomotive.bridge;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

public class GlMapBridgeSavedPlacesTest {

    @Before
    public void setUp() {
        BridgeSymbols.resetForTest();
    }

    @After
    public void tearDown() {
        BridgeSymbols.resetForTest();
    }

    // ---- Fake obfuscated Maps personal-places objects matching 26.10.120003.E ----

    enum FakeAjfk {
        UNKNOWN_ALIAS_TYPE(-1),
        HOME(0),
        WORK(1),
        CONTACT(2),
        NICKNAME(3);

        public final int h;

        FakeAjfk(int h) {
            this.h = h;
        }
    }

    static final class FakeUhg {
        public final double a;
        public final double b;

        FakeUhg(double lat, double lon) {
            this.a = lat;
            this.b = lon;
        }
    }

    static final class FakeUgz {
        public final long b;
        public final long c;
        private final String serialized;

        FakeUgz(long b, long c, String serialized) {
            this.b = b;
            this.c = c;
            this.serialized = serialized;
        }

        @Override
        public String toString() {
            return serialized;
        }
    }

    static final class FakePxj {
        public final FakeAjfk b;
        public final FakeUgz d;
        public final String e;
        public final FakeUhg f;
        public final String g;
        private final String localizedLabel;

        FakePxj(FakeAjfk b, FakeUgz d, String address, FakeUhg latLng, String nickname, String localizedLabel) {
            this.b = b;
            this.d = d;
            this.e = address;
            this.f = latLng;
            this.g = nickname;
            this.localizedLabel = localizedLabel;
        }

        public String f(Context ctx) {
            return localizedLabel;
        }
    }

    static final class FakeListEntry {
        private final String title;

        FakeListEntry(String title) {
            this.title = title;
        }

        public String e() {
            return title;
        }
    }

    static final class FakePyo {
        public final FakeUgz a;
        public final FakeUhg c;
        public final String d;
        public final String e;
        public final boolean f;
        public final FakeAjfk g;
        public final List<?> i;
        public final String j;
        public final List<?> m;

        FakePyo(
                FakeUgz featureId,
                FakeUhg latLng,
                String primary,
                String secondary,
                boolean starred,
                FakeAjfk alias,
                String nickname,
                List<?> savedLists
        ) {
            this.a = featureId;
            this.c = latLng;
            this.d = primary;
            this.e = secondary;
            this.f = starred;
            this.g = alias;
            this.i = Collections.emptyList();
            this.j = nickname;
            this.m = savedLists != null ? savedLists : Collections.emptyList();
        }
    }

    static final class FakePtn {
        private final List<?> items;
        private final RuntimeException failure;

        FakePtn(List<?> items, RuntimeException failure) {
            this.items = items;
            this.failure = failure;
        }

        public List<?> c() {
            if (failure != null) throw failure;
            return items;
        }
    }

    static final class FakeAlmf {
        private final Object value;

        FakeAlmf(Object value) {
            this.value = value;
        }

        public Object b() {
            return value;
        }
    }

    static final class FakePvn {
        public final FakeAlmf a;
        public final List<?> f;
        private final boolean signedIn;

        FakePvn(boolean signedIn, List<?> aliases, FakePtn ptn) {
            this.signedIn = signedIn;
            this.f = aliases;
            this.a = ptn != null ? new FakeAlmf(ptn) : null;
        }

        public boolean s() {
            return signedIn;
        }
    }

    private static final class MapBundleWriter implements BridgeStateStore.BundleWriter {
        final Map<String, Object> map = new LinkedHashMap<>();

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

    private static CommandRouter.ArgsReader mapArgs(Map<String, Object> data) {
        return new CommandRouter.ArgsReader() {
            @Override public boolean containsKey(String key) { return data.containsKey(key); }
            @Override public String getString(String key, String def) {
                Object v = data.get(key);
                return v instanceof String ? (String) v : def;
            }
            @Override public boolean getBoolean(String key, boolean def) {
                Object v = data.get(key);
                return v instanceof Boolean ? (Boolean) v : def;
            }
            @Override public int getInt(String key, int def) {
                Object v = data.get(key);
                return v instanceof Number ? ((Number) v).intValue() : def;
            }
            @Override public long getLong(String key, long def) {
                Object v = data.get(key);
                return v instanceof Number ? ((Number) v).longValue() : def;
            }
            @Override public float getFloat(String key, float def) {
                Object v = data.get(key);
                return v instanceof Number ? ((Number) v).floatValue() : def;
            }
            @Override public double getDouble(String key, double def) {
                Object v = data.get(key);
                return v instanceof Number ? ((Number) v).doubleValue() : def;
            }
        };
    }

    // ---- Tests ----

    @Test
    public void readSavedPlacesFromPvnHandlesSignedOutSafely() throws Exception {
        FakePvn pvn = new FakePvn(false, Collections.emptyList(), null);
        BridgeStateStore.SavedPlacesSnapshot snap = MapsRuntimeBridge.readSavedPlacesFromPvn(pvn, null, 1234L);

        assertTrue(snap.available);
        assertFalse(snap.signedIn);
        assertEquals("NOT_SIGNED_IN", snap.reasonCode);
        assertFalse(snap.hasHome);
        assertFalse(snap.hasWork);
        assertTrue(snap.items.isEmpty());

        MapBundleWriter w = new MapBundleWriter();
        snap.populate(w);
        assertEquals(false, w.map.get("signedIn"));
        assertEquals(true, w.map.get("available"));
        assertEquals("NOT_SIGNED_IN", w.map.get("reasonCode"));
        assertEquals(0, w.map.get("totalCount"));
        assertEquals(false, w.map.get("hasHome"));
        assertTrue(Double.isNaN((Double) w.map.get("homeLat")));
    }

    @Test
    public void readSavedPlacesFromPvnMergesDeduplicatesAndOrdersAllCategories() throws Exception {
        FakePxj homePxj = new FakePxj(
                FakeAjfk.HOME,
                new FakeUgz(1L, 100L, "0x1:0x64"),
                "123 Sukhumvit Rd, Bangkok",
                new FakeUhg(13.7367, 100.5231),
                null,
                "บ้าน"
        );
        FakePxj workPxj = new FakePxj(
                FakeAjfk.WORK,
                new FakeUgz(1L, 200L, "0x1:0xc8"),
                "Silom Complex, Bangkok",
                new FakeUhg(13.7285, 100.5350),
                null,
                "ที่ทำงาน"
        );
        FakePxj nickPxj = new FakePxj(
                FakeAjfk.NICKNAME,
                new FakeUgz(1L, 300L, "0x1:0x12c"),
                "Rama 9, Bangkok",
                new FakeUhg(13.7580, 100.5660),
                "บ้านแม่",
                "บ้านแม่"
        );

        // Duplicate Home in ptn.c() + Starred + Saved List item
        FakePyo dupHome = new FakePyo(
                new FakeUgz(1L, 100L, "0x1:0x64"),
                new FakeUhg(13.7367, 100.5231),
                "123 Sukhumvit Rd, Bangkok",
                "Bangkok",
                false,
                FakeAjfk.HOME,
                null,
                null
        );
        FakePyo starredCafe = new FakePyo(
                new FakeUgz(1L, 400L, "0x1:0x190"),
                new FakeUhg(13.7460, 100.5347),
                "Siam Coffee",
                "Siam Square, Bangkok",
                true,
                null,
                null,
                null
        );
        FakePyo favMall = new FakePyo(
                new FakeUgz(1L, 500L, "0x1:0x1f4"),
                new FakeUhg(13.7267, 100.5100),
                "ICONSIAM",
                "Charoen Nakhon Rd",
                false,
                null,
                null,
                Collections.singletonList(new FakeListEntry("Favorites"))
        );

        FakePvn pvn = new FakePvn(
                true,
                Arrays.asList(workPxj, nickPxj, homePxj),
                new FakePtn(Arrays.asList(favMall, dupHome, starredCafe), null)
        );

        BridgeStateStore.SavedPlacesSnapshot snap = MapsRuntimeBridge.readSavedPlacesFromPvn(pvn, null, 5000L);
        assertTrue(snap.available);
        assertTrue(snap.signedIn);
        assertEquals("", snap.reasonCode);
        assertTrue(snap.hasHome);
        assertEquals("123 Sukhumvit Rd, Bangkok", snap.homeAddress);
        assertEquals(13.7367, snap.homeLat, 1e-6);
        assertEquals("0x1:0x64", snap.homePlaceId);
        assertTrue(snap.hasWork);
        assertEquals("Silom Complex, Bangkok", snap.workAddress);
        assertEquals(5, snap.items.size());

        MapBundleWriter w = new MapBundleWriter();
        snap.populate(w);
        assertEquals(5, w.map.get("totalCount"));
        assertArrayEquals(
                new String[]{"home", "work", "nickname", "starred", "saved"},
                (String[]) w.map.get("labels")
        );
        assertArrayEquals(
                new String[]{"Home", "Work", "บ้านแม่", "Siam Coffee", "ICONSIAM"},
                (String[]) w.map.get("names")
        );
        assertArrayEquals(
                new String[]{"", "", "", "", "Favorites"},
                (String[]) w.map.get("listNames")
        );

        // Filter by label and query
        BridgeStateStore.SavedPlacesSnapshot filtered = snap.filter("siam", "", 10);
        assertEquals(2, filtered.items.size());
        assertEquals("Siam Coffee", filtered.items.get(0).name);
        assertEquals("ICONSIAM", filtered.items.get(1).name);
        assertTrue(filtered.hasHome);

        BridgeStateStore.SavedPlacesSnapshot noMatch = snap.filter("nonexistent-xyz", "", 10);
        assertEquals(0, noMatch.items.size());
        assertEquals("NO_MATCH", noMatch.reasonCode);
    }

    @Test
    public void readSavedPlacesFromPvnSurvivesPtnFailureAndKeepsHomeWork() throws Exception {
        FakePxj homePxj = new FakePxj(
                FakeAjfk.HOME,
                new FakeUgz(0L, 0L, ""),
                "My Home",
                new FakeUhg(13.75, 100.50),
                null,
                "Home"
        );
        FakePvn pvn = new FakePvn(
                true,
                Collections.singletonList(homePxj),
                new FakePtn(null, new IllegalStateException("ptn not ready"))
        );

        BridgeStateStore.SavedPlacesSnapshot snap = MapsRuntimeBridge.readSavedPlacesFromPvn(pvn, null, 999L);
        assertTrue(snap.available);
        assertTrue(snap.signedIn);
        assertTrue(snap.hasHome);
        assertEquals(1, snap.items.size());
        assertEquals("", snap.items.get(0).placeId);
    }

    @Test
    public void commandRouterSupportsGetSavedPlacesAndAliasNavigateWithoutCoords() {
        BridgeCapabilityRegistry caps = new BridgeCapabilityRegistry();
        BridgeStateStore store = new BridgeStateStore();
        CommandRouter router = new CommandRouter(caps, store, null);

        AtomicReference<String> capturedAlias = new AtomicReference<>();
        AtomicReference<String> capturedName = new AtomicReference<>();
        CommandRouter.CommandBackend fakeBackend = new CommandRouter.CommandBackend() {
            @Override
            public CommandRouter.CommandOutcome navigate(
                    Application app, long commandId, double lat, double lon, String name, String placeId, String alias
            ) {
                capturedAlias.set(alias);
                capturedName.set(name);
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_NAVIGATE, CommandRouter.STATUS_OK, "NATIVE", null);
            }

            @Override
            public CommandRouter.CommandOutcome addStop(
                    Application app, long commandId, double lat, double lon, String name, String placeId, String position
            ) {
                return new CommandRouter.CommandOutcome(commandId, CommandRouter.CMD_ADD_STOP, CommandRouter.STATUS_OK, "NATIVE", null);
            }

            @Override
            public CommandRouter.CommandOutcome removeStop(Application app, long commandId, int waypointIndex) {
                return null;
            }

            @Override
            public CommandRouter.CommandOutcome cancelNavigation(Application app, long commandId) {
                return null;
            }

            @Override
            public CommandRouter.CommandOutcome openNativeSearch(
                    Application app, long commandId, String query, boolean alongRoute, boolean aheadOnly,
                    int maxDetourM, int maxDetourSec, String categoryPreset, boolean bringToFront
            ) {
                return null;
            }

            @Override
            public CommandRouter.CommandOutcome selectSearchResult(
                    Application app, long commandId, int index1Based, String action, BridgeStateStore.SearchUiItem item
            ) {
                return null;
            }

            @Override
            public BridgeStateStore.RouteOptionsSnapshot setRouteOptions(
                    Application app, Boolean avoidTolls, Boolean avoidHighways, Boolean avoidFerries
            ) {
                return null;
            }

            @Override
            public CommandRouter.CommandOutcome selectAlternateRoute(Application app, long commandId, int routeIndex, String routeId) {
                return null;
            }

            @Override
            public BridgeStateStore.VoiceSnapshot setVoiceGuidance(Application app, String mode) {
                return null;
            }

            @Override
            public BridgeStateStore.CameraSnapshot controlMapCamera(Application app, String action, float zoomLevel) {
                return null;
            }

            @Override
            public BridgeStateStore.SavedPlacesSnapshot getSavedPlaces(Application app, String query, String label, int limit) {
                BridgeStateStore.SavedPlaceItem home = new BridgeStateStore.SavedPlaceItem(
                        "Home", "123 Road", "home", 13.73, 100.52, "0x1:0x2", "");
                BridgeStateStore.SavedPlacesSnapshot full = new BridgeStateStore.SavedPlacesSnapshot(
                        true, true, "", Collections.singletonList(home), home, null, 777L);
                return full.filter(query, label, limit);
            }

            @Override
            public boolean isActivityReady() {
                return true;
            }
        };

        // 1. GET_SAVED_PLACES succeeds synchronously and caches into BridgeStateStore
        CommandRouter.CommandOutcome getOut = router.dispatch(
                null, 10L, CommandRouter.CMD_GET_SAVED_PLACES, mapArgs(Collections.emptyMap()), fakeBackend, null);
        assertEquals(CommandRouter.STATUS_OK, getOut.status);
        assertEquals("", getOut.reasonCode);
        assertNotNull(store.getLatestSavedPlaces());
        assertTrue(store.getLatestSavedPlaces().hasHome);

        // 2. NAVIGATE with alias="HOME" and NO lat/lon is accepted
        Map<String, Object> navHomeArgs = new HashMap<>();
        navHomeArgs.put("alias", "home");
        AtomicReference<CommandRouter.CommandOutcome> asyncOut = new AtomicReference<>();
        CommandRouter.CommandOutcome ack = router.dispatch(
                null, 11L, CommandRouter.CMD_NAVIGATE, mapArgs(navHomeArgs), fakeBackend, asyncOut::set);
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC, ack.status);
        assertNotNull(asyncOut.get());
        assertEquals(CommandRouter.STATUS_OK, asyncOut.get().status);
        assertEquals("HOME", capturedAlias.get());

        // 3. NAVIGATE with alias="SAVED" + name="Siam Coffee" and NO lat/lon is accepted
        Map<String, Object> navSavedArgs = new HashMap<>();
        navSavedArgs.put("alias", "SAVED");
        navSavedArgs.put("name", "Siam Coffee");
        asyncOut.set(null);
        CommandRouter.CommandOutcome ackSaved = router.dispatch(
                null, 12L, CommandRouter.CMD_NAVIGATE, mapArgs(navSavedArgs), fakeBackend, asyncOut::set);
        assertEquals(CommandRouter.STATUS_ACCEPTED_ASYNC, ackSaved.status);
        assertEquals("SAVED", capturedAlias.get());
        assertEquals("Siam Coffee", capturedName.get());

        // 4. NAVIGATE with alias="SAVED" and empty name and NO lat/lon is rejected
        Map<String, Object> badSavedArgs = new HashMap<>();
        badSavedArgs.put("alias", "SAVED");
        CommandRouter.CommandOutcome badAck = router.dispatch(
                null, 13L, CommandRouter.CMD_NAVIGATE, mapArgs(badSavedArgs), fakeBackend, null);
        assertEquals(CommandRouter.STATUS_INVALID_ARGS, badAck.status);
        assertEquals("INVALID_DESTINATION", badAck.reasonCode);

        // 5. Disabled savedPlacesRead capability returns UNSUPPORTED_CAPABILITY
        caps.setCapabilityForTest(BridgeCapabilityRegistry.CAP_SAVED_PLACES_READ, false,
                BridgeCapabilityRegistry.MODE_DISABLED_SCHEMA_DRIFT, "SCHEMA_DRIFT");
        CommandRouter.CommandOutcome disabledOut = router.dispatch(
                null, 14L, CommandRouter.CMD_GET_SAVED_PLACES, mapArgs(Collections.emptyMap()), fakeBackend, null);
        assertEquals(CommandRouter.STATUS_UNSUPPORTED_CAPABILITY, disabledOut.status);
    }
}
