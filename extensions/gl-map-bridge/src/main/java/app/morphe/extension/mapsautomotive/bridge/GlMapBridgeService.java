package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;

import com.gl.mapbridge.IGlMapBridgeCallback;
import com.gl.mapbridge.IGlMapBridgeService;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GL Launcher Binder v1 endpoint.
 * - routeSync: enabled, fed by CarNavUiState (jdb) constructor hook.
 * - searchNearby: enabled, executed via standalone Path A qgc engine from Dagger singleton fkt.
 * - avoidTolls: enabled, persisted via ndt.c(Map) and recalculated via qxo.c(mvp.c(EnumMap)) on Main Thread.
 * - searchAlongRoute / addWaypoint: disabled until Phase 2 hooks are added.
 */
public final class GlMapBridgeService extends Service {
    private static final int VERSION = 1;
    private static final String LAUNCHER_PACKAGE = "com.gl.launcher";
    // Verified against the GL Launcher v1.2.3.2 release APK. Development signers are excluded.
    private static final String LAUNCHER_SHA256 =
            "219ca207f340b2ef2081deaca6231a83953f204e8ffb5addc991eee3e09b6ecc";
    private static final long PROCESS_EPOCH = new SecureRandom().nextLong() >>> 1 | 1L;

    private static final String[] EMPTY_STRINGS = new String[0];
    private static final double[] EMPTY_DOUBLES = new double[0];

    private static final Object STATE_LOCK = new Object();
    private static final AtomicLong SEQUENCE_GEN = new AtomicLong(0L);
    private static volatile DestinationSnapshot currentDestination;
    private static Session activeSession;
    private static ActiveSearch activeSearch;

    private static volatile MapsSearchEngine.Backend searchBackend = new MapsSearchEngine.ReflectionBackend();
    private static volatile MapsRouteOptionsController.Backend routeOptionsBackend =
            new MapsRouteOptionsController.ReflectionBackend();
    private static volatile long searchTimeoutMs = 12_000L;

