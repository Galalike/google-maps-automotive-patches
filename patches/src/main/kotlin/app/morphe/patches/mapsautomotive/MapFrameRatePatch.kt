package app.morphe.patches.mapsautomotive

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import java.util.logging.Logger

// Map frame rate and render scale:
// 1. Scheduler class (Lwfh in 26.10.120003.E): implements Choreographer$FrameCallback and has
//    doFrame(J)V containing "SharedRendererFrameScheduler.doFrame".
//    - Hook its (D)V FPS setter at index 0 -> MapFrameRate.overrideFps(D)D.
//    - Identify the volatile long interval field written via iput-wide in that setter, then hook
//      right after the iget-wide of that field inside doFrame(J)V -> MapFrameRate.effectiveIntervalMs(J)J.
// 2. Map SurfaceView (Labdw in 26.10.120003.E): extends android.view.SurfaceView and its
//    onTouchEvent(MotionEvent)Z forwards to com.google.ar.imp.view.View.
//    - Hook at index 0 -> MapFrameRate.onMapTouch(MotionEvent)V for Adaptive boost + fling tail.
// 3. Map render scale (Labeb.<init> in 26.10.120003.E): constructor taking com.google.ar.imp.view.View
//    and a float scale, invoking SurfaceHolder.setFixedSize(II)V and clamping via Math.min/Math.max.
//    - Hook right after move-result of Math.max(FF)F -> MapFrameRate.effectiveRenderScale(F)F.

private const val MAP_FRAME_RATE = "Lapp/morphe/extension/mapsautomotive/patches/MapFrameRate;"
private const val FRAME_CALLBACK = "Landroid/view/Choreographer\$FrameCallback;"
private const val DO_FRAME_TRACE = "SharedRendererFrameScheduler.doFrame"
private const val SURFACE_VIEW = "Landroid/view/SurfaceView;"
private const val IMP_VIEW = "Lcom/google/ar/imp/view/View;"
private const val SET_FIXED_SIZE = "Landroid/view/SurfaceHolder;->setFixedSize(II)V"
private const val MATH_MIN_FF = "Ljava/lang/Math;->min(FF)F"
private const val MATH_MAX_FF = "Ljava/lang/Math;->max(FF)F"

private val fpsLogger = Logger.getLogger("app.morphe.patches.mapsautomotive.MapFrameRatePatch")

@Suppress("unused")
val mapFrameRatePatch = bytecodePatch(
    name = "Map frame rate",
    description = "Adds a Settings row to choose the map frame rate (15/20/30/60 FPS or Adaptive on touch) " +
        "and 3D map render resolution scale (100%/85%/75%) without affecting UI responsiveness.",
    default = true,
) {
    compatibleWith(compatibility)
    dependsOn(automotiveMicroGPatch)

    execute {
        requireExtensionMethod(MAP_FRAME_RATE, "overrideFps", listOf("D"), "D")
        requireExtensionMethod(MAP_FRAME_RATE, "effectiveIntervalMs", listOf("J"), "J")
        requireExtensionMethod(MAP_FRAME_RATE, "onMapTouch", listOf("Landroid/view/MotionEvent;"), "V")
        requireExtensionMethod(MAP_FRAME_RATE, "effectiveRenderScale", listOf("F"), "F")
        requireExtensionMethod(MAP_FRAME_RATE, "getSettingsTitle", listOf("Landroid/content/Context;"), "Ljava/lang/String;")
        requireExtensionMethod(MAP_FRAME_RATE, "getSettingsSummary", listOf("Landroid/content/Context;"), "Ljava/lang/String;")
        requireExtensionMethod(
            MAP_FRAME_RATE, "getSettingsAction",
            listOf("Landroid/content/Context;", "Landroid/view/View;"), "Ljava/lang/Runnable;",
        )

        val hookedScheduler = hookFrameScheduler()
        val hookedTouch = hookMapSurfaceTouch()
        val hookedScale = hookMapRenderScale()
        fpsLogger.info(
            "Map frame rate hooks: scheduler=$hookedScheduler, touch=$hookedTouch, renderScale=$hookedScale",
        )
        if (hookedScheduler || hookedScale) {
            IncludedFeatures.features += "map_frame_rate"
            if (MAP_FRAME_RATE !in IncludedFeatures.settingsRows) {
                IncludedFeatures.settingsRows += MAP_FRAME_RATE
            }
        }
    }
}

