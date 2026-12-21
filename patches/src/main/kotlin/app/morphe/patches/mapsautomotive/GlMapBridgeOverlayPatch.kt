package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import java.util.Properties
import java.util.logging.Logger

private const val OVERLAY_TARGET_PACKAGE = "app.morphe.android.apps.maps.automotive"
private const val OVERLAY_BRIDGE_SERVICE = "app.morphe.extension.mapsautomotive.bridge.GlMapBridgeService"
private const val OVERLAY_BRIDGE_SERVICE_DESC = "Lapp/morphe/extension/mapsautomotive/bridge/GlMapBridgeService;"
private const val OVERLAY_LAUNCHER_PACKAGE = "com.gl.launcher"
private const val CAR_NAV_UI_STATE_MARKER = "CarNavUiState(aggregatedNavigationState="
private const val ACTIVITY_ROOT_MARKER = "Recent stopover card replug events"
private const val SYMBOLS_ASSET_PATH = "assets/gl_bridge_symbols.properties"

private val bridgeOverlayLogger = Logger.getLogger("app.morphe.patches.mapsautomotive.GlMapBridgeOverlayPatch")

private object BridgeOverlaySymbolState {
    val properties = LinkedHashMap<String, String>()

    fun reset() {
        properties.clear()
    }

    fun recordFeature(capability: String, enabled: Boolean, reason: String = "") {
        properties["feature.$capability.enabled"] = enabled.toString()
        properties["feature.$capability.mode"] = if (enabled) "NATIVE" else "DISABLED_SCHEMA_DRIFT"
        if (!enabled && reason.isNotEmpty()) {
            properties["feature.$capability.reason"] = reason
        }
    }
}

internal val patchedAutomotiveCompatibility = Compatibility(
    name = "Google Maps Automotive (Patched)",
    packageName = OVERLAY_TARGET_PACKAGE,
    apkFileType = ApkFileType.APK_REQUIRED,
    appIconColor = 0x4285F4,
    targets = listOf(
        AppTarget(
            version = null,
            isExperimental = false,
            minSdk = 29,
        ),
    ),
    formFactor = FormFactor.AUTOMOTIVE,
)

private val glMapBridgeOverlayManifestPatch = resourcePatch {
    execute {
        BridgeOverlaySymbolState.reset()
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement
            val application = manifest.directChildren("application").single()
            if (application.directChildren("service").any { it.getAttribute("android:name") == OVERLAY_BRIDGE_SERVICE }) {
                throw PatchException("GL Map Bridge service already exists")
            }
            application.appendChild(document.createElement("service").apply {
                setAttribute("android:name", OVERLAY_BRIDGE_SERVICE)
                setAttribute("android:exported", "true")
            })

            val queries = manifest.directChildren("queries").firstOrNull()
                ?: document.createElement("queries").also { manifest.appendChild(it) }
            if (queries.directChildren("package").none { it.getAttribute("android:name") == OVERLAY_LAUNCHER_PACKAGE }) {
                queries.appendChild(document.createElement("package").apply {
                    setAttribute("android:name", OVERLAY_LAUNCHER_PACKAGE)
                })
            }
        }
    }

    finalize {
        if (BridgeOverlaySymbolState.properties.isNotEmpty()) {
            val target = get(SYMBOLS_ASSET_PATH, false)
            target.parentFile.mkdirs()
            val props = Properties()
            BridgeOverlaySymbolState.properties.forEach { (k, v) -> props.setProperty(k, v) }
            target.outputStream().use { out ->
                props.store(out, "Generated at patch-time by GlMapBridgeOverlayPatch v2")
            }
            bridgeOverlayLogger.info(
                "GL Map Bridge v2: wrote ${BridgeOverlaySymbolState.properties.size} symbol/feature entries to $SYMBOLS_ASSET_PATH",
            )
        }
    }
}

