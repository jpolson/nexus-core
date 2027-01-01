package dev.jpolson.nexuscore.bridge.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class ShizukuState(
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val versionCode: Int? = null,
    val uid: Int? = null,
    val seLinuxContext: String? = null,
    val lastUnlockStatus: String = "",
    val lastError: String? = null
) {
    val versionLabel: String
        get() = versionCode?.let { "v$it (uid=${uid ?: "?"})" } ?: "—"
}

data class ShellExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val errorMessage: String? = null
) {
    val isSuccess: Boolean get() = errorMessage == null && exitCode == 0
}

data class RestrictedUnlockResult(
    val restrictedSettingsUnlocked: Boolean,
    val exactAlarmUnlocked: Boolean,
    val accessibilityEnabled: Boolean,
    val assistantRoleGranted: Boolean,
    val summary: String
)

/**
 * Privileged UserService hosted inside Shizuku's ADB/root process via `Shizuku.bindUserService`.
 * Uses a self-contained Binder Parcel protocol so no external AIDL generation path is required.
 */
class ShizukuShellUserService() : Binder() {

    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == TRANSACTION_EXEC) {
            data.enforceInterface(INTERFACE_DESCRIPTOR)
            val command = data.readString().orEmpty()
            val timeoutMs = data.readLong().coerceIn(500L, 60_000L)
            val result = runShellInShizukuProcess(command, timeoutMs)
            reply?.writeNoException()
            reply?.writeInt(result.exitCode)
            reply?.writeString(result.stdout)
            reply?.writeString(result.stderr)
            reply?.writeString(result.errorMessage)
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun runShellInShizukuProcess(command: String, timeoutMs: Long): ShellExecResult {
        if (command.isBlank()) {
            return ShellExecResult(exitCode = 1, stdout = "", stderr = "", errorMessage = "Empty command")
        }
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(false)
                .start()

            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            val outThread = Thread {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null && stdoutBuilder.length < MAX_STREAM_CHARS) {
                        stdoutBuilder.appendLine(line)
                        line = reader.readLine()
                    }
                }
            }
            val errThread = Thread {
                BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null && stderrBuilder.length < MAX_STREAM_CHARS) {
                        stderrBuilder.appendLine(line)
                        line = reader.readLine()
                    }
                }
            }
            outThread.start()
            errThread.start()

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                outThread.join(300)
                errThread.join(300)
                ShellExecResult(
                    exitCode = 124,
                    stdout = stdoutBuilder.toString().trimEnd(),
                    stderr = stderrBuilder.toString().trimEnd(),
                    errorMessage = "Command timed out after ${timeoutMs}ms"
                )
            } else {
                outThread.join(500)
                errThread.join(500)
                ShellExecResult(
                    exitCode = process.exitValue(),
                    stdout = stdoutBuilder.toString().trimEnd(),
                    stderr = stderrBuilder.toString().trimEnd()
                )
            }
        } catch (t: Throwable) {
            ShellExecResult(
                exitCode = -1,
                stdout = "",
                stderr = "",
                errorMessage = "${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    companion object {
        const val INTERFACE_DESCRIPTOR = "dev.jpolson.nexuscore.bridge.shizuku.IShizukuShell"
        const val TRANSACTION_EXEC = FIRST_CALL_TRANSACTION + 1
        private const val MAX_STREAM_CHARS = 32_768
    }
}

/**
 * Manages Shizuku (Wireless ADB) lifecycle, permission negotiation, UserService shell execution,
 * and one-tap Pixel 11 Sideload Restricted Settings unlocking (P0 finding #6).
 */
