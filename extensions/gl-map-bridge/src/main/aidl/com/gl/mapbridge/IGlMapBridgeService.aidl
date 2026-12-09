package com.gl.mapbridge;

import android.os.Bundle;
import com.gl.mapbridge.IGlMapBridgeCallback;

interface IGlMapBridgeService {
    Bundle handshake(int clientVersion, String sessionNonce, IGlMapBridgeCallback callback);
    void requestSearch(int version, String sessionNonce, long requestId, String query, int limit);
    void cancelSearch(String sessionNonce, long requestId);
    void unregisterCallback(String sessionNonce, IGlMapBridgeCallback callback);
    boolean setAvoidTolls(String sessionNonce, boolean avoidTolls);
}
