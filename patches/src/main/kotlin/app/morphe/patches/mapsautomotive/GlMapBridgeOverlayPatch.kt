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
    description = "Test overlay patch: injects the certificate-verified GL Launcher Binder v1 service, " +
        "CarNavUiState real-destination sync hook, standalone Path A searchPlaces (qgc), and avoidTolls " +
        "route options toggle into an already-patched app.morphe.android.apps.maps.automotive APK " +
        "without re-applying core patches.",
    default = false,
) {
    compatibleWith(patchedAutomotiveCompatibility)
    dependsOn(glMapBridgeOverlayManifestPatch)
    extendWith("extensions/gl-map-bridge.mpe")

    execute {
        hookCarNavUiState()
        verifySearchPlacesPathASchema()
        verifyAvoidTollsSchema()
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

/**
 * Patch-time schema verification for standalone Path A searchPlaces (dedicated qgc from Dagger singleton fkt).
 * Fails fast during patching if target Maps APK obfuscation differs from 26.10.120003.E.
 */
private fun BytecodePatchContext.verifySearchPlacesPathASchema() {
    fun requireClass(type: String): ClassDef =
        classDefByOrNull(type)
            ?: throw PatchException("searchPlaces Path A: missing class $type")

    fun requireField(cls: ClassDef, name: String, type: String? = null) {
        val f = cls.fields.firstOrNull { it.name == name }
            ?: throw PatchException("searchPlaces Path A: missing field ${cls.type}->$name")
        if (type != null && f.type != type) {
            throw PatchException("searchPlaces Path A: expected ${cls.type}->$name:$type, found ${f.type}")
        }
    }

    fun requireMethod(cls: ClassDef, name: String, params: List<String>, returnType: String) {
        val matched = cls.methods.any { m ->
            m.name == name &&
                m.returnType == returnType &&
                m.parameterTypes.map { it.toString() } == params
        }
        if (!matched) {
            throw PatchException(
                "searchPlaces Path A: missing method ${cls.type}->$name(${params.joinToString("")})$returnType",
            )
        }
    }

    // 1. Application -> alnf -> fkt / fkx
    requireMethod(requireClass("Lgtm;"), "l", emptyList(), "Lalnf;")
    requireMethod(requireClass("Lalnf;"), "kZ", emptyList(), "Ljava/lang/Object;")

    val fkt = requireClass("Lfkt;")
    requireField(fkt, "a", "Lfkx;")
    for (providerField in listOf(
        "c", "d", "e", "k", "N", "T", "V", "af", "ax", "aB", "aS", "bo", "bt", "fC", "ik", "jR", "so", "Ai",
    )) {
        requireField(fkt, providerField)
    }

    val fkx = requireClass("Lfkx;")
    requireField(fkx, "f")
    requireField(fkx, "g")

    // 2. Dedicated qgc + helpers (yhv, adpc, alof, aloc)
    requireClass("Laoaq;")
    requireClass("Laloe;")
    requireMethod(requireClass("Lalof;"), "<init>", listOf("Laloe;"), "V")
    requireMethod(requireClass("Laloc;"), "a", listOf("Laloe;"), "Lalmf;")
    requireMethod(
        requireClass("Lyhv;"),
        "<init>",
        List(11) { "Laoaq;" },
        "V",
    )
    requireMethod(
        requireClass("Ladpc;"),
        "<init>",
        listOf("Laoaq;", "Laoaq;", "Laoaq;", "Laoaq;", "Laoaq;", "[B", "[B"),
        "V",
    )
    val qgc = requireClass("Lqgc;")
    requireMethod(
        qgc,
        "<init>",
        listOf(
            "Landroid/app/Application;", "Lqjh;", "Lrlz;", "Lrvt;", "Lryd;",
            "Lyhv;", "Ladpc;", "Laddo;", "Lalmf;",
        ),
        "V",
    )
    requireMethod(qgc, "e", listOf("Lqfu;"), "V")
    requireMethod(qgc, "a", listOf("Lqfu;"), "V")

    // 3. Location (nza / oca)
    requireMethod(requireClass("Lnza;"), "c", emptyList(), "Loca;")
    val oca = requireClass("Loca;")
    requireField(oca, "c", "D")
    requireField(oca, "d", "D")
    requireMethod(oca, "lx", emptyList(), "Lakig;")

    // 4. Request protos (afok, afoj, afom, afon, jbq, aiue, afft, algy, fof, no, abfr)
    val afok = requireClass("Lafok;")
    requireField(afok, "a", "Lafok;")
    requireField(afok, "b", "I")
    requireField(afok, "c", "D")
    requireField(afok, "d", "D")
    requireField(afok, "e", "D")

    val afoj = requireClass("Lafoj;")
    requireField(afoj, "a", "Lafoj;")
    requireField(afoj, "b", "I")
    requireField(afoj, "c", "Lafok;")
    requireField(afoj, "d", "Lafom;")
    requireField(afoj, "e", "Lafon;")
    requireField(afoj, "f", "F")

    requireField(requireClass("Lafom;"), "a", "Lafom;")
    requireField(requireClass("Lafon;"), "a", "Lafon;")

    val jbq = requireClass("Ljbq;")
    requireMethod(jbq, "<init>", listOf("Ljava/lang/Object;", "Ljava/lang/Object;", "Ljava/lang/Object;"), "V")
    requireMethod(jbq, "m", emptyList(), "Laiue;")

    requireMethod(requireClass("Lafft;"), "t", emptyList(), "Lairk;")
    val aiue = requireClass("Laiue;")
    requireField(aiue, "b", "I")
    requireField(aiue, "f", "Lairk;")

    val algy = requireClass("Lalgy;")
    requireField(algy, "a", "Lalgy;")
    requireField(algy, "b", "I")
    requireField(algy, "d", "Ljava/lang/String;")
    requireField(algy, "e", "Lafoj;")
    requireField(algy, "g", "I")
    requireField(algy, "h", "Lakig;")
    requireField(algy, "n", "Laiue;")

    requireMethod(requireClass("Lfof;"), "<init>", emptyList(), "V")
    requireField(requireClass("Labfr;"), "a", "Labfr;")
    requireMethod(requireClass("Lno;"), "<init>", listOf("Laoaq;", "[B"), "V")

    // 5. qfu / qft / qfw / qga / fnv / uhg
    val qfu = requireClass("Lqfu;")
    requireMethod(
        qfu,
        "<init>",
        listOf("Z", "Lno;", "Lalgy;", "Lfof;", "Lobw;", "Labpy;"),
        "V",
    )
    requireField(qfu, "e", "Lqfw;")
    requireField(qfu, "f", "Lqft;")

    val qft = requireClass("Lqft;")
    requireMethod(qft, "a", listOf("Lqfu;"), "V")
    requireMethod(qft, "b", listOf("Lqfu;"), "V")
    requireMethod(qft, "c", listOf("Lqfu;", "Lamce;"), "V")

    val qfw = requireClass("Lqfw;")
    requireMethod(qfw, "m", emptyList(), "Z")
    requireMethod(qfw, "d", emptyList(), "I")
    requireMethod(qfw, "g", listOf("I"), "Lqga;")

    val qga = requireClass("Lqga;")
    requireMethod(qga, "a", emptyList(), "Z")
    requireMethod(qga, "b", emptyList(), "Lfnv;")

    val fnv = requireClass("Lfnv;")
    requireMethod(fnv, "j", emptyList(), "Luhg;")
    requireMethod(fnv, "Q", listOf("Z"), "Ljava/lang/String;")
    requireMethod(fnv, "G", emptyList(), "Ljava/lang/String;")
    requireMethod(fnv, "R", emptyList(), "Ljava/lang/String;")

    val uhg = requireClass("Luhg;")
    requireField(uhg, "a", "D")
    requireField(uhg, "b", "D")

    bridgeOverlayLogger.info("GL Map Bridge overlay: verified searchPlaces Path A schema (fkt/qgc/algy/qfu/qft/qfw/fnv)")
}

/**
 * Patch-time schema verification for avoidTolls toggle via Dagger singletons fkt.wz (ndt) + fkt.W (qxo).
 */
private fun BytecodePatchContext.verifyAvoidTollsSchema() {
    fun requireClass(type: String): ClassDef =
        classDefByOrNull(type)
            ?: throw PatchException("avoidTolls: missing class $type")

    fun requireField(cls: ClassDef, name: String, type: String? = null) {
        val f = cls.fields.firstOrNull { it.name == name }
            ?: throw PatchException("avoidTolls: missing field ${cls.type}->$name")
        if (type != null && f.type != type) {
            throw PatchException("avoidTolls: expected ${cls.type}->$name:$type, found ${f.type}")
        }
    }

    fun requireMethod(cls: ClassDef, name: String, params: List<String>, returnType: String) {
        val matched = cls.methods.any { m ->
            m.name == name &&
                m.returnType == returnType &&
                m.parameterTypes.map { it.toString() } == params
        }
        if (!matched) {
            throw PatchException(
                "avoidTolls: missing method ${cls.type}->$name(${params.joinToString("")})$returnType",
            )
        }
    }

    val fkt = requireClass("Lfkt;")
    requireField(fkt, "wz")
    requireField(fkt, "W")

    requireField(requireClass("Lndl;"), "d", "Lndl;")
    requireMethod(requireClass("Lndt;"), "c", listOf("Ljava/util/Map;"), "V")
    requireMethod(requireClass("Lmvp;"), "c", listOf("Ljava/util/EnumMap;"), "Lmvp;")
    requireClass("Lqxr;")
    requireMethod(requireClass("Lqxo;"), "c", listOf("Lqxr;"), "V")

    bridgeOverlayLogger.info("GL Map Bridge overlay: verified avoidTolls schema (fkt.wz/fkt.W/ndl/ndt/mvp/qxo)")
}