class ShizukuBridge(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val execMutex = Mutex()

    private val _stateFlow = MutableStateFlow(ShizukuState())
    val stateFlow: StateFlow<ShizukuState> = _stateFlow.asStateFlow()

    @Volatile
    private var permissionCallback: ((Boolean) -> Unit)? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        _stateFlow.value = _stateFlow.value.copy(
            binderAlive = false,
            permissionGranted = false,
            lastError = "Shizuku binder dead (Wireless ADB disconnected or device rebooted)"
        )
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            refreshState()
            permissionCallback?.invoke(granted)
            permissionCallback = null
        }
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshState()
    }

    fun dispose() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    fun refreshState(): ShizukuState {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            val updated = _stateFlow.value.copy(
                binderAlive = false,
                permissionGranted = false
            )
            _stateFlow.value = updated
            return updated
        }

        val granted = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        val version = runCatching { Shizuku.getVersion() }.getOrNull()
        val uid = if (granted) runCatching { Shizuku.getUid() }.getOrNull() else null
        val seLinux = if (granted) runCatching { Shizuku.getSELinuxContext() }.getOrNull() else null

        val updated = _stateFlow.value.copy(
            binderAlive = true,
            permissionGranted = granted,
            versionCode = version,
            uid = uid,
            seLinuxContext = seLinux,
            lastError = if (granted) null else _stateFlow.value.lastError
        )
        _stateFlow.value = updated
        return updated
    }

    fun requestPermission(onResult: ((Boolean) -> Unit)? = null): Boolean {
        val state = refreshState()
        if (!state.binderAlive) {
            _stateFlow.value = state.copy(lastError = "Shizuku service not running. Start Wireless ADB in Shizuku app.")
            onResult?.invoke(false)
            return false
        }
        if (state.permissionGranted) {
            onResult?.invoke(true)
            return true
        }
        permissionCallback = onResult
        return runCatching {
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                _stateFlow.value = state.copy(lastError = "Grant Shizuku permission when prompted.")
            }
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        }.getOrElse { t ->
            permissionCallback = null
            _stateFlow.value = state.copy(lastError = "Permission request failed: ${t.message}")
            onResult?.invoke(false)
            false
        }
    }

    suspend fun executeShell(command: String, timeoutMs: Long = 15_000L): ShellExecResult =
        withContext(Dispatchers.IO) {
            val current = refreshState()
            if (!current.binderAlive) {
                return@withContext ShellExecResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    errorMessage = "SHIZUKU_OFFLINE: Binder not alive. Start Shizuku via Wireless Debugging."
                )
            }
            if (!current.permissionGranted) {
                return@withContext ShellExecResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    errorMessage = "SHIZUKU_PERMISSION_DENIED: Grant NEXUS // CORE permission inside Shizuku."
                )
            }

            execMutex.withLock {
                val binderDeferred = CompletableDeferred<IBinder?>()
                val args = Shizuku.UserServiceArgs(
                    ComponentName(appContext.packageName, ShizukuShellUserService::class.java.name)
                )
                    .daemon(false)
                    .processNameSuffix("shizuku_shell")
                    .debuggable(false)
                    .version(1)

                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        if (!binderDeferred.isCompleted) {
                            binderDeferred.complete(service)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        if (!binderDeferred.isCompleted) {
                            binderDeferred.complete(null)
                        }
                    }
                }

                try {
                    Shizuku.bindUserService(args, connection)
                    val remote = withTimeoutOrNull(4_000L) { binderDeferred.await() }
                    if (remote == null) {
                        return@withLock ShellExecResult(
                            exitCode = -1,
                            stdout = "",
                            stderr = "",
                            errorMessage = "SHIZUKU_BIND_TIMEOUT: Could not bind ShizukuShellUserService."
                        )
                    }

                    val data = Parcel.obtain()
                    val reply = Parcel.obtain()
                    try {
                        data.writeInterfaceToken(ShizukuShellUserService.INTERFACE_DESCRIPTOR)
                        data.writeString(command)
                        data.writeLong(timeoutMs)
                        remote.transact(ShizukuShellUserService.TRANSACTION_EXEC, data, reply, 0)
                        reply.readException()
                        val exitCode = reply.readInt()
                        val stdout = reply.readString().orEmpty()
                        val stderr = reply.readString().orEmpty()
                        val err = reply.readString()
                        ShellExecResult(exitCode, stdout, stderr, err)
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                } catch (t: Throwable) {
                    ShellExecResult(
                        exitCode = -1,
                        stdout = "",
                        stderr = "",
                        errorMessage = "SHIZUKU_EXEC_ERROR: ${t.javaClass.simpleName}: ${t.message}"
                    )
                } finally {
                    runCatching { Shizuku.unbindUserService(args, connection, true) }
                }
            }
        }

    /**
     * One-tap Pixel 11 Sideload Restricted Settings Unlocker (P0 Finding #6 & §B3):
     * - `appops set dev.jpolson.nexuscore ACCESS_RESTRICTED_SETTINGS allow`
     * - `appops set dev.jpolson.nexuscore SCHEDULE_EXACT_ALARM allow`
     * - Optional Accessibility Service enablement
     * - Optional Assistant role assignment
     */
    suspend fun unlockRestrictedSettings(
        enableAccessibility: Boolean = true,
        grantAssistantRole: Boolean = false
    ): RestrictedUnlockResult {
        val pkg = appContext.packageName
        val restrictedRes = executeShell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
        val alarmRes = executeShell("appops set $pkg SCHEDULE_EXACT_ALARM allow")

        var accessibilityOk = false
        if (enableAccessibility) {
            val component = "$pkg/.service.NexusAccessibilityService"
            val currentRes = executeShell("settings get secure enabled_accessibility_services")
            val current = currentRes.stdout.trim().let { if (it == "null") "" else it }
            val services = current.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()
            services.add(component)
            val joined = services.joinToString(":")
            val putRes = executeShell(
                "settings put secure enabled_accessibility_services '$joined' && settings put secure accessibility_enabled 1"
            )
            accessibilityOk = putRes.isSuccess
        }

        var assistantOk = false
        if (grantAssistantRole) {
            val roleRes = executeShell("cmd role add-role-holder android.app.role.ASSISTANT $pkg")
            assistantOk = roleRes.isSuccess
        }

        val summary = buildString {
            append("RESTRICTED_SETTINGS=").append(if (restrictedRes.isSuccess) "ALLOW" else "FAIL(${restrictedRes.errorMessage ?: restrictedRes.stderr})")
            append(" | EXACT_ALARM=").append(if (alarmRes.isSuccess) "ALLOW" else "FAIL")
            if (enableAccessibility) {
                append(" | A11Y=").append(if (accessibilityOk) "ENABLED" else "FAIL")
            }
            if (grantAssistantRole) {
                append(" | ASSISTANT_ROLE=").append(if (assistantOk) "GRANTED" else "FALLBACK_SETTINGS")
            }
        }
        _stateFlow.value = _stateFlow.value.copy(lastUnlockStatus = summary)
        return RestrictedUnlockResult(
            restrictedSettingsUnlocked = restrictedRes.isSuccess,
            exactAlarmUnlocked = alarmRes.isSuccess,
            accessibilityEnabled = accessibilityOk,
            assistantRoleGranted = assistantOk,
            summary = summary
        )
    }

    suspend fun grantRuntimePermission(permission: String): ShellExecResult {
        val clean = permission.trim()
        if (!clean.matches(Regex("^[A-Za-z0-9_.]+$"))) {
            return ShellExecResult(1, "", "", "Invalid permission name: $clean")
        }
        return executeShell("pm grant ${appContext.packageName} $clean")
    }

    companion object {
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
    }
}
