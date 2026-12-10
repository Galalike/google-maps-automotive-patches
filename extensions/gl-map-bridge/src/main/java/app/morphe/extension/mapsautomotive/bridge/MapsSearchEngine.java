package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Headless standalone search engine (Path A & Path A++ Search Along Active Blue Route)
 * for Google Maps Automotive 26.10.120003.E.
 *
 * Uses a dedicated {@code qgc} instance constructed from the Dagger Application singleton {@code fkt},
 * isolated from the Maps UI search controller and without requiring MapsActivity.
 * In v2 (Path A++), optionally attaches {@code algy.q} ({@code aius}/{@code aiur} built via
 * {@code pgb.I(wjl)} + {@code pgb.L(...)}) for true Search Along Active Blue Route with
 * backend detour seconds ({@code fnv.D()}) + rich place metadata (phone, rating, hours, EV stalls).
 *
 * All diagnostic logs strictly omit user queries, place names, phone numbers, and GPS coordinates.
 */
final class MapsSearchEngine {
    static final String TAG = "GlMapBridgeSearch";
    private static final double DEFAULT_VIEWPORT_ALTITUDE_M = 10000.0d;
    private static final float DEFAULT_VIEWPORT_FOV = 30.0f;

    interface Callback {
        void onResults(String status, List<GlMapBridgeService.PlacePoint> results);

        void onCancelled();
    }

    interface RichCallback {
        void onResults(String status, List<BridgeStateStore.SearchUiItem> results);

        void onCancelled();
    }

    interface SearchHandle {
        void cancel();
    }

    interface Backend {
        SearchHandle execute(
                Application app,
                String query,
                int limit,
                GlMapBridgeService.PlacePoint fallbackLocation,
                Callback callback
        );

        default SearchHandle executeRich(
                Application app,
                String query,
                int limit,
                GlMapBridgeService.PlacePoint fallbackLocation,
                Object activeCarNavUiState,
                boolean alongRoute,
                RichCallback callback
        ) {
            return execute(app, query, limit, fallbackLocation, new Callback() {
                @Override
                public void onResults(String status, List<GlMapBridgeService.PlacePoint> results) {
                    List<BridgeStateStore.SearchUiItem> rich = new ArrayList<>();
                    if (results != null) {
                        for (GlMapBridgeService.PlacePoint p : results) {
                            rich.add(new BridgeStateStore.SearchUiItem(
                                    "", p.name, "", p.lat, p.lon,
                                    -1, -1, -1, -1, true, "",
                                    -1f, -1, false, -1, -1, ""
                            ));
                        }
                    }
                    callback.onResults(status, rich);
                }

                @Override
                public void onCancelled() {
                    callback.onCancelled();
                }
            });
        }
    }

    static final class ReflectionBackend implements Backend {
        private final Object initLock = new Object();
        private volatile boolean initialized;
        private volatile boolean initFailed;

        // Cached runtime instances
        private Object qgcInstance;
        private Object nzaInstance;
        private Object jbqInstance;
        private Object abfrAbsent;
        private Object afomDefault;
        private Object afonDefault;

        // Cached reflection handles
        private Class<?> aoaqInterface;
        private Class<?> qftInterface;
        private Method qgcExecuteMethod;
        private Method qgcCancelMethod;
        private Method nzaGetLocationMethod;
        private Field ocaLatField;
        private Field ocaLonField;
        private Method ocaToProtoMethod;

        private Object afokDefault;
        private Object afojDefault;
        private Object algyDefault;
        private Method protoNewBuilderMethod; // Lakbr;->cC()Lakbl;
        private Method protoToBuilderMethod;  // Lakbr;->cX()Lakbl;
        private Method builderEnsureMutable;  // Lakbl;->bI()V
        private Method builderBuild;          // Lakbl;->bG()Lakbr;
        private Field builderInstanceField;   // Lakbl;->b:Lakbr;

        private Field afokBitmaskField;
        private Field afokLonField;
        private Field afokLatField;
        private Field afokAltField;

        private Field afojBitmaskField;
        private Field afojCenterField;
        private Field afojTiltField;
        private Field afojScreenField;
        private Field afojFovField;

        private Method jbqBuildAiueMethod;    // Ljbq;->m()Laiue;
        private Method afftGetAirkMethod;     // Lafft;->t()Lairk;
        private Field aiueBitmaskField;
        private Field aiueFieldF;

        private Field algyBitmaskField;
        private Field algyQueryField;
        private Field algyViewportField;
        private Field algyLimitField;
        private Field algyUserLocField;
        private Field algyOptionsField;
        private Field algySarField;           // Lalgy;->q:Laius;