private fun BytecodePatchContext.hookFrameScheduler(): Boolean {
    var schedulerClass: ClassDef? = null
    var doFrameMethod: Method? = null
    classDefForEach { classDef ->
        if (schedulerClass != null) return@classDefForEach
        if (classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        if (FRAME_CALLBACK !in classDef.interfaces) return@classDefForEach
        val doFrame = classDef.methods.firstOrNull { m ->
            m.name == "doFrame" && m.returnType == "V" &&
                m.parameterTypes.map { it.toString() } == listOf("J") &&
                m.implementation?.instructions?.any { insn ->
                    ((insn as? ReferenceInstruction)?.reference as? StringReference)?.string == DO_FRAME_TRACE
                } == true
        }
        if (doFrame != null) {
            schedulerClass = classDef
            doFrameMethod = doFrame
        }
    }
    val cls = schedulerClass ?: run {
        fpsLogger.warning("Map frame rate: SharedRendererFrameScheduler not found; skipping scheduler hooks")
        return false
    }
    val doFrame = doFrameMethod!!

    // Find the (D)V FPS setter method and the volatile long interval field it writes.
    val setter = cls.methods.singleOrNull { m ->
        !AccessFlags.STATIC.isSet(m.accessFlags) &&
            m.returnType == "V" &&
            m.parameterTypes.map { it.toString() } == listOf("D")
    }
    if (setter == null) {
        fpsLogger.warning("Map frame rate: FPS setter (D)V not found in ${cls.type}")
        return false
    }

    val intervalField = setter.implementation?.instructions?.mapNotNull { insn ->
        if (insn.opcode == Opcode.IPUT_WIDE) {
            val ref = (insn as ReferenceInstruction).reference as? FieldReference
            if (ref?.definingClass == cls.type && ref.type == "J") ref else null
        } else {
            null
        }
    }?.singleOrNull()

    // Hook 1: overrideFps(D)D at start of setter(double).
    mutableMethodOf(setter).addInstructions(
        0,
        """
            invoke-static/range { p1 .. p2 }, $MAP_FRAME_RATE->overrideFps(D)D
            move-result-wide p1
        """.trimIndent(),
    )

    // Hook 2: effectiveIntervalMs(J)J right after iget-wide of intervalField in doFrame(long).
    if (intervalField != null) {
        val code = doFrame.implementation!!.instructions.toList()
        val readIndex = code.indexOfFirst { insn ->
            insn.opcode == Opcode.IGET_WIDE &&
                ((insn as ReferenceInstruction).reference as? FieldReference)?.let {
                    it.definingClass == intervalField.definingClass && it.name == intervalField.name && it.type == "J"
                } == true
        }
        if (readIndex >= 0) {
            val reg = (code[readIndex] as TwoRegisterInstruction).registerA
            mutableMethodOf(doFrame).addInstructions(
                readIndex + 1,
                """
                    invoke-static/range { v$reg .. v${reg + 1} }, $MAP_FRAME_RATE->effectiveIntervalMs(J)J
                    move-result-wide v$reg
                """.trimIndent(),
            )
            fpsLogger.info(
                "Map frame rate: hooked ${cls.type}->${setter.name}(D)V and ${cls.type}->doFrame(J)V (field=${intervalField.name}, v$reg)",
            )
        } else {
            fpsLogger.warning("Map frame rate: interval field ${intervalField.name} read not found in doFrame")
        }
    } else {
        fpsLogger.warning("Map frame rate: interval field (J) not uniquely identified in ${cls.type}->${setter.name}")
    }
    return true
}

private fun BytecodePatchContext.hookMapSurfaceTouch(): Boolean {
    var touchMethod: Method? = null
    classDefForEach { classDef ->
        if (touchMethod != null) return@classDefForEach
        if (classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        if (classDef.superclass != SURFACE_VIEW) return@classDefForEach
        val candidate = classDef.methods.firstOrNull { m ->
            m.name == "onTouchEvent" &&
                m.returnType == "Z" &&
                m.parameterTypes.map { it.toString() } == listOf("Landroid/view/MotionEvent;") &&
                m.implementation?.instructions?.any { insn ->
                    val ref = (insn as? ReferenceInstruction)?.reference as? MethodReference
                    ref?.definingClass == IMP_VIEW &&
                        ref.parameterTypes.map { it.toString() } == listOf("Landroid/view/MotionEvent;")
                } == true
        }
        if (candidate != null) touchMethod = candidate
    }
    val method = touchMethod ?: run {
        fpsLogger.warning("Map frame rate: map SurfaceView.onTouchEvent not found; Adaptive touch boost disabled")
        return false
    }
    mutableMethodOf(method).addInstructions(
        0,
        """
            invoke-static/range { p1 .. p1 }, $MAP_FRAME_RATE->onMapTouch(Landroid/view/MotionEvent;)V
        """.trimIndent(),
    )
    fpsLogger.info("Map frame rate: hooked touch boost on ${method.definingClass}->onTouchEvent")
    return true
}

private fun BytecodePatchContext.hookMapRenderScale(): Boolean {
    var targetMethod: Method? = null
    var insertIndex = -1
    var scaleReg = -1

    classDefForEach { classDef ->
        if (targetMethod != null) return@classDefForEach
        if (classDef.type.startsWith("Lapp/morphe/")) return@classDefForEach
        for (method in classDef.methods) {
            if (method.name != "<init>") continue
            val params = method.parameterTypes.map { it.toString() }
            if (IMP_VIEW !in params || params.count { it == "F" } != 1) continue
            val code = method.implementation?.instructions?.toList() ?: continue
            val hasSetFixedSize = code.any { insn ->
                ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.let {
                    "${it.definingClass}->${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" == SET_FIXED_SIZE
                } == true
            }
            if (!hasSetFixedSize) continue
            val hasMin = code.any { insn ->
                ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.let {
                    "${it.definingClass}->${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" == MATH_MIN_FF
                } == true
            }
            val maxIndex = code.indexOfFirst { insn ->
                ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.let {
                    "${it.definingClass}->${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" == MATH_MAX_FF
                } == true
            }
            if (!hasMin || maxIndex < 0 || maxIndex + 1 >= code.size) continue
            val moveResult = code[maxIndex + 1]
            if (moveResult.opcode != Opcode.MOVE_RESULT) continue
            targetMethod = method
            insertIndex = maxIndex + 2
            scaleReg = (moveResult as OneRegisterInstruction).registerA
            break
        }
    }

    val method = targetMethod ?: run {
        fpsLogger.warning("Map frame rate: render scale constructor not found; skipping render scale hook")
        return false
    }

    mutableMethodOf(method).addInstructions(
        insertIndex,
        """
            invoke-static/range { v$scaleReg .. v$scaleReg }, $MAP_FRAME_RATE->effectiveRenderScale(F)F
            move-result v$scaleReg
        """.trimIndent(),
    )
    fpsLogger.info("Map frame rate: hooked render scale on ${method.definingClass}-><init> at idx=$insertIndex (v$scaleReg)")
    return true
}
