package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import app.morphe.extension.shared.Utils;

/**
 * Map frame rate and render resolution scale (patch "Map frame rate", switch "map_frame_rate").
 * <p>
 * Controls the map's {@code SharedRendererFrameScheduler} frame interval on the {@code ImpressUpdate}
 * thread without slowing down Android UI, buttons, or touch dispatch (which stay at 60 Hz).
 * Supports fixed rates (15, 20, 30, 60 FPS) and Adaptive modes (20 FPS during normal cruise,
 * boosting to 30 or 60 FPS on map touch/drag/zoom with a 1.8 s fling tail), plus optional 3D map
 * surface resolution scaling (100%, 85%, 75%) that reduces GPU fill-rate while keeping UI crisp.
 */
@SuppressWarnings("unused")
public final class MapFrameRate {
    static final String TAG = "MorpheMapFrameRate";
    private static final String PREFS = "morphe_map_frame_rate";
    private static final String KEY_FPS_MODE = "fps_mode";
    private static final String KEY_RENDER_SCALE = "render_scale";

    static final String MODE_30 = "30";
    static final String MODE_20 = "20";
    static final String MODE_15 = "15";
    static final String MODE_60 = "60";
    static final String MODE_ADAPTIVE_20_60 = "adaptive_20_60";
    static final String MODE_ADAPTIVE_20_30 = "adaptive_20_30";

    private static final int CODE_30 = 0;
    private static final int CODE_20 = 1;
    private static final int CODE_15 = 2;
    private static final int CODE_60 = 3;
    private static final int CODE_ADAPTIVE_20_60 = 4;
    private static final int CODE_ADAPTIVE_20_30 = 5;

    private static final long INTERVAL_60_MS = 16L;
    private static final long INTERVAL_30_MS = 33L;
    private static final long INTERVAL_20_MS = 50L;
    private static final long INTERVAL_15_MS = 66L;

    private static final long TOUCH_BOOST_MS = 2_000L;
    private static final long FLING_TAIL_MS = 1_800L;

    private static final String[] MODES = {
            MODE_30, MODE_20, MODE_ADAPTIVE_20_60, MODE_ADAPTIVE_20_30, MODE_15, MODE_60
    };
    private static final int[] SCALES = {100, 85, 75};

    private static volatile Boolean safeOn;
    private static volatile boolean prefsLoaded;
    private static volatile int fpsModeCode = CODE_30;
    private static volatile int renderScalePct = 100;
    private static volatile long activeUntilMs;

    private MapFrameRate() {
    }

    // ---- Injection points ----

    /** Injection point: start of SharedRendererFrameScheduler's setFps(double) method. */
    public static double overrideFps(double mapsFps) {
        try {
            if (!enabled()) return mapsFps;
            ensureLoaded();
            switch (fpsModeCode) {
                case CODE_60: return 60.0;
                case CODE_30: return 30.0;
                case CODE_20: return 20.0;
                case CODE_15: return 15.0;
                case CODE_ADAPTIVE_20_60: return isTouchActive() ? 60.0 : 20.0;
                case CODE_ADAPTIVE_20_30: return isTouchActive() ? 30.0 : 20.0;
                default: return mapsFps;
            }
        } catch (Throwable ignored) {
            return mapsFps;
        }
    }

    /** Injection point: after reading the scheduler's min frame interval (j) inside doFrame(long). */
    public static long effectiveIntervalMs(long mapsIntervalMs) {
        try {
            if (!enabled()) return mapsIntervalMs;
            ensureLoaded();
            switch (fpsModeCode) {
                case CODE_60: return INTERVAL_60_MS;
                case CODE_30: return INTERVAL_30_MS;
                case CODE_20: return INTERVAL_20_MS;
                case CODE_15: return INTERVAL_15_MS;
                case CODE_ADAPTIVE_20_60: return isTouchActive() ? INTERVAL_60_MS : INTERVAL_20_MS;
                case CODE_ADAPTIVE_20_30: return isTouchActive() ? INTERVAL_30_MS : INTERVAL_20_MS;
                default: return mapsIntervalMs;
            }
        } catch (Throwable ignored) {
            return mapsIntervalMs;
        }
    }