@Suppress("unused")
val glMapBridgeOverlayPatch = bytecodePatch(
    name = "GL Map Bridge (Patched Overlay)",
    description = "Injects the certificate-verified GL Launcher Binder v1+v2 Full Two-Way Bridge " +
        "(CarNavUiState live telemetry, EV arrival SOC, frw native UI hook for Place Details & Search List, " +
        "Path A++ Search Along Active Blue Route, 10 Native Commands, Route Options, Voice, Camera, and Crash Reporter) " +
        "into an already-patched app.morphe.android.apps.maps.automotive APK.",
    default = false,
) {
    compatibleWith(patchedAutomotiveCompatibility)
    dependsOn(glMapBridgeOverlayManifestPatch)
    extendWith("extensions/gl-map-bridge.mpe")

    val strictSchema by booleanOption(
        key = "strictSchema",
        default = false,
        title = "Strict v2 Schema Verification",
        description = "Fail patching if any Bridge v2 feature schema does not match the target Maps APK. " +
            "When false, only drifted features are disabled cleanly (fail-soft).",
    )

    execute {
        val strict = strictSchema == true

        // 1. Core v1+v2 hook: CarNavUiState (jdb.<init>)
        val navHookOk = runFeatureCheck("routeSync", strict) {
            hookCarNavUiState()
        }
        BridgeOverlaySymbolState.recordFeature("routeSync", navHookOk, if (navHookOk) "" else "SCHEMA_DRIFT")

        val navTelOk = navHookOk && runFeatureCheck("navTelemetry", strict) {
            verifyNavTelemetrySchema()
        }
        BridgeOverlaySymbolState.recordFeature("navTelemetry", navTelOk, if (navTelOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("routePolylineRead", navTelOk, if (navTelOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("altRoutes", navTelOk, if (navTelOk) "" else "SCHEMA_DRIFT")

        // 2. EV Telemetry (fkt.zW quv + fkt.nO fuu + allv/aiyv)
        val evOk = runFeatureCheck("evTelemetry", strict) {
            verifyEvTelemetrySchema()
        }
        BridgeOverlaySymbolState.recordFeature("evTelemetry", evOk, if (evOk) "" else "SCHEMA_DRIFT")

        // 3. Path A + Path A++ Search & SAR (qgc + pgb.I/L + algy.q)
        val searchOk = runFeatureCheck("searchNearby", strict) {
            verifySearchPlacesPathASchema()
        }
        BridgeOverlaySymbolState.recordFeature("searchNearby", searchOk, if (searchOk) "" else "SCHEMA_DRIFT")

        val sarOk = navTelOk && searchOk && runFeatureCheck("searchAlongRoute", strict) {
            verifySearchAlongRouteSchema()
        }
        BridgeOverlaySymbolState.recordFeature("searchAlongRoute", sarOk, if (sarOk) "" else "SCHEMA_DRIFT")

        // 4. Route Options (Tolls + Highways + Ferries via ndl/ndt/mvp/qxo)
        val routeOptsOk = runFeatureCheck("routeOptions", strict) {
            verifyRouteOptionsFullSchema()
        }
        BridgeOverlaySymbolState.recordFeature("avoidTolls", routeOptsOk, if (routeOptsOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("routeOptionsFull", routeOptsOk, if (routeOptsOk) "" else "SCHEMA_DRIFT")

        // 5. Tier 1 Navigation Commands (jez + wmr, plus directions fetching for navigation and add-stop)
        val navCmdOk = runFeatureCheck("navCommands", strict) {
            verifyNavigationCommandsSchema()
        }
        val guidanceOk = navCmdOk && runFeatureCheck("nativeGuidance", strict) {
            verifyNativeGuidanceSchema()
        }
        BridgeOverlaySymbolState.recordFeature("nativeNavigate", guidanceOk, if (guidanceOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("addWaypoint", guidanceOk, if (guidanceOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("removeWaypoint", navCmdOk, if (navCmdOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("cancelNavigation", navCmdOk, if (navCmdOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("selectAlternateRoute", navCmdOk, if (navCmdOk) "" else "SCHEMA_DRIFT")

        // 6. Voice Guidance (fkt.po xlt/xlu)
        val voiceOk = runFeatureCheck("voiceGuidanceControl", strict) {
            verifyVoiceGuidanceSchema()
        }
        BridgeOverlaySymbolState.recordFeature("voiceGuidanceControl", voiceOk, if (voiceOk) "" else "SCHEMA_DRIFT")

        // 7. Tier 2 Activity Root Hook (frw.<init>) -> Native UI Readers & Commands + Camera
        val frwHookOk = runFeatureCheck("activityRoot", strict) {
            hookActivityRootController()
        }
        val uiContextOk = frwHookOk && runFeatureCheck("nativeUi", strict) {
            verifyNativeUiSchema()
            hookOverlayStackEvents()
            hookSearchResultsListUpdates()
        }
        BridgeOverlaySymbolState.recordFeature("placeDetailsRead", uiContextOk, if (uiContextOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("nativeSearchListRead", uiContextOk, if (uiContextOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("openNativeSearch", uiContextOk, if (uiContextOk) "" else "SCHEMA_DRIFT")
        BridgeOverlaySymbolState.recordFeature("selectNativeSearchResult", uiContextOk, if (uiContextOk) "" else "SCHEMA_DRIFT")

        val cameraOk = frwHookOk && runFeatureCheck("mapCameraControl", strict) {
            verifyMapCameraSchema()
        }
        BridgeOverlaySymbolState.recordFeature("mapCameraControl", cameraOk, if (cameraOk) "" else "SCHEMA_DRIFT")

        // 8. Saved Places / Home / Work (fkt.kY pvn + ptn + pyo + pxj + ajfk + ikq.a)
        val savedPlacesOk = runFeatureCheck("savedPlacesRead", strict) {
            verifySavedPlacesSchema()
        }
        BridgeOverlaySymbolState.recordFeature("savedPlacesRead", savedPlacesOk, if (savedPlacesOk) "" else "SCHEMA_DRIFT")
    }
}

private inline fun runFeatureCheck(name: String, strict: Boolean, block: () -> Unit): Boolean {
    return try {
        block()
        true
    } catch (e: PatchException) {
        if (strict) {
            throw e
        }
        bridgeOverlayLogger.warning("GL Map Bridge v2 fail-soft disabled '$name': ${e.message}")
        false
    }
}

private fun BytecodePatchContext.requireClass(tag: String, type: String): ClassDef =
    classDefByOrNull(type)
        ?: throw PatchException("$tag: missing class $type")

private fun requireField(tag: String, cls: ClassDef, name: String, type: String? = null) {
    val f = cls.fields.firstOrNull { it.name == name }
        ?: throw PatchException("$tag: missing field ${cls.type}->$name")
    if (type != null && f.type != type) {
        throw PatchException("$tag: expected ${cls.type}->$name:$type, found ${f.type}")
    }
}

private fun requireMethod(tag: String, cls: ClassDef, name: String, params: List<String>, returnType: String) {
    val matched = cls.methods.any { m ->
        m.name == name &&
            m.returnType == returnType &&
            m.parameterTypes.map { it.toString() } == params
    }
    if (!matched) {
        throw PatchException(
            "$tag: missing method ${cls.type}->$name(${params.joinToString("")})$returnType",
        )
    }
}

private fun BytecodePatchContext.hookCarNavUiState() {
    var carNavUiStateClass: ClassDef? = null
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/extension/")) return@classDefForEach
        val toStringMethod = classDef.methods.firstOrNull {
            it.name == "toString" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
        } ?: return@classDefForEach
        val hasMarker = toStringMethod.implementation?.instructions?.any { insn ->
            (insn as? ReferenceInstruction)?.reference
                ?.let { it as? StringReference }
                ?.string == CAR_NAV_UI_STATE_MARKER
        } == true
        if (hasMarker) {
            if (carNavUiStateClass != null) {
                throw PatchException("Multiple CarNavUiState classes matched: ${carNavUiStateClass!!.type}, ${classDef.type}")
            }
            carNavUiStateClass = classDef
        }
    }

    val jdb = carNavUiStateClass
        ?: throw PatchException("CarNavUiState class not found (marker: $CAR_NAV_UI_STATE_MARKER)")

    val fieldsByName = jdb.fields.associateBy { it.name }
    val destsField = fieldsByName["b"]
        ?: throw PatchException("Missing destinations field 'b' on ${jdb.type}")
    val navStateField = fieldsByName["c"]
        ?: throw PatchException("Missing navState field 'c' on ${jdb.type}")
    val routeDescField = fieldsByName["e"]
        ?: throw PatchException("Missing routeDesc field 'e' on ${jdb.type}")
    val reroutingField = fieldsByName["l"]
        ?: throw PatchException("Missing isRerouting field 'l' on ${jdb.type}")
    if (reroutingField.type != "Z") {
        throw PatchException("Expected boolean field 'l' on ${jdb.type}, found ${reroutingField.type}")
    }

    val nbmClass = classDefByOrNull(routeDescField.type)
        ?: throw PatchException("RouteDescription class ${routeDescField.type} not found")
    val routeIdField = nbmClass.fields.firstOrNull { it.name == "ad" && it.type == "Ljava/lang/String;" }
        ?: throw PatchException("Missing String field 'ad' (routeId) on ${nbmClass.type}")

    val ctor = jdb.methods.singleOrNull {
        it.name == "<init>" &&
            !AccessFlags.STATIC.isSet(it.accessFlags) &&
            it.parameterTypes.size == 3 &&
            it.parameterTypes[1].toString() == destsField.type &&
            it.parameterTypes[2].toString() == navStateField.type
    } ?: throw PatchException("Expected 3-arg CarNavUiState.<init> on ${jdb.type}")

    val mutableCtor = mutableMethodOf(ctor)
    val impl = mutableCtor.implementation
        ?: throw PatchException("Missing implementation for ${jdb.type}.<init>")

    val paramRegs = 1 + ctor.parameterTypes.sumOf {
        if (it.toString() == "J" || it.toString() == "D") 2 else 1
    }
    val thisReg = impl.registerCount - paramRegs
    val returnIndices = impl.instructions.indices.filter {
        impl.instructions[it].opcode == Opcode.RETURN_VOID
    }
    if (returnIndices.isEmpty()) {
        throw PatchException("No return-void found in ${jdb.type}.<init>")
    }

    for (retIdx in returnIndices.sortedDescending()) {
        mutableCtor.addInstructions(
            retIdx,
            "invoke-static/range { v$thisReg .. v$thisReg }, " +
                "$OVERLAY_BRIDGE_SERVICE_DESC->onCarNavUiState(Ljava/lang/Object;)V",
        )
    }

    bridgeOverlayLogger.info(
        "GL Map Bridge v2: hooked ${jdb.type}.<init> (this=v$thisReg, " +
            "routeDesc=${nbmClass.type}.${routeIdField.name}, returns=${returnIndices.size})",
    )
}

/**
 * Single Tier-2 bytecode hook at the end of Maps Activity root controller ({@code frw.<init>}).
 * Unlocks native UI reads (Place Details, Visible Search List) and UI commands (Open Search,
 * Select Result #N, Recenter, Overview, Zoom) via a WeakReference.
 */
private fun BytecodePatchContext.hookActivityRootController() {
    var frwClass: ClassDef? = null
    classDefForEach { classDef ->
        if (classDef.type.startsWith("Lapp/morphe/extension/")) return@classDefForEach
        val hasMarker = classDef.methods.any { m ->
            m.name == "<init>" &&
                m.implementation?.instructions?.any { insn ->
                    (insn as? ReferenceInstruction)?.reference
                        ?.let { it as? StringReference }
                        ?.string == ACTIVITY_ROOT_MARKER
                } == true
        }
        if (hasMarker) {
            if (frwClass != null) {
                throw PatchException("Multiple Activity root controllers matched: ${frwClass!!.type}, ${classDef.type}")
            }
            frwClass = classDef
        }
    }

    val frw = frwClass
        ?: throw PatchException("Activity root controller (frw) not found (marker: $ACTIVITY_ROOT_MARKER)")

    requireField("activityRoot", frw, "r", "Likx;")
    requireField("activityRoot", frw, "j", "Lgan;")
    requireField("activityRoot", frw, "g", "Ljez;")

    val ctor = frw.methods.singleOrNull {
        it.name == "<init>" && !AccessFlags.STATIC.isSet(it.accessFlags)
    } ?: throw PatchException("Expected single <init> on ${frw.type}")

    val mutableCtor = mutableMethodOf(ctor)
    val impl = mutableCtor.implementation
        ?: throw PatchException("Missing implementation for ${frw.type}.<init>")

    val paramRegs = 1 + ctor.parameterTypes.sumOf {
        if (it.toString() == "J" || it.toString() == "D") 2 else 1
    }
    val p0Reg = impl.registerCount - paramRegs
    val returnIndices = impl.instructions.indices.filter {
        impl.instructions[it].opcode == Opcode.RETURN_VOID
    }
    if (returnIndices.isEmpty()) {
        throw PatchException("No return-void found in ${frw.type}.<init>")
    }

    for (retIdx in returnIndices.sortedDescending()) {
        // Prefer the local register holding 'this' from the immediately preceding iput on frw
        // if present; otherwise use p0Reg (never clobbered in frw.<init>).
        var thisReg = p0Reg
        if (retIdx > 0) {
            val prev = impl.instructions[retIdx - 1]
            if (prev is TwoRegisterInstruction && prev is ReferenceInstruction) {
                val fRef = prev.reference as? FieldReference
                if (fRef != null && fRef.definingClass == frw.type) {
                    thisReg = prev.registerB
                }
            }
        }
        mutableCtor.addInstructions(
            retIdx,
            "invoke-static/range { v$thisReg .. v$thisReg }, " +
                "$OVERLAY_BRIDGE_SERVICE_DESC->onActivityControllerCreated(Ljava/lang/Object;)V",
        )
    }

    bridgeOverlayLogger.info(
        "GL Map Bridge v2: hooked ${frw.type}.<init> (returns=${returnIndices.size}, p0=v$p0Reg)",
    )
}

private fun BytecodePatchContext.hookOverlayStackEvents() {
    val mgx = requireClass("nativeUi", "Lmgx;")
    val method = mgx.methods.singleOrNull { m ->
        m.name == "r" &&
            !AccessFlags.STATIC.isSet(m.accessFlags) &&
            m.returnType == "V" &&
            m.parameterTypes.map { it.toString() } == listOf("Lmht;", "Libl;")
    } ?: throw PatchException("nativeUi: missing Lmgx;->r(Lmht;Libl;)V")

    val mutableMethod = mutableMethodOf(method)
    val impl = mutableMethod.implementation
        ?: throw PatchException("Missing implementation for ${mgx.type}.r")

    val paramRegs = 1 + method.parameterTypes.sumOf {
        if (it.toString() == "J" || it.toString() == "D") 2 else 1
    }
    val p0Reg = impl.registerCount - paramRegs
    val p2Reg = p0Reg + paramRegs - 1
    mutableMethod.addInstructions(
        0,
        "invoke-static/range { v$p0Reg .. v$p2Reg }, " +
            "$OVERLAY_BRIDGE_SERVICE_DESC->onOverlayStackChanged(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V",
    )

    bridgeOverlayLogger.info(
        "GL Map Bridge v2: hooked ${mgx.type}.r (range=v$p0Reg..v$p2Reg)",
    )
}

private fun BytecodePatchContext.hookSearchResultsListUpdates() {
    val jgo = requireClass("nativeUi", "Ljgo;")
    val method = jgo.methods.singleOrNull { m ->
        m.name == "n" &&
            !AccessFlags.STATIC.isSet(m.accessFlags) &&
            m.returnType == "V" &&
            m.parameterTypes.map { it.toString() } == listOf("Ljgx;")
    } ?: throw PatchException("nativeUi: missing Ljgo;->n(Ljgx;)V")

    val mutableMethod = mutableMethodOf(method)
    val impl = mutableMethod.implementation
        ?: throw PatchException("Missing implementation for ${jgo.type}.n")

    val paramRegs = 1 + method.parameterTypes.sumOf {
        if (it.toString() == "J" || it.toString() == "D") 2 else 1
    }
    val p0Reg = impl.registerCount - paramRegs
    val returnIndices = impl.instructions.indices.filter {
        impl.instructions[it].opcode == Opcode.RETURN_VOID
    }
    if (returnIndices.isEmpty()) {
        throw PatchException("No return-void found in ${jgo.type}.n")
    }

    for (retIdx in returnIndices.sortedDescending()) {
        var thisReg = p0Reg
        if (retIdx > 0) {
            val prev = impl.instructions[retIdx - 1]
            if (prev is TwoRegisterInstruction && prev is ReferenceInstruction) {
                val fRef = prev.reference as? FieldReference
                if (fRef != null && fRef.definingClass == jgo.type && fRef.name == "ai") {
                    thisReg = prev.registerB
                }
            }
        }
        if (thisReg == p0Reg) {
            val first = impl.instructions.firstOrNull()
            if (first is TwoRegisterInstruction &&
                (first.opcode == Opcode.MOVE_OBJECT ||
                    first.opcode == Opcode.MOVE_OBJECT_FROM16 ||
                    first.opcode == Opcode.MOVE_OBJECT_16) &&
                first.registerB == p0Reg
            ) {
                thisReg = first.registerA
            }
        }
        mutableMethod.addInstructions(
            retIdx,
            "invoke-static/range { v$thisReg .. v$thisReg }, " +
                "$OVERLAY_BRIDGE_SERVICE_DESC->onSearchResultsUpdated(Ljava/lang/Object;)V",
        )
    }

    bridgeOverlayLogger.info(
        "GL Map Bridge v2: hooked ${jgo.type}.n (returns=${returnIndices.size}, p0=v$p0Reg)",
    )
}

private fun BytecodePatchContext.verifyNavTelemetrySchema() {
    val tag = "navTelemetry"
    val fkt = requireClass(tag, "Lfkt;")
    requireField(tag, fkt, "tu")
    requireField(tag, requireClass(tag, "Ljdk;"), "e", "Laord;")

    val jdb = requireClass(tag, "Ljdb;")
    requireField(tag, jdb, "d", "Lwjl;")
    requireField(tag, jdb, "f", "Ljava/lang/Integer;")
    requireField(tag, jdb, "h", "Lj\$/time/Duration;")
    requireField(tag, jdb, "i", "Ljava/lang/Integer;")
    requireField(tag, jdb, "k", "Lj\$/time/Duration;")
    requireField(tag, jdb, "m", "Lwvn;")

    val wjl = requireClass(tag, "Lwjl;")
    requireField(tag, wjl, "b", "Lnbm;")
    requireField(tag, wjl, "c", "Lnby;")
    requireField(tag, wjl, "h", "I")
    requireField(tag, wjl, "l", "I")
    requireField(tag, wjl, "m", "I")
    requireField(tag, wjl, "n", "Lnar;")
    requireField(tag, wjl, "o", "Lnar;")
    requireMethod(tag, wjl, "f", listOf("F"), "Luib;")
    requireMethod(tag, wjl, "i", emptyList(), "Ljava/lang/String;")

    val uib = requireClass(tag, "Luib;")
    requireMethod(tag, uib, "a", emptyList(), "I")
    requireMethod(tag, uib, "b", listOf("I"), "Luhn;")

    val wvn = requireClass(tag, "Lwvn;")
    requireMethod(tag, wvn, "c", emptyList(), "Lnbn;")
    requireMethod(tag, wvn, "d", emptyList(), "Lwjl;")
    requireMethod(tag, wvn, "j", emptyList(), "[Lwjl;")
    requireField(tag, requireClass(tag, "Lnak;"), "b", "I")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified navTelemetry + polyline + altRoutes schema")
}

private fun BytecodePatchContext.verifyEvTelemetrySchema() {
    val tag = "evTelemetry"
    val fkt = requireClass(tag, "Lfkt;")
    requireField(tag, fkt, "zW")
    requireField(tag, fkt, "nO")

    val quv = requireClass(tag, "Lquv;")
    requireMethod(tag, quv, "b", listOf("Lallv;", "I", "Ljava/lang/Integer;"), "Lqut;")
    requireField(tag, requireClass(tag, "Lqut;"), "b", "Lqus;")
    requireField(tag, requireClass(tag, "Lqus;"), "f", "I")

    val fuu = requireClass(tag, "Lfuu;")
    requireMethod(tag, fuu, "a", emptyList(), "Laepy;")
    requireField(tag, requireClass(tag, "Laepy;"), "c", "Laeqa;")
    val aeqa = requireClass(tag, "Laeqa;")
    requireField(tag, aeqa, "d", "Laepl;")
    requireField(tag, aeqa, "e", "Laepl;")

    val allv = requireClass(tag, "Lallv;")
    requireMethod(tag, allv, "g", emptyList(), "I")
    requireMethod(tag, allv, "h", listOf("I"), "Lnbd;")
    requireField(tag, requireClass(tag, "Lnbd;"), "e", "Laiyv;")
    requireMethod(tag, requireClass(tag, "Lnbm;"), "ap", listOf("Laiyv;"), "Z")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified evTelemetry schema (quv/fuu/allv/aiyv)")
}

private fun BytecodePatchContext.verifySearchPlacesPathASchema() {
    val tag = "searchPlaces"
    requireMethod(tag, requireClass(tag, "Lgtm;"), "l", emptyList(), "Lalnf;")
    requireMethod(tag, requireClass(tag, "Lalnf;"), "kZ", emptyList(), "Ljava/lang/Object;")

    val fkt = requireClass(tag, "Lfkt;")
    requireField(tag, fkt, "a", "Lfkx;")
    for (providerField in listOf(
        "c", "d", "e", "k", "N", "T", "V", "af", "ax", "aB", "aS", "bo", "bt", "fC", "ik", "jR", "so", "Ai",
    )) {
        requireField(tag, fkt, providerField)
    }

    val fkx = requireClass(tag, "Lfkx;")
    requireField(tag, fkx, "f")
    requireField(tag, fkx, "g")

    requireClass(tag, "Laoaq;")
    requireClass(tag, "Laloe;")
    requireMethod(tag, requireClass(tag, "Lalof;"), "<init>", listOf("Laloe;"), "V")
    requireMethod(tag, requireClass(tag, "Laloc;"), "a", listOf("Laloe;"), "Lalmf;")
    requireMethod(tag, requireClass(tag, "Lyhv;"), "<init>", List(11) { "Laoaq;" }, "V")
    requireMethod(
        tag,
        requireClass(tag, "Ladpc;"),
        "<init>",
        listOf("Laoaq;", "Laoaq;", "Laoaq;", "Laoaq;", "Laoaq;", "[B", "[B"),
        "V",
    )
    val qgc = requireClass(tag, "Lqgc;")
    requireMethod(
        tag,
        qgc,
        "<init>",
        listOf(
            "Landroid/app/Application;", "Lqjh;", "Lrlz;", "Lrvt;", "Lryd;",
            "Lyhv;", "Ladpc;", "Laddo;", "Lalmf;",
        ),
        "V",
    )
    requireMethod(tag, qgc, "e", listOf("Lqfu;"), "V")
    requireMethod(tag, qgc, "a", listOf("Lqfu;"), "V")

    requireMethod(tag, requireClass(tag, "Lnza;"), "c", emptyList(), "Loca;")
    val oca = requireClass(tag, "Loca;")
    requireField(tag, oca, "c", "D")
    requireField(tag, oca, "d", "D")
    requireMethod(tag, oca, "lx", emptyList(), "Lakig;")

    val afok = requireClass(tag, "Lafok;")
    requireField(tag, afok, "a", "Lafok;")
    requireField(tag, afok, "b", "I")
    requireField(tag, afok, "c", "D")
    requireField(tag, afok, "d", "D")
    requireField(tag, afok, "e", "D")

    val afoj = requireClass(tag, "Lafoj;")
    requireField(tag, afoj, "a", "Lafoj;")
    requireField(tag, afoj, "b", "I")
    requireField(tag, afoj, "c", "Lafok;")
    requireField(tag, afoj, "d", "Lafom;")
    requireField(tag, afoj, "e", "Lafon;")
    requireField(tag, afoj, "f", "F")

    requireField(tag, requireClass(tag, "Lafom;"), "a", "Lafom;")
    requireField(tag, requireClass(tag, "Lafon;"), "a", "Lafon;")

    val jbq = requireClass(tag, "Ljbq;")
    requireMethod(tag, jbq, "<init>", listOf("Ljava/lang/Object;", "Ljava/lang/Object;", "Ljava/lang/Object;"), "V")
    requireMethod(tag, jbq, "m", emptyList(), "Laiue;")

    requireMethod(tag, requireClass(tag, "Lafft;"), "t", emptyList(), "Lairk;")
    val aiue = requireClass(tag, "Laiue;")
    requireField(tag, aiue, "b", "I")
    requireField(tag, aiue, "f", "Lairk;")

    val algy = requireClass(tag, "Lalgy;")
    requireField(tag, algy, "a", "Lalgy;")
    requireField(tag, algy, "b", "I")
    requireField(tag, algy, "d", "Ljava/lang/String;")
    requireField(tag, algy, "e", "Lafoj;")
    requireField(tag, algy, "g", "I")
    requireField(tag, algy, "h", "Lakig;")
    requireField(tag, algy, "n", "Laiue;")

    requireMethod(tag, requireClass(tag, "Lfof;"), "<init>", emptyList(), "V")
    requireField(tag, requireClass(tag, "Labfr;"), "a", "Labfr;")
    requireMethod(tag, requireClass(tag, "Lno;"), "<init>", listOf("Laoaq;", "[B"), "V")

    val qfu = requireClass(tag, "Lqfu;")
    requireMethod(tag, qfu, "<init>", listOf("Z", "Lno;", "Lalgy;", "Lfof;", "Lobw;", "Labpy;"), "V")
    requireField(tag, qfu, "e", "Lqfw;")
    requireField(tag, qfu, "f", "Lqft;")

    val qft = requireClass(tag, "Lqft;")
    requireMethod(tag, qft, "a", listOf("Lqfu;"), "V")
    requireMethod(tag, qft, "b", listOf("Lqfu;"), "V")
    requireMethod(tag, qft, "c", listOf("Lqfu;", "Lamce;"), "V")

    val qfw = requireClass(tag, "Lqfw;")
    requireMethod(tag, qfw, "m", emptyList(), "Z")
    requireMethod(tag, qfw, "d", emptyList(), "I")
    requireMethod(tag, qfw, "g", listOf("I"), "Lqga;")

    val qga = requireClass(tag, "Lqga;")
    requireMethod(tag, qga, "a", emptyList(), "Z")
    requireMethod(tag, qga, "b", emptyList(), "Lfnv;")

    val fnv = requireClass(tag, "Lfnv;")
    requireMethod(tag, fnv, "a", emptyList(), "F")
    requireMethod(tag, fnv, "b", emptyList(), "I")
    requireMethod(tag, fnv, "H", emptyList(), "Ljava/lang/String;")
    requireMethod(tag, fnv, "J", emptyList(), "Ljava/lang/String;")
    requireMethod(tag, fnv, "j", emptyList(), "Luhg;")
    requireMethod(tag, fnv, "Q", listOf("Z"), "Ljava/lang/String;")
    requireMethod(tag, fnv, "G", emptyList(), "Ljava/lang/String;")
    requireMethod(tag, fnv, "R", emptyList(), "Ljava/lang/String;")

    val uhg = requireClass(tag, "Luhg;")
    requireField(tag, uhg, "a", "D")
    requireField(tag, uhg, "b", "D")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified searchPlaces Path A schema")
}

private fun BytecodePatchContext.verifySearchAlongRouteSchema() {
    val tag = "searchAlongRoute"
    val pgb = requireClass(tag, "Lpgb;")
    requireMethod(tag, pgb, "I", listOf("Lwjl;"), "Laiyw;")
    requireMethod(tag, pgb, "L", listOf("Lwjl;", "Loca;", "Z", "Laiyw;", "Lpvn;"), "Laiur;")
    val aius = requireClass(tag, "Laius;")
    requireField(tag, aius, "a", "Laius;")
    requireField(tag, aius, "b", "I")
    requireField(tag, aius, "c", "I")
    requireField(tag, aius, "d", "Ljava/lang/Object;")
    requireField(tag, aius, "e", "Z")
    requireField(tag, aius, "h", "I")
    requireField(tag, aius, "i", "Z")
    requireField(tag, requireClass(tag, "Lalgy;"), "q", "Laius;")
    bridgeOverlayLogger.info("GL Map Bridge v2: verified Path A++ SAR schema (pgb.I/L + algy.q + aius)")
}

private fun BytecodePatchContext.verifyRouteOptionsFullSchema() {
    val tag = "routeOptions"
    val fkt = requireClass(tag, "Lfkt;")
    requireField(tag, fkt, "wz")
    requireField(tag, fkt, "W")

    val ndl = requireClass(tag, "Lndl;")
    requireField(tag, ndl, "c", "Lndl;") // AVOID_HIGHWAYS
    requireField(tag, ndl, "d", "Lndl;") // AVOID_TOLLS
    requireField(tag, ndl, "f", "Lndl;") // AVOID_FERRIES

    val ndt = requireClass(tag, "Lndt;")
    requireMethod(tag, ndt, "b", emptyList(), "Ljava/util/EnumSet;")
    requireMethod(tag, ndt, "c", listOf("Ljava/util/Map;"), "V")
    requireMethod(tag, requireClass(tag, "Lmvp;"), "c", listOf("Ljava/util/EnumMap;"), "Lmvp;")
    requireClass(tag, "Lqxr;")
    requireMethod(tag, requireClass(tag, "Lqxo;"), "c", listOf("Lqxr;"), "V")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified routeOptionsFull schema (Tolls/Highways/Ferries)")
}

private fun BytecodePatchContext.verifyNavigationCommandsSchema() {
    val tag = "navCommands"
    val fkt = requireClass(tag, "Lfkt;")
    requireField(tag, fkt, "wv") // jez
    requireField(tag, fkt, "uA") // wmr

    val jez = requireClass(tag, "Ljez;")
    requireMethod(tag, jez, "n", emptyList(), "V")
    requireMethod(tag, jez, "o", emptyList(), "Z")

    val wmr = requireClass(tag, "Lwmr;")
    requireMethod(tag, wmr, "c", listOf("Lncl;"), "Lcom/google/common/util/concurrent/ListenableFuture;")
    requireField(tag, requireClass(tag, "Likq;"), "e", "Lncl;")
    requireMethod(tag, wmr, "f", listOf("Ljava/lang/String;"), "Lcom/google/common/util/concurrent/ListenableFuture;")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified navigation controls schema (jez/wmr)")
}

private fun BytecodePatchContext.verifyNativeGuidanceSchema() {
    val tag = "nativeGuidance"
    requireField(tag, requireClass(tag, "Lfkt;"), "Av") // hzn
    requireMethod(tag, requireClass(tag, "Lhzn;"), "a", emptyList(), "Lhza;")
    requireMethod(
        tag, requireClass(tag, "Lhza;"), "a",
        listOf("Ljava/util/List;", "Lhzx;", "Lj\$/time/Duration;", "Laodp;"), "Ljava/lang/Object;",
    )
    requireMethod(
        tag, requireClass(tag, "Lhzx;"), "<init>",
        listOf("Lajbs;", "Loca;", "Laepl;", "Z", "Lnde;", "Z", "I", "Lhzw;", "Z", "Z", "Z", "Z", "I"),
        "V",
    )
    requireMethod(tag, requireClass(tag, "Ljew;"), "<init>", listOf("Ljev;", "Ljwm;"), "V")
    requireMethod(
        tag, requireClass(tag, "Ljez;"), "e",
        listOf("Lhzs;", "Landroid/content/Context;", "Ljew;"), "Ljava/util/concurrent/Future;",
    )
    requireClass(tag, "Lhzs;")
    requireClass(tag, "Lajbs;")
    requireClass(tag, "Laodp;")
    requireField(tag, requireClass(tag, "Laosg;"), "b", "Laodt;")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified native guidance schema (hzn/hzx/jez)")
}

private fun BytecodePatchContext.verifyVoiceGuidanceSchema() {
    val tag = "voiceGuidance"
    requireField(tag, requireClass(tag, "Lfkt;"), "po")
    val xlt = requireClass(tag, "Lxlt;")
    requireMethod(tag, xlt, "b", emptyList(), "Lxlu;")
    requireMethod(tag, xlt, "i", listOf("Lxlu;"), "V")
    requireClass(tag, "Lxlu;")
    bridgeOverlayLogger.info("GL Map Bridge v2: verified voiceGuidanceControl schema (fkt.po/xlt/xlu)")
}

private fun BytecodePatchContext.verifyNativeUiSchema() {
    val tag = "nativeUi"
    val ikx = requireClass(tag, "Likx;")
    requireField(tag, ikx, "D", "Lmgx;")
    requireField(tag, ikx, "G", "Lilh;")
    requireField(tag, ikx, "z", "Lith;")

    val mgx = requireClass(tag, "Lmgx;")
    requireMethod(tag, mgx, "a", emptyList(), "Lmht;")
    requireMethod(tag, mgx, "r", listOf("Lmht;", "Libl;"), "V")
    requireClass(tag, "Libl;")
    requireMethod(tag, requireClass(tag, "Lgan;"), "m", emptyList(), "Lpgd;")

    requireField(tag, requireClass(tag, "Lkfv;"), "o", "Lkah;")
    requireField(tag, requireClass(tag, "Lkdo;"), "l", "Likq;")
    requireMethod(tag, requireClass(tag, "Lkah;"), "k", listOf("I"), "V")

    val jgo = requireClass(tag, "Ljgo;")
    requireField(tag, jgo, "o", "Ljmh;")
    requireField(tag, jgo, "u", "Lotr;")
    requireField(tag, jgo, "ai", "Z")
    requireMethod(tag, jgo, "B", listOf("Ljkr;", "I"), "V")
    requireMethod(tag, jgo, "n", listOf("Ljgx;"), "V")
    val jmh = requireClass(tag, "Ljmh;")
    requireField(tag, jmh, "s", "Ljmg;")
    requireField(tag, jmh, "t", "I")
    requireMethod(tag, jmh, "j", emptyList(), "Ljava/lang/CharSequence;")
    requireField(tag, requireClass(tag, "Ljmg;"), "w", "Labpy;")
    val jkr = requireClass(tag, "Ljkr;")
    requireMethod(tag, jkr, "g", emptyList(), "Likq;")
    requireMethod(tag, jkr, "q", emptyList(), "Lxnq;")

    val otr = requireClass(tag, "Lotr;")
    requireMethod(tag, otr, "a", emptyList(), "Lotq;")
    requireField(tag, otr, "f", "Ljava/lang/String;")
    requireField(tag, otr, "i", "Ljava/lang/String;")
    requireMethod(tag, requireClass(tag, "Lilh;"), "a", listOf("Lotr;", "Ljwm;", "Z", "Z"), "V")
    requireMethod(tag, requireClass(tag, "Lisj;"), "a", listOf("Lotr;", "Ljwm;", "Z", "Z"), "V")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified native UI schema (mgx/kfv/kdo/jgo/ilh/isj/otr)")
}

private fun BytecodePatchContext.verifyMapCameraSchema() {
    val tag = "mapCamera"
    val gan = requireClass(tag, "Lgan;")
    requireMethod(tag, gan, "e", emptyList(), "V")
    requireField(tag, gan, "f", "Lpgd;")
    requireField(tag, gan, "g", "Lpgd;")

    requireField(tag, requireClass(tag, "Likx;"), "k", "Lijb;")
    requireField(tag, requireClass(tag, "Liif;"), "b", "Lija;")
    val ija = requireClass(tag, "Lija;")
    requireMethod(tag, ija, "a", emptyList(), "F")
    requireMethod(tag, ija, "c", listOf("F"), "V")
    requireMethod(tag, ija, "d", listOf("F"), "V")
    requireClass(tag, "Liqx;")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified mapCameraControl schema (gan/iif/ija/iqx)")
}

private fun BytecodePatchContext.verifySavedPlacesSchema() {
    val tag = "savedPlacesRead"
    val fkt = requireClass(tag, "Lfkt;")
    requireField(tag, fkt, "kY")

    val pvn = requireClass(tag, "Lpvn;")
    requireField(tag, pvn, "f", "Labpy;")
    requireField(tag, pvn, "a", "Lalmf;")
    requireMethod(tag, pvn, "s", emptyList(), "Z")

    val ptn = requireClass(tag, "Lptn;")
    requireMethod(tag, ptn, "c", emptyList(), "Labpy;")

    val pxj = requireClass(tag, "Lpxj;")
    requireField(tag, pxj, "b", "Lajfk;")
    requireField(tag, pxj, "d", "Lugz;")
    requireField(tag, pxj, "e", "Ljava/lang/String;")
    requireField(tag, pxj, "f", "Luhg;")
    requireField(tag, pxj, "g", "Ljava/lang/String;")
    requireMethod(tag, pxj, "f", listOf("Landroid/content/Context;"), "Ljava/lang/String;")

    val pyo = requireClass(tag, "Lpyo;")
    requireField(tag, pyo, "a", "Lugz;")
    requireField(tag, pyo, "c", "Luhg;")
    requireField(tag, pyo, "d", "Ljava/lang/String;")
    requireField(tag, pyo, "e", "Ljava/lang/String;")
    requireField(tag, pyo, "f", "Z")
    requireField(tag, pyo, "g", "Lajfk;")
    requireField(tag, pyo, "j", "Ljava/lang/String;")
    requireField(tag, pyo, "m", "Labrf;")

    val ajfk = requireClass(tag, "Lajfk;")
    requireField(tag, ajfk, "h", "I")

    requireMethod(tag, requireClass(tag, "Likq;"), "a", listOf("Lpxj;", "Ljava/lang/String;"), "Likq;")

    bridgeOverlayLogger.info("GL Map Bridge v2: verified savedPlacesRead schema (fkt.kY/pvn/ptn/pxj/pyo/ajfk/ikq.a)")
}
