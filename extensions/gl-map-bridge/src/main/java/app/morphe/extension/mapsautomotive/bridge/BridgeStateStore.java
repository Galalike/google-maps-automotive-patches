package app.morphe.extension.mapsautomotive.bridge;

import android.os.Bundle;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Immutable topic snapshots, diff/throttling engine (AC-1), and visible search list epoch/detour
 * filter (AC-2) for GlMapBridge v2.
 *
 * Uses pure-Java snapshot models + {@link BundleWriter} so every schema field can be verified
 * directly in pure-JVM JUnit tests without Android framework stubs.
 */
final class BridgeStateStore {
    static final int SCHEMA_VERSION = 1;
    static final String TOPIC_NAV = "nav";
    static final String TOPIC_EV = "ev";
    static final String TOPIC_PLACE = "place";
    static final String TOPIC_SEARCH_UI = "search_ui";
    static final String TOPIC_ROUTE_OPTIONS = "route_options";
    static final String TOPIC_VOICE = "voice";
    static final String TOPIC_CAMERA = "camera";
    static final String TOPIC_SAVED_PLACES = "saved_places";
    static final String TOPIC_CAPABILITIES = "capabilities";

    static final String[] ALL_STATE_TOPICS = new String[]{
            TOPIC_NAV, TOPIC_EV, TOPIC_PLACE, TOPIC_SEARCH_UI,
            TOPIC_ROUTE_OPTIONS, TOPIC_VOICE, TOPIC_CAMERA, TOPIC_SAVED_PLACES
    };

    static final int MAX_SEARCH_UI_ITEMS = 20;
    static final int MAX_SAVED_PLACES_ITEMS = 50;
    static final int DEFAULT_TELEMETRY_INTERVAL_MS = 1_500;
    static final int MIN_TELEMETRY_INTERVAL_MS = 500;
    static final int DISTANCE_PUSH_THRESHOLD_M = 100;
    static final int DURATION_PUSH_THRESHOLD_SEC = 30;

    private static final String[] EMPTY_STRINGS = new String[0];
    private static final double[] EMPTY_DOUBLES = new double[0];
    private static final int[] EMPTY_INTS = new int[0];
    private static final float[] EMPTY_FLOATS = new float[0];
    private static final boolean[] EMPTY_BOOLEANS = new boolean[0];

    interface Clock {
        long nowMs();
    }

    interface BundleWriter {
        void putBoolean(String key, boolean value);
        void putInt(String key, int value);
        void putLong(String key, long value);
        void putFloat(String key, float value);
        void putDouble(String key, double value);
        void putString(String key, String value);
        void putStringArray(String key, String[] value);
        void putDoubleArray(String key, double[] value);
        void putIntArray(String key, int[] value);
        void putFloatArray(String key, float[] value);
        void putBooleanArray(String key, boolean[] value);
    }

    static BundleWriter wrapBundle(final Bundle b) {
        return new BundleWriter() {
            @Override public void putBoolean(String key, boolean value) { b.putBoolean(key, value); }
            @Override public void putInt(String key, int value) { b.putInt(key, value); }
            @Override public void putLong(String key, long value) { b.putLong(key, value); }
            @Override public void putFloat(String key, float value) { b.putFloat(key, value); }
            @Override public void putDouble(String key, double value) { b.putDouble(key, value); }
            @Override public void putString(String key, String value) { b.putString(key, value); }
            @Override public void putStringArray(String key, String[] value) { b.putStringArray(key, value); }
            @Override public void putDoubleArray(String key, double[] value) { b.putDoubleArray(key, value); }
            @Override public void putIntArray(String key, int[] value) { b.putIntArray(key, value); }
            @Override public void putFloatArray(String key, float[] value) { b.putFloatArray(key, value); }
            @Override public void putBooleanArray(String key, boolean[] value) { b.putBooleanArray(key, value); }
        };
    }

    static final class NavSnapshot {
        final String status;
        final String routeId;
        final String destName;
        final String destAlias;
        final double destLat;
        final double destLon;
        final String[] wpNames;
        final double[] wpLats;
        final double[] wpLons;
        final int remainingDistanceM;
        final int remainingDurationSec;
        final long etaEpochMs;
        final long distanceUpdatedAtMs;
        final int remainingDistanceToNextStopM;
        final int remainingDurationToNextStopSec;
        final double currentLat;
        final double currentLon;
        final float currentBearingDeg;
        final String remainingPolylineEncoded;
        final List<PolylineUtils.LatLon> remainingPolylinePoints;
        final String currentRoad;
        final int speedLimitKmh;
        final String maneuverType;
        final String maneuverText;
        final String nextRoad;
        final int distanceToManeuverM;
        final String[] altRouteIds;
        final String[] altSummaries;
        final int[] altDurationSec;
        final int[] altDistanceM;
        final boolean[] altHasTolls;
        final int[] altDeltaSec;
        final int selectedRouteIndex;
        final long updatedAtMs;