    /** Injection point: start of the map SurfaceView's onTouchEvent(MotionEvent). */
    public static void onMapTouch(MotionEvent event) {
        if (event == null) return;
        int mode = fpsModeCode;
        if (mode != CODE_ADAPTIVE_20_60 && mode != CODE_ADAPTIVE_20_30) return;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN
                || action == MotionEvent.ACTION_POINTER_DOWN
                || action == MotionEvent.ACTION_MOVE) {
            activeUntilMs = SystemClock.elapsedRealtime() + TOUCH_BOOST_MS;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            activeUntilMs = SystemClock.elapsedRealtime() + FLING_TAIL_MS;
        }
    }

    /** Injection point: after clamping the map SurfaceHolder resolution scale (0.1f..1.0f). */
    public static float effectiveRenderScale(float mapsScale) {
        try {
            if (!enabled()) return mapsScale;
            ensureLoaded();
            int pct = renderScalePct;
            if (pct >= 100 || pct < 50) return mapsScale;
            float chosen = pct / 100.0f;
            float result = Math.min(mapsScale, chosen);
            ReportLog.i(TAG, "map render scale " + pct + "% (maps=" + mapsScale + " -> " + result + ")");
            return result;
        } catch (Throwable ignored) {
            return mapsScale;
        }
    }

    private static boolean isTouchActive() {
        long until = activeUntilMs;
        return until != 0L && SystemClock.elapsedRealtime() < until;
    }

    private static boolean enabled() {
        Boolean safe = safeOn;
        if (safe == null) {
            safe = SafeMode.on(SafeMode.MAP_FRAME_RATE);
            safeOn = safe;
        }
        return safe;
    }

    private static void ensureLoaded() {
        if (prefsLoaded) return;
        Context context = Utils.isContextSet() ? Utils.getContext() : null;
        if (context == null) return;
        loadFrom(context);
    }

    private static synchronized void loadFrom(Context context) {
        if (prefsLoaded) return;
        SharedPreferences p = prefs(context);
        fpsModeCode = parseModeCode(p.getString(KEY_FPS_MODE, MODE_30));
        renderScalePct = clampScale(p.getInt(KEY_RENDER_SCALE, 100));
        prefsLoaded = true;
    }

    static String chosenMode(Context context) {
        loadFrom(context);
        return codeToMode(fpsModeCode);
    }

    static int chosenScale(Context context) {
        loadFrom(context);
        return renderScalePct;
    }

    static void setMode(Context context, String mode) {
        int code = parseModeCode(mode);
        String canonical = codeToMode(code);
        prefs(context).edit().putString(KEY_FPS_MODE, canonical).apply();
        fpsModeCode = code;
        prefsLoaded = true;
        if (code != CODE_ADAPTIVE_20_60 && code != CODE_ADAPTIVE_20_30) {
            activeUntilMs = 0L;
        }
        ReportLog.i(TAG, "map FPS mode -> " + canonical);
        ReportBuilder.saveSnapshot(context.getApplicationContext(), false);
    }

    static void setRenderScale(Context context, int scalePct) {
        int clamped = clampScale(scalePct);
        prefs(context).edit().putInt(KEY_RENDER_SCALE, clamped).apply();
        renderScalePct = clamped;
        prefsLoaded = true;
        ReportLog.i(TAG, "map render scale -> " + clamped + "% (applies on next start)");
        ReportBuilder.saveSnapshot(context.getApplicationContext(), false);
    }

    private static int parseModeCode(String mode) {
        if (MODE_20.equals(mode)) return CODE_20;
        if (MODE_15.equals(mode)) return CODE_15;
        if (MODE_60.equals(mode)) return CODE_60;
        if (MODE_ADAPTIVE_20_60.equals(mode)) return CODE_ADAPTIVE_20_60;
        if (MODE_ADAPTIVE_20_30.equals(mode)) return CODE_ADAPTIVE_20_30;
        return CODE_30;
    }

    private static String codeToMode(int code) {
        switch (code) {
            case CODE_20: return MODE_20;
            case CODE_15: return MODE_15;
            case CODE_60: return MODE_60;
            case CODE_ADAPTIVE_20_60: return MODE_ADAPTIVE_20_60;
            case CODE_ADAPTIVE_20_30: return MODE_ADAPTIVE_20_30;
            default: return MODE_30;
        }
    }

    private static int clampScale(int scalePct) {
        if (scalePct == 75 || scalePct == 85 || scalePct == 100) return scalePct;
        return 100;
    }

    private static SharedPreferences prefs(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---- Settings row ----

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.isThai(context)
                ? "อัตราเฟรมและความละเอียดแผนที่"
                : "Map frame rate and resolution";
    }

    /** Injection point: the row subtitle. */
    public static String getSettingsSummary(Context context) {
        return summary(context, UiDensityPatch.isThai(context));
    }

    private static String summary(Context context, boolean thai) {
        if (!SafeMode.on(context, SafeMode.MAP_FRAME_RATE)) {
            return (thai ? "ปิดชั่วคราวใน " : "Off for now in ") + ReportPatch.reportPlace(context, thai);
        }
        String mode = chosenMode(context);
        int scale = chosenScale(context);
        String fpsPart = shortModeLabel(mode, thai);
        return thai
                ? fpsPart + " · ความละเอียด " + scale + "%"
                : fpsPart + " · " + scale + "% scale";
    }

    /** Injection point: the row's click action. */
    public static Runnable getSettingsAction(Context context, View container) {
        return () -> show(context, container);
    }

    private static void show(Context context, View container) {
        Activity activity = UiDensityPatch.findActivity(context);
        if (activity == null && container != null) activity = UiDensityPatch.findActivity(container.getContext());
        if (activity == null || activity.isFinishing()) {
            ReportLog.w(TAG, "No activity for the map frame rate dialog: " + context);
            return;
        }
        Activity host = activity;
        boolean thai = UiDensityPatch.isThai(host);
        String before = summary(host, thai);
        boolean featureOn = SafeMode.on(host, SafeMode.MAP_FRAME_RATE);

        M3.Builder builder = new M3.Builder(host).setTitle(getSettingsTitle(host));
        Context themed = builder.getContext();
        M3.Colors colors = builder.colors();
        LinearLayout content = new LinearLayout(themed);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(M3.px(themed, 24), M3.px(themed, 8), M3.px(themed, 24), M3.px(themed, 8));
        ScrollView root = new ScrollView(themed);
        root.addView(content);

        if (!featureOn) {
            TextView note = M3.text(themed, 15, colors.onSurfaceVariant, false);
            note.setText((thai ? "ปิดชั่วคราวอยู่ (เปิดคืนใน " : "Off for now (turn back on in ")
                    + ReportPatch.reportPlace(host, thai) + ")");
            note.setPadding(0, M3.px(themed, 8), 0, M3.px(themed, 12));
            content.addView(note);
        }

        // Section 1: Map frame rate
        content.addView(sectionHeader(themed, colors,
                thai ? "อัตราเฟรมแผนที่ (มีผลทันที)" : "Map frame rate (applies immediately)"));
        final TextView[] modeDots = new TextView[MODES.length];
        for (int i = 0; i < MODES.length; i++) {
            final String mode = MODES[i];
            View row = optionRow(themed, colors, modeTitle(mode, thai), modeDescription(mode, thai),
                    mode.equals(chosenMode(host)), featureOn, dot -> modeDots[0] = dot);
            // Store dot reference in tag for clean radio update.
            modeDots[i] = (TextView) row.getTag();
            row.setOnClickListener(v -> {
                if (!featureOn) return;
                setMode(host, mode);
                for (int j = 0; j < MODES.length; j++) {
                    updateRadioDot(modeDots[j], MODES[j].equals(mode), colors);
                }
            });
            content.addView(row);
        }

        // Section 2: Map render resolution scale
        View divider = new View(themed);
        divider.setBackgroundColor(colors.outline);
        LinearLayout.LayoutParams divParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, M3.px(themed, 1)));
        divParams.topMargin = M3.px(themed, 12);
        divParams.bottomMargin = M3.px(themed, 8);
        content.addView(divider, divParams);

        content.addView(sectionHeader(themed, colors,
                thai ? "ความละเอียดฉากแผนที่ (มีผลเมื่อเปิดแอปครั้งถัดไป)" : "Map render scale (applies on next start)"));
        final TextView[] scaleDots = new TextView[SCALES.length];
        for (int i = 0; i < SCALES.length; i++) {
            final int scale = SCALES[i];
            View row = optionRow(themed, colors, scaleTitle(scale, thai), scaleDescription(scale, thai),
                    scale == chosenScale(host), featureOn, null);
            scaleDots[i] = (TextView) row.getTag();
            row.setOnClickListener(v -> {
                if (!featureOn) return;
                setRenderScale(host, scale);
                for (int j = 0; j < SCALES.length; j++) {
                    updateRadioDot(scaleDots[j], SCALES[j] == scale, colors);
                }
            });
            content.addView(row);
        }

        builder.setView(root)
                .setPositiveButton(thai ? "ปิดหน้าต่าง" : "Close", null)
                .setOnDismissListener(dialog -> {
                    TextView row = findText(container != null ? container : host.getWindow().getDecorView(), before);
                    if (row != null) row.setText(summary(host, thai));
                })
                .show();
    }

    private static TextView sectionHeader(Context themed, M3.Colors colors, String text) {
        TextView header = M3.text(themed, 15, colors.primary, true);
        header.setText(text);
        header.setPadding(0, M3.px(themed, 8), 0, M3.px(themed, 6));
        return header;
    }

    private interface DotSink {
        void accept(TextView dot);
    }

    private static View optionRow(Context themed, M3.Colors colors, String titleText, String descText,
                                  boolean selected, boolean enabled, DotSink ignored) {
        LinearLayout row = new LinearLayout(themed);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(M3.px(themed, 56));
        row.setPadding(0, M3.px(themed, 6), 0, M3.px(themed, 6));
        row.setEnabled(enabled);
        M3.selectable(row, colors);

        TextView dot = M3.text(themed, 20, selected ? colors.primary : colors.onSurfaceVariant, true);
        dot.setText(selected ? "●" : "○");
        dot.setPadding(0, 0, M3.px(themed, 14), 0);
        row.addView(dot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setTag(dot);

        LinearLayout texts = new LinearLayout(themed);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = M3.text(themed, 17, enabled ? colors.onSurface : colors.onSurfaceVariant, false);
        title.setText(titleText);
        texts.addView(title);
        if (descText != null && !descText.isEmpty()) {
            TextView desc = M3.text(themed, 13, colors.onSurfaceVariant, false);
            desc.setText(descText);
            desc.setLineSpacing(0, 1.15f);
            texts.addView(desc);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private static void updateRadioDot(TextView dot, boolean selected, M3.Colors colors) {
        if (dot == null) return;
        dot.setText(selected ? "●" : "○");
        dot.setTextColor(selected ? colors.primary : colors.onSurfaceVariant);
    }

    private static String shortModeLabel(String mode, boolean thai) {
        switch (mode) {
            case MODE_20: return thai ? "20 เฟรม/วิ" : "20 FPS";
            case MODE_15: return thai ? "15 เฟรม/วิ" : "15 FPS";
            case MODE_60: return thai ? "60 เฟรม/วิ" : "60 FPS";
            case MODE_ADAPTIVE_20_60: return thai ? "อัตโนมัติ 20–60 เฟรม/วิ" : "Adaptive 20–60 FPS";
            case MODE_ADAPTIVE_20_30: return thai ? "อัตโนมัติ 20–30 เฟรม/วิ" : "Adaptive 20–30 FPS";
            default: return thai ? "30 เฟรม/วิ" : "30 FPS";
        }
    }

    private static String modeTitle(String mode, boolean thai) {
        switch (mode) {
            case MODE_20: return thai ? "20 เฟรม/วิ (แนะนำในเมือง)" : "20 FPS (recommended for city)";
            case MODE_15: return thai ? "15 เฟรม/วิ (ประหยัดสูงสุด)" : "15 FPS (power saver)";
            case MODE_60: return thai ? "60 เฟรม/วิ (ปลดล็อกสูงสุด)" : "60 FPS (unlocked)";
            case MODE_ADAPTIVE_20_60: return thai ? "อัตโนมัติ 20–60 เฟรม/วิ" : "Adaptive 20–60 FPS";
            case MODE_ADAPTIVE_20_30: return thai ? "อัตโนมัติ 20–30 เฟรม/วิ" : "Adaptive 20–30 FPS";
            default: return thai ? "30 เฟรม/วิ (ค่าเริ่มต้น)" : "30 FPS (default)";
        }
    }

    private static String modeDescription(String mode, boolean thai) {
        switch (mode) {
            case MODE_20:
                return thai ? "จังหวะนิ่ง 50 มิลลิวินาที ลดอาการกระตุกในเมืองและลดภาระเครื่อง ~33%"
                        : "Steady 50 ms pacing, eliminates city judder and cuts map load by ~33%";
            case MODE_15:
                return thai ? "ประหยัดซีพียูและความร้อนสูงสุด ปุ่มและสัมผัสยังลื่นปกติ"
                        : "Lowest CPU and heat; UI buttons and touch stay at 60 Hz";
            case MODE_60:
                return thai ? "ปลดล็อก 60 เฟรม/วิ ใช้เครื่องและความร้อนสูงกว่า"
                        : "Unlocked 60 FPS; higher CPU/GPU load and heat";
            case MODE_ADAPTIVE_20_60:
                return thai ? "นำทางปกติ 20 เฟรม/วิ เร่งเป็น 60 เฟรม/วิ ทันทีเมื่อแตะลากหรือซูม"
                        : "20 FPS while cruising; boosts to 60 FPS during touch, drag, and fling";
            case MODE_ADAPTIVE_20_30:
                return thai ? "นำทางปกติ 20 เฟรม/วิ เร่งเป็น 30 เฟรม/วิ ทันทีเมื่อแตะลากหรือซูม"
                        : "20 FPS while cruising; boosts to 30 FPS during touch, drag, and fling";
            default:
                return thai ? "ค่าเดิมของแผนที่" : "Maps' original frame rate";
        }
    }

    private static String scaleTitle(int scalePct, boolean thai) {
        switch (scalePct) {
            case 85: return thai ? "85% (สมดุล)" : "85% (balanced)";
            case 75: return thai ? "75% (ลื่นสูงสุดในเมือง)" : "75% (smoothest in city)";
            default: return thai ? "100% (ค่าเริ่มต้น)" : "100% (default)";
        }
    }

    private static String scaleDescription(int scalePct, boolean thai) {
        switch (scalePct) {
            case 85:
                return thai ? "ลดภาระวาดฉาก 3 มิติ ~28% ปุ่มและตัวอักษรยังคมชัด 100%"
                        : "Reduces 3D map GPU fill-rate by ~28%; UI text and buttons stay 100% sharp";
            case 75:
                return thai ? "ลดภาระวาดฉาก 3 มิติ ~44% ปุ่มและตัวอักษรยังคมชัด 100%"
                        : "Reduces 3D map GPU fill-rate by ~44%; UI text and buttons stay 100% sharp";
            default:
                return thai ? "ความละเอียดฉากแผนที่เดิมเต็มหน้าจอ" : "Native map surface resolution";
        }
    }

    private static TextView findText(View view, String text) {
        if (view instanceof TextView) {
            CharSequence shown = ((TextView) view).getText();
            return shown != null && text.contentEquals(shown) ? (TextView) view : null;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                TextView found = findText(group.getChildAt(index), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** For the problem report (main process). */
    static JSONObject report(Context context) throws JSONException {
        return new JSONObject()
                .put("on", SafeMode.on(context, SafeMode.MAP_FRAME_RATE))
                .put("fps_mode", chosenMode(context))
                .put("render_scale_pct", chosenScale(context));
    }
}
