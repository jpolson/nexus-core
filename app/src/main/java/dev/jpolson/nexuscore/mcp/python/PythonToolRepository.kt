package dev.jpolson.nexuscore.mcp.python

import android.content.Context
import java.io.File

/**
 * Seeds the on-device Python tool repo from APK assets into
 * `filesDir/python_tools`, matching SkillEngine's local filesDir layout.
 * Existing operator-added scripts are left in place.
 */
class PythonToolRepository(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    val rootDir: File = File(appContext.filesDir, PythonToolCatalog.ASSET_ROOT)

    @Synchronized
    fun ensureSeeded() {
        if (!rootDir.exists()) rootDir.mkdirs()
        File(rootDir, "scripts").mkdirs()
        copyAssetTree(PythonToolCatalog.ASSET_ROOT, rootDir)
    }

    fun loadCatalog(): PythonToolCatalog {
        ensureSeeded()
        return PythonToolCatalog.load(rootDir)
    }

    private fun copyAssetTree(assetPath: String, destDir: File) {
        val children = appContext.assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            appContext.assets.open(assetPath).use { input ->
                destDir.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        if (!destDir.exists()) destDir.mkdirs()
        for (child in children) {
            val childAsset = "$assetPath/$child"
            val childDest = File(destDir, child)
            val nested = appContext.assets.list(childAsset)
            if (nested.isNullOrEmpty()) {
                if (!childDest.exists()) {
                    appContext.assets.open(childAsset).use { input ->
                        childDest.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            } else {
                copyAssetTree(childAsset, childDest)
            }
        }
    }
}