    private static final ExecutorService DISPATCH_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "GlMapBridgeDispatch");
        t.setDaemon(true);
        return t;
    });

    private static final ScheduledExecutorService SEARCH_EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "GlMapBridgeSearch");
        t.setDaemon(true);
        return t;
    });

    // Cached reflection handles for CarNavUiState (jdb), RouteDescription (nbm), WaypointInfo (ikq), LatLng (uhg).
    // Verified at patch time by GlMapBridgeOverlayPatch against 26.10.120003.E.
    private static volatile Field jdbDestinationsField;
    private static volatile Field jdbNavStateField;
    private static volatile Field jdbRouteDescField;
    private static volatile Field jdbIsReroutingField;
    private static volatile Field nbmRouteIdField;
    private static volatile Field ikqTitleField;
    private static volatile Field ikqSubtitleField;
    private static volatile Field ikqQueryField;
    private static volatile Method ikqLatLngMethod;
    private static volatile Field uhgLatField;
    private static volatile Field uhgLonField;

    static final class PlacePoint {
        final String name;
        final double lat;
        final double lon;

        PlacePoint(String name, double lat, double lon) {
            this.name = name != null ? name : "";
            this.lat = lat;
            this.lon = lon;
        }
    }

    static final class DestinationSnapshot {
        final String routeId;
        final long sequence;
        final String status;
        final String destName;
        final double destLat;
        final double destLon;
        final String[] wpNames;
        final double[] wpLats;
        final double[] wpLons;

        DestinationSnapshot(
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
            this.routeId = routeId != null ? routeId : "";
            this.sequence = sequence;
            this.status = status;
            this.destName = destName != null ? destName : "";
            this.destLat = destLat;
            this.destLon = destLon;
            this.wpNames = wpNames != null ? wpNames : EMPTY_STRINGS;
            this.wpLats = wpLats != null ? wpLats : EMPTY_DOUBLES;
            this.wpLons = wpLons != null ? wpLons : EMPTY_DOUBLES;
        }

        boolean sameContent(DestinationSnapshot other) {
            if (other == null) return false;
            return routeId.equals(other.routeId)
                    && status.equals(other.status)
                    && destName.equals(other.destName)
                    && Double.doubleToLongBits(destLat) == Double.doubleToLongBits(other.destLat)
                    && Double.doubleToLongBits(destLon) == Double.doubleToLongBits(other.destLon)
                    && Arrays.equals(wpNames, other.wpNames)
                    && Arrays.equals(wpLats, other.wpLats)
                    && Arrays.equals(wpLons, other.wpLons);
        }
    }

    private static final class ActiveSearch {
        final Session session;
        final long requestId;
        volatile boolean cancelled;
        volatile boolean completed;
        volatile MapsSearchEngine.SearchHandle handle;
        volatile ScheduledFuture<?> timeoutFuture;

        ActiveSearch(Session session, long requestId) {
            this.session = session;
            this.requestId = requestId;
        }
    }

    static final class Session implements IBinder.DeathRecipient {
        final int uid;
        final String nonce;
        final IGlMapBridgeCallback callback;
        final IBinder binder;

        Session(int uid, String nonce, IGlMapBridgeCallback callback) {
            this.uid = uid;
            this.nonce = nonce;
            this.callback = callback;
            this.binder = callback != null ? callback.asBinder() : null;
        }

        @Override
        public void binderDied() {
            MapsSearchEngine.SearchHandle toCancel = null;
            synchronized (STATE_LOCK) {
                if (activeSession == this) {
                    activeSession = null;
                    toCancel = cancelActiveSearchLocked(null);
                }
            }
            cancelHandleSafely(toCancel);
        }
    }

    /**
     * Hook target invoked at the end of CarNavUiState (jdb) constructor.
     * Never throws so it cannot disrupt Google Maps navigation.
     */
    public static void onCarNavUiState(Object carNavUiState) {
        if (carNavUiState == null) return;
        try {
            Class<?> jdbClass = carNavUiState.getClass();
            Field navStateField = jdbNavStateField;
            if (navStateField == null) {
                navStateField = resolveField(jdbClass, "c");
                jdbNavStateField = navStateField;
            }
            Object navState = navStateField.get(carNavUiState);
            if (navState == null) {
                // Intermediate CarNavUiState before navigationState is computed; ignore.
                return;
            }
            String navStateName = navState.toString();

            Field reroutingField = jdbIsReroutingField;
            if (reroutingField == null) {
                reroutingField = resolveField(jdbClass, "l");
                jdbIsReroutingField = reroutingField;
            }
            boolean isRerouting = reroutingField.getBoolean(carNavUiState);

            Field routeDescField = jdbRouteDescField;
            if (routeDescField == null) {
                routeDescField = resolveField(jdbClass, "e");
                jdbRouteDescField = routeDescField;
            }
            Object routeDesc = routeDescField.get(carNavUiState);
            String routeId = extractRouteId(routeDesc);

            Field destsField = jdbDestinationsField;
            if (destsField == null) {
                destsField = resolveField(jdbClass, "b");
                jdbDestinationsField = destsField;
            }
            Object rawList = destsField.get(carNavUiState);
            List<PlacePoint> places = extractPlaces(rawList);

            publishNavigationState(navStateName, routeId, isRerouting, places);
        } catch (Throwable t) {
            // Never propagate hook errors into Maps; report non-fatal with rate-limit.
            GlMapsCrashReporter.reportNonFatal("routeSync", t);
        }
    }

    static DestinationSnapshot publishNavigationState(
            String navStateName,
            String routeId,
            boolean isRerouting,
            List<PlacePoint> destinations
    ) {
        if (navStateName == null) return null;

        final DestinationSnapshot emitted;
        final Session targetSession;
        synchronized (STATE_LOCK) {
            DestinationSnapshot prev = currentDestination;
            String prevStatus = prev != null ? prev.status : "IDLE";
            String fallbackRouteId = prev != null ? prev.routeId : "";
            String effectiveRouteId = (routeId != null && !routeId.trim().isEmpty())
                    ? routeId.trim()
                    : fallbackRouteId;

            DestinationSnapshot candidate;
            if ("FreeNav".equals(navStateName)) {
                if ("ACTIVE".equals(prevStatus) || "REROUTING".equals(prevStatus)) {
                    candidate = new DestinationSnapshot(
                            fallbackRouteId, 0L, "CANCELLED",
                            "", 0.0, 0.0, EMPTY_STRINGS, EMPTY_DOUBLES, EMPTY_DOUBLES
                    );
                } else {
                    return null;
                }
            } else if ("ReachedDestination".equals(navStateName)) {
                candidate = new DestinationSnapshot(
                        effectiveRouteId, 0L, "ENDED",
                        "", 0.0, 0.0, EMPTY_STRINGS, EMPTY_DOUBLES, EMPTY_DOUBLES
                );
            } else if ("ActiveGuidance".equals(navStateName)
                    || "ApproachingDestination".equals(navStateName)
                    || "PassedDestination".equals(navStateName)
                    || "TooFarAwayFromDestination".equals(navStateName)) {
                if (destinations == null || destinations.isEmpty()) {
                    return null;
                }
                // CarNavUiState.currentDestinations lists [stop1, ..., finalDestination] in route order.
                PlacePoint finalDest = destinations.get(destinations.size() - 1);
                if (finalDest == null || !isValidWgs84(finalDest.lat, finalDest.lon)) {
                    return null;
                }

                List<PlacePoint> validWaypoints = new ArrayList<>();
                for (int i = 0; i < destinations.size() - 1; i++) {
                    PlacePoint wp = destinations.get(i);
                    if (wp != null && isValidWgs84(wp.lat, wp.lon)) {
                        validWaypoints.add(wp);
                    }
                }
                String[] wpNames = new String[validWaypoints.size()];
                double[] wpLats = new double[validWaypoints.size()];
                double[] wpLons = new double[validWaypoints.size()];
                for (int i = 0; i < validWaypoints.size(); i++) {
                    PlacePoint wp = validWaypoints.get(i);
                    wpNames[i] = wp.name;
                    wpLats[i] = wp.lat;
                    wpLons[i] = wp.lon;
                }

                String status = isRerouting ? "REROUTING" : "ACTIVE";
                candidate = new DestinationSnapshot(
                        effectiveRouteId, 0L, status,
                        finalDest.name, finalDest.lat, finalDest.lon,
                        wpNames, wpLats, wpLons
                );
            } else {
                return null;
            }

            if (candidate.sameContent(prev)) {
                return null;
            }

            long seq = SEQUENCE_GEN.incrementAndGet();
            emitted = new DestinationSnapshot(
                    candidate.routeId, seq, candidate.status,
                    candidate.destName, candidate.destLat, candidate.destLon,
                    candidate.wpNames, candidate.wpLats, candidate.wpLons
            );
            currentDestination = emitted;
            targetSession = activeSession;
        }

        GlMapsCrashReporter.recordAction("routeSync");
        if (targetSession != null) {
            dispatchDestinationAsync(targetSession, emitted);
        }
        return emitted;
    }

    static DestinationSnapshot getCurrentDestinationForTest() {
        return currentDestination;
    }

    static void resetStateForTest() {
        MapsSearchEngine.SearchHandle toCancel;
        synchronized (STATE_LOCK) {
            currentDestination = null;
            activeSession = null;
            toCancel = cancelActiveSearchLocked(null);
            SEQUENCE_GEN.set(0L);
        }
        cancelHandleSafely(toCancel);
        searchBackend = new MapsSearchEngine.ReflectionBackend();
        routeOptionsBackend = new MapsRouteOptionsController.ReflectionBackend();
        searchTimeoutMs = 12_000L;
    }

    static void setSearchBackendForTest(MapsSearchEngine.Backend backend, long timeoutMs) {
        searchBackend = backend != null ? backend : new MapsSearchEngine.ReflectionBackend();
        searchTimeoutMs = timeoutMs > 0 ? timeoutMs : 12_000L;
    }

    static void setRouteOptionsBackendForTest(MapsRouteOptionsController.Backend backend) {
        routeOptionsBackend = backend != null ? backend : new MapsRouteOptionsController.ReflectionBackend();
    }

    static boolean setAvoidTollsForSession(Application app, boolean avoidTolls) {
        try {
            return routeOptionsBackend.setAvoidTolls(app, avoidTolls);
        } catch (Throwable t) {
            GlMapsCrashReporter.reportNonFatal("setAvoidTolls", t);
            return false;
        }
    }

    static void startSearchForSession(
            final Application app,
            final Session session,
            final long requestId,
            final int version,
            final String query,
            final int limit
    ) {
        if (session == null || session.callback == null) return;
        String validation = validateSearchRequest(version, requestId, query, limit);
        if (validation != null) {
            dispatchSearchResultAsync(session, requestId, validation, Collections.emptyList(), limit);
            return;
        }

        final String trimmedQuery = query.trim();
        final ActiveSearch task = new ActiveSearch(session, requestId);
        final MapsSearchEngine.SearchHandle previousHandle;
        final PlacePoint fallbackLocation;

        synchronized (STATE_LOCK) {
            previousHandle = cancelActiveSearchLocked(null);
            activeSearch = task;
            DestinationSnapshot snap = currentDestination;
            if (snap != null
                    && ("ACTIVE".equals(snap.status) || "REROUTING".equals(snap.status))
                    && MapsSearchEngine.isUsableLocation(snap.destLat, snap.destLon)) {
                fallbackLocation = new PlacePoint(snap.destName, snap.destLat, snap.destLon);
            } else {
                fallbackLocation = null;
            }
        }
        cancelHandleSafely(previousHandle);

        task.timeoutFuture = SEARCH_EXECUTOR.schedule(() -> {
            MapsSearchEngine.SearchHandle timedOutHandle = null;
            boolean emitTimeout = false;
            synchronized (STATE_LOCK) {
                if (activeSearch == task && !task.completed && !task.cancelled) {
                    task.completed = true;
                    activeSearch = null;
                    timedOutHandle = task.handle;
                    emitTimeout = true;
                }
            }
            cancelHandleSafely(timedOutHandle);
            if (emitTimeout) {
                dispatchSearchResultAsync(session, requestId, "ERROR", Collections.emptyList(), limit);
            }
        }, searchTimeoutMs, TimeUnit.MILLISECONDS);

        SEARCH_EXECUTOR.execute(() -> {
            if (task.cancelled || task.completed) {
                return;
            }
            try {
                MapsSearchEngine.Callback cb = new MapsSearchEngine.Callback() {
                    @Override
                    public void onResults(String status, List<PlacePoint> results) {
                        boolean shouldEmit = false;
                        ScheduledFuture<?> timeout = null;
                        synchronized (STATE_LOCK) {
                            if (activeSearch == task && !task.completed && !task.cancelled) {
                                task.completed = true;
                                activeSearch = null;
                                timeout = task.timeoutFuture;
                                shouldEmit = true;
                            }
                        }
                        if (timeout != null) {
                            timeout.cancel(false);
                        }
                        if (shouldEmit) {
                            dispatchSearchResultAsync(session, requestId, status, results, limit);
                        }
                    }

                    @Override
                    public void onCancelled() {
                        ScheduledFuture<?> timeout = null;
                        synchronized (STATE_LOCK) {
                            if (activeSearch == task) {
                                task.cancelled = true;
                                activeSearch = null;
                                timeout = task.timeoutFuture;
                            }
                        }
                        if (timeout != null) {
                            timeout.cancel(false);
                        }
                    }
                };

                MapsSearchEngine.SearchHandle handle = searchBackend.execute(
                        app, trimmedQuery, limit, fallbackLocation, cb
                );
                task.handle = handle;
                if (task.cancelled && handle != null) {
                    cancelHandleSafely(handle);
                }
            } catch (Throwable t) {
                GlMapsCrashReporter.reportNonFatal("searchPlaces", t);
                boolean shouldEmit = false;
                ScheduledFuture<?> timeout = null;
                synchronized (STATE_LOCK) {
                    if (activeSearch == task && !task.completed && !task.cancelled) {
                        task.completed = true;
                        activeSearch = null;
                        timeout = task.timeoutFuture;
                        shouldEmit = true;
                    }
                }
                if (timeout != null) {
                    timeout.cancel(false);
                }
                if (shouldEmit) {
                    dispatchSearchResultAsync(session, requestId, "ERROR", Collections.emptyList(), limit);
                }
            }
        });
    }

    static boolean cancelSearchForSession(Session session, long requestId) {
        MapsSearchEngine.SearchHandle toCancel;
        synchronized (STATE_LOCK) {
            if (activeSearch == null
                    || activeSearch.session != session
                    || activeSearch.requestId != requestId) {
                return false;
            }
            toCancel = cancelActiveSearchLocked(requestId);
        }
        cancelHandleSafely(toCancel);
        return true;
    }

    private static MapsSearchEngine.SearchHandle cancelActiveSearchLocked(Long onlyIfRequestId) {
        ActiveSearch cur = activeSearch;
        if (cur == null) return null;
        if (onlyIfRequestId != null && cur.requestId != onlyIfRequestId.longValue()) {
            return null;
        }
        cur.cancelled = true;
        activeSearch = null;
        if (cur.timeoutFuture != null) {
            cur.timeoutFuture.cancel(false);
        }
        return cur.handle;
    }

    private static void cancelHandleSafely(MapsSearchEngine.SearchHandle handle) {
        if (handle == null) return;
        try {
            handle.cancel();
        } catch (Throwable ignored) {
        }
    }

    private static void dispatchSearchResultAsync(
            final Session session,
            final long requestId,
            final String rawStatus,
            final List<PlacePoint> rawResults,
            final int limit
    ) {
        final String status;
        final String[] names;
        final double[] lats;
        final double[] lons;

        if ("OK".equals(rawStatus) && rawResults != null && !rawResults.isEmpty()) {
            int max = Math.max(1, Math.min(limit, 5));
            List<PlacePoint> valid = new ArrayList<>(Math.min(rawResults.size(), max));
            for (PlacePoint p : rawResults) {
                if (valid.size() >= max) break;
                if (p != null && isValidWgs84(p.lat, p.lon)) {
                    valid.add(p);
                }
            }
            if (valid.isEmpty()) {
                status = "NO_MATCH";
                names = EMPTY_STRINGS;
                lats = EMPTY_DOUBLES;
                lons = EMPTY_DOUBLES;
            } else {
                status = "OK";
                names = new String[valid.size()];
                lats = new double[valid.size()];
                lons = new double[valid.size()];
                for (int i = 0; i < valid.size(); i++) {
                    PlacePoint p = valid.get(i);
                    names[i] = p.name;
                    lats[i] = p.lat;
                    lons[i] = p.lon;
                }
            }
        } else {
            status = rawStatus != null ? rawStatus : "ERROR";
            names = EMPTY_STRINGS;
            lats = EMPTY_DOUBLES;
            lons = EMPTY_DOUBLES;
        }

        DISPATCH_EXECUTOR.execute(() -> {
            try {
                session.callback.onSearchResult(
                        VERSION,
                        session.nonce,
                        requestId,
                        status,
                        names,
                        lats,
                        lons
                );
            } catch (Throwable ignored) {
                // Dead binder or client error; DeathRecipient cleans up activeSession.
            }
        });
    }

    private static void dispatchDestinationAsync(final Session session, final DestinationSnapshot snap) {
        DISPATCH_EXECUTOR.execute(() -> {
            try {
                session.callback.onDestinationChanged(
                        VERSION,
                        session.nonce,
                        PROCESS_EPOCH,
                        snap.routeId,
                        snap.sequence,
                        snap.status,
                        snap.destName,
                        snap.destLat,
                        snap.destLon,
                        snap.wpNames,
                        snap.wpLats,
                        snap.wpLons
                );
            } catch (Throwable ignored) {
                // Dead binder or client error; DeathRecipient cleans up activeSession.
            }
        });
    }

    private static String extractRouteId(Object routeDesc) {
        if (routeDesc == null) return "";
        try {
            Field f = nbmRouteIdField;
            if (f == null) {
                f = resolveField(routeDesc.getClass(), "ad");
                nbmRouteIdField = f;
            }
            Object val = f.get(routeDesc);
            return val instanceof String ? ((String) val).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static List<PlacePoint> extractPlaces(Object rawList) {
        if (!(rawList instanceof List)) {
            return Collections.emptyList();
        }
        List<?> items = (List<?>) rawList;
        if (items.isEmpty()) {
            return Collections.emptyList();
        }
        List<PlacePoint> out = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item == null) continue;
            try {
                Class<?> ikqClass = item.getClass();
                Method latLngMethod = ikqLatLngMethod;
                if (latLngMethod == null) {
                    latLngMethod = ikqClass.getMethod("j");
                    latLngMethod.setAccessible(true);
                    ikqLatLngMethod = latLngMethod;
                }
                Object uhg = latLngMethod.invoke(item);
                if (uhg == null) continue;

                Class<?> uhgClass = uhg.getClass();
                Field latF = uhgLatField;
                Field lonF = uhgLonField;
                if (latF == null || lonF == null) {
                    latF = resolveField(uhgClass, "a");
                    lonF = resolveField(uhgClass, "b");
                    uhgLatField = latF;
                    uhgLonField = lonF;
                }
                double lat = latF.getDouble(uhg);
                double lon = lonF.getDouble(uhg);
                if (!isValidWgs84(lat, lon)) continue;

                String name = extractWaypointName(ikqClass, item);
                out.add(new PlacePoint(name, lat, lon));
            } catch (Throwable ignored) {
                // Skip malformed entry safely.
            }
        }
        return out;
    }

    private static String extractWaypointName(Class<?> ikqClass, Object ikq) throws IllegalAccessException, NoSuchFieldException {
        Field titleF = ikqTitleField;
        Field subF = ikqSubtitleField;
        Field queryF = ikqQueryField;
        if (titleF == null || subF == null || queryF == null) {
            titleF = resolveField(ikqClass, "b");
            subF = resolveField(ikqClass, "c");
            queryF = resolveField(ikqClass, "a");
            ikqTitleField = titleF;
            ikqSubtitleField = subF;
            ikqQueryField = queryF;
        }
        String title = asTrimmedString(titleF.get(ikq));
        if (!title.isEmpty()) return title;
        String subtitle = asTrimmedString(subF.get(ikq));
        if (!subtitle.isEmpty()) return subtitle;
        return asTrimmedString(queryF.get(ikq));
    }

    private static String asTrimmedString(Object value) {
        return value instanceof String ? ((String) value).trim() : "";
    }

    private static Field resolveField(Class<?> cls, String name) throws NoSuchFieldException {
        Field field = cls.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    static boolean isValidWgs84(double lat, double lon) {
        return !Double.isNaN(lat) && !Double.isInfinite(lat)
                && !Double.isNaN(lon) && !Double.isInfinite(lon)
                && lat >= -90.0 && lat <= 90.0
                && lon >= -180.0 && lon <= 180.0;
    }

    private final IGlMapBridgeService.Stub endpoint = new IGlMapBridgeService.Stub() {
        @Override
        public Bundle handshake(int clientVersion, String nonce, IGlMapBridgeCallback callback)
                throws RemoteException {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("handshake");
            if (clientVersion != VERSION) return handshakeReply("UNSUPPORTED_VERSION", null);
            if (nonce == null || nonce.isEmpty() || nonce.length() > 128 || callback == null) {
                throw new IllegalArgumentException("Invalid bridge session");
            }
            Session next = new Session(uid, nonce, callback);
            final DestinationSnapshot snapshot;
            final MapsSearchEngine.SearchHandle cancelledSearch;
            synchronized (STATE_LOCK) {
                next.binder.linkToDeath(next, 0);
                cancelledSearch = clearSessionLocked();
                activeSession = next;
                snapshot = currentDestination;
            }
            cancelHandleSafely(cancelledSearch);
            if (snapshot != null) {
                dispatchDestinationAsync(next, snapshot);
            }
            return handshakeReply("OK", snapshot);
        }

        @Override
        public void requestSearch(int version, String nonce, long requestId, String query, int limit) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("searchPlaces");
            Session current;
            synchronized (STATE_LOCK) {
                current = requireSessionLocked(uid, nonce);
            }
            startSearchForSession(getApplication(), current, requestId, version, query, limit);
        }

        @Override
        public void cancelSearch(String nonce, long requestId) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("cancelSearch");
            Session current;
            synchronized (STATE_LOCK) {
                current = requireSessionLocked(uid, nonce);
            }
            cancelSearchForSession(current, requestId);
        }

        @Override
        public void unregisterCallback(String nonce, IGlMapBridgeCallback callback) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("unregisterCallback");
            MapsSearchEngine.SearchHandle cancelledSearch;
            synchronized (STATE_LOCK) {
                Session current = requireSessionLocked(uid, nonce);
                if (callback == null || current.binder != callback.asBinder()) {
                    throw new SecurityException("Bridge callback mismatch");
                }
                cancelledSearch = clearSessionLocked();
            }
            cancelHandleSafely(cancelledSearch);
        }

        @Override
        public boolean setAvoidTolls(String nonce, boolean avoidTolls) {
            int uid = verifyCaller();
            GlMapsCrashReporter.recordAction("setAvoidTolls");
            synchronized (STATE_LOCK) {
                requireSessionLocked(uid, nonce);
            }
            return setAvoidTollsForSession(getApplication(), avoidTolls);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        GlMapsCrashReporter.install(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return endpoint;
    }

    @Override
    public void onDestroy() {
        MapsSearchEngine.SearchHandle cancelledSearch;
        synchronized (STATE_LOCK) {
            cancelledSearch = clearSessionLocked();
        }
        cancelHandleSafely(cancelledSearch);
        super.onDestroy();
    }

    private static Session requireSessionLocked(int uid, String nonce) {
        if (activeSession == null || activeSession.uid != uid || !activeSession.nonce.equals(nonce)) {
            throw new SecurityException("Bridge session mismatch");
        }
        return activeSession;
    }

    private static MapsSearchEngine.SearchHandle clearSessionLocked() {
        if (activeSession != null) {
            try {
                if (activeSession.binder != null) {
                    activeSession.binder.unlinkToDeath(activeSession, 0);
                }
            } catch (Throwable ignored) {
            }
            activeSession = null;
        }
        return cancelActiveSearchLocked(null);
    }

    @SuppressWarnings("deprecation")
    private int verifyCaller() {
        int uid = Binder.getCallingUid();
        PackageManager manager = getPackageManager();
        String[] packages = manager.getPackagesForUid(uid);
        if (packages == null || packages.length != 1 || !LAUNCHER_PACKAGE.equals(packages[0])) {
            throw new SecurityException("Bridge caller package rejected");
        }
        try {
            PackageInfo info = manager.getPackageInfo(LAUNCHER_PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo signingInfo = info.signingInfo;
            if (info.applicationInfo == null || info.applicationInfo.uid != uid ||
                    signingInfo == null || signingInfo.hasMultipleSigners()) {
                throw new SecurityException("Bridge caller identity rejected");
            }
            Signature[] signers = signingInfo.getApkContentsSigners();
            if (signers == null || signers.length != 1) {
                throw new SecurityException("Bridge caller certificate unavailable");
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
            if (!MessageDigest.isEqual(digest, parseSha256(LAUNCHER_SHA256))) {
                throw new SecurityException("Bridge caller certificate rejected");
            }
            return uid;
        } catch (PackageManager.NameNotFoundException | NoSuchAlgorithmException e) {
            throw new SecurityException("Cannot verify the Bridge caller", e);
        }
    }

    private static byte[] parseSha256(String hex) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return bytes;
    }

    static Bundle handshakeReply(String status, DestinationSnapshot snapshot) {
        Bundle capabilities = new Bundle();
        capabilities.putBoolean("searchAlongRoute", false);
        capabilities.putBoolean("searchNearby", true);
        capabilities.putBoolean("addWaypoint", false);
        capabilities.putBoolean("avoidTolls", true);
        capabilities.putBoolean("routeSync", true);

        Bundle result = new Bundle();
        result.putInt("version", VERSION);
        result.putString("status", status);
        result.putLong("sessionEpoch", PROCESS_EPOCH);
        result.putBundle("capabilities", capabilities);
        if (snapshot != null && "OK".equals(status)) {
            Bundle dest = new Bundle();
            dest.putString("routeId", snapshot.routeId);
            dest.putLong("sequence", snapshot.sequence);
            dest.putString("status", snapshot.status);
            dest.putString("destName", snapshot.destName);
            dest.putDouble("destLat", snapshot.destLat);
            dest.putDouble("destLon", snapshot.destLon);
            dest.putStringArray("wpNames", snapshot.wpNames);
            dest.putDoubleArray("wpLats", snapshot.wpLats);
            dest.putDoubleArray("wpLons", snapshot.wpLons);
            result.putBundle("currentDestination", dest);
        }
        return result;
    }

    static String validateSearchRequest(int version, long requestId, String query, int limit) {
        if (version != VERSION || requestId <= 0 || limit < 1 || limit > 5 ||
                query == null || query.length() > 160 || query.trim().isEmpty()) {
            return "INVALID_REQUEST";
        }
        return null;
    }

    static String searchStatus(int version, long requestId, String query, int limit) {
        String invalid = validateSearchRequest(version, requestId, query, limit);
        return invalid != null ? invalid : "OK";
    }
}
