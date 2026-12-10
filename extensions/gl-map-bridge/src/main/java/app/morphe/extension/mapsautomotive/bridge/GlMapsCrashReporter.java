package app.morphe.extension.mapsautomotive.bridge;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Captures uncaught Java exceptions and severe non-fatal Bridge errors inside
 * Google Maps Automotive and forwards them to GL Launcher via an explicit broadcast.
 *
 * Design guarantees:
 * - Idempotent installation of Thread.setDefaultUncaughtExceptionHandler.
 * - Always chains to the previous default UncaughtExceptionHandler in a finally block.
 * - Never stores API keys, endpoints, search queries, or user coordinates.
 * - Wraps all operations in try/catch(Throwable) so reporting can never crash or hang Maps.
 */
public final class GlMapsCrashReporter {
    public static final String ACTION_CRASH_REPORT = "com.gl.launcher.action.GL_MAPS_CRASH_REPORT";
    public static final String TARGET_PACKAGE = "com.gl.launcher";

    public static final String EXTRA_EXCEPTION_CLASS = "exception_class";
    public static final String EXTRA_EXCEPTION_MESSAGE = "exception_message";
    public static final String EXTRA_STACK_TRACE = "stack_trace";
    public static final String EXTRA_MAPS_VERSION = "maps_version";
    public static final String EXTRA_LAST_ACTION = "last_action";
    public static final String EXTRA_TIMESTAMP_MS = "timestamp_ms";

    static final int MAX_STACK_TRACE_CHARS = 8192;
    static final long NON_FATAL_RATE_LIMIT_MS = 60_000L;
    private static final int MAX_RATE_LIMIT_ENTRIES = 64;
    private static final String TRUNCATED_SUFFIX = "\n... [truncated]";

    private static final Object INSTALL_LOCK = new Object();
    private static volatile boolean installed;
    private static volatile Context appContext;
    private static volatile String cachedMapsVersion = "unknown";

    private static volatile String lastActionName = "none";
    private static volatile long lastActionTimestampMs = 0L;

    private static final ConcurrentHashMap<String, Long> nonFatalLastSentMs = new ConcurrentHashMap<>();

    interface Clock {
        long nowMs();
    }

    interface Broadcaster {
        void send(CrashPayload payload);
    }

    interface IntentPopulator {
        void setAction(String action);
        void setPackage(String pkg);
        void putStringExtra(String key, String value);
        void putLongExtra(String key, long value);
    }

    static final class CrashPayload {
        final String action;
        final String targetPackage;
        final String exceptionClass;
        final String exceptionMessage;
        final String stackTrace;
        final String mapsVersion;
        final String lastAction;
        final long timestampMs;

        CrashPayload(
                String action,
                String targetPackage,
                String exceptionClass,
                String exceptionMessage,
                String stackTrace,
                String mapsVersion,
                String lastAction,
                long timestampMs
        ) {
            this.action = action;
            this.targetPackage = targetPackage;
            this.exceptionClass = exceptionClass;
            this.exceptionMessage = exceptionMessage;
            this.stackTrace = stackTrace;
            this.mapsVersion = mapsVersion;
            this.lastAction = lastAction;
            this.timestampMs = timestampMs;
        }
    }

    private static volatile Clock clock = System::currentTimeMillis;
    private static volatile Broadcaster broadcaster = GlMapsCrashReporter::sendViaAndroidBroadcast;

    private GlMapsCrashReporter() {
    }

    /**
     * Installs the uncaught exception handler once (idempotent) and caches Maps version metadata.
     */
    public static void install(Context context) {
        try {
            if (context != null) {
                Context resolved = context.getApplicationContext();
                appContext = resolved != null ? resolved : context;
                cachedMapsVersion = resolveMapsVersion(appContext);
            }
            installHandlerIdempotent();
        } catch (Throwable ignored) {
            // Never disrupt service startup.
        }
    }

