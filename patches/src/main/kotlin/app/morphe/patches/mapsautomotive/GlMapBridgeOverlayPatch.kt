package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import java.util.logging.Logger

private const val OVERLAY_TARGET_PACKAGE = "app.morphe.android.apps.maps.automotive"
private const val OVERLAY_BRIDGE_SERVICE = "app.morphe.extension.mapsautomotive.bridge.GlMapBridgeService"
private const val OVERLAY_BRIDGE_SERVICE_DESC = "Lapp/morphe/extension/mapsautomotive/bridge/GlMapBridgeService;"
private const val OVERLAY_LAUNCHER_PACKAGE = "com.gl.launcher"
private const val CAR_NAV_UI_STATE_MARKER = "CarNavUiState(aggregatedNavigationState="

private val bridgeOverlayLogger = Logger.getLogger("app.morphe.patches.mapsautomotive.GlMapBridgeOverlayPatch")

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
}

@Suppress("unused")
val glMapBridgeOverlayPatch = bytecodePatch(
    name = "GL Map Bridge (Patched Overlay)",
    description = "Test overlay patch: injects the certificate-verified GL Launcher Binder v1 service and " +
        "CarNavUiState real-destination sync hook into an already-patched app.morphe.android.apps.maps.automotive APK " +
        "without re-applying core patches.",
    default = false,
) {
    compatibleWith(patchedAutomotiveCompatibility)
    dependsOn(glMapBridgeOverlayManifestPatch)
    extendWith("extensions/gl-map-bridge.mpe")

    execute {
        hookCarNavUiState()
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

    // Verify expected fields on CarNavUiState (b: destinations, c: navState, e: routeDesc, l: isRerouting)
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

    // Verify routeId field 'ad: Ljava/lang/String;' on RouteDescription (nbm)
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

    // Insert bottom-up so indices remain valid
    for (retIdx in returnIndices.sortedDescending()) {
        mutableCtor.addInstructions(
            retIdx,
            "invoke-static/range { v$thisReg .. v$thisReg }, " +
                "$OVERLAY_BRIDGE_SERVICE_DESC->onCarNavUiState(Ljava/lang/Object;)V",
        )
    }

    bridgeOverlayLogger.info(
        "GL Map Bridge overlay: hooked ${jdb.type}.<init> (this=v$thisReg, " +
            "routeDesc=${nbmClass.type}.${routeIdField.name}, returns=${returnIndices.size})",
    )
}
