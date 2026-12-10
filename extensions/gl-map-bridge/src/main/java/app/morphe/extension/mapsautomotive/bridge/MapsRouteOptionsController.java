package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Route options controller for Google Maps Automotive 26.10.120003.E (v1 + v2).
 * Supports partial updates for AVOID_TOLLS (ndl.d), AVOID_HIGHWAYS (ndl.c), AVOID_FERRIES (ndl.f),
 * and reading current options via {@code ndt.b()} ({@code EnumSet<ndl>}).
 *
 * - {@code fkt.wz.b()} ({@code ndt.c(Map)}): persists specified flags (1/0) without touching other flags.
 * - {@code fkt.W.b()} ({@code qxo.c(mvp.c(EnumMap))}): triggers immediate route recalculation & UI sync.
 */
final class MapsRouteOptionsController {
    static final String TAG = "GlMapBridgeRouteOpts";
    private static final long MAIN_THREAD_TIMEOUT_MS = 2_000L;

    interface Backend {
        boolean setAvoidTolls(Application app, boolean avoidTolls);

        default BridgeStateStore.RouteOptionsSnapshot setRouteOptions(
                Application app,
                Boolean avoidTolls,
                Boolean avoidHighways,
                Boolean avoidFerries
        ) {
            if (avoidTolls != null && avoidHighways == null && avoidFerries == null) {
                boolean ok = setAvoidTolls(app, avoidTolls);
                if (!ok) return null;
                return new BridgeStateStore.RouteOptionsSnapshot(
                        avoidTolls, false, false, System.currentTimeMillis()
                );
            }
            return null;
        }

        default BridgeStateStore.RouteOptionsSnapshot readRouteOptions(Application app) {
            return null;
        }
    }

    static final class ReflectionBackend implements Backend {
        private final Object initLock = new Object();
        private volatile boolean initialized;
        private volatile boolean initFailed;

        private Object ndtInstance;
        private Object qxoInstance;
        private Class<?> ndlEnumClass;
        private Object ndlAvoidTollsValue;
        private Object ndlAvoidHighwaysValue;
        private Object ndlAvoidFerriesValue;
        private Method ndtGetOptionsMethod;
        private Method ndtSetOptionsMethod;
        private Method mvpCreateMethod;
        private Method qxoPostMethod;

        @Override
        public boolean setAvoidTolls(Application app, final boolean avoidTolls) {
            return setRouteOptions(app, avoidTolls, null, null) != null;
        }

