package app.morphe.extension.mapsautomotive.bridge;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Map;

public class MapsGuidanceOptionsTest {
    @Test
    public void buildsTurnByTurnOptionsWithoutABuilderConstructor() throws Exception {
        Map<String, Class<?>> mapsTypes = Map.of(
                "hzo", BuilderWithoutDefaultConstructor.class,
                "hzx", DirectionsOptions.class,
                "ajbs", Detail.class,
                "oca", Origin.class,
                "aepl", StartingBattery.class,
                "nde", RouteOptions.class,
                "hzw", UpdateToken.class);
        ClassLoader loader = new ClassLoader() {
            @Override
            public Class<?> loadClass(String name) throws ClassNotFoundException {
                Class<?> mapsType = mapsTypes.get(name);
                return mapsType != null ? mapsType : super.loadClass(name);
            }
        };

        DirectionsOptions options = (DirectionsOptions) MapsRuntimeBridge.buildTurnByTurnOptions(loader);

        assertEquals(Detail.TURN_BY_TURN, options.detail);
        assertEquals(2, options.priority);
        assertEquals(0x3fbe, options.defaultMask);
    }

    public enum Detail { TURN_BY_TURN }

    private static final class BuilderWithoutDefaultConstructor {
        private BuilderWithoutDefaultConstructor(int ignored) {}
    }

    private static final class Origin {}
    private static final class StartingBattery {}
    private static final class RouteOptions {}
    private static final class UpdateToken {}

    public static final class DirectionsOptions {
        private final Detail detail;
        private final int priority;
        private final int defaultMask;

        public DirectionsOptions(Detail detail, Origin origin, StartingBattery startingBattery,
                                 boolean fetchReturnDirections, RouteOptions routeOptions,
                                 boolean refineWaypoints, int priority, UpdateToken updateToken,
                                 boolean fetchParking, boolean onlineOnly, boolean prefetch,
                                 boolean requestCorridorToken, int defaultMask) {
            this.detail = detail;
            this.priority = priority;
            this.defaultMask = defaultMask;
        }
    }
}