        NavSnapshot(
                String status,
                String routeId,
                String destName,
                String destAlias,
                double destLat,
                double destLon,
                String[] wpNames,
                double[] wpLats,
                double[] wpLons,
                int remainingDistanceM,
                int remainingDurationSec,
                long etaEpochMs,
                long distanceUpdatedAtMs,
                int remainingDistanceToNextStopM,
                int remainingDurationToNextStopSec,
                double currentLat,
                double currentLon,
                float currentBearingDeg,
                String remainingPolylineEncoded,
                List<PolylineUtils.LatLon> remainingPolylinePoints,
                String currentRoad,
                int speedLimitKmh,
                String maneuverType,
                String maneuverText,
                String nextRoad,
                int distanceToManeuverM,
                String[] altRouteIds,
                String[] altSummaries,
                int[] altDurationSec,
                int[] altDistanceM,
                boolean[] altHasTolls,
                int[] altDeltaSec,
                int selectedRouteIndex,
                long updatedAtMs
        ) {
            this.status = nonNull(status, "IDLE");
            this.routeId = nonNull(routeId, "");
            this.destName = nonNull(destName, "");
            this.destAlias = nonNull(destAlias, "");
            this.destLat = GlMapBridgeService.isValidWgs84(destLat, destLon) ? destLat : 0.0;
            this.destLon = GlMapBridgeService.isValidWgs84(destLat, destLon) ? destLon : 0.0;
            this.wpNames = wpNames != null ? wpNames : EMPTY_STRINGS;
            this.wpLats = wpLats != null ? wpLats : EMPTY_DOUBLES;
            this.wpLons = wpLons != null ? wpLons : EMPTY_DOUBLES;
            this.remainingDistanceM = remainingDistanceM;
            this.remainingDurationSec = remainingDurationSec;
            this.etaEpochMs = etaEpochMs;
            this.distanceUpdatedAtMs = distanceUpdatedAtMs;
            this.remainingDistanceToNextStopM = remainingDistanceToNextStopM;
            this.remainingDurationToNextStopSec = remainingDurationToNextStopSec;
            boolean validCur = GlMapBridgeService.isValidWgs84(currentLat, currentLon);
            this.currentLat = validCur ? currentLat : Double.NaN;
            this.currentLon = validCur ? currentLon : Double.NaN;
            this.currentBearingDeg = currentBearingDeg;
            this.remainingPolylineEncoded = nonNull(remainingPolylineEncoded, "");
            this.remainingPolylinePoints = remainingPolylinePoints != null
                    ? Collections.unmodifiableList(new ArrayList<>(remainingPolylinePoints))
                    : Collections.emptyList();
            this.currentRoad = nonNull(currentRoad, "");
            this.speedLimitKmh = speedLimitKmh;
            this.maneuverType = nonNull(maneuverType, "UNKNOWN");
            this.maneuverText = nonNull(maneuverText, "");
            this.nextRoad = nonNull(nextRoad, "");
            this.distanceToManeuverM = distanceToManeuverM;
            this.altRouteIds = altRouteIds != null ? altRouteIds : EMPTY_STRINGS;
            this.altSummaries = altSummaries != null ? altSummaries : EMPTY_STRINGS;
            this.altDurationSec = altDurationSec != null ? altDurationSec : EMPTY_INTS;
            this.altDistanceM = altDistanceM != null ? altDistanceM : EMPTY_INTS;
            this.altHasTolls = altHasTolls != null ? altHasTolls : EMPTY_BOOLEANS;
            this.altDeltaSec = altDeltaSec != null ? altDeltaSec : EMPTY_INTS;
            this.selectedRouteIndex = selectedRouteIndex;
            this.updatedAtMs = updatedAtMs;
        }

        boolean isActive() {
            return "ACTIVE".equals(status) || "REROUTING".equals(status) || "APPROACHING".equals(status);
        }

        boolean hasStructuralDifference(NavSnapshot prev) {
            if (prev == null) return true;
            return !status.equals(prev.status)
                    || !routeId.equals(prev.routeId)
                    || !destName.equals(prev.destName)
                    || !destAlias.equals(prev.destAlias)
                    || Double.doubleToLongBits(destLat) != Double.doubleToLongBits(prev.destLat)
                    || Double.doubleToLongBits(destLon) != Double.doubleToLongBits(prev.destLon)
                    || !Arrays.equals(wpNames, prev.wpNames)
                    || !Arrays.equals(wpLats, prev.wpLats)
                    || !Arrays.equals(wpLons, prev.wpLons)
                    || !maneuverType.equals(prev.maneuverType)
                    || !maneuverText.equals(prev.maneuverText)
                    || !currentRoad.equals(prev.currentRoad)
                    || !Arrays.equals(altRouteIds, prev.altRouteIds)
                    || selectedRouteIndex != prev.selectedRouteIndex;
        }

        boolean hasSignificantNumericDelta(NavSnapshot prev) {
            if (prev == null) return true;
            if (remainingDistanceM != prev.remainingDistanceM) {
                if (remainingDistanceM < 0 || prev.remainingDistanceM < 0
                        || Math.abs(remainingDistanceM - prev.remainingDistanceM) >= DISTANCE_PUSH_THRESHOLD_M) {
                    return true;
                }
            }
            if (remainingDurationSec != prev.remainingDurationSec) {
                if (remainingDurationSec < 0 || prev.remainingDurationSec < 0
                        || Math.abs(remainingDurationSec - prev.remainingDurationSec) >= DURATION_PUSH_THRESHOLD_SEC) {
                    return true;
                }
            }
            if (distanceToManeuverM != prev.distanceToManeuverM
                    && distanceToManeuverM >= 0
                    && prev.distanceToManeuverM >= 0
                    && Math.abs(distanceToManeuverM - prev.distanceToManeuverM) >= DISTANCE_PUSH_THRESHOLD_M) {
                return true;
            }
            return false;
        }

        boolean hasAnyNumericChange(NavSnapshot prev) {
            if (prev == null) return true;
            return remainingDistanceM != prev.remainingDistanceM
                    || remainingDurationSec != prev.remainingDurationSec
                    || distanceToManeuverM != prev.distanceToManeuverM
                    || remainingDistanceToNextStopM != prev.remainingDistanceToNextStopM;
        }

        void populate(BundleWriter w, boolean includePolyline) {
            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putString("status", status);
            w.putString("routeId", routeId);
            w.putString("destName", destName);
            w.putString("destAlias", destAlias);
            w.putDouble("destLat", destLat);
            w.putDouble("destLon", destLon);
            w.putStringArray("wpNames", wpNames);
            w.putDoubleArray("wpLats", wpLats);
            w.putDoubleArray("wpLons", wpLons);
            w.putInt("remainingDistanceM", remainingDistanceM);
            w.putInt("remainingDurationSec", remainingDurationSec);
            w.putLong("etaEpochMs", etaEpochMs);
            w.putLong("distanceUpdatedAtMs", distanceUpdatedAtMs);
            w.putInt("remainingDistanceToNextStopM", remainingDistanceToNextStopM);
            w.putInt("remainingDurationToNextStopSec", remainingDurationToNextStopSec);
            w.putDouble("currentLat", currentLat);
            w.putDouble("currentLon", currentLon);
            w.putFloat("currentBearingDeg", currentBearingDeg);
            w.putString("remainingPolylineEncoded", includePolyline ? remainingPolylineEncoded : "");
            w.putString("currentRoad", currentRoad);
            w.putInt("speedLimitKmh", speedLimitKmh);
            w.putString("maneuverType", maneuverType);
            w.putString("maneuverText", maneuverText);
            w.putString("nextRoad", nextRoad);
            w.putInt("distanceToManeuverM", distanceToManeuverM);
            w.putStringArray("altRouteIds", altRouteIds);
            w.putStringArray("altSummaries", altSummaries);
            w.putIntArray("altDurationSec", altDurationSec);
            w.putIntArray("altDistanceM", altDistanceM);
            w.putBooleanArray("altHasTolls", altHasTolls);
            w.putIntArray("altDeltaSec", altDeltaSec);
            w.putInt("selectedRouteIndex", selectedRouteIndex);
        }

        Bundle toBundle(boolean includePolyline) {
            Bundle b = new Bundle();
            populate(wrapBundle(b), includePolyline);
            return b;
        }
    }