    static void installHandlerIdempotent() {
        synchronized (INSTALL_LOCK) {
            if (installed) {
                return;
            }
            Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
            if (current instanceof GlMapsUncaughtHandler) {
                installed = true;
                return;
            }
            Thread.setDefaultUncaughtExceptionHandler(new GlMapsUncaughtHandler(current));
            installed = true;
        }
    }

    /**
     * Records the latest high-level Binder action name (never store user queries or coordinates).
     */
    public static void recordAction(String action) {
        try {
            if (action == null || action.trim().isEmpty()) {
                return;
            }
            lastActionName = action.trim();
            lastActionTimestampMs = clock.nowMs();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Reports a caught severe Throwable from Bridge operations with per-signature rate limiting.
     */
    public static void reportNonFatal(String action, Throwable throwable) {
        try {
            if (throwable == null) {
                return;
            }
            long nowMs = clock.nowMs();
            String safeAction = (action != null && !action.trim().isEmpty()) ? action.trim() : "unknown";
            String exClass = safeExceptionClass(throwable);
            String signature = exClass + ":" + safeAction;

            Long prevSent = nonFatalLastSentMs.get(signature);
            if (prevSent != null && (nowMs - prevSent) < NON_FATAL_RATE_LIMIT_MS) {
                return;
            }
            if (nonFatalLastSentMs.size() >= MAX_RATE_LIMIT_ENTRIES) {
                nonFatalLastSentMs.clear();
            }
            nonFatalLastSentMs.put(signature, nowMs);

            String formattedAction = "non_fatal:" + safeAction + " (" + formatLastAction(nowMs) + ")";
            CrashPayload payload = buildPayload(throwable, formattedAction, nowMs);
            broadcaster.send(payload);
        } catch (Throwable ignored) {
            // Never propagate reporter errors.
        }
    }

    static void handleUncaught(Throwable throwable) {
        try {
            long nowMs = clock.nowMs();
            CrashPayload payload = buildPayload(throwable, formatLastAction(nowMs), nowMs);
            broadcaster.send(payload);
        } catch (Throwable ignored) {
            // Never fail inside uncaught exception handler.
        }
    }

    static CrashPayload buildPayload(Throwable throwable, String actionSummary, long nowMs) {
        String exClass = safeExceptionClass(throwable);
        String exMessage = safeExceptionMessage(throwable);
        String stackTrace = formatStackTrace(throwable, MAX_STACK_TRACE_CHARS);
        String version = cachedMapsVersion != null && !cachedMapsVersion.isEmpty()
                ? cachedMapsVersion
                : "unknown";
        String actionText = actionSummary != null && !actionSummary.isEmpty()
                ? actionSummary
                : "none";
        return new CrashPayload(
                ACTION_CRASH_REPORT,
                TARGET_PACKAGE,
                exClass,
                exMessage,
                stackTrace,
                version,
                actionText,
                nowMs
        );
    }

    static String formatLastAction(long nowMs) {
        String name = lastActionName;
        long ts = lastActionTimestampMs;
        if (name == null || name.isEmpty() || "none".equals(name) || ts <= 0L) {
            return "none";
        }
        long deltaSec = Math.max(0L, (nowMs - ts) / 1000L);
        return name + " (" + deltaSec + "s ago)";
    }

    static String formatStackTrace(Throwable throwable, int maxChars) {
        if (throwable == null) {
            return "";
        }
        String raw;
        try {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            throwable.printStackTrace(pw);
            pw.flush();
            raw = sw.toString();
        } catch (Throwable fallbackErr) {
            raw = safeExceptionClass(throwable) + ": " + safeExceptionMessage(throwable);
        }
        return truncateStackTrace(raw, maxChars);
    }

    static String truncateStackTrace(String trace, int maxChars) {
        if (trace == null) {
            return "";
        }
        if (maxChars <= 0) {
            return "";
        }
        if (trace.length() <= maxChars) {
            return trace;
        }
        if (maxChars <= TRUNCATED_SUFFIX.length()) {
            return trace.substring(0, maxChars);
        }
        return trace.substring(0, maxChars - TRUNCATED_SUFFIX.length()) + TRUNCATED_SUFFIX;
    }

    static void populateIntent(IntentPopulator populator, CrashPayload payload) {
        populator.setAction(payload.action);
        populator.setPackage(payload.targetPackage);
        populator.putStringExtra(EXTRA_EXCEPTION_CLASS, payload.exceptionClass);
        populator.putStringExtra(EXTRA_EXCEPTION_MESSAGE, payload.exceptionMessage);
        populator.putStringExtra(EXTRA_STACK_TRACE, payload.stackTrace);
        populator.putStringExtra(EXTRA_MAPS_VERSION, payload.mapsVersion);
        populator.putStringExtra(EXTRA_LAST_ACTION, payload.lastAction);
        populator.putLongExtra(EXTRA_TIMESTAMP_MS, payload.timestampMs);
    }

    static Intent toIntent(CrashPayload payload) {
        final Intent intent = new Intent();
        populateIntent(new IntentPopulator() {
            @Override
            public void setAction(String action) {
                intent.setAction(action);
            }

            @Override
            public void setPackage(String pkg) {
                intent.setPackage(pkg);
            }

            @Override
            public void putStringExtra(String key, String value) {
                intent.putExtra(key, value);
            }

            @Override
            public void putLongExtra(String key, long value) {
                intent.putExtra(key, value);
            }
        }, payload);
        return intent;
    }

    private static void sendViaAndroidBroadcast(CrashPayload payload) {
        try {
            Context ctx = appContext;
            if (ctx == null || payload == null) {
                return;
            }
            Intent intent = toIntent(payload);
            ctx.sendBroadcast(intent);
        } catch (Throwable ignored) {
            // Never throw from broadcast dispatch.
        }
    }

    private static String resolveMapsVersion(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) {
                return "unknown";
            }
            PackageInfo info = pm.getPackageInfo(ctx.getPackageName(), 0);
            if (info != null && info.versionName != null && !info.versionName.trim().isEmpty()) {
                return info.versionName.trim();
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static String safeExceptionClass(Throwable t) {
        if (t == null) {
            return "UnknownThrowable";
        }
        try {
            return t.getClass().getName();
        } catch (Throwable ignored) {
            return "UnknownThrowable";
        }
    }

    private static String safeExceptionMessage(Throwable t) {
        if (t == null) {
            return "";
        }
        try {
            String msg = t.getMessage();
            return msg != null ? msg : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    static final class GlMapsUncaughtHandler implements Thread.UncaughtExceptionHandler {
        final Thread.UncaughtExceptionHandler previous;

        GlMapsUncaughtHandler(Thread.UncaughtExceptionHandler previous) {
            this.previous = previous;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable throwable) {
            try {
                handleUncaught(throwable);
            } catch (Throwable ignored) {
                // Swallow any error from crash reporting.
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                }
            }
        }
    }

    // ---- Test helpers ----

    static void resetForTest(Thread.UncaughtExceptionHandler restoreHandler) {
        synchronized (INSTALL_LOCK) {
            installed = false;
            Thread.setDefaultUncaughtExceptionHandler(restoreHandler);
        }
        appContext = null;
        cachedMapsVersion = "unknown";
        lastActionName = "none";
        lastActionTimestampMs = 0L;
        nonFatalLastSentMs.clear();
        clock = System::currentTimeMillis;
        broadcaster = GlMapsCrashReporter::sendViaAndroidBroadcast;
    }

    static void setClockForTest(Clock testClock) {
        clock = testClock != null ? testClock : System::currentTimeMillis;
    }

    static void setBroadcasterForTest(Broadcaster testBroadcaster) {
        broadcaster = testBroadcaster != null ? testBroadcaster : GlMapsCrashReporter::sendViaAndroidBroadcast;
    }

    static void setMapsVersionForTest(String version) {
        cachedMapsVersion = version != null ? version : "unknown";
    }
}
