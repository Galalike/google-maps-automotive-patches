package app.morphe.extension.mapsautomotive.bridge;

import android.app.Application;
import android.os.Bundle;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * Validates and dispatches all 10 GlMapBridge v2 commands with capability enforcement,
 * circuit-breaker failure accounting, listEpoch verification, and sync/async response semantics.
 */
final class CommandRouter {
    // Supported command names
    static final String CMD_NAVIGATE = "NAVIGATE";
    static final String CMD_ADD_STOP = "ADD_STOP";
    static final String CMD_REMOVE_STOP = "REMOVE_STOP";
    static final String CMD_CANCEL_NAVIGATION = "CANCEL_NAVIGATION";
    static final String CMD_OPEN_NATIVE_SEARCH = "OPEN_NATIVE_SEARCH";
    static final String CMD_SELECT_SEARCH_RESULT = "SELECT_SEARCH_RESULT";
    static final String CMD_SET_ROUTE_OPTIONS = "SET_ROUTE_OPTIONS";
    static final String CMD_SELECT_ALTERNATE_ROUTE = "SELECT_ALTERNATE_ROUTE";
    static final String CMD_SET_VOICE_GUIDANCE = "SET_VOICE_GUIDANCE";
    static final String CMD_MAP_CAMERA = "MAP_CAMERA";
    static final String CMD_GET_SAVED_PLACES = "GET_SAVED_PLACES";

    // Standard statuses
    static final String STATUS_OK = "OK";
    static final String STATUS_ACCEPTED_ASYNC = "ACCEPTED_ASYNC";
    static final String STATUS_UNSUPPORTED_CAPABILITY = "UNSUPPORTED_CAPABILITY";
    static final String STATUS_INVALID_ARGS = "INVALID_ARGS";
    static final String STATUS_STALE_EPOCH = "STALE_EPOCH";
    static final String STATUS_NO_ACTIVE_ROUTE = "NO_ACTIVE_ROUTE";
    static final String STATUS_NO_VISIBLE_LIST = "NO_VISIBLE_LIST";
    static final String STATUS_INDEX_OUT_OF_RANGE = "INDEX_OUT_OF_RANGE";
    static final String STATUS_MAPS_NOT_IN_FOREGROUND = "MAPS_NOT_IN_FOREGROUND";
    static final String STATUS_EXECUTION_FAILED = "EXECUTION_FAILED";

    /**
     * Pure-Java abstraction over command arguments so unit tests don't require Android Bundle mocks.
     */
    interface ArgsReader {
        boolean containsKey(String key);
        String getString(String key, String defaultValue);
        boolean getBoolean(String key, boolean defaultValue);
        int getInt(String key, int defaultValue);
        long getLong(String key, long defaultValue);
        float getFloat(String key, float defaultValue);
        double getDouble(String key, double defaultValue);
    }

    static ArgsReader wrapBundle(final Bundle b) {
        return new ArgsReader() {
            @Override public boolean containsKey(String key) { return b != null && b.containsKey(key); }
            @Override public String getString(String key, String def) {
                if (b == null || !b.containsKey(key)) return def;
                String v = b.getString(key);
                return v != null ? v : def;
            }
            @Override public boolean getBoolean(String key, boolean def) { return b != null ? b.getBoolean(key, def) : def; }
            @Override public int getInt(String key, int def) { return b != null ? b.getInt(key, def) : def; }
            @Override public long getLong(String key, long def) { return b != null ? b.getLong(key, def) : def; }
            @Override public float getFloat(String key, float def) { return b != null ? b.getFloat(key, def) : def; }
            @Override public double getDouble(String key, double def) { return b != null ? b.getDouble(key, def) : def; }
        };
    }

    static final class CommandOutcome {
        final long commandId;
        final String command;
        final String status;
        final String reasonCode;
        final Bundle resultBundle;

        CommandOutcome(long commandId, String command, String status, String reasonCode, Bundle resultBundle) {
            this.commandId = commandId;
            this.command = command != null ? command : "";
            this.status = status != null ? status : STATUS_EXECUTION_FAILED;
            this.reasonCode = reasonCode != null ? reasonCode : "";
            this.resultBundle = resultBundle;
        }

        Bundle toAckBundle() {
            Bundle b = new Bundle();
            b.putLong("commandId", commandId);
            b.putString("status", status);
            b.putString("reasonCode", reasonCode);
            if (resultBundle != null) {
                b.putBundle("result", resultBundle);
            }
            return b;
        }
    }