    static final class EvSnapshot {
        final boolean available;
        final String socSource;
        final float currentSocPct;
        final float arrivalSocPct;
        final float arrivalRangeKm;
        final boolean rangeLearnerReady;
        final boolean lowBatteryWarning;
        final String[] chargerNames;
        final double[] chargerLats;
        final double[] chargerLons;
        final int[] chargerChargeMinutes;
        final int[] chargerMaxKw;
        final String[] chargerConnectors;
        final long updatedAtMs;

        EvSnapshot(
                boolean available,
                String socSource,
                float currentSocPct,
                float arrivalSocPct,
                float arrivalRangeKm,
                boolean rangeLearnerReady,
                boolean lowBatteryWarning,
                String[] chargerNames,
                double[] chargerLats,
                double[] chargerLons,
                int[] chargerChargeMinutes,
                int[] chargerMaxKw,
                String[] chargerConnectors,
                long updatedAtMs
        ) {
            this.available = available;
            this.socSource = nonNull(socSource, "UNAVAILABLE");
            this.currentSocPct = currentSocPct;
            this.arrivalSocPct = arrivalSocPct;
            this.arrivalRangeKm = arrivalRangeKm;
            this.rangeLearnerReady = rangeLearnerReady;
            this.lowBatteryWarning = lowBatteryWarning;
            this.chargerNames = chargerNames != null ? chargerNames : EMPTY_STRINGS;
            this.chargerLats = chargerLats != null ? chargerLats : EMPTY_DOUBLES;
            this.chargerLons = chargerLons != null ? chargerLons : EMPTY_DOUBLES;
            this.chargerChargeMinutes = chargerChargeMinutes != null ? chargerChargeMinutes : EMPTY_INTS;
            this.chargerMaxKw = chargerMaxKw != null ? chargerMaxKw : EMPTY_INTS;
            this.chargerConnectors = chargerConnectors != null ? chargerConnectors : EMPTY_STRINGS;
            this.updatedAtMs = updatedAtMs;
        }

        boolean sameContent(EvSnapshot other) {
            if (other == null) return false;
            return available == other.available
                    && socSource.equals(other.socSource)
                    && Math.round(currentSocPct) == Math.round(other.currentSocPct)
                    && Math.round(arrivalSocPct) == Math.round(other.arrivalSocPct)
                    && Math.round(arrivalRangeKm) == Math.round(other.arrivalRangeKm)
                    && rangeLearnerReady == other.rangeLearnerReady
                    && lowBatteryWarning == other.lowBatteryWarning
                    && Arrays.equals(chargerNames, other.chargerNames)
                    && Arrays.equals(chargerChargeMinutes, other.chargerChargeMinutes);
        }

        void populate(BundleWriter w) {
            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putBoolean("available", available);
            w.putString("socSource", socSource);
            w.putFloat("currentSocPct", currentSocPct);
            w.putFloat("arrivalSocPct", arrivalSocPct);
            w.putFloat("arrivalRangeKm", arrivalRangeKm);
            w.putBoolean("rangeLearnerReady", rangeLearnerReady);
            w.putBoolean("lowBatteryWarning", lowBatteryWarning);
            w.putStringArray("chargerNames", chargerNames);
            w.putDoubleArray("chargerLats", chargerLats);
            w.putDoubleArray("chargerLons", chargerLons);
            w.putIntArray("chargerChargeMinutes", chargerChargeMinutes);
            w.putIntArray("chargerMaxKw", chargerMaxKw);
            w.putStringArray("chargerConnectors", chargerConnectors);
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            populate(wrapBundle(b));
            return b;
        }
    }

    static final class PlaceSnapshot {
        final boolean visible;
        final String placeId;
        final String name;
        final String address;
        final String category;
        final double lat;
        final double lon;
        final String phone;
        final int openNow;
        final String hoursSummary;
        final float rating;
        final int reviewCount;
        final String price;
        final int distanceM;
        final int etaSec;
        final int evTotalStalls;
        final int evAvailableStalls;
        final int evMaxKw;
        final String[] evConnectorSummaries;
        final long updatedAtMs;

        PlaceSnapshot(
                boolean visible,
                String placeId,
                String name,
                String address,
                String category,
                double lat,
                double lon,
                String phone,
                int openNow,
                String hoursSummary,
                float rating,
                int reviewCount,
                int distanceM,
                int etaSec,
                int evTotalStalls,
                int evAvailableStalls,
                int evMaxKw,
                String[] evConnectorSummaries,
                long updatedAtMs
        ) {
            this(visible, placeId, name, address, category, lat, lon, phone, openNow, hoursSummary,
                    rating, reviewCount, "", distanceM, etaSec, evTotalStalls, evAvailableStalls,
                    evMaxKw, evConnectorSummaries, updatedAtMs);
        }

        PlaceSnapshot(
                boolean visible,
                String placeId,
                String name,
                String address,
                String category,
                double lat,
                double lon,
                String phone,
                int openNow,
                String hoursSummary,
                float rating,
                int reviewCount,
                String price,
                int distanceM,
                int etaSec,
                int evTotalStalls,
                int evAvailableStalls,
                int evMaxKw,
                String[] evConnectorSummaries,
                long updatedAtMs
        ) {
            this.visible = visible;
            this.placeId = nonNull(placeId, "");
            this.name = nonNull(name, "");
            this.address = nonNull(address, "");
            this.category = nonNull(category, "");
            boolean valid = GlMapBridgeService.isValidWgs84(lat, lon);
            this.lat = valid ? lat : 0.0;
            this.lon = valid ? lon : 0.0;
            this.phone = nonNull(phone, "");
            this.openNow = openNow;
            this.hoursSummary = nonNull(hoursSummary, "");
            this.rating = rating;
            this.reviewCount = reviewCount;
            this.price = nonNull(price, "");
            this.distanceM = distanceM;
            this.etaSec = etaSec;
            this.evTotalStalls = evTotalStalls;
            this.evAvailableStalls = evAvailableStalls;
            this.evMaxKw = evMaxKw;
            this.evConnectorSummaries = evConnectorSummaries != null ? evConnectorSummaries : EMPTY_STRINGS;
            this.updatedAtMs = updatedAtMs;
        }

        static PlaceSnapshot hidden(long nowMs) {
            return new PlaceSnapshot(
                    false, "", "", "", "", 0.0, 0.0, "", -1, "",
                    -1f, -1, "", -1, -1, -1, -1, -1, EMPTY_STRINGS, nowMs
            );
        }

        boolean sameContent(PlaceSnapshot other) {
            if (other == null) return false;
            return visible == other.visible
                    && placeId.equals(other.placeId)
                    && name.equals(other.name)
                    && address.equals(other.address)
                    && phone.equals(other.phone)
                    && price.equals(other.price)
                    && Double.doubleToLongBits(lat) == Double.doubleToLongBits(other.lat)
                    && Double.doubleToLongBits(lon) == Double.doubleToLongBits(other.lon)
                    && openNow == other.openNow
                    && Float.floatToIntBits(rating) == Float.floatToIntBits(other.rating)
                    && reviewCount == other.reviewCount
                    && evAvailableStalls == other.evAvailableStalls;
        }