        // Path A++ SAR handles (optional, fail-soft)
        private boolean sarReady;
        private Method pgbBuildAiywMethod;    // Lpgb;->I(Lwjl;)Laiyw;
        private Method pgbBuildAiurMethod;    // Lpgb;->L(Lwjl;Loca;ZLaiyw;Lpvn;)Laiur;
        private Object aiusDefault;
        private Field aiusBitmaskField;       // Laius;->b:I
        private Field aiusOneofCaseField;     // Laius;->c:I
        private Field aiusOneofObjField;      // Laius;->d:Ljava/lang/Object;
        private Field aiusFlagEField;         // Laius;->e:Z
        private Field aiusFieldH;             // Laius;->h:I
        private Field aiusFlagIField;         // Laius;->i:Z

        private Constructor<?> fofCtor;
        private Constructor<?> noCtor;
        private Constructor<?> qfuCtor;
        private Field qfuCallbackField;
        private Field qfuResponseField;

        private Method qfwIsFinalMethod;
        private Method qfwCountMethod;
        private Method qfwGetItemMethod;
        private Method qgaIsAdMethod;
        private Method qgaGetPlaceMethod;
        private Method fnvGetLatLngMethod;
        private Method fnvNameQMethod;
        private Method fnvNameGMethod;
        private Method fnvNameRMethod;
        private Field uhgLatField;
        private Field uhgLonField;

        private volatile double lastKnownLat = Double.NaN;
        private volatile double lastKnownLon = Double.NaN;

        @Override
        public SearchHandle execute(
                Application app,
                String query,
                int limit,
                GlMapBridgeService.PlacePoint fallbackLocation,
                Callback callback
        ) {
            return executeInternal(app, query, limit, fallbackLocation, null, false, callback, null);
        }

        @Override
        public SearchHandle executeRich(
                Application app,
                String query,
                int limit,
                GlMapBridgeService.PlacePoint fallbackLocation,
                Object activeCarNavUiState,
                boolean alongRoute,
                RichCallback callback
        ) {
            return executeInternal(app, query, limit, fallbackLocation, activeCarNavUiState, alongRoute, null, callback);
        }