    interface AsyncResultSink {
        void onResult(CommandOutcome outcome);
    }

    interface CommandBackend {
        CommandOutcome navigate(Application app, long commandId, double lat, double lon, String name, String placeId, String alias);
        CommandOutcome addStop(Application app, long commandId, double lat, double lon, String name, String placeId, String position);
        default CommandOutcome addStop(Application app, long commandId, double lat, double lon, String name, String placeId, String alias, String position) {
            return addStop(app, commandId, lat, lon, name, placeId, position);
        }
        default CommandOutcome addStop(Application app, long commandId, double lat, double lon, String name, String placeId, String alias, String position, int insertIndex) {
            return addStop(app, commandId, lat, lon, name, placeId, alias, position);
        }
        default boolean hasLiveActiveRoute(Application app) {
            return false;
        }
        CommandOutcome removeStop(Application app, long commandId, int waypointIndex);
        CommandOutcome cancelNavigation(Application app, long commandId);
        CommandOutcome openNativeSearch(
                Application app,
                long commandId,
                String query,
                boolean alongRoute,
                boolean aheadOnly,
                int maxDetourM,
                int maxDetourSec,
                String categoryPreset,
                boolean bringToFront
        );
        CommandOutcome selectSearchResult(
                Application app,
                long commandId,
                int index1Based,
                String action,
                BridgeStateStore.SearchUiItem item
        );
        BridgeStateStore.RouteOptionsSnapshot setRouteOptions(
                Application app,
                Boolean avoidTolls,
                Boolean avoidHighways,
                Boolean avoidFerries
        );
        CommandOutcome selectAlternateRoute(Application app, long commandId, int routeIndex, String routeId);
        BridgeStateStore.VoiceSnapshot setVoiceGuidance(Application app, String mode);
        BridgeStateStore.CameraSnapshot controlMapCamera(Application app, String action, float zoomLevel);
        default BridgeStateStore.SavedPlacesSnapshot getSavedPlaces(Application app, String query, String label, int limit) {
            return BridgeStateStore.SavedPlacesSnapshot.unavailable("UNIMPLEMENTED", System.currentTimeMillis());
        }
        boolean isActivityReady();
    }

    private final BridgeCapabilityRegistry capabilities;
    private final BridgeStateStore stateStore;
    private final ExecutorService asyncExecutor;

    CommandRouter(
            BridgeCapabilityRegistry capabilities,
            BridgeStateStore stateStore,
            ExecutorService asyncExecutor
    ) {
        this.capabilities = capabilities;
        this.stateStore = stateStore;
        this.asyncExecutor = asyncExecutor;
    }

    CommandOutcome dispatch(
            final Application app,
            final long commandId,
            final String command,
            final ArgsReader args,
            final CommandBackend backend,
            final AsyncResultSink asyncSink
    ) {
        if (commandId <= 0 || command == null || command.trim().isEmpty()) {
            return new CommandOutcome(commandId, command, STATUS_INVALID_ARGS, "MISSING_COMMAND_OR_ID", null);
        }
        if (backend == null) {
            return new CommandOutcome(commandId, command, STATUS_EXECUTION_FAILED, "BACKEND_UNAVAILABLE", null);
        }
        final String cmd = command.trim().toUpperCase(Locale.US);
        GlMapsCrashReporter.recordAction("cmd:" + cmd);

        switch (cmd) {
            case CMD_NAVIGATE:
                return handleNavigate(app, commandId, args, backend, asyncSink);
            case CMD_ADD_STOP:
                return handleAddStop(app, commandId, args, backend, asyncSink);
            case CMD_REMOVE_STOP:
                return handleRemoveStop(app, commandId, args, backend, asyncSink);
            case CMD_CANCEL_NAVIGATION:
                return handleCancelNavigation(app, commandId, backend, asyncSink);
            case CMD_OPEN_NATIVE_SEARCH:
                return handleOpenNativeSearch(app, commandId, args, backend, asyncSink);
            case CMD_SELECT_SEARCH_RESULT:
                return handleSelectSearchResult(app, commandId, args, backend, asyncSink);
            case CMD_SET_ROUTE_OPTIONS:
                return handleSetRouteOptions(app, commandId, args, backend);
            case CMD_SELECT_ALTERNATE_ROUTE:
                return handleSelectAlternateRoute(app, commandId, args, backend, asyncSink);
            case CMD_SET_VOICE_GUIDANCE:
                return handleSetVoiceGuidance(app, commandId, args, backend);
            case CMD_MAP_CAMERA:
                return handleMapCamera(app, commandId, args, backend);
            case CMD_GET_SAVED_PLACES:
                return handleGetSavedPlaces(app, commandId, args, backend);
            default:
                return new CommandOutcome(commandId, cmd, STATUS_INVALID_ARGS, "UNKNOWN_COMMAND", null);
        }
    }