        void populate(BundleWriter w) {
            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putBoolean("visible", visible);
            w.putString("placeId", placeId);
            w.putString("name", name);
            w.putString("address", address);
            w.putString("category", category);
            w.putDouble("lat", lat);
            w.putDouble("lon", lon);
            w.putString("phone", phone);
            w.putInt("openNow", openNow);
            w.putString("hoursSummary", hoursSummary);
            w.putFloat("rating", rating);
            w.putInt("reviewCount", reviewCount);
            w.putString("price", price);
            w.putInt("distanceM", distanceM);
            w.putInt("etaSec", etaSec);
            w.putInt("evTotalStalls", evTotalStalls);
            w.putInt("evAvailableStalls", evAvailableStalls);
            w.putInt("evMaxKw", evMaxKw);
            w.putStringArray("evConnectorSummaries", evConnectorSummaries);
        }

        Bundle toBundle() {
            Bundle b = safeNewBundle();
            if (b == null) return null;
            populate(wrapBundle(b));
            return b;
        }
    }

    static final class SearchUiItem {
        final String placeId;
        final String name;
        final String address;
        final double lat;
        final double lon;
        final int distanceM;
        final int distanceAlongRouteM;
        final int detourDistanceM;
        final int detourSec;
        final boolean isAheadOnRoute;
        final String detourSource;
        final float rating;
        final int openNow;
        final boolean isEvCharger;
        final int evMaxKw;
        final int evAvailableStalls;
        final String phone;
        final int reviewCount;
        final String price;

        SearchUiItem(
                String placeId,
                String name,
                String address,
                double lat,
                double lon,
                int distanceM,
                int distanceAlongRouteM,
                int detourDistanceM,
                int detourSec,
                boolean isAheadOnRoute,
                String detourSource,
                float rating,
                int openNow,
                boolean isEvCharger,
                int evMaxKw,
                int evAvailableStalls,
                String phone
        ) {
            this(placeId, name, address, lat, lon, distanceM, distanceAlongRouteM, detourDistanceM,
                    detourSec, isAheadOnRoute, detourSource, rating, openNow, isEvCharger,
                    evMaxKw, evAvailableStalls, phone, -1, "");
        }

        SearchUiItem(
                String placeId,
                String name,
                String address,
                double lat,
                double lon,
                int distanceM,
                int distanceAlongRouteM,
                int detourDistanceM,
                int detourSec,
                boolean isAheadOnRoute,
                String detourSource,
                float rating,
                int openNow,
                boolean isEvCharger,
                int evMaxKw,
                int evAvailableStalls,
                String phone,
                int reviewCount,
                String price
        ) {
            this.placeId = nonNull(placeId, "");
            this.name = nonNull(name, "");
            this.address = nonNull(address, "");
            this.lat = lat;
            this.lon = lon;
            this.distanceM = distanceM;
            this.distanceAlongRouteM = distanceAlongRouteM;
            this.detourDistanceM = detourDistanceM;
            this.detourSec = detourSec;
            this.isAheadOnRoute = isAheadOnRoute;
            this.detourSource = nonNull(detourSource, "");
            this.rating = rating;
            this.openNow = openNow;
            this.isEvCharger = isEvCharger;
            this.evMaxKw = evMaxKw;
            this.evAvailableStalls = evAvailableStalls;
            this.phone = nonNull(phone, "");
            this.reviewCount = reviewCount;
            this.price = nonNull(price, "");
        }

        boolean samePlace(SearchUiItem other) {
            return placeId.equals(other.placeId) && name.equals(other.name)
                    && Double.compare(lat, other.lat) == 0 && Double.compare(lon, other.lon) == 0;
        }
    }

    static final class SearchUiSnapshot {
        final boolean visible;
        final long listEpoch;
        final String query;
        final boolean isAlongRoute;
        final List<SearchUiItem> items;
        final long updatedAtMs;

        SearchUiSnapshot(
                boolean visible,
                long listEpoch,
                String query,
                boolean isAlongRoute,
                List<SearchUiItem> items,
                long updatedAtMs
        ) {
            this.visible = visible;
            this.listEpoch = listEpoch;
            this.query = nonNull(query, "");
            this.isAlongRoute = isAlongRoute;
            List<SearchUiItem> safe = new ArrayList<>();
            if (items != null) {
                for (SearchUiItem item : items) {
                    if (safe.size() >= MAX_SEARCH_UI_ITEMS) break;
                    if (item != null && GlMapBridgeService.isValidWgs84(item.lat, item.lon)) {
                        safe.add(item);
                    }
                }
            }
            this.items = Collections.unmodifiableList(safe);
            this.updatedAtMs = updatedAtMs;
        }

        static SearchUiSnapshot hidden(long listEpoch, long nowMs) {
            return new SearchUiSnapshot(false, listEpoch, "", false, Collections.emptyList(), nowMs);
        }

        boolean sameItems(SearchUiSnapshot other) {
            if (other == null) return false;
            if (visible != other.visible || isAlongRoute != other.isAlongRoute || !query.equals(other.query)) {
                return false;
            }
            if (items.size() != other.items.size()) return false;
            for (int i = 0; i < items.size(); i++) {
                SearchUiItem a = items.get(i);
                SearchUiItem b = other.items.get(i);
                if (!a.samePlace(b)
                        || a.detourDistanceM != b.detourDistanceM
                        || a.detourSec != b.detourSec
                        || a.reviewCount != b.reviewCount
                        || !a.price.equals(b.price)
                        || !a.phone.equals(b.phone)) {
                    return false;
                }
            }
            return true;
        }