        private SearchHandle executeInternal(
                Application app,
                String query,
                int limit,
                GlMapBridgeService.PlacePoint fallbackLocation,
                Object activeCarNavUiState,
                boolean alongRoute,
                Callback v1Callback,
                RichCallback richCallback
        ) {
            if (app == null) {
                logDiag("execute skipped: application is null -> NOT_READY");
                emitError(v1Callback, richCallback, "NOT_READY");
                return null;
            }
            if (!ensureInitialized(app)) {
                emitError(v1Callback, richCallback, "NOT_READY");
                return null;
            }
            try {
                // 1. Resolve location from nza.c() with safe fallback (never 0.0, 0.0)
                Object oca = nzaGetLocationMethod.invoke(nzaInstance);
                double lat = Double.NaN;
                double lon = Double.NaN;
                Object userLocationProto = null;
                String locSource = "none";

                if (oca != null) {
                    double candLat = ocaLatField.getDouble(oca);
                    double candLon = ocaLonField.getDouble(oca);
                    if (isUsableLocation(candLat, candLon)) {
                        lat = candLat;
                        lon = candLon;
                        lastKnownLat = candLat;
                        lastKnownLon = candLon;
                        userLocationProto = ocaToProtoMethod.invoke(oca);
                        locSource = "nza_gps";
                    }
                }
                logDiag("diag1 nza.c() present=" + (oca != null) + " source=" + locSource);

                if (!isUsableLocation(lat, lon)) {
                    if (isUsableLocation(lastKnownLat, lastKnownLon)) {
                        lat = lastKnownLat;
                        lon = lastKnownLon;
                        locSource = "cached_gps";
                    } else if (fallbackLocation != null
                            && isUsableLocation(fallbackLocation.lat, fallbackLocation.lon)) {
                        lat = fallbackLocation.lat;
                        lon = fallbackLocation.lon;
                        locSource = "active_dest";
                    } else {
                        logDiag("diag1 no usable location -> NOT_READY");
                        emitError(v1Callback, richCallback, "NOT_READY");
                        return null;
                    }
                    logDiag("diag1 fallback source=" + locSource);
                }

                // 2. Build afok (viewport center: c=lon, d=lat, e=altitude)
                Object afokBuilder = protoNewBuilderMethod.invoke(afokDefault);
                builderEnsureMutable.invoke(afokBuilder);
                Object afokInst = builderInstanceField.get(afokBuilder);
                afokLonField.setDouble(afokInst, lon);
                afokLatField.setDouble(afokInst, lat);
                afokAltField.setDouble(afokInst, DEFAULT_VIEWPORT_ALTITUDE_M);
                afokBitmaskField.setInt(afokInst, afokBitmaskField.getInt(afokInst) | 7);
                Object afok = builderBuild.invoke(afokBuilder);

                // 3. Build afoj (viewport: c=afok, d=afom.a, e=afon.a, f=30.0f)
                Object afojBuilder = protoNewBuilderMethod.invoke(afojDefault);
                builderEnsureMutable.invoke(afojBuilder);
                Object afojInst = builderInstanceField.get(afojBuilder);
                afojCenterField.set(afojInst, afok);
                afojTiltField.set(afojInst, afomDefault);
                afojScreenField.set(afojInst, afonDefault);
                afojFovField.setFloat(afojInst, DEFAULT_VIEWPORT_FOV);
                afojBitmaskField.setInt(afojInst, afojBitmaskField.getInt(afojInst) | 15);
                Object afoj = builderBuild.invoke(afojBuilder);

                // 4. Build aiue (search options: jbq.m().cX(), f=afft.t(), b |= 1)
                Object baseAiue = jbqBuildAiueMethod.invoke(jbqInstance);
                Object aiueBuilder = protoToBuilderMethod.invoke(baseAiue);
                builderEnsureMutable.invoke(aiueBuilder);
                Object aiueInst = builderInstanceField.get(aiueBuilder);
                Object airk = afftGetAirkMethod.invoke(null);
                aiueFieldF.set(aiueInst, airk);
                aiueBitmaskField.setInt(aiueInst, aiueBitmaskField.getInt(aiueInst) | 1);
                Object aiue = builderBuild.invoke(aiueBuilder);

                // 5. Build algy (SearchRequest) + optional Path A++ SAR (algy.q = aius)
                Object algyBuilder = protoNewBuilderMethod.invoke(algyDefault);
                builderEnsureMutable.invoke(algyBuilder);
                Object algyInst = builderInstanceField.get(algyBuilder);
                int algyMask = algyBitmaskField.getInt(algyInst);
                algyQueryField.set(algyInst, query);
                algyMask |= 1;
                algyViewportField.set(algyInst, afoj);
                algyMask |= 2;
                algyLimitField.setInt(algyInst, limit);
                algyMask |= 16;
                if (userLocationProto != null) {
                    algyUserLocField.set(algyInst, userLocationProto);
                    algyMask |= 2048;
                }
                algyOptionsField.set(algyInst, aiue);
                algyMask |= 33554432;

                if (alongRoute) {
                    Object aius = sarReady && activeCarNavUiState != null
                            ? tryBuildSarProto(activeCarNavUiState, oca) : null;
                    if (aius == null || algySarField == null) {
                        emitError(v1Callback, richCallback, "ROUTE_CONTEXT_UNAVAILABLE");
                        return null;
                    }
                    algySarField.set(algyInst, aius);
                    algyMask |= 1073741824;
                }

                algyBitmaskField.setInt(algyInst, algyMask);
                Object algy = builderBuild.invoke(algyBuilder);

                // 6. Build fof, no, and qfu
                Object fof = fofCtor.newInstance();
                Object aoaqProxy = Proxy.newProxyInstance(
                        aoaqInterface.getClassLoader(),
                        new Class<?>[]{aoaqInterface},
                        (proxy, method, args) -> {
                            if ("b".equals(method.getName()) && (args == null || args.length == 0)) {
                                return abfrAbsent;
                            }
                            return handleObjectMethod(proxy, method, args);
                        }
                );
                Object noObj = noCtor.newInstance(aoaqProxy, null);
                final Object qfu = qfuCtor.newInstance(Boolean.FALSE, noObj, algy, fof, null, null);

                // 7. Attach qft Proxy callback
                Object qftProxy = Proxy.newProxyInstance(
                        qftInterface.getClassLoader(),
                        new Class<?>[]{qftInterface},
                        new QftHandler(limit, lat, lon, v1Callback, richCallback)
                );
                qfuCallbackField.set(qfu, qftProxy);

                // 8. Dispatch via dedicated qgc.e(qfu)
                qgcExecuteMethod.invoke(qgcInstance, qfu);

                return () -> {
                    try {
                        qgcCancelMethod.invoke(qgcInstance, qfu);
                    } catch (Throwable t) {
                        logDiag("qgc.a(qfu) failed: " + t.getClass().getSimpleName());
                    }
                };
            } catch (Throwable t) {
                logDiag("execute failed: " + t.getClass().getSimpleName());
                emitError(v1Callback, richCallback, "ERROR");
                return null;
            }
        }

