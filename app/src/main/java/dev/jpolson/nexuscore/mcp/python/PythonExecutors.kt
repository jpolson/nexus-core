package dev.jpolson.nexuscore.mcp.python

import dev.jpolson.nexuscore.bridge.omalauncher.OmaArchProotBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

data class PythonExecResult(
    val isError: Boolean,
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val runtime: String
)

fun interface PythonExecutor {
    suspend fun run(scriptFile: File, argsJson: String, timeoutMs: Long): PythonExecResult
}

/**
 * Runs a script with a host/device `python3` binary. Used on the JVM test
 * runner and on devices that expose a local interpreter.
 */
class LocalPythonExecutor(
    private val pythonBinary: String = "python3",
    private val maxOutputChars: Int = 32_000
) : PythonExecutor {
    override suspend fun run(scriptFile: File, argsJson: String, timeoutMs: Long): PythonExecResult =
        withContext(Dispatchers.IO) {
            val process = try {
                ProcessBuilder(pythonBinary, scriptFile.absolutePath)
                    .directory(scriptFile.parentFile)
                    .redirectErrorStream(false)
                    .start()
            } catch (err: Exception) {
                return@withContext PythonExecResult(
                    isError = true,
                    stdout = "",
                    stderr = err.message ?: "python interpreter unavailable",
                    exitCode = 127,
                    runtime = "local:$pythonBinary"
                )
            }
            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(argsJson.ifBlank { "{}" })
                }
                val finished = process.waitFor(timeoutMs.coerceAtLeast(250), TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    return@withContext PythonExecResult(
                        isError = true,
                        stdout = "",
                        stderr = "Python tool timed out after ${timeoutMs}ms",
                        exitCode = -1,
                        runtime = "local:$pythonBinary"
                    )
                }
                val stdout = process.inputStream.bufferedReader(Charsets.UTF_8).readText().take(maxOutputChars)
                val stderr = process.errorStream.bufferedReader(Charsets.UTF_8).readText().take(maxOutputChars)
                PythonExecResult(
                    isError = process.exitValue() != 0,
                    stdout = stdout,
                    stderr = stderr,
                    exitCode = process.exitValue(),
                    runtime = "local:$pythonBinary"
                )
            } catch (err: Exception) {
                process.destroyForcibly()
                PythonExecResult(
                    isError = true,
                    stdout = "",
                    stderr = err.message ?: "local python failed",
                    exitCode = -1,
                    runtime = "local:$pythonBinary"
                )
            }
        }
}

/**
 * Executes the same script through the Omalauncher Arch proot bridge.
 * Script source and JSON args travel as base64 so the guest does not need
 * access to the app-private filesDir.
 */
class ArchPythonExecutor(
    private val bridge: OmaArchProotBridge,
    private val maxOutputChars: Int = 32_000
) : PythonExecutor {
    override suspend fun run(scriptFile: File, argsJson: String, timeoutMs: Long): PythonExecResult {
        val scriptB64 = Base64.getEncoder().encodeToString(scriptFile.readBytes())
        val argsB64 = Base64.getEncoder().encodeToString(argsJson.ifBlank { "{}" }.toByteArray(Charsets.UTF_8))
        val timeoutSec = ((timeoutMs + 999) / 1000).toInt().coerceIn(1, 120)
        val guestCmd = """
            tmp=${'$'}(mktemp /tmp/nexus_py_XXXXXX.py)
            printf '%s' '$scriptB64' | base64 -d > "${'$'}tmp"
            printf '%s' '$argsB64' | base64 -d | python3 "${'$'}tmp"
            status=${'$'}?
            rm -f "${'$'}tmp"
            exit ${'$'}status
        """.trimIndent()
        val result = bridge.execBash(command = guestCmd, timeoutSec = timeoutSec)
        return PythonExecResult(
            isError = result.isError,
            stdout = result.stdout.take(maxOutputChars),
            stderr = result.stderr.take(maxOutputChars),
            exitCode = result.exitCode,
            runtime = "arch_proot"
        )
    }
}

/**
 * Local-first: try on-device python3, then the Omalauncher Arch bridge.
 */
class DevicePythonExecutor(
    private val local: PythonExecutor = LocalPythonExecutor(),
    private val arch: PythonExecutor? = null
) : PythonExecutor {
    override suspend fun run(scriptFile: File, argsJson: String, timeoutMs: Long): PythonExecResult {
        val localResult = local.run(scriptFile, argsJson, timeoutMs)
        if (!localResult.isError || localResult.exitCode != 127) {
            return localResult
        }
        val archExecutor = arch ?: return localResult.copy(
            stderr = (localResult.stderr + "\nNo local python3 and Arch bridge is not wired.").trim()
        )
        return archExecutor.run(scriptFile, argsJson, timeoutMs)
    }
}