    private CommandOutcome handleNavigate(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend,
            AsyncResultSink sink
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_NATIVE_NAVIGATE)) {
            return unsupported(commandId, CMD_NAVIGATE, BridgeCapabilityRegistry.CAP_NATIVE_NAVIGATE);
        }
        double lat = args.getDouble("lat", Double.NaN);
        double lon = args.getDouble("lon", Double.NaN);
        String name = args.getString("name", "").trim();
        String placeId = args.getString("placeId", "").trim();
        String alias = args.getString("alias", "").trim().toUpperCase(Locale.US);
        boolean hasAliasTarget = isValidAliasTarget(alias, name);
        if (!GlMapBridgeService.isValidWgs84(lat, lon) && placeId.isEmpty() && !hasAliasTarget) {
            return new CommandOutcome(commandId, CMD_NAVIGATE, STATUS_INVALID_ARGS, "INVALID_DESTINATION", null);
        }

        Boolean avoidTolls = args.containsKey("avoidTolls") ? args.getBoolean("avoidTolls", false) : null;
        Boolean avoidHighways = args.containsKey("avoidHighways") ? args.getBoolean("avoidHighways", false) : null;
        Boolean avoidFerries = args.containsKey("avoidFerries") ? args.getBoolean("avoidFerries", false) : null;
        if ((avoidHighways != null || avoidFerries != null)
                && !capabilities.isEnabled(BridgeCapabilityRegistry.CAP_ROUTE_OPTIONS_FULL)) {
            return unsupported(commandId, CMD_NAVIGATE, BridgeCapabilityRegistry.CAP_ROUTE_OPTIONS_FULL);
        }
        if (avoidTolls != null && !capabilities.isEnabled(BridgeCapabilityRegistry.CAP_AVOID_TOLLS)) {
            return unsupported(commandId, CMD_NAVIGATE, BridgeCapabilityRegistry.CAP_AVOID_TOLLS);
        }

        runAsync(commandId, CMD_NAVIGATE, BridgeCapabilityRegistry.CAP_NATIVE_NAVIGATE, sink, () -> {
            if (avoidTolls != null || avoidHighways != null || avoidFerries != null) {
                BridgeStateStore.RouteOptionsSnapshot opts =
                        backend.setRouteOptions(app, avoidTolls, avoidHighways, avoidFerries);
                if (opts == null) {
                    return new CommandOutcome(commandId, CMD_NAVIGATE, STATUS_EXECUTION_FAILED, "ROUTE_OPTIONS_APPLY_FAILED", null);
                }
                stateStore.updateRouteOptions(opts);
            }
            return backend.navigate(app, commandId, lat, lon, name, placeId, alias);
        });
        return new CommandOutcome(commandId, CMD_NAVIGATE, STATUS_ACCEPTED_ASYNC, "", null);
    }

    private CommandOutcome handleAddStop(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend,
            AsyncResultSink sink
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_ADD_WAYPOINT)) {
            return unsupported(commandId, CMD_ADD_STOP, BridgeCapabilityRegistry.CAP_ADD_WAYPOINT);
        }
        BridgeStateStore.NavSnapshot nav = stateStore.getLatestNav();
        if ((nav == null || !nav.isActive()) && !backend.hasLiveActiveRoute(app)) {
            return new CommandOutcome(commandId, CMD_ADD_STOP, STATUS_NO_ACTIVE_ROUTE, "NOT_NAVIGATING", null);
        }
        double lat = args.getDouble("lat", Double.NaN);
        double lon = args.getDouble("lon", Double.NaN);
        String name = args.getString("name", "").trim();
        String placeId = args.getString("placeId", "").trim();
        String alias = args.getString("alias", "").trim().toUpperCase(Locale.US);
        String rawPosition = args.getString("position", "NEXT");
        String position = rawPosition != null && !rawPosition.trim().isEmpty()
                ? rawPosition.trim().toUpperCase(Locale.US)
                : "NEXT";
        boolean hasInsertIndex = args.containsKey("insertIndex");
        int insertIndex = hasInsertIndex ? args.getInt("insertIndex", -1) : -1;
        if (("AT_INDEX".equals(position) && (!hasInsertIndex || insertIndex < 0))
                || (hasInsertIndex && insertIndex < 0)) {
            return new CommandOutcome(commandId, CMD_ADD_STOP, STATUS_INVALID_ARGS, "INVALID_INSERT_INDEX", null);
        }
        boolean hasAliasTarget = isValidAliasTarget(alias, name);
        if (!GlMapBridgeService.isValidWgs84(lat, lon) && placeId.isEmpty() && !hasAliasTarget) {
            return new CommandOutcome(commandId, CMD_ADD_STOP, STATUS_INVALID_ARGS, "INVALID_STOP_COORDS", null);
        }

        final int resolvedInsertIndex = insertIndex;
        runAsync(commandId, CMD_ADD_STOP, BridgeCapabilityRegistry.CAP_ADD_WAYPOINT, sink, () ->
                backend.addStop(app, commandId, lat, lon, name, placeId, alias, position, resolvedInsertIndex));
        return new CommandOutcome(commandId, CMD_ADD_STOP, STATUS_ACCEPTED_ASYNC, "", null);
    }

    private CommandOutcome handleRemoveStop(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend,
            AsyncResultSink sink
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_REMOVE_WAYPOINT)) {
            return unsupported(commandId, CMD_REMOVE_STOP, BridgeCapabilityRegistry.CAP_REMOVE_WAYPOINT);
        }
        BridgeStateStore.NavSnapshot nav = stateStore.getLatestNav();
        if (nav == null || !nav.isActive()) {
            return new CommandOutcome(commandId, CMD_REMOVE_STOP, STATUS_NO_ACTIVE_ROUTE, "NOT_NAVIGATING", null);
        }
        int wpCount = nav.wpNames != null ? nav.wpNames.length : 0;
        int resolvedIndex = -1;
        if (args.containsKey("waypointIndex")) {
            resolvedIndex = args.getInt("waypointIndex", -1);
        } else if (args.containsKey("waypointName")) {
            String targetName = args.getString("waypointName", "").trim().toLowerCase(Locale.US);
            if (!targetName.isEmpty() && nav.wpNames != null) {
                for (int i = 0; i < nav.wpNames.length; i++) {
                    if (nav.wpNames[i] != null && nav.wpNames[i].toLowerCase(Locale.US).contains(targetName)) {
                        resolvedIndex = i;
                        break;
                    }
                }
            }
        } else if (wpCount > 0) {
            resolvedIndex = 0;
        }

        if (wpCount == 0 || resolvedIndex < 0 || resolvedIndex >= wpCount) {
            return new CommandOutcome(commandId, CMD_REMOVE_STOP, STATUS_INDEX_OUT_OF_RANGE, "WAYPOINT_INDEX_INVALID", null);
        }

        final int idx = resolvedIndex;
        runAsync(commandId, CMD_REMOVE_STOP, BridgeCapabilityRegistry.CAP_REMOVE_WAYPOINT, sink, () ->
                backend.removeStop(app, commandId, idx));
        return new CommandOutcome(commandId, CMD_REMOVE_STOP, STATUS_ACCEPTED_ASYNC, "", null);
    }

    private CommandOutcome handleCancelNavigation(
            Application app,
            long commandId,
            CommandBackend backend,
            AsyncResultSink sink
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_CANCEL_NAVIGATION)) {
            return unsupported(commandId, CMD_CANCEL_NAVIGATION, BridgeCapabilityRegistry.CAP_CANCEL_NAVIGATION);
        }
        BridgeStateStore.NavSnapshot nav = stateStore.getLatestNav();
        if (nav == null || !nav.isActive()) {
            return new CommandOutcome(commandId, CMD_CANCEL_NAVIGATION, STATUS_NO_ACTIVE_ROUTE, "NOT_NAVIGATING", null);
        }
        runAsync(commandId, CMD_CANCEL_NAVIGATION, BridgeCapabilityRegistry.CAP_CANCEL_NAVIGATION, sink, () ->
                backend.cancelNavigation(app, commandId));
        return new CommandOutcome(commandId, CMD_CANCEL_NAVIGATION, STATUS_ACCEPTED_ASYNC, "", null);
    }

    private CommandOutcome handleOpenNativeSearch(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend,
            AsyncResultSink sink
    ) {
        boolean alongRoute = args.getBoolean("alongRoute", false);
        String requiredCap = alongRoute
                ? BridgeCapabilityRegistry.CAP_SEARCH_ALONG_ROUTE
                : BridgeCapabilityRegistry.CAP_OPEN_NATIVE_SEARCH;
        if (!capabilities.isEnabled(requiredCap)) {
            return unsupported(commandId, CMD_OPEN_NATIVE_SEARCH, requiredCap);
        }
        String query = args.getString("query", "").trim();
        if (query.isEmpty() || query.length() > 160) {
            return new CommandOutcome(commandId, CMD_OPEN_NATIVE_SEARCH, STATUS_INVALID_ARGS, "INVALID_QUERY", null);
        }
        if (alongRoute) {
            BridgeStateStore.NavSnapshot nav = stateStore.getLatestNav();
            if (nav == null || !nav.isActive()) {
                return new CommandOutcome(commandId, CMD_OPEN_NATIVE_SEARCH, STATUS_NO_ACTIVE_ROUTE, "SAR_REQUIRES_ACTIVE_ROUTE", null);
            }
        }
        boolean aheadOnly = args.containsKey("aheadOnly") ? args.getBoolean("aheadOnly", true) : alongRoute;
        int maxDetourM = args.getInt("maxDetourM", -1);
        int maxDetourSec = args.getInt("maxDetourSec", -1);
        String categoryPreset = args.getString("categoryPreset", "").trim();
        boolean bringToFront = args.getBoolean("bringToFront", false);

        runAsync(commandId, CMD_OPEN_NATIVE_SEARCH, requiredCap, sink, () ->
                backend.openNativeSearch(
                        app, commandId, query, alongRoute, aheadOnly,
                        maxDetourM, maxDetourSec, categoryPreset, bringToFront
                ));
        return new CommandOutcome(commandId, CMD_OPEN_NATIVE_SEARCH, STATUS_ACCEPTED_ASYNC, "", null);
    }

    private CommandOutcome handleSelectSearchResult(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend,
            AsyncResultSink sink
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_SELECT_NATIVE_SEARCH_RESULT)) {
            return unsupported(commandId, CMD_SELECT_SEARCH_RESULT, BridgeCapabilityRegistry.CAP_SELECT_NATIVE_SEARCH_RESULT);
        }
        BridgeStateStore.SearchUiSnapshot searchUi = stateStore.getLatestSearchUi();
        if (searchUi == null || !searchUi.visible || searchUi.items.isEmpty()) {
            return new CommandOutcome(commandId, CMD_SELECT_SEARCH_RESULT, STATUS_NO_VISIBLE_LIST, "NO_SEARCH_LIST", null);
        }
        long expectedEpoch = args.getLong("expectedListEpoch", -1L);
        if (expectedEpoch > 0L && expectedEpoch != searchUi.listEpoch) {
            return new CommandOutcome(commandId, CMD_SELECT_SEARCH_RESULT, STATUS_STALE_EPOCH, "LIST_EPOCH_MISMATCH", null);
        }
        int index1Based = args.getInt("index", -1);
        List<BridgeStateStore.SearchUiItem> items = searchUi.items;
        if (index1Based < 1 || index1Based > items.size()) {
            return new CommandOutcome(commandId, CMD_SELECT_SEARCH_RESULT, STATUS_INDEX_OUT_OF_RANGE, "INDEX_OUT_OF_RANGE", null);
        }
        String action = args.getString("action", "PREVIEW").trim().toUpperCase(Locale.US);
        if (!"PREVIEW".equals(action) && !"NAVIGATE".equals(action) && !"ADD_STOP".equals(action)) {
            return new CommandOutcome(commandId, CMD_SELECT_SEARCH_RESULT, STATUS_INVALID_ARGS, "INVALID_SELECT_ACTION", null);
        }
        if ("NAVIGATE".equals(action) && !capabilities.isEnabled(BridgeCapabilityRegistry.CAP_NATIVE_NAVIGATE)) {
            return unsupported(commandId, CMD_SELECT_SEARCH_RESULT, BridgeCapabilityRegistry.CAP_NATIVE_NAVIGATE);
        }
        if ("ADD_STOP".equals(action)) {
            if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_ADD_WAYPOINT)) {
                return unsupported(commandId, CMD_SELECT_SEARCH_RESULT, BridgeCapabilityRegistry.CAP_ADD_WAYPOINT);
            }
            BridgeStateStore.NavSnapshot nav = stateStore.getLatestNav();
            if (nav == null || !nav.isActive()) {
                return new CommandOutcome(commandId, CMD_SELECT_SEARCH_RESULT, STATUS_NO_ACTIVE_ROUTE, "NOT_NAVIGATING", null);
            }
        }
        final BridgeStateStore.SearchUiItem selected = items.get(index1Based - 1);
        runAsync(commandId, CMD_SELECT_SEARCH_RESULT, BridgeCapabilityRegistry.CAP_SELECT_NATIVE_SEARCH_RESULT, sink, () ->
                backend.selectSearchResult(app, commandId, index1Based, action, selected));
        return new CommandOutcome(commandId, CMD_SELECT_SEARCH_RESULT, STATUS_ACCEPTED_ASYNC, "", null);
    }

    private CommandOutcome handleSetRouteOptions(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend
    ) {
        Boolean avoidTolls = args.containsKey("avoidTolls") ? args.getBoolean("avoidTolls", false) : null;
        Boolean avoidHighways = args.containsKey("avoidHighways") ? args.getBoolean("avoidHighways", false) : null;
        Boolean avoidFerries = args.containsKey("avoidFerries") ? args.getBoolean("avoidFerries", false) : null;

        if (avoidTolls == null && avoidHighways == null && avoidFerries == null) {
            return new CommandOutcome(commandId, CMD_SET_ROUTE_OPTIONS, STATUS_INVALID_ARGS, "NO_OPTION_SPECIFIED", null);
        }
        boolean needsFull = (avoidHighways != null || avoidFerries != null);
        String cap = needsFull
                ? BridgeCapabilityRegistry.CAP_ROUTE_OPTIONS_FULL
                : BridgeCapabilityRegistry.CAP_AVOID_TOLLS;
        if (!capabilities.isEnabled(cap) && !(cap.equals(BridgeCapabilityRegistry.CAP_AVOID_TOLLS)
                && capabilities.isEnabled(BridgeCapabilityRegistry.CAP_ROUTE_OPTIONS_FULL))) {
            return unsupported(commandId, CMD_SET_ROUTE_OPTIONS, cap);
        }

        try {
            BridgeStateStore.RouteOptionsSnapshot updated =
                    backend.setRouteOptions(app, avoidTolls, avoidHighways, avoidFerries);
            if (updated == null) {
                return new CommandOutcome(commandId, CMD_SET_ROUTE_OPTIONS, STATUS_EXECUTION_FAILED, "APPLY_FAILED", null);
            }
            stateStore.updateRouteOptions(updated);
            return new CommandOutcome(commandId, CMD_SET_ROUTE_OPTIONS, STATUS_OK, "", safeToBundle(updated));
        } catch (Throwable t) {
            capabilities.recordFailure(cap, t);
            return new CommandOutcome(commandId, CMD_SET_ROUTE_OPTIONS, STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    private CommandOutcome handleSelectAlternateRoute(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend,
            AsyncResultSink sink
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_SELECT_ALTERNATE_ROUTE)) {
            return unsupported(commandId, CMD_SELECT_ALTERNATE_ROUTE, BridgeCapabilityRegistry.CAP_SELECT_ALTERNATE_ROUTE);
        }
        int routeIndex = args.getInt("routeIndex", -1);
        String routeId = args.getString("routeId", "").trim();
        if (routeIndex < 0 && routeId.isEmpty()) {
            return new CommandOutcome(commandId, CMD_SELECT_ALTERNATE_ROUTE, STATUS_INVALID_ARGS, "MISSING_ROUTE_SELECTOR", null);
        }
        BridgeStateStore.NavSnapshot nav = stateStore.getLatestNav();
        if (nav != null && nav.altRouteIds != null && nav.altRouteIds.length > 0) {
            if (routeId.isEmpty()) {
                if (routeIndex >= nav.altRouteIds.length) {
                    return new CommandOutcome(commandId, CMD_SELECT_ALTERNATE_ROUTE, STATUS_INDEX_OUT_OF_RANGE, "ALT_ROUTE_OUT_OF_RANGE", null);
                }
                routeId = nav.altRouteIds[routeIndex];
            }
        } else if (routeId.isEmpty() && !backend.isActivityReady()) {
            return new CommandOutcome(commandId, CMD_SELECT_ALTERNATE_ROUTE, STATUS_NO_ACTIVE_ROUTE, "NO_ALTERNATE_ROUTES", null);
        }

        final int idx = routeIndex;
        final String rid = routeId;
        runAsync(commandId, CMD_SELECT_ALTERNATE_ROUTE, BridgeCapabilityRegistry.CAP_SELECT_ALTERNATE_ROUTE, sink, () ->
                backend.selectAlternateRoute(app, commandId, idx, rid));
        return new CommandOutcome(commandId, CMD_SELECT_ALTERNATE_ROUTE, STATUS_ACCEPTED_ASYNC, "", null);
    }

    private CommandOutcome handleSetVoiceGuidance(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_VOICE_GUIDANCE_CONTROL)) {
            return unsupported(commandId, CMD_SET_VOICE_GUIDANCE, BridgeCapabilityRegistry.CAP_VOICE_GUIDANCE_CONTROL);
        }
        String rawMode = args.getString("mode", "").trim().toUpperCase(Locale.US);
        String normalized;
        if ("UNMUTED".equals(rawMode)) {
            normalized = "UNMUTED";
        } else if ("ALERTS_ONLY".equals(rawMode) || "MINIMAL".equals(rawMode)) {
            normalized = "ALERTS_ONLY";
        } else if ("MUTED".equals(rawMode)) {
            normalized = "MUTED";
        } else {
            return new CommandOutcome(commandId, CMD_SET_VOICE_GUIDANCE, STATUS_INVALID_ARGS, "INVALID_VOICE_MODE", null);
        }

        try {
            BridgeStateStore.VoiceSnapshot updated = backend.setVoiceGuidance(app, normalized);
            if (updated == null) {
                return new CommandOutcome(commandId, CMD_SET_VOICE_GUIDANCE, STATUS_EXECUTION_FAILED, "VOICE_SET_FAILED", null);
            }
            stateStore.updateVoice(updated);
            return new CommandOutcome(commandId, CMD_SET_VOICE_GUIDANCE, STATUS_OK, "", safeToBundle(updated));
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_VOICE_GUIDANCE_CONTROL, t);
            return new CommandOutcome(commandId, CMD_SET_VOICE_GUIDANCE, STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    private CommandOutcome handleMapCamera(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL)) {
            return unsupported(commandId, CMD_MAP_CAMERA, BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL);
        }
        String action = args.getString("action", "").trim().toUpperCase(Locale.US);
        if (!"RECENTER".equals(action)
                && !"OVERVIEW".equals(action)
                && !"SHOW_ALTERNATES".equals(action)
                && !"ZOOM_IN".equals(action)
                && !"ZOOM_OUT".equals(action)
                && !"SET_ZOOM".equals(action)) {
            return new CommandOutcome(commandId, CMD_MAP_CAMERA, STATUS_INVALID_ARGS, "INVALID_CAMERA_ACTION", null);
        }
        if (!backend.isActivityReady()) {
            return new CommandOutcome(commandId, CMD_MAP_CAMERA, STATUS_MAPS_NOT_IN_FOREGROUND, "ACTIVITY_NOT_READY", null);
        }
        float zoomLevel = args.getFloat("zoomLevel", Float.NaN);
        if ("SET_ZOOM".equals(action) && (Float.isNaN(zoomLevel) || zoomLevel < 2.0f || zoomLevel > 22.0f)) {
            return new CommandOutcome(commandId, CMD_MAP_CAMERA, STATUS_INVALID_ARGS, "INVALID_ZOOM_LEVEL", null);
        }
        try {
            BridgeStateStore.CameraSnapshot updated = backend.controlMapCamera(app, action, zoomLevel);
            if (updated == null) {
                return new CommandOutcome(commandId, CMD_MAP_CAMERA, STATUS_EXECUTION_FAILED, "CAMERA_FAILED", null);
            }
            stateStore.updateCamera(updated);
            return new CommandOutcome(commandId, CMD_MAP_CAMERA, STATUS_OK, "", safeToBundle(updated));
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_MAP_CAMERA_CONTROL, t);
            return new CommandOutcome(commandId, CMD_MAP_CAMERA, STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    private CommandOutcome handleGetSavedPlaces(
            Application app,
            long commandId,
            ArgsReader args,
            CommandBackend backend
    ) {
        if (!capabilities.isEnabled(BridgeCapabilityRegistry.CAP_SAVED_PLACES_READ)) {
            return unsupported(commandId, CMD_GET_SAVED_PLACES, BridgeCapabilityRegistry.CAP_SAVED_PLACES_READ);
        }
        String query = args.getString("query", "").trim();
        String label = args.getString("label", "").trim().toLowerCase(Locale.US);
        int limit = args.getInt("limit", BridgeStateStore.MAX_SAVED_PLACES_ITEMS);
        if (limit <= 0) {
            limit = BridgeStateStore.MAX_SAVED_PLACES_ITEMS;
        } else if (limit > BridgeStateStore.MAX_SAVED_PLACES_ITEMS) {
            limit = BridgeStateStore.MAX_SAVED_PLACES_ITEMS;
        }
        try {
            BridgeStateStore.SavedPlacesSnapshot snap = backend.getSavedPlaces(app, query, label, limit);
            if (snap == null) {
                return new CommandOutcome(commandId, CMD_GET_SAVED_PLACES, STATUS_EXECUTION_FAILED, "PERSONAL_PLACES_UNAVAILABLE", null);
            }
            if (!snap.available) {
                String rc = snap.reasonCode.isEmpty() ? "PERSONAL_PLACES_UNAVAILABLE" : snap.reasonCode;
                return new CommandOutcome(commandId, CMD_GET_SAVED_PLACES, STATUS_EXECUTION_FAILED, rc, safeToBundle(snap));
            }
            if (query.isEmpty() && label.isEmpty()) {
                stateStore.updateSavedPlaces(snap);
            }
            return new CommandOutcome(commandId, CMD_GET_SAVED_PLACES, STATUS_OK, snap.reasonCode, safeToBundle(snap));
        } catch (Throwable t) {
            capabilities.recordFailure(BridgeCapabilityRegistry.CAP_SAVED_PLACES_READ, t);
            return new CommandOutcome(commandId, CMD_GET_SAVED_PLACES, STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
        }
    }

    private static boolean isValidAliasTarget(String alias, String name) {
        if ("HOME".equals(alias) || "WORK".equals(alias)) {
            return true;
        }
        return ("SAVED".equals(alias) || "STARRED".equals(alias) || "NICKNAME".equals(alias))
                && name != null && !name.isEmpty();
    }

    private interface AsyncWork {
        CommandOutcome run() throws Throwable;
    }

    private void runAsync(
            final long commandId,
            final String command,
            final String capability,
            final AsyncResultSink sink,
            final AsyncWork work
    ) {
        Runnable task = () -> {
            CommandOutcome outcome;
            try {
                outcome = capabilities.isEnabled(capability)
                        ? work.run() : unsupported(commandId, command, capability);
                if (outcome == null) {
                    outcome = new CommandOutcome(commandId, command, STATUS_EXECUTION_FAILED, "NULL_RESULT", null);
                }
            } catch (Throwable t) {
                capabilities.recordFailure(capability, t);
                outcome = new CommandOutcome(commandId, command, STATUS_EXECUTION_FAILED, t.getClass().getSimpleName(), null);
            }
            if (sink != null) {
                try {
                    sink.onResult(outcome);
                } catch (Throwable ignored) {
                }
            }
        };
        if (asyncExecutor != null) {
            asyncExecutor.execute(task);
        } else {
            task.run();
        }
    }

    private static CommandOutcome unsupported(long commandId, String cmd, String cap) {
        return new CommandOutcome(commandId, cmd, STATUS_UNSUPPORTED_CAPABILITY, "CAPABILITY_DISABLED:" + cap, null);
    }

    private static Bundle safeToBundle(BridgeStateStore.RouteOptionsSnapshot snap) {
        try {
            return snap.toBundle();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bundle safeToBundle(BridgeStateStore.VoiceSnapshot snap) {
        try {
            return snap.toBundle();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bundle safeToBundle(BridgeStateStore.CameraSnapshot snap) {
        try {
            return snap.toBundle();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bundle safeToBundle(BridgeStateStore.SavedPlacesSnapshot snap) {
        try {
            return snap.toBundle();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