        void populate(BundleWriter w) {
            int n = items.size();
            String[] names = new String[n];
            String[] addresses = new String[n];
            double[] lats = new double[n];
            double[] lons = new double[n];
            int[] distanceM = new int[n];
            int[] distanceAlongRouteM = new int[n];
            int[] detourDistanceM = new int[n];
            int[] detourSec = new int[n];
            boolean[] isAheadOnRoute = new boolean[n];
            String[] detourSource = new String[n];
            float[] ratings = new float[n];
            int[] openNow = new int[n];
            boolean[] isEvCharger = new boolean[n];
            int[] evMaxKw = new int[n];
            int[] evAvailableStalls = new int[n];
            int[] reviewCounts = new int[n];
            String[] prices = new String[n];
            String[] phones = new String[n];

            for (int i = 0; i < n; i++) {
                SearchUiItem item = items.get(i);
                names[i] = item.name;
                addresses[i] = item.address;
                lats[i] = item.lat;
                lons[i] = item.lon;
                distanceM[i] = item.distanceM;
                distanceAlongRouteM[i] = item.distanceAlongRouteM;
                detourDistanceM[i] = item.detourDistanceM;
                detourSec[i] = item.detourSec;
                isAheadOnRoute[i] = item.isAheadOnRoute;
                detourSource[i] = item.detourSource;
                ratings[i] = item.rating;
                openNow[i] = item.openNow;
                isEvCharger[i] = item.isEvCharger;
                evMaxKw[i] = item.evMaxKw;
                evAvailableStalls[i] = item.evAvailableStalls;
                reviewCounts[i] = item.reviewCount;
                prices[i] = item.price;
                phones[i] = item.phone;
            }

            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putBoolean("visible", visible);
            w.putLong("listEpoch", listEpoch);
            w.putString("query", query);
            w.putBoolean("isAlongRoute", isAlongRoute);
            w.putInt("totalCount", n);
            String[] placeIds = new String[n];
            for (int i = 0; i < n; i++) placeIds[i] = items.get(i).placeId;
            w.putStringArray("placeIds", placeIds);
            w.putStringArray("names", names);
            w.putStringArray("addresses", addresses);
            w.putDoubleArray("lats", lats);
            w.putDoubleArray("lons", lons);
            w.putIntArray("distanceM", distanceM);
            w.putIntArray("distanceAlongRouteM", distanceAlongRouteM);
            w.putIntArray("detourDistanceM", detourDistanceM);
            w.putIntArray("detourSec", detourSec);
            w.putBooleanArray("isAheadOnRoute", isAheadOnRoute);
            w.putStringArray("detourSource", detourSource);
            w.putFloatArray("ratings", ratings);
            w.putIntArray("reviewCounts", reviewCounts);
            w.putStringArray("prices", prices);
            w.putStringArray("phones", phones);
            w.putIntArray("openNow", openNow);
            w.putBooleanArray("isEvCharger", isEvCharger);
            w.putIntArray("evMaxKw", evMaxKw);
            w.putIntArray("evAvailableStalls", evAvailableStalls);
        }

        Bundle toBundle() {
            Bundle b = safeNewBundle();
            if (b == null) return null;
            populate(wrapBundle(b));
            return b;
        }
    }

    static final class RouteOptionsSnapshot {
        final boolean avoidTolls;
        final boolean avoidHighways;
        final boolean avoidFerries;
        final long updatedAtMs;

        RouteOptionsSnapshot(boolean avoidTolls, boolean avoidHighways, boolean avoidFerries, long updatedAtMs) {
            this.avoidTolls = avoidTolls;
            this.avoidHighways = avoidHighways;
            this.avoidFerries = avoidFerries;
            this.updatedAtMs = updatedAtMs;
        }

        boolean sameContent(RouteOptionsSnapshot other) {
            return other != null
                    && avoidTolls == other.avoidTolls
                    && avoidHighways == other.avoidHighways
                    && avoidFerries == other.avoidFerries;
        }

        void populate(BundleWriter w) {
            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putBoolean("avoidTolls", avoidTolls);
            w.putBoolean("avoidHighways", avoidHighways);
            w.putBoolean("avoidFerries", avoidFerries);
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            populate(wrapBundle(b));
            return b;
        }
    }

    static final class VoiceSnapshot {
        final String mode;
        final long updatedAtMs;

        VoiceSnapshot(String mode, long updatedAtMs) {
            this.mode = nonNull(mode, "UNKNOWN");
            this.updatedAtMs = updatedAtMs;
        }

        boolean sameContent(VoiceSnapshot other) {
            return other != null && mode.equals(other.mode);
        }

        void populate(BundleWriter w) {
            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putString("mode", mode);
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            populate(wrapBundle(b));
            return b;
        }
    }

    static final class CameraSnapshot {
        final String mode;
        final float zoomLevel;
        final long updatedAtMs;

        CameraSnapshot(String mode, float zoomLevel, long updatedAtMs) {
            this.mode = nonNull(mode, "UNKNOWN");
            this.zoomLevel = zoomLevel;
            this.updatedAtMs = updatedAtMs;
        }

        boolean sameContent(CameraSnapshot other) {
            return other != null
                    && mode.equals(other.mode)
                    && Math.abs(zoomLevel - other.zoomLevel) < 0.05f;
        }

        void populate(BundleWriter w) {
            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putString("mode", mode);
            w.putFloat("zoomLevel", zoomLevel);
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            populate(wrapBundle(b));
            return b;
        }
    }

    static final class SavedPlaceItem {
        final String name;
        final String address;
        final String label;
        final double lat;
        final double lon;
        final String placeId;
        final String listName;

        SavedPlaceItem(
                String name,
                String address,
                String label,
                double lat,
                double lon,
                String placeId,
                String listName
        ) {
            this.name = nonNull(name, "");
            this.address = nonNull(address, "");
            this.label = nonNull(label, "saved").toLowerCase(java.util.Locale.US);
            boolean valid = GlMapBridgeService.isValidWgs84(lat, lon);
            this.lat = valid ? lat : Double.NaN;
            this.lon = valid ? lon : Double.NaN;
            this.placeId = nonNull(placeId, "");
            this.listName = nonNull(listName, "");
        }

        boolean sameContent(SavedPlaceItem other) {
            if (other == null) return false;
            return name.equals(other.name)
                    && address.equals(other.address)
                    && label.equals(other.label)
                    && Double.doubleToLongBits(lat) == Double.doubleToLongBits(other.lat)
                    && Double.doubleToLongBits(lon) == Double.doubleToLongBits(other.lon)
                    && placeId.equals(other.placeId)
                    && listName.equals(other.listName);
        }
    }

    static final class SavedPlacesSnapshot {
        final boolean signedIn;
        final boolean available;
        final String reasonCode;
        final List<SavedPlaceItem> items;
        final boolean hasHome;
        final String homeName;
        final String homeAddress;
        final double homeLat;
        final double homeLon;
        final String homePlaceId;
        final boolean hasWork;
        final String workName;
        final String workAddress;
        final double workLat;
        final double workLon;
        final String workPlaceId;
        final long updatedAtMs;

