package app.morphe.patches.mapsautomotive

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.FormFactor
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch

private const val OVERLAY_TARGET_PACKAGE = "app.morphe.android.apps.maps.automotive"
private const val OVERLAY_BRIDGE_SERVICE = "app.morphe.extension.mapsautomotive.bridge.GlMapBridgeService"
private const val OVERLAY_LAUNCHER_PACKAGE = "com.gl.launcher"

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
    description = "Test overlay patch: injects the certificate-verified GL Launcher Binder v1 service into an " +
        "already-patched app.morphe.android.apps.maps.automotive APK without re-applying core patches.",
    default = false,
) {
    compatibleWith(patchedAutomotiveCompatibility)
    dependsOn(glMapBridgeOverlayManifestPatch)
    extendWith("extensions/gl-map-bridge.mpe")
}
