package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import java.util.logging.Logger

/**
 * Disables Google Maps Automotive's default "Auto-download offline maps" preference
 * on initial Privacy Center setup.
 *
 * How it works (structural fingerprint, zero hardcoded obfuscated names):
 * 1. Finds the OfflineMapsDownload proto enum class ({@code Lhcr;} in 26.10.120003.E)
 *    containing enum constants UNKNOWN_OFFLINE_MAPS_DOWNLOAD, AUTOMATIC, MANUAL, UNRECOGNIZED,
 *    and extracts the exact static field references for AUTOMATIC and MANUAL from {@code <clinit>}.
 * 2. Finds the unique static ProtoDataStore schema-0 initialization/migration method
 *    ({@code Ldoa;->x(Lhda;)Lcom/google/common/util/concurrent/ListenableFuture;} in 26.10.120003.E)
 *    that seeds the initial Privacy Center proto with AUTOMATIC (without referencing MANUAL).
 * 3. Replaces {@code sget-object vN, <enum>->AUTOMATIC} with {@code sget-object vN, <enum>->MANUAL}.
 *
 * Users retain full control: opening Settings > Privacy center > Offline maps and explicitly
 * selecting "Auto-download offline maps" still persists AUTOMATIC normally.
 */
private val offlineAutoDownloadLogger =
    Logger.getLogger("app.morphe.patches.mapsautomotive.OfflineMapsAutoDownloadPatch")

private const val LISTENABLE_FUTURE = "Lcom/google/common/util/concurrent/ListenableFuture;"

@Suppress("unused")
val disableOfflineAutoDownloadPatch = bytecodePatch(
    name = "Disable auto-download offline maps by default",
    description = "Sets Google Maps Automotive's initial Privacy Center offline maps download mode " +
        "to MANUAL instead of AUTOMATIC. Users can still enable auto-download in Privacy Center.",
    default = true,
) {
    compatibleWith(compatibility)
    compatibleWith(patchedAutomotiveCompatibility)

    execute {
        patchOfflineAutoDownloadDefault()
    }
}

private data class OfflineDownloadEnumInfo(
    val enumType: String,
    val automaticField: String,
    val manualField: String,
)

private fun BytecodePatchContext.patchOfflineAutoDownloadDefault() {
    val enumInfo = findOfflineDownloadEnum()
    val targetSite = findInitialMigrationAutomaticLoad(enumInfo)
    val (method, insnIndex, reg) = targetSite

    val mutableMethod = mutableMethodOf(method)
    mutableMethod.replaceInstruction(
        insnIndex,
        "sget-object v$reg, ${enumInfo.enumType}->${enumInfo.manualField}:${enumInfo.enumType}",
    )

    offlineAutoDownloadLogger.info(
        "Disabled auto-download offline maps default in ${method.definingClass}->${method.name} " +
            "(${enumInfo.enumType}.${enumInfo.automaticField} -> ${enumInfo.manualField} @ insn #$insnIndex)",
    )
}

private fun BytecodePatchContext.findOfflineDownloadEnum(): OfflineDownloadEnumInfo {
    val matches = mutableListOf<OfflineDownloadEnumInfo>()
    classDefForEach { cls ->
        if (cls.type.startsWith("Lapp/morphe/")) return@classDefForEach
        if (!AccessFlags.ENUM.isSet(cls.accessFlags)) return@classDefForEach
        val clinit = cls.methods.firstOrNull { it.name == "<clinit>" } ?: return@classDefForEach
        val insns = clinit.implementation?.instructions?.toList() ?: return@classDefForEach

        val strings = insns.mapNotNull { ((it as? ReferenceInstruction)?.reference as? StringReference)?.string }.toSet()
        if ("UNKNOWN_OFFLINE_MAPS_DOWNLOAD" !in strings ||
            "AUTOMATIC" !in strings ||
            "MANUAL" !in strings ||
            "UNRECOGNIZED" !in strings
        ) {
            return@classDefForEach
        }

        // Map each enum constant string to the next sput-object of cls.type in <clinit>
        var automaticField: String? = null
        var manualField: String? = null
        var lastConstLabel: String? = null
        for (insn in insns) {
            if (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) {
                lastConstLabel = ((insn as ReferenceInstruction).reference as StringReference).string
            } else if (insn.opcode == Opcode.SPUT_OBJECT) {
                val fRef = (insn as ReferenceInstruction).reference as FieldReference
                if (fRef.definingClass == cls.type && fRef.type == cls.type) {
                    if (lastConstLabel == "AUTOMATIC") automaticField = fRef.name
                    if (lastConstLabel == "MANUAL") manualField = fRef.name
                }
            }
        }
        if (automaticField != null && manualField != null) {
            matches += OfflineDownloadEnumInfo(cls.type, automaticField, manualField)
        }
    }

    return matches.singleOrNull()
        ?: throw PatchException(
            "Expected exactly 1 OfflineMapsDownload enum with AUTOMATIC/MANUAL fields, found ${matches.size}",
        )
}

private data class MigrationSite(
    val method: Method,
    val insnIndex: Int,
    val registerA: Int,
)

private fun BytecodePatchContext.findInitialMigrationAutomaticLoad(
    enumInfo: OfflineDownloadEnumInfo,
): MigrationSite {
    val sites = mutableListOf<MigrationSite>()
    classDefForEach { cls ->
        if (cls.type.startsWith("Lapp/morphe/")) return@classDefForEach
        for (method in cls.methods) {
            if (!AccessFlags.STATIC.isSet(method.accessFlags)) continue
            if (method.returnType != LISTENABLE_FUTURE) continue
            if (method.parameterTypes.size != 1) continue

            val insns = method.implementation?.instructions?.toList() ?: continue
            var readsManual = false
            var callsProtoNumber = false
            val autoIndices = mutableListOf<Pair<Int, Int>>()

            insns.forEachIndexed { idx, insn ->
                if (insn.opcode == Opcode.SGET_OBJECT && insn is ReferenceInstruction && insn is OneRegisterInstruction) {
                    val fRef = insn.reference as FieldReference
                    if (fRef.definingClass == enumInfo.enumType && fRef.type == enumInfo.enumType) {
                        if (fRef.name == enumInfo.automaticField) {
                            autoIndices += idx to insn.registerA
                        } else if (fRef.name == enumInfo.manualField) {
                            readsManual = true
                        }
                    }
                } else if (insn is ReferenceInstruction && insn.reference is MethodReference) {
                    val mRef = insn.reference as MethodReference
                    if (mRef.definingClass == enumInfo.enumType && mRef.returnType == "I" && mRef.parameterTypes.isEmpty()) {
                        callsProtoNumber = true
                    }
                }
            }

            if (autoIndices.size == 1 && !readsManual && callsProtoNumber) {
                val (idx, reg) = autoIndices.single()
                sites += MigrationSite(method, idx, reg)
            }
        }
    }

    return sites.singleOrNull()
        ?: throw PatchException(
            "Expected exactly 1 Privacy Center default migration site loading " +
                "${enumInfo.enumType}.${enumInfo.automaticField}, found ${sites.size}",
        )
}
