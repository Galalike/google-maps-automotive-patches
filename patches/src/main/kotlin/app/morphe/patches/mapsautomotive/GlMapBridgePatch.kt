package app.morphe.patches.mapsautomotive

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.resourcePatch

private const val BRIDGE_SERVICE = "app.morphe.extension.mapsautomotive.bridge.GlMapBridgeService"
private const val LAUNCHER_PACKAGE = "com.gl.launcher"

@Suppress("unused")
val glMapBridgePatch = resourcePatch(
    name = "GL Map Bridge",
    description = "Exposes the certificate-verified GL Launcher Binder v1 endpoint. Maps search and route sync " +
        "stay unavailable until the target APK's data hooks are verified.",
    default = false,
) {
    compatibleWith(compatibility)
    dependsOn(automotiveMicroGPatch)

    execute {
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement
            val application = manifest.directChildren("application").single()
            if (application.directChildren("service").any { it.getAttribute("android:name") == BRIDGE_SERVICE }) {
                throw PatchException("GL Map Bridge service already exists")
            }
            application.appendChild(document.createElement("service").apply {
                setAttribute("android:name", BRIDGE_SERVICE)
                setAttribute("android:exported", "true")
            })

            val queries = manifest.directChildren("queries").firstOrNull()
                ?: document.createElement("queries").also { manifest.appendChild(it) }
            if (queries.directChildren("package").none { it.getAttribute("android:name") == LAUNCHER_PACKAGE }) {
                queries.appendChild(document.createElement("package").apply {
                    setAttribute("android:name", LAUNCHER_PACKAGE)
                })
            }
        }
    }
}