        SavedPlacesSnapshot(
                boolean signedIn,
                boolean available,
                String reasonCode,
                List<SavedPlaceItem> rawItems,
                SavedPlaceItem homeItem,
                SavedPlaceItem workItem,
                long updatedAtMs
        ) {
            this.signedIn = signedIn;
            this.available = available;
            List<SavedPlaceItem> capped = new ArrayList<>();
            SavedPlaceItem resolvedHome = homeItem;
            SavedPlaceItem resolvedWork = workItem;
            if (rawItems != null) {
                for (SavedPlaceItem item : rawItems) {
                    if (item == null) continue;
                    if (resolvedHome == null && "home".equals(item.label)) {
                        resolvedHome = item;
                    } else if (resolvedWork == null && "work".equals(item.label)) {
                        resolvedWork = item;
                    }
                    if (capped.size() < MAX_SAVED_PLACES_ITEMS) {
                        capped.add(item);
                    }
                }
            }
            this.items = Collections.unmodifiableList(capped);
            this.hasHome = resolvedHome != null && GlMapBridgeService.isValidWgs84(resolvedHome.lat, resolvedHome.lon);
            this.homeName = this.hasHome ? resolvedHome.name : "";
            this.homeAddress = this.hasHome ? resolvedHome.address : "";
            this.homeLat = this.hasHome ? resolvedHome.lat : Double.NaN;
            this.homeLon = this.hasHome ? resolvedHome.lon : Double.NaN;
            this.homePlaceId = this.hasHome ? resolvedHome.placeId : "";

            this.hasWork = resolvedWork != null && GlMapBridgeService.isValidWgs84(resolvedWork.lat, resolvedWork.lon);
            this.workName = this.hasWork ? resolvedWork.name : "";
            this.workAddress = this.hasWork ? resolvedWork.address : "";
            this.workLat = this.hasWork ? resolvedWork.lat : Double.NaN;
            this.workLon = this.hasWork ? resolvedWork.lon : Double.NaN;
            this.workPlaceId = this.hasWork ? resolvedWork.placeId : "";

            String rc = nonNull(reasonCode, "");
            if (rc.isEmpty() && available) {
                if (!signedIn) {
                    rc = "NOT_SIGNED_IN";
                } else if (this.items.isEmpty()) {
                    rc = "NO_SAVED_PLACES";
                }
            }
            this.reasonCode = rc;
            this.updatedAtMs = updatedAtMs;
        }

        static SavedPlacesSnapshot notSignedIn(long nowMs) {
            return new SavedPlacesSnapshot(false, true, "NOT_SIGNED_IN", Collections.emptyList(), null, null, nowMs);
        }

        static SavedPlacesSnapshot unavailable(String reasonCode, long nowMs) {
            return new SavedPlacesSnapshot(
                    false,
                    false,
                    nonNull(reasonCode, "PERSONAL_PLACES_UNAVAILABLE"),
                    Collections.emptyList(),
                    null,
                    null,
                    nowMs
            );
        }

        SavedPlacesSnapshot filter(String queryRaw, String labelRaw, int limit) {
            if (!available || !signedIn) {
                return this;
            }
            String q = nonNull(queryRaw, "").trim().toLowerCase(java.util.Locale.US);
            String lbl = nonNull(labelRaw, "").trim().toLowerCase(java.util.Locale.US);
            int max = Math.max(1, Math.min(limit <= 0 ? MAX_SAVED_PLACES_ITEMS : limit, MAX_SAVED_PLACES_ITEMS));
            if (q.isEmpty() && lbl.isEmpty() && items.size() <= max) {
                return this;
            }
            List<SavedPlaceItem> matched = new ArrayList<>();
            for (SavedPlaceItem item : items) {
                if (!lbl.isEmpty() && !lbl.equals(item.label)) {
                    continue;
                }
                if (!q.isEmpty()) {
                    boolean hit = item.name.toLowerCase(java.util.Locale.US).contains(q)
                            || item.address.toLowerCase(java.util.Locale.US).contains(q)
                            || item.label.contains(q)
                            || item.listName.toLowerCase(java.util.Locale.US).contains(q);
                    if (!hit) continue;
                }
                matched.add(item);
                if (matched.size() >= max) break;
            }
            SavedPlaceItem homeItem = hasHome
                    ? new SavedPlaceItem(homeName, homeAddress, "home", homeLat, homeLon, homePlaceId, "")
                    : null;
            SavedPlaceItem workItem = hasWork
                    ? new SavedPlaceItem(workName, workAddress, "work", workLat, workLon, workPlaceId, "")
                    : null;
            String rc = matched.isEmpty()
                    ? (items.isEmpty() ? "NO_SAVED_PLACES" : "NO_MATCH")
                    : "";
            return new SavedPlacesSnapshot(signedIn, available, rc, matched, homeItem, workItem, updatedAtMs);
        }

        boolean sameContent(SavedPlacesSnapshot other) {
            if (other == null) return false;
            if (signedIn != other.signedIn
                    || available != other.available
                    || !reasonCode.equals(other.reasonCode)
                    || hasHome != other.hasHome
                    || !homeName.equals(other.homeName)
                    || !homeAddress.equals(other.homeAddress)
                    || Double.doubleToLongBits(homeLat) != Double.doubleToLongBits(other.homeLat)
                    || Double.doubleToLongBits(homeLon) != Double.doubleToLongBits(other.homeLon)
                    || !homePlaceId.equals(other.homePlaceId)
                    || hasWork != other.hasWork
                    || !workName.equals(other.workName)
                    || !workAddress.equals(other.workAddress)
                    || Double.doubleToLongBits(workLat) != Double.doubleToLongBits(other.workLat)
                    || Double.doubleToLongBits(workLon) != Double.doubleToLongBits(other.workLon)
                    || !workPlaceId.equals(other.workPlaceId)
                    || items.size() != other.items.size()) {
                return false;
            }
            for (int i = 0; i < items.size(); i++) {
                if (!items.get(i).sameContent(other.items.get(i))) return false;
            }
            return true;
        }

        void populate(BundleWriter w) {
            int n = items.size();
            String[] names = new String[n];
            String[] addresses = new String[n];
            String[] labels = new String[n];
            double[] lats = new double[n];
            double[] lons = new double[n];
            String[] placeIds = new String[n];
            String[] listNames = new String[n];
            for (int i = 0; i < n; i++) {
                SavedPlaceItem it = items.get(i);
                names[i] = it.name;
                addresses[i] = it.address;
                labels[i] = it.label;
                lats[i] = it.lat;
                lons[i] = it.lon;
                placeIds[i] = it.placeId;
                listNames[i] = it.listName;
            }
            w.putInt("schemaVersion", SCHEMA_VERSION);
            w.putLong("updatedAtMs", updatedAtMs);
            w.putBoolean("signedIn", signedIn);
            w.putBoolean("available", available);
            w.putString("reasonCode", reasonCode);
            w.putInt("totalCount", n);

            w.putBoolean("hasHome", hasHome);
            w.putString("homeName", homeName);
            w.putString("homeAddress", homeAddress);
            w.putDouble("homeLat", homeLat);
            w.putDouble("homeLon", homeLon);
            w.putString("homePlaceId", homePlaceId);

            w.putBoolean("hasWork", hasWork);
            w.putString("workName", workName);
            w.putString("workAddress", workAddress);
            w.putDouble("workLat", workLat);
            w.putDouble("workLon", workLon);
            w.putString("workPlaceId", workPlaceId);

            w.putStringArray("names", names);
            w.putStringArray("addresses", addresses);
            w.putStringArray("labels", labels);
            w.putDoubleArray("lats", lats);
            w.putDoubleArray("lons", lons);
            w.putStringArray("placeIds", placeIds);
            w.putStringArray("listNames", listNames);
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            populate(wrapBundle(b));
            return b;
        }
    }

