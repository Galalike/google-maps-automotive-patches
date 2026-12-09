package app.morphe.extension.mapsautomotive.bridge;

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

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/** The Launcher v1 endpoint. Search and route sync remain unavailable pending Maps data hooks. */
public final class GlMapBridgeService extends Service {
    private static final int VERSION = 1;
    private static final String LAUNCHER_PACKAGE = "com.gl.launcher";
    // Verified against the GL Launcher v1.2.3.2 release APK. Development signers are excluded.
    private static final String LAUNCHER_SHA256 =
            "219ca207f340b2ef2081deaca6231a83953f204e8ffb5addc991eee3e09b6ecc";
    private static final long PROCESS_EPOCH = new SecureRandom().nextLong() >>> 1 | 1L;

    private final Object sessionLock = new Object();
    private Session session;

    private final class Session implements IBinder.DeathRecipient {
        final int uid;
        final String nonce;
        final IGlMapBridgeCallback callback;
        final IBinder binder;

        Session(int uid, String nonce, IGlMapBridgeCallback callback) {
            this.uid = uid;
            this.nonce = nonce;
            this.callback = callback;
            this.binder = callback.asBinder();
        }

        @Override
        public void binderDied() {
            synchronized (sessionLock) {
                if (session == this) session = null;
            }
        }
    }

    private final IGlMapBridgeService.Stub endpoint = new IGlMapBridgeService.Stub() {
        @Override
        public Bundle handshake(int clientVersion, String nonce, IGlMapBridgeCallback callback)
                throws RemoteException {
            int uid = verifyCaller();
            if (clientVersion != VERSION) return handshakeReply("UNSUPPORTED_VERSION");
            if (nonce == null || nonce.isEmpty() || nonce.length() > 128 || callback == null) {
                throw new IllegalArgumentException("Invalid bridge session");
            }
            Session next = new Session(uid, nonce, callback);
            synchronized (sessionLock) {
                next.binder.linkToDeath(next, 0);
                clearSessionLocked();
                session = next;
            }
            return handshakeReply("OK");
        }

        @Override
        public void requestSearch(int version, String nonce, long requestId, String query, int limit)
                throws RemoteException {
            int uid = verifyCaller();
            Session current;
            synchronized (sessionLock) {
                current = requireSessionLocked(uid, nonce);
            }
            // No asynchronous work or search data is queued before Maps hooks are enabled.
            current.callback.onSearchResult(VERSION, current.nonce, requestId,
                    searchStatus(version, requestId, query, limit),
                    new String[0], new double[0], new double[0]);
        }

        @Override
        public void cancelSearch(String nonce, long requestId) {
            int uid = verifyCaller();
            synchronized (sessionLock) {
                requireSessionLocked(uid, nonce);
                // Search returns immediately in this build, so there is no pending work to cancel.
            }
        }

        @Override
        public void unregisterCallback(String nonce, IGlMapBridgeCallback callback) {
            int uid = verifyCaller();
            synchronized (sessionLock) {
                Session current = requireSessionLocked(uid, nonce);
                if (callback == null || current.binder != callback.asBinder()) {
                    throw new SecurityException("Bridge callback mismatch");
                }
                clearSessionLocked();
            }
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return endpoint;
    }

    @Override
    public void onDestroy() {
        synchronized (sessionLock) {
            clearSessionLocked();
        }
        super.onDestroy();
    }

    private Session requireSessionLocked(int uid, String nonce) {
        if (session == null || session.uid != uid || !session.nonce.equals(nonce)) {
            throw new SecurityException("Bridge session mismatch");
        }
        return session;
    }

    private void clearSessionLocked() {
        if (session != null) {
            session.binder.unlinkToDeath(session, 0);
            session = null;
        }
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

    private static Bundle handshakeReply(String status) {
        Bundle capabilities = new Bundle();
        capabilities.putBoolean("searchAlongRoute", false);
        capabilities.putBoolean("searchNearby", false);
        capabilities.putBoolean("addWaypoint", false);
        capabilities.putBoolean("avoidTolls", false);
        capabilities.putBoolean("routeSync", false);
        Bundle result = new Bundle();
        result.putInt("version", VERSION);
        result.putString("status", status);
        result.putLong("sessionEpoch", PROCESS_EPOCH);
        result.putBundle("capabilities", capabilities);
        return result;
    }

    static String searchStatus(int version, long requestId, String query, int limit) {
        if (version != VERSION || requestId <= 0 || limit < 1 || limit > 5 ||
                query == null || query.length() > 160 || query.trim().isEmpty()) {
            return "INVALID_REQUEST";
        }
        return "NOT_READY";
    }
}
