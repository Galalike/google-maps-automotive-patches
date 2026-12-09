package com.gl.mapbridge;

interface IGlMapBridgeCallback {
    oneway void onSearchResult(
        int version,
        String sessionNonce,
        long requestId,
        String status,
        in String[] names,
        in double[] lats,
        in double[] lons
    );

    oneway void onDestinationChanged(
        int version,
        String sessionNonce,
        long sessionEpoch,
        String routeId,
        long sequence,
        String status,
        String destName,
        double destLat,
        double destLon,
        in String[] wpNames,
        in double[] wpLats,
        in double[] wpLons
    );
}
