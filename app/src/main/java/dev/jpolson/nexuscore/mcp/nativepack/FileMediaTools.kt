package dev.jpolson.nexuscore.mcp.nativepack

import android.content.Context
import android.os.Environment
import java.io.File
import java.util.Locale

/**
 * Layer 1 scoped & external storage filesystem helper with path-traversal protection and size caps.
 */
class FileMediaTools(
    private val context: Context,
    private val cameraCapturePort: CameraCapturePort = CameraCapturePort.NO_OP
) {
    private val appContext: Context = context.applicationContext ?: context

    fun handleFs(
        op: String,
        path: String?,
        content: String?,
        pattern: String?
    ): Pair<Boolean, String> {
        val cleanOp = op.lowercase(Locale.ROOT).trim()
        val target = resolveSafeFile(path)
            ?: return true to "Access denied or invalid path '$path'. Use app-scoped relative path or permitted external path."

        return when (cleanOp) {
            "list" -> {
                if (!target.exists()) return true to "Path does not exist: ${target.absolutePath}"
                if (!target.isDirectory) return false to "FILE: ${target.name} (${target.length()} bytes)"
                val entries = target.listFiles()
                    ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
                    ?.take(60)
                    ?.map { f ->
                        if (f.isDirectory) "[DIR]  ${f.name}/" else "[FILE] ${f.name} (${f.length()}B)"
                    }
                    .orEmpty()
                false to if (entries.isEmpty()) "DIR ${target.absolutePath}: (empty)" else entries.joinToString("\n")
            }

            "read" -> {
                if (!target.exists() || !target.isFile) {
                    return true to "File not found: ${target.absolutePath}"
                }
                val bytes = target.length()
                val text = runCatching {
                    target.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buf = CharArray(MAX_READ_CHARS)
                        val read = reader.read(buf)
                        if (read <= 0) "" else String(buf, 0, read)
                    }
                }.getOrElse { err ->
                    return true to "Read failed: ${err.message}"
                }
                val suffix = if (bytes > MAX_READ_CHARS) "\n...[truncated, total=${bytes}B]" else ""
                false to text + suffix
            }

            "write" -> {
                val data = content ?: return true to "fs write requires content."
                if (data.length > MAX_WRITE_CHARS) {
                    return true to "Write exceeds ${MAX_WRITE_CHARS} char cap."
                }
                return runCatching {
                    target.parentFile?.let { if (!it.exists()) it.mkdirs() }
                    target.writeText(data, Charsets.UTF_8)
                    false to "Wrote ${data.length} chars to ${target.absolutePath}"
                }.getOrElse { err ->
                    true to "Write failed: ${err.message}"
                }
            }

            "search" -> {
                val q = pattern.orEmpty().trim()
                if (q.isEmpty()) return true to "fs search requires pattern."
                if (!target.exists()) return true to "Search root not found: ${target.absolutePath}"
                val matches = mutableListOf<String>()
                val regex = runCatching { Regex(q, RegexOption.IGNORE_CASE) }.getOrNull()
                val queue = ArrayDeque<File>()
                queue.add(target)
                var visited = 0
                while (queue.isNotEmpty() && matches.size < MAX_SEARCH_HITS && visited < MAX_SEARCH_FILES) {
                    val cur = queue.removeFirst()
                    visited++
                    if (cur.isDirectory) {
                        cur.listFiles()?.forEach { queue.addLast(it) }
                    } else if (cur.isFile) {
                        val nameMatch = regex?.containsMatchIn(cur.name) ?: cur.name.contains(q, ignoreCase = true)
                        if (nameMatch) {
                            matches.add(cur.absolutePath)
                        } else if (cur.length() in 1..256_000L && isLikelyText(cur.name)) {
                            val hitLine = runCatching {
                                cur.useLines { lines ->
                                    lines.firstOrNull { line ->
                                        regex?.containsMatchIn(line) ?: line.contains(q, ignoreCase = true)
                                    }
                                }
                            }.getOrNull()
                            if (hitLine != null) {
                                matches.add("${cur.absolutePath}: ${hitLine.trim().take(120)}")
                            }
                        }
                    }
                }
                false to if (matches.isEmpty()) "SEARCH '$q': 0 matches." else matches.joinToString("\n")
            }

            else -> true to "Unknown fs op '$op'. Use: list|read|write|search."
        }
    }

    suspend fun snapCamera(facing: String): CameraSnapResult =
        cameraCapturePort.snapPhoto(facing.ifBlank { "back" })

    private fun resolveSafeFile(rawPath: String?): File? {
        val defaultRoot = appContext.filesDir
        val clean = rawPath.orEmpty().trim()
        if (clean.isEmpty() || clean == ".") return defaultRoot

        val candidate = if (clean.startsWith("/")) {
            File(clean)
        } else {
            File(defaultRoot, clean)
        }
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null

        val allowedRoots = buildList {
            add(appContext.filesDir.canonicalFile)
            appContext.getExternalFilesDir(null)?.canonicalFile?.let { add(it) }
            appContext.cacheDir.canonicalFile.let { add(it) }
            if (Environment.isExternalStorageManager()) {
                add(Environment.getExternalStorageDirectory().canonicalFile)
            } else {
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.canonicalFile?.let {
                    add(it)
                }
            }
        }

        val allowed = allowedRoots.any { root ->
            canonical.path == root.path || canonical.path.startsWith(root.path + File.separator)
        }
        return if (allowed) canonical else null
    }

    private fun isLikelyText(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in setOf("txt", "md", "json", "xml", "kt", "py", "sh", "yaml", "yml", "toml", "log", "csv", "owl")
    }

    companion object {
        private const val MAX_READ_CHARS = 16_384
        private const val MAX_WRITE_CHARS = 256_000
        private const val MAX_SEARCH_HITS = 40
        private const val MAX_SEARCH_FILES = 400
    }
}
