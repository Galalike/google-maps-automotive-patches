package app.morphe.extension.mapsautomotive.bridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure geometry and Google Encoded Polyline utilities for AC-1 / AC-2:
 * - Downsamples and encodes active remaining blue route polyline (<= 200 pts).
 * - Projects candidate POIs onto remaining route polyline to compute perpendicular
 *   detour distance (meters), distance along route (meters), and ahead-of-vehicle check.
 */
final class PolylineUtils {
    static final int MAX_ENCODED_POINTS = 200;
    private static final double EARTH_RADIUS_M = 6_371_000.0;

    static final class LatLon {
        final double lat;
        final double lon;

        LatLon(double lat, double lon) {
            this.lat = lat;
            this.lon = lon;
        }
    }

    static final class RouteProjection {
        final int detourDistanceM;
        final int distanceAlongRouteM;
        final boolean isAheadOnRoute;

        RouteProjection(int detourDistanceM, int distanceAlongRouteM, boolean isAheadOnRoute) {
            this.detourDistanceM = detourDistanceM;
            this.distanceAlongRouteM = distanceAlongRouteM;
            this.isAheadOnRoute = isAheadOnRoute;
        }
    }

    private PolylineUtils() {
    }

    static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_M * c;
    }

    static List<LatLon> downsample(List<LatLon> points, int maxPoints) {
        if (points == null || points.isEmpty()) {
            return Collections.emptyList();
        }
        if (maxPoints < 2 || points.size() <= maxPoints) {
            return new ArrayList<>(points);
        }
        List<LatLon> out = new ArrayList<>(maxPoints);
        int n = points.size();
        double step = (double) (n - 1) / (double) (maxPoints - 1);
        for (int i = 0; i < maxPoints - 1; i++) {
            int idx = (int) Math.round(i * step);
            if (idx >= n) idx = n - 1;
            out.add(points.get(idx));
        }
        out.add(points.get(n - 1));
        return out;
    }

    static String encodePolyline(List<LatLon> points, int maxPoints) {
        if (points == null || points.isEmpty()) {
            return "";
        }
        List<LatLon> sampled = downsample(points, maxPoints > 0 ? maxPoints : MAX_ENCODED_POINTS);
        StringBuilder sb = new StringBuilder(sampled.size() * 6);
        int prevLat = 0;
        int prevLon = 0;
        for (LatLon p : sampled) {
            if (p == null || !GlMapBridgeService.isValidWgs84(p.lat, p.lon)) {
                continue;
            }
            int latE5 = (int) Math.round(p.lat * 1e5);
            int lonE5 = (int) Math.round(p.lon * 1e5);
            encodeSigned(latE5 - prevLat, sb);
            encodeSigned(lonE5 - prevLon, sb);
            prevLat = latE5;
            prevLon = lonE5;
        }
        return sb.toString();
    }

    static List<LatLon> decodePolyline(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return Collections.emptyList();
        }
        List<LatLon> out = new ArrayList<>();
        int index = 0;
        int len = encoded.length();
        int lat = 0;
        int lon = 0;
        while (index < len) {
            int b;
            int shift = 0;
            int result = 0;
            do {
                if (index >= len) return out;
                b = encoded.charAt(index++) - 63;
                result |= (b & 0x1f) << shift;
                shift += 5;
            } while (b >= 0x20);
            int dLat = ((result & 1) != 0) ? ~(result >> 1) : (result >> 1);
            lat += dLat;

            shift = 0;
            result = 0;
            do {
                if (index >= len) return out;
                b = encoded.charAt(index++) - 63;
                result |= (b & 0x1f) << shift;
                shift += 5;
            } while (b >= 0x20);
            int dLon = ((result & 1) != 0) ? ~(result >> 1) : (result >> 1);
            lon += dLon;

            out.add(new LatLon(lat / 1e5, lon / 1e5));
        }
        return out;
    }

    /**
     * Projects a candidate POI (lat, lon) onto the remaining active blue route polyline
     * starting at index 0 (the vehicle's current position along the route).
     *
     * A point is considered "behind" (isAheadOnRoute=false) if its closest projection
     * falls strictly before the start of the first segment (dot product < 0 on segment 0
     * with best distance at vertex 0 and > 25m behind).
     */
    static RouteProjection projectOntoRemainingRoute(double lat, double lon, List<LatLon> remainingRoute) {
        if (!GlMapBridgeService.isValidWgs84(lat, lon)
                || remainingRoute == null
                || remainingRoute.size() < 2) {
            return null;
        }

        double cosLat0 = Math.cos(Math.toRadians(remainingRoute.get(0).lat));
        double metersPerDegLat = 111_320.0;
        double metersPerDegLon = 111_320.0 * Math.max(0.01, cosLat0);

        double px = (lon - remainingRoute.get(0).lon) * metersPerDegLon;
        double py = (lat - remainingRoute.get(0).lat) * metersPerDegLat;

        double bestDistSq = Double.POSITIVE_INFINITY;
        double bestAlongM = 0.0;
        int bestSegIndex = 0;
        double bestRawT = 0.0;
        double cumulativeM = 0.0;

        for (int i = 0; i < remainingRoute.size() - 1; i++) {
            LatLon a = remainingRoute.get(i);
            LatLon b = remainingRoute.get(i + 1);
            double ax = (a.lon - remainingRoute.get(0).lon) * metersPerDegLon;
            double ay = (a.lat - remainingRoute.get(0).lat) * metersPerDegLat;
            double bx = (b.lon - remainingRoute.get(0).lon) * metersPerDegLon;
            double by = (b.lat - remainingRoute.get(0).lat) * metersPerDegLat;

            double vx = bx - ax;
            double vy = by - ay;
            double segLenSq = vx * vx + vy * vy;
            double segLen = Math.sqrt(segLenSq);

            double rawT;
            double t;
            if (segLenSq < 1e-6) {
                rawT = 0.0;
                t = 0.0;
            } else {
                rawT = ((px - ax) * vx + (py - ay) * vy) / segLenSq;
                t = Math.max(0.0, Math.min(1.0, rawT));
            }
            double projX = ax + t * vx;
            double projY = ay + t * vy;
            double dx = px - projX;
            double dy = py - projY;
            double distSq = dx * dx + dy * dy;

            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                bestAlongM = cumulativeM + t * segLen;
                bestSegIndex = i;
                bestRawT = rawT;
            }
            cumulativeM += segLen;
        }

        double perpDistM = Math.sqrt(bestDistSq);
        // Estimate round-trip detour (turn off route + return) or perpendicular offset.
        // We report perpendicular distance to the blue route (consistent with user expectation:
        // "เลี้ยวเข้าไปไม่กี่ร้อยเมตร" -> +200m off the blue route).
        int detourM = (int) Math.round(perpDistM);
        int alongM = (int) Math.round(bestAlongM);

        boolean isAhead = true;
        if (bestSegIndex == 0 && bestRawT < 0.0) {
            LatLon a = remainingRoute.get(0);
            LatLon b = remainingRoute.get(1);
            double segLen = haversineMeters(a.lat, a.lon, b.lat, b.lon);
            double behindM = -bestRawT * segLen;
            if (behindM > 25.0) {
                isAhead = false;
            }
        }
        return new RouteProjection(detourM, alongM, isAhead);
    }

    private static void encodeSigned(int value, StringBuilder sb) {
        int sgn = value << 1;
        if (value < 0) {
            sgn = ~sgn;
        }
        while (sgn >= 0x20) {
            sb.append((char) ((0x20 | (sgn & 0x1f)) + 63));
            sgn >>>= 5;
        }
        sb.append((char) (sgn + 63));
    }
}