        private Object tryBuildSarProto(Object jdb, Object fallbackOca) {
            try {
                Object wvn = resolveField(jdb.getClass(), BridgeSymbols.get("jdb.navSession", "m")).get(jdb);
                if (wvn == null) return null;
                boolean rerouting = resolveField(wvn.getClass(), "g").getBoolean(wvn);
                if (rerouting) return null;
                Object wjl = resolveMethod(wvn.getClass(), "d").invoke(wvn);
                if (wjl == null) return null;
                Object navOca = resolveField(wvn.getClass(), "a").get(wvn);
                Object effectiveOca = navOca != null ? navOca : fallbackOca;
                if (effectiveOca == null) return null;

                Object aiyw = pgbBuildAiywMethod.invoke(null, wjl);
                if (aiyw == null) return null;
                Object aiur = pgbBuildAiurMethod.invoke(null, wjl, effectiveOca, Boolean.FALSE, aiyw, null);
                if (aiur == null) return null;

                Object aiusBuilder = protoNewBuilderMethod.invoke(aiusDefault);
                builderEnsureMutable.invoke(aiusBuilder);
                Object aiusInst = builderInstanceField.get(aiusBuilder);
                aiusFlagEField.setBoolean(aiusInst, false);
                aiusOneofObjField.set(aiusInst, aiur);
                aiusOneofCaseField.setInt(aiusInst, 2);
                aiusFieldH.setInt(aiusInst, 1);
                aiusFlagIField.setBoolean(aiusInst, true);
                aiusBitmaskField.setInt(aiusInst, aiusBitmaskField.getInt(aiusInst) | 1 | 8 | 16);
                return builderBuild.invoke(aiusBuilder);
            } catch (Throwable t) {
                logDiag("tryBuildSarProto skipped: " + t.getClass().getSimpleName());
                return null;
            }
        }

        private static void emitError(Callback v1, RichCallback rich, String status) {
            if (v1 != null) v1.onResults(status, Collections.emptyList());
            if (rich != null) rich.onResults(status, Collections.emptyList());
        }

        private final class QftHandler implements InvocationHandler {
            private final int limit;
            private final double refLat;
            private final double refLon;
            private final Callback v1Callback;
            private final RichCallback richCallback;

            QftHandler(int limit, double refLat, double refLon, Callback v1Callback, RichCallback richCallback) {
                this.limit = limit;
                this.refLat = refLat;
                this.refLon = refLon;
                this.v1Callback = v1Callback;
                this.richCallback = richCallback;
            }

            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                if ("a".equals(name)) {
                    logDiag("diag3 qft.a(cancelled) thread=" + currentThreadTag());
                    if (v1Callback != null) v1Callback.onCancelled();
                    if (richCallback != null) richCallback.onCancelled();
                    return null;
                }
                if ("b".equals(name)) {
                    handleSuccess(args != null && args.length > 0 ? args[0] : null);
                    return null;
                }
                if ("c".equals(name)) {
                    Object amce = args != null && args.length > 1 ? args[1] : null;
                    String errCode = describeStatusSafely(amce);
                    logDiag("diag2/3 qft.c(error) status=" + errCode + " thread=" + currentThreadTag());
                    emitError(v1Callback, richCallback, "ERROR");
                    return null;
                }
                return handleObjectMethod(proxy, method, args);
            }