    static final class NavUpdateDecision {
        final boolean shouldEmit;
        final boolean includePolyline;
        final NavSnapshot snapshot;

        NavUpdateDecision(boolean shouldEmit, boolean includePolyline, NavSnapshot snapshot) {
            this.shouldEmit = shouldEmit;
            this.includePolyline = includePolyline;
            this.snapshot = snapshot;
        }
    }

    private final Object lock = new Object();
    private final AtomicLong listEpochGen = new AtomicLong(0L);
    private volatile Clock clock = System::currentTimeMillis;

    private NavSnapshot latestNav;
    private NavSnapshot lastEmittedNav;
    private long lastNavEmitMs;
    private int telemetryIntervalMs = DEFAULT_TELEMETRY_INTERVAL_MS;

    private EvSnapshot latestEv;
    private PlaceSnapshot latestPlace;
    private SearchUiSnapshot latestSearchUi;
    private RouteOptionsSnapshot latestRouteOptions;
    private VoiceSnapshot latestVoice;
    private CameraSnapshot latestCamera;
    private SavedPlacesSnapshot latestSavedPlaces;

    void setClockForTest(Clock testClock) {
        this.clock = testClock != null ? testClock : System::currentTimeMillis;
    }

    void reset() {
        synchronized (lock) {
            latestNav = null;
            lastEmittedNav = null;
            lastNavEmitMs = 0L;
            telemetryIntervalMs = DEFAULT_TELEMETRY_INTERVAL_MS;
            latestEv = null;
            latestPlace = null;
            latestSearchUi = null;
            latestRouteOptions = null;
            latestVoice = null;
            latestCamera = null;
            latestSavedPlaces = null;
            listEpochGen.set(0L);
        }
    }

    void setTelemetryIntervalMs(int intervalMs) {
        synchronized (lock) {
            if (intervalMs <= 0) {
                telemetryIntervalMs = DEFAULT_TELEMETRY_INTERVAL_MS;
            } else {
                telemetryIntervalMs = Math.max(MIN_TELEMETRY_INTERVAL_MS, intervalMs);
            }
        }
    }

    int getTelemetryIntervalMs() {
        synchronized (lock) {
            return telemetryIntervalMs;
        }
    }

    /**
     * Updates the latest nav snapshot and decides whether to emit an onBridgeEvent("nav")
     * according to the AC-1 freshness & throttling policy.
     */
    NavUpdateDecision updateNav(NavSnapshot candidate) {
        if (candidate == null) {
            return new NavUpdateDecision(false, false, null);
        }
        synchronized (lock) {
            if (latestNav != null && candidate.updatedAtMs < latestNav.updatedAtMs) {
                return new NavUpdateDecision(false, false, latestNav);
            }
            latestNav = candidate;
            NavSnapshot prevEmitted = lastEmittedNav;
            long now = clock.nowMs();
            boolean structural = candidate.hasStructuralDifference(prevEmitted);
            boolean significantDelta = candidate.hasSignificantNumericDelta(prevEmitted);
            boolean intervalElapsed = candidate.hasAnyNumericChange(prevEmitted)
                    && (now - lastNavEmitMs) >= telemetryIntervalMs;

            if (structural || significantDelta || intervalElapsed) {
                boolean includePolyline = structural
                        || prevEmitted == null
                        || !candidate.routeId.equals(prevEmitted.routeId);
                lastEmittedNav = candidate;
                lastNavEmitMs = now;
                return new NavUpdateDecision(true, includePolyline, candidate);
            }
            return new NavUpdateDecision(false, false, candidate);
        }
    }

    NavSnapshot getLatestNav() {
        synchronized (lock) {
            return latestNav;
        }
    }

    boolean updateEv(EvSnapshot candidate) {
        if (candidate == null) return false;
        synchronized (lock) {
            if (candidate.sameContent(latestEv)) {
                return false;
            }
            latestEv = candidate;
            return true;
        }
    }

    EvSnapshot getLatestEv() {
        synchronized (lock) {
            return latestEv;
        }
    }

    boolean updatePlace(PlaceSnapshot candidate) {
        if (candidate == null) return false;
        synchronized (lock) {
            if (candidate.sameContent(latestPlace)) {
                return false;
            }
            latestPlace = candidate;
            return true;
        }
    }

    PlaceSnapshot getLatestPlace() {
        synchronized (lock) {
            return latestPlace;
        }
    }

    /**
     * Updates visible search results list. Increments monotonic {@code listEpoch} whenever
     * visibility or content changes.
     */
    SearchUiSnapshot updateSearchUi(
            boolean visible,
            String query,
            boolean isAlongRoute,
            List<SearchUiItem> rawItems
    ) {
        long now = clock.nowMs();
        synchronized (lock) {
            SearchUiSnapshot prev = latestSearchUi;
            long tentativeEpoch = prev != null ? prev.listEpoch : 0L;
            SearchUiSnapshot probe = visible
                    ? new SearchUiSnapshot(true, tentativeEpoch, query, isAlongRoute, rawItems, now)
                    : SearchUiSnapshot.hidden(tentativeEpoch, now);
            if (probe.sameItems(prev)) {
                return null;
            }
            long nextEpoch = listEpochGen.incrementAndGet();
            SearchUiSnapshot committed = visible
                    ? new SearchUiSnapshot(true, nextEpoch, query, isAlongRoute, rawItems, now)
                    : SearchUiSnapshot.hidden(nextEpoch, now);
            latestSearchUi = committed;
            return committed;
        }
    }

    SearchUiSnapshot getLatestSearchUi() {
        synchronized (lock) {
            return latestSearchUi;
        }
    }

    boolean updateRouteOptions(RouteOptionsSnapshot candidate) {
        if (candidate == null) return false;
        synchronized (lock) {
            if (candidate.sameContent(latestRouteOptions)) {
                return false;
            }
            latestRouteOptions = candidate;
            return true;
        }
    }

    RouteOptionsSnapshot getLatestRouteOptions() {
        synchronized (lock) {
            return latestRouteOptions;
        }
    }

