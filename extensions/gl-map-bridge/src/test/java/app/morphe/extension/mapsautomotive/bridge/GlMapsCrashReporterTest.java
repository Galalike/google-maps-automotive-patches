package app.morphe.extension.mapsautomotive.bridge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class GlMapsCrashReporterTest {
    private Thread.UncaughtExceptionHandler originalDefaultHandler;

    @Before
    public void setUp() {
        originalDefaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        GlMapsCrashReporter.resetForTest(originalDefaultHandler);
    }

    @After
    public void tearDown() {
        GlMapsCrashReporter.resetForTest(originalDefaultHandler);
    }

    @Test
    public void populateIntentSetsExpectedActionPackageAndAllExtras() {
        AtomicLong now = new AtomicLong(1_700_000_000_000L);
        GlMapsCrashReporter.setClockForTest(now::get);
        GlMapsCrashReporter.setMapsVersionForTest("26.10.120003.E");
        GlMapsCrashReporter.recordAction("searchPlaces");
        now.addAndGet(5_000L);

        IllegalStateException error = new IllegalStateException("boom");
        GlMapsCrashReporter.CrashPayload payload = GlMapsCrashReporter.buildPayload(
                error,
                GlMapsCrashReporter.formatLastAction(now.get()),
                now.get()
        );

        final AtomicReference<String> actionRef = new AtomicReference<>();
        final AtomicReference<String> pkgRef = new AtomicReference<>();
        final Map<String, String> stringExtras = new HashMap<>();
        final Map<String, Long> longExtras = new HashMap<>();

        GlMapsCrashReporter.populateIntent(new GlMapsCrashReporter.IntentPopulator() {
            @Override
            public void setAction(String action) {
                actionRef.set(action);
            }

            @Override
            public void setPackage(String pkg) {
                pkgRef.set(pkg);
            }

            @Override
            public void putStringExtra(String key, String value) {
                stringExtras.put(key, value);
            }

            @Override
            public void putLongExtra(String key, long value) {
                longExtras.put(key, value);
            }
        }, payload);

        assertEquals("com.gl.launcher.action.GL_MAPS_CRASH_REPORT", actionRef.get());
        assertEquals("com.gl.launcher", pkgRef.get());
        assertEquals("java.lang.IllegalStateException", stringExtras.get("exception_class"));
        assertEquals("boom", stringExtras.get("exception_message"));
        assertNotNull(stringExtras.get("stack_trace"));
        assertTrue(stringExtras.get("stack_trace").contains("IllegalStateException: boom"));
        assertEquals("26.10.120003.E", stringExtras.get("maps_version"));
        assertEquals("searchPlaces (5s ago)", stringExtras.get("last_action"));
        assertEquals(Long.valueOf(1_700_000_005_000L), longExtras.get("timestamp_ms"));
    }

    @Test
    public void truncatesStackTraceAt8192Chars() {
        StringBuilder longTrace = new StringBuilder();
        for (int i = 0; i < 12_000; i++) {
            longTrace.append('x');
        }
        String truncated = GlMapsCrashReporter.truncateStackTrace(
                longTrace.toString(),
                GlMapsCrashReporter.MAX_STACK_TRACE_CHARS
        );
        assertEquals(8192, truncated.length());
        assertTrue(truncated.endsWith("\n... [truncated]"));

        String shortTrace = "short";
        assertEquals(shortTrace, GlMapsCrashReporter.truncateStackTrace(shortTrace, 8192));
    }

    @Test
    public void uncaughtHandlerChainsToPreviousDefaultHandlerAndIsIdempotent() {
        AtomicInteger prevCalls = new AtomicInteger(0);
        AtomicReference<Throwable> prevThrowable = new AtomicReference<>();
        Thread.UncaughtExceptionHandler sentinel = (t, e) -> {
            prevCalls.incrementAndGet();
            prevThrowable.set(e);
        };
        Thread.setDefaultUncaughtExceptionHandler(sentinel);

        List<GlMapsCrashReporter.CrashPayload> sent = new ArrayList<>();
        AtomicLong now = new AtomicLong(1_700_000_100_000L);
        GlMapsCrashReporter.setClockForTest(now::get);
        GlMapsCrashReporter.setMapsVersionForTest("26.10.120003.E");
        GlMapsCrashReporter.setBroadcasterForTest(sent::add);

        GlMapsCrashReporter.installHandlerIdempotent();
        Thread.UncaughtExceptionHandler installedFirst = Thread.getDefaultUncaughtExceptionHandler();
        GlMapsCrashReporter.installHandlerIdempotent();
        Thread.UncaughtExceptionHandler installedSecond = Thread.getDefaultUncaughtExceptionHandler();

        assertSame("Install must be idempotent and not wrap twice", installedFirst, installedSecond);

        GlMapsCrashReporter.recordAction("setAvoidTolls");
        now.addAndGet(12_000L);

        RuntimeException crash = new RuntimeException("fatal-test");
        installedFirst.uncaughtException(Thread.currentThread(), crash);

        assertEquals(1, sent.size());
        assertEquals("java.lang.RuntimeException", sent.get(0).exceptionClass);
        assertEquals("fatal-test", sent.get(0).exceptionMessage);
        assertEquals("setAvoidTolls (12s ago)", sent.get(0).lastAction);
        assertEquals(1, prevCalls.get());
        assertSame(crash, prevThrowable.get());
    }

    @Test
    public void uncaughtHandlerStillChainsPreviousWhenBroadcasterThrows() {
        AtomicInteger prevCalls = new AtomicInteger(0);
        Thread.UncaughtExceptionHandler sentinel = (t, e) -> prevCalls.incrementAndGet();
        Thread.setDefaultUncaughtExceptionHandler(sentinel);

        GlMapsCrashReporter.setBroadcasterForTest(payload -> {
            throw new RuntimeException("broadcast-failed");
        });
        GlMapsCrashReporter.installHandlerIdempotent();

        Thread.UncaughtExceptionHandler handler = Thread.getDefaultUncaughtExceptionHandler();
        handler.uncaughtException(Thread.currentThread(), new NullPointerException("npe"));

        assertEquals("Previous handler must still be chained even if broadcaster throws", 1, prevCalls.get());
    }

    @Test
    public void nonFatalReportRateLimitsPerSignatureFor60Seconds() {
        AtomicLong now = new AtomicLong(1_700_000_200_000L);
        List<GlMapsCrashReporter.CrashPayload> sent = new ArrayList<>();
        GlMapsCrashReporter.setClockForTest(now::get);
        GlMapsCrashReporter.setMapsVersionForTest("26.10.120003.E");
        GlMapsCrashReporter.setBroadcasterForTest(sent::add);

        GlMapsCrashReporter.reportNonFatal("searchPlaces", new IllegalArgumentException("bad-1"));
        assertEquals(1, sent.size());
        assertTrue(sent.get(0).lastAction.startsWith("non_fatal:searchPlaces"));

        // Same signature within 60s -> suppressed
        now.addAndGet(30_000L);
        GlMapsCrashReporter.reportNonFatal("searchPlaces", new IllegalArgumentException("bad-2"));
        assertEquals(1, sent.size());

        // Different action signature -> allowed immediately
        GlMapsCrashReporter.reportNonFatal("setAvoidTolls", new IllegalArgumentException("bad-3"));
        assertEquals(2, sent.size());

        // Original signature after >= 60s -> allowed again
        now.addAndGet(30_000L);
        GlMapsCrashReporter.reportNonFatal("searchPlaces", new IllegalArgumentException("bad-4"));
        assertEquals(3, sent.size());
    }

    @Test
    public void reportNonFatalNeverThrowsWhenBroadcasterFails() {
        GlMapsCrashReporter.setBroadcasterForTest(payload -> {
            throw new AssertionError("boom-in-broadcaster");
        });
        GlMapsCrashReporter.reportNonFatal("routeSync", new IllegalStateException("hook-err"));
    }
}
