package com.gl.mapbridge;

import android.os.Bundle;
import com.gl.mapbridge.IGlMapBridgeCallback;

interface IGlMapBridgeService {
    // ---- v1 (Frozen transaction codes 1..5 — DO NOT REORDER OR MODIFY) ----
    Bundle handshake(int clientVersion, String sessionNonce, IGlMapBridgeCallback callback);
    void requestSearch(int version, String sessionNonce, long requestId, String query, int limit);
    void cancelSearch(String sessionNonce, long requestId);
    void unregisterCallback(String sessionNonce, IGlMapBridgeCallback callback);
    boolean setAvoidTolls(String sessionNonce, boolean avoidTolls);

    // ---- v2 (Appended transaction codes 6..9) ----
    Bundle getStateSnapshot(String sessionNonce, in String[] topics);
    Bundle executeCommand(int protocolVersion, String sessionNonce, long commandId, String command, in Bundle args);
    void setEventSubscriptions(String sessionNonce, in String[] topics, int telemetryIntervalMs);
    Bundle getDiagnostics(String sessionNonce);
}
