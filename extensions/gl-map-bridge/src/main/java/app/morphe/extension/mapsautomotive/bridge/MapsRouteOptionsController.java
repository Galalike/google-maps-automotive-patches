package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Route options controller for Google Maps Automotive 26.10.120003.E.
 * Toggles AVOID_TOLLS via Application singletons from Dagger component {@code fkt}:
 * - {@code fkt.wz.b()} ({@code ndt.c(Map)}): persists AVOID_TOLLS (1/0) without touching other flags.
 * - {@code fkt.W.b()} ({@code qxo.c(mvp.c(EnumMap))}): triggers immediate route recalculation & UI sync.
 */
final class MapsRouteOptionsController {
    static final String TAG = "GlMapBridgeRouteOpts";
    private static final long MAIN_THREAD_TIMEOUT_MS = 2_000L;

    interface Backend {
        boolean setAvoidTolls(Application app, boolean avoidTolls);
    }

    static final class ReflectionBackend implements Backend {
        private final Object initLock = new Object();
        private volatile boolean initialized;
        private volatile boolean initFailed;

        private Object ndtInstance;
        private Object qxoInstance;
        private Class<?> ndlEnumClass;
        private Object ndlAvoidTollsValue;
        private Method ndtSetOptionsMethod;
        private Method mvpCreateMethod;
        private Method qxoPostMethod;

        @Override
        public boolean setAvoidTolls(Application app, final boolean avoidTolls) {
            if (app == null) {
                logDiag("setAvoidTolls skipped: application is null");
                return false;
            }
            if (!ensureInitialized(app)) {
                return false;
            }
            try {
                Looper mainLooper = Looper.getMainLooper();
                if (mainLooper == null || Looper.myLooper() == mainLooper) {
                    return applyOnCurrentThread(avoidTolls);
                }

                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicBoolean success = new AtomicBoolean(false);
                boolean posted = new Handler(mainLooper).post(() -> {
                    try {
                        success.set(applyOnCurrentThread(avoidTolls));
                    } finally {
                        latch.countDown();
                    }
                });
                if (!posted) {
                    logDiag("setAvoidTolls failed: main handler post rejected");
                    return false;
                }
                if (!latch.await(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    logDiag("setAvoidTolls timed out waiting for main thread");
                    return false;
                }
                return success.get();
            } catch (Throwable t) {
                logDiag("setAvoidTolls error: " + t.getClass().getSimpleName());
                return false;
            }
        }

        private boolean applyOnCurrentThread(boolean avoidTolls) {
            try {
                EnumMap<?, Integer> enumMap = buildAvoidTollsMap(ndlEnumClass, ndlAvoidTollsValue, avoidTolls);
                ndtSetOptionsMethod.invoke(ndtInstance, enumMap);
                Object mvpEvent = mvpCreateMethod.invoke(null, enumMap);
                qxoPostMethod.invoke(qxoInstance, mvpEvent);
                logDiag("setAvoidTolls=" + avoidTolls + " applied=true");
                return true;
            } catch (Throwable t) {
                logDiag("applyOnCurrentThread failed: " + t.getClass().getSimpleName());
                return false;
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

                    // Application (gtm) -> l() -> alnf -> kZ() -> fkt
                    Method getAlnf = resolveMethod(app.getClass(), "l");
                    Object alnf = getAlnf.invoke(app);
                    Method getFkt = resolveMethod(alnf.getClass(), "kZ");
                    Object fkt = getFkt.invoke(alnf);
                    Class<?> fktClass = fkt.getClass();

                    Class<?> aoaqInterface = cl.loadClass("aoaq");
                    Method providerGet = aoaqInterface.getMethod("b");

                    Object pNdt = resolveField(fktClass, "wz").get(fkt);
                    Object pQxo = resolveField(fktClass, "W").get(fkt);
                    ndtInstance = providerGet.invoke(pNdt);
                    qxoInstance = providerGet.invoke(pQxo);

                    ndlEnumClass = cl.loadClass("ndl");
                    ndlAvoidTollsValue = resolveField(ndlEnumClass, "d").get(null);

                    Class<?> ndtClass = cl.loadClass("ndt");
                    ndtSetOptionsMethod = ndtClass.getMethod("c", Map.class);

                    Class<?> mvpClass = cl.loadClass("mvp");
                    mvpCreateMethod = mvpClass.getMethod("c", EnumMap.class);

                    Class<?> qxrClass = cl.loadClass("qxr");
                    Class<?> qxoClass = cl.loadClass("qxo");
                    qxoPostMethod = qxoClass.getMethod("c", qxrClass);

                    initialized = true;
                    logDiag("Route options controller initialized");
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
        if (ndlEnumClass == null || !ndlEnumClass.isEnum() || avoidTollsEnumValue == null) {
            throw new IllegalArgumentException("Invalid ndl enum metadata");
        }
        EnumMap map = new EnumMap(ndlEnumClass);
        map.put(avoidTollsEnumValue, avoidTolls ? 1 : 0);
        return map;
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
            // Unit test JVM without android.util.Log mock
        }
    }
}
