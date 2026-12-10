package com.gl.mapbridge;

import android.os.Bundle;

interface IGlMapBridgeCallback {
    // ---- v1 (Frozen transaction codes 1..2 — DO NOT REORDER OR MODIFY) ----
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

    // ---- v2 (Appended transaction codes 3..4) ----
    oneway void onBridgeEvent(
        int protocolVersion,
        String sessionNonce,
        long sessionEpoch,
        long sequence,
        String topic,
        in Bundle payload
    );

    oneway void onCommandResult(
        int protocolVersion,
        String sessionNonce,
        long commandId,
        String command,
        String status,
        String reasonCode,
        in Bundle result
    );
}