            private void handleSuccess(Object qfu) {
                try {
                    Object qfw = qfu != null ? qfuResponseField.get(qfu) : null;
                    if (qfw == null) {
                        logDiag("diag2/3 qft.b qfw=null thread=" + currentThreadTag());
                        emitError(v1Callback, richCallback, "NO_MATCH");
                        return;
                    }
                    boolean isFinal = Boolean.TRUE.equals(qfwIsFinalMethod.invoke(qfw));
                    if (!isFinal) {
                        logDiag("diag3 qft.b intermediate frame ignored thread=" + currentThreadTag());
                        return;
                    }
                    int rawCount = ((Integer) qfwCountMethod.invoke(qfw)).intValue();
                    if (richCallback != null) {
                        List<BridgeStateStore.SearchUiItem> rich = extractRichSearchResults(
                                qfw, rawCount, limit, refLat, refLon,
                                qfwGetItemMethod, qgaIsAdMethod, qgaGetPlaceMethod,
                                fnvGetLatLngMethod, fnvNameQMethod, fnvNameGMethod, fnvNameRMethod,
                                uhgLatField, uhgLonField
                        );
                        String status = rich.isEmpty() ? "NO_MATCH" : "OK";
                        logDiag("diag2/3 qft.b(rich) final=true raw=" + rawCount + " out=" + rich.size()
                                + " status=" + status);
                        richCallback.onResults(status, rich);
                    } else if (v1Callback != null) {
                        List<GlMapBridgeService.PlacePoint> results = extractSearchResults(
                                qfw, rawCount, limit,
                                qfwGetItemMethod, qgaIsAdMethod, qgaGetPlaceMethod,
                                fnvGetLatLngMethod, fnvNameQMethod, fnvNameGMethod, fnvNameRMethod,
                                uhgLatField, uhgLonField
                        );
                        String status = results.isEmpty() ? "NO_MATCH" : "OK";
                        logDiag("diag2/3 qft.b final=true raw=" + rawCount + " out=" + results.size()
                                + " status=" + status + " thread=" + currentThreadTag());
                        v1Callback.onResults(status, results);
                    }
                } catch (Throwable t) {
                    logDiag("diag2/3 qft.b parse error=" + t.getClass().getSimpleName()
                            + " thread=" + currentThreadTag());
                    emitError(v1Callback, richCallback, "ERROR");
                }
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
                    Method getAlnf = resolveMethod(app.getClass(), BridgeSymbols.get("app.getAlnf", "l"));
                    Object alnf = getAlnf.invoke(app);
                    Method getFkt = resolveMethod(alnf.getClass(), BridgeSymbols.get("alnf.getFkt", "kZ"));
                    Object fkt = getFkt.invoke(alnf);
                    Class<?> fktClass = fkt.getClass();

                    Object fkx = resolveField(fktClass, "a").get(fkt);
                    Class<?> fkxClass = fkx.getClass();

                    Object pApp = resolveField(fktClass, "c").get(fkt);
                    Object pQjh = resolveField(fktClass, "N").get(fkt);
                    Object pD = resolveField(fktClass, "d").get(fkt);
                    Object pAS = resolveField(fktClass, "aS").get(fkt);
                    Object pRlz = resolveField(fktClass, "e").get(fkt);
                    Object pRvt = resolveField(fktClass, "bt").get(fkt);
                    Object pRyd = resolveField(fktClass, "T").get(fkt);
                    Object pAddo = resolveField(fktClass, "af").get(fkt);
                    Object pNza = resolveField(fktClass, BridgeSymbols.get("fkt.nza", "ik")).get(fkt);
                    Object pAB = resolveField(fktClass, "aB").get(fkt);
                    Object pSo = resolveField(fktClass, "so").get(fkt);
                    Object pFC = resolveField(fktClass, "fC").get(fkt);
                    Object pK = resolveField(fktClass, "k").get(fkt);
                    Object pJR = resolveField(fktClass, "jR").get(fkt);
                    Object pV = resolveField(fktClass, "V").get(fkt);
                    Object pBo = resolveField(fktClass, "bo").get(fkt);
                    Object pAx = resolveField(fktClass, "ax").get(fkt);
                    Object pAi = resolveField(fktClass, "Ai").get(fkt);
                    Object pFkxF = resolveField(fkxClass, "f").get(fkx);
                    Object pFkxG = resolveField(fkxClass, "g").get(fkx);

                    Class<?> aloeClass = cl.loadClass("aloe");
                    aoaqInterface = cl.loadClass(BridgeSymbols.get("aoaq.class", "aoaq"));
                    Method providerGet = aoaqInterface.getMethod(BridgeSymbols.get("aoaq.get", "b"));

                    Object appObj = providerGet.invoke(pApp);
                    Object qjhObj = providerGet.invoke(pQjh);
                    Object dObj = providerGet.invoke(pD);
                    Object aSObj = providerGet.invoke(pAS);
                    Object rlzObj = providerGet.invoke(pRlz);
                    Object rvtObj = providerGet.invoke(pRvt);
                    Object rydObj = providerGet.invoke(pRyd);
                    Object addoObj = providerGet.invoke(pAddo);
                    nzaInstance = providerGet.invoke(pNza);

                    Class<?> alofClass = cl.loadClass("alof");
                    Constructor<?> alofCtor = alofClass.getDeclaredConstructor(aloeClass);
                    alofCtor.setAccessible(true);

                    Class<?> yhvClass = cl.loadClass("yhv");
                    Constructor<?> yhvCtor = yhvClass.getDeclaredConstructor(
                            aoaqInterface, aoaqInterface, aoaqInterface, aoaqInterface, aoaqInterface,
                            aoaqInterface, aoaqInterface, aoaqInterface, aoaqInterface, aoaqInterface,
                            aoaqInterface
                    );
                    yhvCtor.setAccessible(true);
                    Object yhvObj = yhvCtor.newInstance(
                            pAB, pFkxF, pFkxG, pSo, pFC, pRvt, pK,
                            alofCtor.newInstance(pJR),
                            alofCtor.newInstance(pV),
                            alofCtor.newInstance(pBo),
                            alofCtor.newInstance(pAx)
                    );

                    Class<?> adpcClass = cl.loadClass("adpc");
                    Constructor<?> adpcCtor = adpcClass.getDeclaredConstructor(
                            aoaqInterface, aoaqInterface, aoaqInterface, aoaqInterface, aoaqInterface,
                            byte[].class, byte[].class
                    );
                    adpcCtor.setAccessible(true);
                    Object adpcObj = adpcCtor.newInstance(pAB, pFkxF, pSo, pRvt, pK, null, null);

                    Class<?> alocClass = cl.loadClass("aloc");
                    Method alocWrap = alocClass.getDeclaredMethod("a", aloeClass);
                    alocWrap.setAccessible(true);
                    Object almfObj = alocWrap.invoke(null, pAi);

                    Class<?> qgcClass = cl.loadClass("qgc");
                    Class<?> qjhClass = cl.loadClass("qjh");
                    Class<?> rlzClass = cl.loadClass("rlz");
                    Class<?> rvtClass = cl.loadClass("rvt");
                    Class<?> rydClass = cl.loadClass("ryd");
                    Class<?> addoClass = cl.loadClass("addo");
                    Class<?> almfClass = cl.loadClass("almf");
                    Constructor<?> qgcCtor = qgcClass.getDeclaredConstructor(
                            Application.class, qjhClass, rlzClass, rvtClass, rydClass,
                            yhvClass, adpcClass, addoClass, almfClass
                    );
                    qgcCtor.setAccessible(true);
                    qgcInstance = qgcCtor.newInstance(
                            appObj, qjhObj, rlzObj, rvtObj, rydObj, yhvObj, adpcObj, addoObj, almfObj
                    );

                    Class<?> qfuClass = cl.loadClass("qfu");
                    qgcExecuteMethod = qgcClass.getMethod("e", qfuClass);
                    qgcCancelMethod = qgcClass.getMethod("a", qfuClass);

                    Class<?> nzaClass = cl.loadClass("nza");
                    nzaGetLocationMethod = nzaClass.getMethod("c");
                    Class<?> ocaClass = cl.loadClass("oca");
                    ocaLatField = resolveField(ocaClass, "c");
                    ocaLonField = resolveField(ocaClass, "d");
                    ocaToProtoMethod = ocaClass.getMethod("lx");

                    Class<?> akbrClass = cl.loadClass("akbr");
                    protoNewBuilderMethod = akbrClass.getMethod("cC");
                    protoToBuilderMethod = akbrClass.getMethod("cX");
                    Class<?> akblClass = cl.loadClass("akbl");
                    builderEnsureMutable = akblClass.getMethod("bI");
                    builderBuild = akblClass.getMethod("bG");
                    builderInstanceField = resolveField(akblClass, "b");

                    Class<?> afokClass = cl.loadClass("afok");
                    afokDefault = resolveField(afokClass, "a").get(null);
                    afokBitmaskField = resolveField(afokClass, "b");
                    afokLonField = resolveField(afokClass, "c");
                    afokLatField = resolveField(afokClass, "d");
                    afokAltField = resolveField(afokClass, "e");

                    Class<?> afojClass = cl.loadClass("afoj");
                    afojDefault = resolveField(afojClass, "a").get(null);
                    afojBitmaskField = resolveField(afojClass, "b");
                    afojCenterField = resolveField(afojClass, "c");
                    afojTiltField = resolveField(afojClass, "d");
                    afojScreenField = resolveField(afojClass, "e");
                    afojFovField = resolveField(afojClass, "f");

                    afomDefault = resolveField(cl.loadClass("afom"), "a").get(null);
                    afonDefault = resolveField(cl.loadClass("afon"), "a").get(null);

                    Class<?> jbqClass = cl.loadClass("jbq");
                    Constructor<?> jbqCtor = jbqClass.getDeclaredConstructor(Object.class, Object.class, Object.class);
                    jbqCtor.setAccessible(true);
                    jbqInstance = jbqCtor.newInstance(qjhObj, dObj, aSObj);
                    jbqBuildAiueMethod = jbqClass.getMethod("m");

                    Class<?> afftClass = cl.loadClass("afft");
                    afftGetAirkMethod = afftClass.getDeclaredMethod("t");
                    afftGetAirkMethod.setAccessible(true);

                    Class<?> aiueClass = cl.loadClass("aiue");
                    aiueBitmaskField = resolveField(aiueClass, "b");
                    aiueFieldF = resolveField(aiueClass, "f");

                    Class<?> algyClass = cl.loadClass("algy");
                    algyDefault = resolveField(algyClass, "a").get(null);
                    algyBitmaskField = resolveField(algyClass, "b");
                    algyQueryField = resolveField(algyClass, "d");
                    algyViewportField = resolveField(algyClass, "e");
                    algyLimitField = resolveField(algyClass, "g");
                    algyUserLocField = resolveField(algyClass, "h");
                    algyOptionsField = resolveField(algyClass, "n");
                    try {
                        algySarField = resolveField(algyClass, "q");
                    } catch (Throwable ignored) {
                        algySarField = null;
                    }

                    initSarHandles(cl, ocaClass);

                    Class<?> fofClass = cl.loadClass("fof");
                    fofCtor = fofClass.getDeclaredConstructor();
                    fofCtor.setAccessible(true);

                    abfrAbsent = resolveField(cl.loadClass("abfr"), "a").get(null);

                    Class<?> noClass = cl.loadClass("no");
                    noCtor = noClass.getDeclaredConstructor(aoaqInterface, byte[].class);
                    noCtor.setAccessible(true);

                    Class<?> obwClass = cl.loadClass("obw");
                    Class<?> abpyClass = cl.loadClass("abpy");
                    qfuCtor = qfuClass.getDeclaredConstructor(
                            boolean.class, noClass, algyClass, fofClass, obwClass, abpyClass
                    );
                    qfuCtor.setAccessible(true);
                    qfuCallbackField = resolveField(qfuClass, "f");
                    qfuResponseField = resolveField(qfuClass, "e");

                    qftInterface = cl.loadClass("qft");
                    Class<?> qfwClass = cl.loadClass("qfw");
                    qfwIsFinalMethod = qfwClass.getMethod("m");
                    qfwCountMethod = qfwClass.getMethod("d");
                    qfwGetItemMethod = qfwClass.getMethod("g", int.class);

                    Class<?> qgaClass = cl.loadClass("qga");
                    qgaIsAdMethod = qgaClass.getMethod("a");
                    qgaGetPlaceMethod = qgaClass.getMethod("b");

                    Class<?> fnvClass = cl.loadClass("fnv");
                    fnvGetLatLngMethod = fnvClass.getMethod("j");
                    fnvNameQMethod = fnvClass.getMethod("Q", boolean.class);
                    fnvNameGMethod = fnvClass.getMethod("G");
                    fnvNameRMethod = fnvClass.getMethod("R");

                    Class<?> uhgClass = cl.loadClass("uhg");
                    uhgLatField = resolveField(uhgClass, "a");
                    uhgLonField = resolveField(uhgClass, "b");

                    initialized = true;
                    logDiag("Path A++ search engine initialized (sarReady=" + sarReady + ")");
                    return true;
                } catch (Throwable t) {
                    initFailed = true;
                    logDiag("Path A++ init failed: " + t.getClass().getSimpleName());
                    return false;
                }
            }
        }

        private void initSarHandles(ClassLoader cl, Class<?> ocaClass) {
            try {
                Class<?> pgbClass = cl.loadClass("pgb");
                Class<?> wjlClass = cl.loadClass("wjl");
                Class<?> aiywClass = cl.loadClass("aiyw");
                Class<?> pvnClass = cl.loadClass("pvn");
                pgbBuildAiywMethod = pgbClass.getMethod("I", wjlClass);
                pgbBuildAiurMethod = pgbClass.getMethod("L", wjlClass, ocaClass, boolean.class, aiywClass, pvnClass);

                Class<?> aiusClass = cl.loadClass("aius");
                aiusDefault = resolveField(aiusClass, "a").get(null);
                aiusBitmaskField = resolveField(aiusClass, "b");
                aiusOneofCaseField = resolveField(aiusClass, "c");
                aiusOneofObjField = resolveField(aiusClass, "d");
                aiusFlagEField = resolveField(aiusClass, "e");
                aiusFieldH = resolveField(aiusClass, "h");
                aiusFlagIField = resolveField(aiusClass, "i");
                sarReady = (algySarField != null);
            } catch (Throwable ignored) {
                sarReady = false;
            }
        }
    }

    static List<GlMapBridgeService.PlacePoint> extractSearchResults(
            Object qfw,
            int rawCount,
            int limit,
            Method qfwGetItemMethod,
            Method qgaIsAdMethod,
            Method qgaGetPlaceMethod,
            Method fnvGetLatLngMethod,
            Method fnvNameQMethod,
            Method fnvNameGMethod,
            Method fnvNameRMethod,
            Field uhgLatField,
            Field uhgLonField
    ) {
        if (qfw == null || rawCount <= 0 || limit <= 0) {
            return Collections.emptyList();
        }
        List<GlMapBridgeService.PlacePoint> out = new ArrayList<>(Math.min(rawCount, limit));
        for (int i = 0; i < rawCount && out.size() < limit; i++) {
            try {
                Object qga = qfwGetItemMethod.invoke(qfw, i);
                if (qga == null) continue;
                if (Boolean.TRUE.equals(qgaIsAdMethod.invoke(qga))) {
                    continue;
                }
                Object fnv = qgaGetPlaceMethod.invoke(qga);
                if (fnv == null) continue;
                Object uhg = fnvGetLatLngMethod.invoke(fnv);
                if (uhg == null) continue;
                double lat = uhgLatField.getDouble(uhg);
                double lon = uhgLonField.getDouble(uhg);
                if (!GlMapBridgeService.isValidWgs84(lat, lon)) continue;

                String name = extractPlaceName(fnv, fnvNameQMethod, fnvNameGMethod, fnvNameRMethod);
                out.add(new GlMapBridgeService.PlacePoint(name, lat, lon));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    static List<BridgeStateStore.SearchUiItem> extractRichSearchResults(
            Object qfw,
            int rawCount,
            int limit,
            double refLat,
            double refLon,
            Method qfwGetItemMethod,
            Method qgaIsAdMethod,
            Method qgaGetPlaceMethod,
            Method fnvGetLatLngMethod,
            Method fnvNameQMethod,
            Method fnvNameGMethod,
            Method fnvNameRMethod,
            Field uhgLatField,
            Field uhgLonField
    ) {
        if (qfw == null || rawCount <= 0 || limit <= 0) {
            return Collections.emptyList();
        }
        int cap = Math.min(limit, BridgeStateStore.MAX_SEARCH_UI_ITEMS);
        List<BridgeStateStore.SearchUiItem> out = new ArrayList<>(Math.min(rawCount, cap));
        for (int i = 0; i < rawCount && out.size() < cap; i++) {
            try {
                Object qga = qfwGetItemMethod.invoke(qfw, i);
                if (qga == null) continue;
                if (Boolean.TRUE.equals(qgaIsAdMethod.invoke(qga))) {
                    continue;
                }
                Object fnv = qgaGetPlaceMethod.invoke(qga);
                if (fnv == null) continue;
                Object uhg = fnvGetLatLngMethod.invoke(fnv);
                if (uhg == null) continue;
                double lat = uhgLatField.getDouble(uhg);
                double lon = uhgLonField.getDouble(uhg);
                if (!GlMapBridgeService.isValidWgs84(lat, lon)) continue;

                String name = extractPlaceName(fnv, fnvNameQMethod, fnvNameGMethod, fnvNameRMethod);
                int distanceM = isUsableLocation(refLat, refLon)
                        ? (int) Math.round(PolylineUtils.haversineMeters(refLat, refLon, lat, lon))
                        : -1;
                out.add(MapsRuntimeBridge.buildSearchUiItemFromFnv(fnv, name, "", lat, lon, distanceM, -1));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static String extractPlaceName(
            Object fnv,
            Method nameQ,
            Method nameG,
            Method nameR
    ) {
        String s = safeTrimmedCall(nameQ, fnv, Boolean.TRUE);
        if (!s.isEmpty()) return s;
        s = safeTrimmedCall(nameG, fnv);
        if (!s.isEmpty()) return s;
        return safeTrimmedCall(nameR, fnv);
    }

    private static String safeTrimmedCall(Method method, Object target, Object... args) {
        try {
            Object val = method.invoke(target, args);
            return val instanceof String ? ((String) val).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    static boolean isUsableLocation(double lat, double lon) {
        return GlMapBridgeService.isValidWgs84(lat, lon)
                && !(Double.compare(lat, 0.0d) == 0 && Double.compare(lon, 0.0d) == 0);
    }

    static String describeStatusSafely(Object amce) {
        if (amce == null) return "null";
        if (amce instanceof Enum<?>) {
            Enum<?> e = (Enum<?>) amce;
            return e.name() + "#" + e.ordinal();
        }
        return amce.getClass().getSimpleName();
    }

    private static Object handleObjectMethod(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        if ("toString".equals(name)) return proxy.getClass().getName();
        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
        if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
        return null;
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

    private static String currentThreadTag() {
        Thread t = Thread.currentThread();
        boolean isMain = false;
        try {
            Looper main = Looper.getMainLooper();
            isMain = main != null && main.getThread() == t;
        } catch (Throwable ignored) {
        }
        return t.getName() + "(main=" + isMain + ")";
    }

    private static void logDiag(String message) {
        try {
            Log.d(TAG, message);
        } catch (Throwable ignored) {
        }
    }
}