        @Override
        public BridgeStateStore.RouteOptionsSnapshot setRouteOptions(
                Application app,
                final Boolean avoidTolls,
                final Boolean avoidHighways,
                final Boolean avoidFerries
        ) {
            if (app == null) {
                logDiag("setRouteOptions skipped: application is null");
                return null;
            }
            if (avoidTolls == null && avoidHighways == null && avoidFerries == null) {
                return readRouteOptions(app);
            }
            if (!ensureInitialized(app)) {
                return null;
            }
            try {
                Looper mainLooper = Looper.getMainLooper();
                if (mainLooper == null || Looper.myLooper() == mainLooper) {
                    return applyOnCurrentThread(avoidTolls, avoidHighways, avoidFerries);
                }

                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicReference<BridgeStateStore.RouteOptionsSnapshot> result = new AtomicReference<>();
                boolean posted = new Handler(mainLooper).post(() -> {
                    try {
                        result.set(applyOnCurrentThread(avoidTolls, avoidHighways, avoidFerries));
                    } finally {
                        latch.countDown();
                    }
                });
                if (!posted) {
                    logDiag("setRouteOptions failed: main handler post rejected");
                    return null;
                }
                if (!latch.await(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    logDiag("setRouteOptions timed out waiting for main thread");
                    return null;
                }
                return result.get();
            } catch (Throwable t) {
                logDiag("setRouteOptions error: " + t.getClass().getSimpleName());
                return null;
            }
        }

        @Override
        public BridgeStateStore.RouteOptionsSnapshot readRouteOptions(Application app) {
            if (app == null || !ensureInitialized(app)) {
                return null;
            }
            try {
                return readCurrentOptionsUnsafe();
            } catch (Throwable t) {
                logDiag("readRouteOptions error: " + t.getClass().getSimpleName());
                return null;
            }
        }

        private BridgeStateStore.RouteOptionsSnapshot applyOnCurrentThread(
                Boolean avoidTolls,
                Boolean avoidHighways,
                Boolean avoidFerries
        ) {
            try {
                EnumMap<?, Integer> enumMap = buildOptionsMap(
                        ndlEnumClass,
                        ndlAvoidTollsValue, avoidTolls,
                        ndlAvoidHighwaysValue, avoidHighways,
                        ndlAvoidFerriesValue, avoidFerries
                );
                if (enumMap.isEmpty()) {
                    return readCurrentOptionsUnsafe();
                }
                ndtSetOptionsMethod.invoke(ndtInstance, enumMap);
                Object mvpEvent = mvpCreateMethod.invoke(null, enumMap);
                qxoPostMethod.invoke(qxoInstance, mvpEvent);
                BridgeStateStore.RouteOptionsSnapshot current = readCurrentOptionsUnsafe();
                if (current == null) {
                    current = new BridgeStateStore.RouteOptionsSnapshot(
                            Boolean.TRUE.equals(avoidTolls),
                            Boolean.TRUE.equals(avoidHighways),
                            Boolean.TRUE.equals(avoidFerries),
                            System.currentTimeMillis()
                    );
                }
                logDiag("setRouteOptions applied=true");
                return current;
            } catch (Throwable t) {
                logDiag("applyOnCurrentThread failed: " + t.getClass().getSimpleName());
                return null;
            }
        }

        private BridgeStateStore.RouteOptionsSnapshot readCurrentOptionsUnsafe() {
            try {
                if (ndtGetOptionsMethod == null || ndtInstance == null) {
                    return null;
                }
                Object raw = ndtGetOptionsMethod.invoke(ndtInstance);
                if (!(raw instanceof EnumSet<?>)) {
                    return null;
                }
                EnumSet<?> set = (EnumSet<?>) raw;
                boolean tolls = ndlAvoidTollsValue != null && set.contains(ndlAvoidTollsValue);
                boolean highways = ndlAvoidHighwaysValue != null && set.contains(ndlAvoidHighwaysValue);
                boolean ferries = ndlAvoidFerriesValue != null && set.contains(ndlAvoidFerriesValue);
                return new BridgeStateStore.RouteOptionsSnapshot(tolls, highways, ferries, System.currentTimeMillis());
            } catch (Throwable ignored) {
                return null;
            }
        }

        private boolean ensureInitialized(Application app) {
            if (initialized) return true;
            if (initFailed) return false;
            synchronized (initLock) {
                if (initialized) return true;
                if (initFailed) return false;
                try {
                    ClassLoader cl = app.getClassLoader();

                    Method getAlnf = resolveMethod(app.getClass(), BridgeSymbols.get("app.getAlnf", "l"));
                    Object alnf = getAlnf.invoke(app);
                    Method getFkt = resolveMethod(alnf.getClass(), BridgeSymbols.get("alnf.getFkt", "kZ"));
                    Object fkt = getFkt.invoke(alnf);
                    Class<?> fktClass = fkt.getClass();

                    Class<?> aoaqInterface = cl.loadClass(BridgeSymbols.get("aoaq.class", "aoaq"));
                    Method providerGet = aoaqInterface.getMethod(BridgeSymbols.get("aoaq.get", "b"));

                    Object pNdt = resolveField(fktClass, BridgeSymbols.get("fkt.ndt", "wz")).get(fkt);
                    Object pQxo = resolveField(fktClass, BridgeSymbols.get("fkt.qxo", "W")).get(fkt);
                    ndtInstance = providerGet.invoke(pNdt);
                    qxoInstance = providerGet.invoke(pQxo);

                    ndlEnumClass = cl.loadClass(BridgeSymbols.get("ndl.class", "ndl"));
                    ndlAvoidTollsValue = resolveField(ndlEnumClass, BridgeSymbols.get("ndl.avoidTolls", "d")).get(null);
                    ndlAvoidHighwaysValue = resolveOptionalStaticField(
                            ndlEnumClass, BridgeSymbols.get("ndl.avoidHighways", "c"));
                    ndlAvoidFerriesValue = resolveOptionalStaticField(
                            ndlEnumClass, BridgeSymbols.get("ndl.avoidFerries", "f"));

                    Class<?> ndtClass = cl.loadClass("ndt");
                    ndtSetOptionsMethod = ndtClass.getMethod("c", Map.class);
                    try {
                        ndtGetOptionsMethod = ndtClass.getMethod("b");
                    } catch (NoSuchMethodException ignored) {
                        ndtGetOptionsMethod = null;
                    }

                    Class<?> mvpClass = cl.loadClass("mvp");
                    mvpCreateMethod = mvpClass.getMethod("c", EnumMap.class);

                    Class<?> qxrClass = cl.loadClass("qxr");
                    Class<?> qxoClass = cl.loadClass("qxo");
                    qxoPostMethod = qxoClass.getMethod("c", qxrClass);

                    initialized = true;
                    logDiag("Route options controller initialized (v2)");
                    return true;
                } catch (Throwable t) {
                    initFailed = true;
                    logDiag("Route options init failed: " + t.getClass().getSimpleName());
                    return false;
                }
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static EnumMap<?, Integer> buildAvoidTollsMap(
            Class<?> ndlEnumClass,
            Object avoidTollsEnumValue,
            boolean avoidTolls
    ) {
        return buildOptionsMap(ndlEnumClass, avoidTollsEnumValue, avoidTolls, null, null, null, null);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static EnumMap<?, Integer> buildOptionsMap(
            Class<?> ndlEnumClass,
            Object avoidTollsEnumValue,
            Boolean avoidTolls,
            Object avoidHighwaysEnumValue,
            Boolean avoidHighways,
            Object avoidFerriesEnumValue,
            Boolean avoidFerries
    ) {
        if (ndlEnumClass == null || !ndlEnumClass.isEnum()) {
            throw new IllegalArgumentException("Invalid ndl enum metadata");
        }
        EnumMap map = new EnumMap(ndlEnumClass);
        if (avoidTolls != null) {
            if (avoidTollsEnumValue == null) {
                throw new IllegalArgumentException("Missing AVOID_TOLLS enum value");
            }
            map.put(avoidTollsEnumValue, avoidTolls ? 1 : 0);
        }
        if (avoidHighways != null && avoidHighwaysEnumValue != null) {
            map.put(avoidHighwaysEnumValue, avoidHighways ? 1 : 0);
        }
        if (avoidFerries != null && avoidFerriesEnumValue != null) {
            map.put(avoidFerriesEnumValue, avoidFerries ? 1 : 0);
        }
        return map;
    }

    private static Object resolveOptionalStaticField(Class<?> cls, String name) {
        try {
            return resolveField(cls, name).get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field resolveField(Class<?> cls, String name) throws NoSuchFieldException {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchFieldException(cls.getName() + "." + name);
    }

    private static Method resolveMethod(Class<?> cls, String name, Class<?>... params) throws NoSuchMethodException {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchMethodException(cls.getName() + "." + name);
    }

    private static void logDiag(String message) {
        try {
            Log.d(TAG, message);
        } catch (Throwable ignored) {
        }
    }
}