    boolean updateVoice(VoiceSnapshot candidate) {
        if (candidate == null) return false;
        synchronized (lock) {
            if (candidate.sameContent(latestVoice)) {
                return false;
            }
            latestVoice = candidate;
            return true;
        }
    }

    VoiceSnapshot getLatestVoice() {
        synchronized (lock) {
            return latestVoice;
        }
    }

    boolean updateCamera(CameraSnapshot candidate) {
        if (candidate == null) return false;
        synchronized (lock) {
            if (candidate.sameContent(latestCamera)) {
                return false;
            }
            latestCamera = candidate;
            return true;
        }
    }

    CameraSnapshot getLatestCamera() {
        synchronized (lock) {
            return latestCamera;
        }
    }

    boolean updateSavedPlaces(SavedPlacesSnapshot candidate) {
        if (candidate == null) return false;
        synchronized (lock) {
            if (candidate.sameContent(latestSavedPlaces)) {
                return false;
            }
            latestSavedPlaces = candidate;
            return true;
        }
    }

    SavedPlacesSnapshot getLatestSavedPlaces() {
        synchronized (lock) {
            return latestSavedPlaces;
        }
    }

    /**
     * Enriches and filters search items against the remaining active blue route polyline (AC-2).
     * Drops items behind the vehicle when {@code aheadOnly=true}, or exceeding
     * {@code maxDetourM} / {@code maxDetourSec} when positive limits are provided.
     */
    static List<SearchUiItem> enrichAndFilterAlongRoute(
            List<SearchUiItem> rawItems,
            List<PolylineUtils.LatLon> remainingRoute,
            boolean aheadOnly,
            int maxDetourM,
            int maxDetourSec
    ) {
        if (rawItems == null || rawItems.isEmpty()) {
            return Collections.emptyList();
        }
        boolean hasPolyline = remainingRoute != null && remainingRoute.size() >= 2;
        List<SearchUiItem> out = new ArrayList<>(rawItems.size());

        for (SearchUiItem item : rawItems) {
            if (item == null || !GlMapBridgeService.isValidWgs84(item.lat, item.lon)) {
                continue;
            }
            int detourM = item.detourDistanceM;
            int alongM = item.distanceAlongRouteM;
            boolean ahead = item.isAheadOnRoute;
            String source = item.detourSource;

            if (hasPolyline) {
                PolylineUtils.RouteProjection proj =
                        PolylineUtils.projectOntoRemainingRoute(item.lat, item.lon, remainingRoute);
                if (proj != null) {
                    if (detourM < 0) {
                        detourM = proj.detourDistanceM;
                    }
                    if (alongM < 0) {
                        alongM = proj.distanceAlongRouteM;
                    }
                    ahead = proj.isAheadOnRoute;
                    if (source == null || source.isEmpty()) {
                        source = item.detourSec >= 0 ? "MAPS_NATIVE" : "POLYLINE_ESTIMATED";
                    }
                }
            }

            if (aheadOnly && !ahead) {
                continue;
            }
            if (maxDetourM > 0 && (detourM < 0 || detourM > maxDetourM)) {
                continue;
            }
            if (maxDetourSec > 0 && (item.detourSec < 0 || item.detourSec > maxDetourSec)) {
                continue;
            }

            out.add(new SearchUiItem(
                    item.placeId,
                    item.name,
                    item.address,
                    item.lat,
                    item.lon,
                    item.distanceM,
                    alongM,
                    detourM,
                    item.detourSec,
                    ahead,
                    source,
                    item.rating,
                    item.openNow,
                    item.isEvCharger,
                    item.evMaxKw,
                    item.evAvailableStalls,
                    item.phone,
                    item.reviewCount,
                    item.price
            ));
            if (out.size() >= MAX_SEARCH_UI_ITEMS) {
                break;
            }
        }
        return out;
    }

    static String inferDestAlias(String destName, String queryText) {
        String s = nonNull(destName, "").trim();
        String q = nonNull(queryText, "").trim();
        if (isHomeLabel(s) || isHomeLabel(q)) {
            return "HOME";
        }
        if (isWorkLabel(s) || isWorkLabel(q)) {
            return "WORK";
        }
        return "";
    }

    private static boolean isHomeLabel(String text) {
        if (text.isEmpty()) return false;
        String lower = text.toLowerCase();
        return "home".equals(lower) || "บ้าน".equals(text);
    }

    private static boolean isWorkLabel(String text) {
        if (text.isEmpty()) return false;
        String lower = text.toLowerCase();
        return "work".equals(lower) || "ที่ทำงาน".equals(text);
    }

    Bundle buildSnapshotBundle(String[] topics) {
        Bundle out = safeNewBundle();
        if (out == null) {
            return null;
        }
        String[] target = (topics == null || topics.length == 0) ? ALL_STATE_TOPICS : topics;
        synchronized (lock) {
            for (String topic : target) {
                if (topic == null) continue;
                switch (topic) {
                    case TOPIC_NAV:
                        if (latestNav != null) out.putBundle(TOPIC_NAV, latestNav.toBundle(true));
                        break;
                    case TOPIC_EV:
                        if (latestEv != null) out.putBundle(TOPIC_EV, latestEv.toBundle());
                        break;
                    case TOPIC_PLACE:
                        if (latestPlace != null) out.putBundle(TOPIC_PLACE, latestPlace.toBundle());
                        break;
                    case TOPIC_SEARCH_UI:
                        if (latestSearchUi != null) out.putBundle(TOPIC_SEARCH_UI, latestSearchUi.toBundle());
                        break;
                    case TOPIC_ROUTE_OPTIONS:
                        if (latestRouteOptions != null) out.putBundle(TOPIC_ROUTE_OPTIONS, latestRouteOptions.toBundle());
                        break;
                    case TOPIC_VOICE:
                        if (latestVoice != null) out.putBundle(TOPIC_VOICE, latestVoice.toBundle());
                        break;
                    case TOPIC_CAMERA:
                        if (latestCamera != null) out.putBundle(TOPIC_CAMERA, latestCamera.toBundle());
                        break;
                    case TOPIC_SAVED_PLACES:
                        if (latestSavedPlaces != null) out.putBundle(TOPIC_SAVED_PLACES, latestSavedPlaces.toBundle());
                        break;
                    default:
                        break;
                }
            }
        }
        return out;
    }

    private static final boolean BUNDLE_USABLE = checkBundleUsable();

    private static boolean checkBundleUsable() {
        try {
            Bundle b = new Bundle();
            b.putBoolean("_", true);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static Bundle safeNewBundle() {
        return BUNDLE_USABLE ? new Bundle() : null;
    }

    private static String nonNull(String value, String fallback) {
        return value != null ? value : fallback;
    }
}
