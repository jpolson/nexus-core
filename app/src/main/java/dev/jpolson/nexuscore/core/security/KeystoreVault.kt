package dev.jpolson.nexuscore.core.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dev.jpolson.nexuscore.core.contract.RoutingPolicyMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed secret vault for NEXUS // CORE.
 *
 * Uses Android Keystore AES-256-GCM ([MasterKey] + [EncryptedSharedPreferences]) on device,
 * with a safe in-memory/standard-prefs fallback so JVM unit tests execute cleanly.
 *
 * Also manages Android Keystore `HmacSHA256` secret keys used for:
 * - Anchoring the Room audit log SHA-256 hash chain against DB rewrites.
 * - Signing loopback / Tailscale requests to the Omalauncher Arch proot daemon (`:8766`).
 */
class KeystoreVault(context: Context) {

    private val appContext: Context = context.applicationContext ?: context
    private val secureRandom = SecureRandom()
    private val fallbackMemoryStore = ConcurrentHashMap<String, Any>()
    private val fallbackHmacKeys = ConcurrentHashMap<String, ByteArray>()

    @Volatile
    private var hardwareKeystoreBacked: Boolean = false

    private val prefs: SharedPreferences? = createEncryptedPrefs()

    private val _routingPolicyModeFlow = MutableStateFlow(readRoutingPolicyMode())
    val routingPolicyModeFlow: StateFlow<RoutingPolicyMode> = _routingPolicyModeFlow.asStateFlow()

    private val _reverseMcpLanEnabledFlow = MutableStateFlow(getBoolean(KEY_REVERSE_MCP_LAN_ENABLED, false))
    val reverseMcpLanEnabledFlow: StateFlow<Boolean> = _reverseMcpLanEnabledFlow.asStateFlow()

    private val _wakeWordEnabledFlow = MutableStateFlow(getBoolean(KEY_WAKE_WORD_ENABLED, false))
    val wakeWordEnabledFlow: StateFlow<Boolean> = _wakeWordEnabledFlow.asStateFlow()

    init {
        // Ensure loopback authentication tokens exist immediately on first boot (P0 finding #4).
        if (getString(KEY_REVERSE_MCP_BEARER_TOKEN).isBlank()) {
            putString(KEY_REVERSE_MCP_BEARER_TOKEN, generateHexToken(32))
        }
        if (getString(KEY_ARCH_DAEMON_HMAC_SECRET).isBlank()) {
            putString(KEY_ARCH_DAEMON_HMAC_SECRET, generateHexToken(32))
        }
    }

    var geminiApiKey: String
        get() = getString(KEY_GEMINI_API_KEY)
        set(value) = putString(KEY_GEMINI_API_KEY, value.trim())

    var openaiCompatBaseUrl: String
        get() = getString(KEY_OPENAI_COMPAT_BASE_URL)
        set(value) = putString(KEY_OPENAI_COMPAT_BASE_URL, value.trim())

    var openaiCompatApiKey: String
        get() = getString(KEY_OPENAI_COMPAT_API_KEY)
        set(value) = putString(KEY_OPENAI_COMPAT_API_KEY, value.trim())

    var openaiCompatModel: String
        get() = getString(KEY_OPENAI_COMPAT_MODEL)
        set(value) = putString(KEY_OPENAI_COMPAT_MODEL, value.trim())

    var anthropicApiKey: String
        get() = getString(KEY_ANTHROPIC_API_KEY)
        set(value) = putString(KEY_ANTHROPIC_API_KEY, value.trim())

    var grokApiKey: String
        get() = getString(KEY_GROK_API_KEY)
        set(value) = putString(KEY_GROK_API_KEY, value.trim())

    val reverseMcpBearerToken: String
        get() {
            val current = getString(KEY_REVERSE_MCP_BEARER_TOKEN)
            if (current.isNotBlank()) return current
            return rotateReverseMcpBearerToken()
        }

    val archDaemonHmacSecret: String
        get() {
            val current = getString(KEY_ARCH_DAEMON_HMAC_SECRET)
            if (current.isNotBlank()) return current
            return rotateArchDaemonHmacSecret()
        }

    var routingPolicyMode: RoutingPolicyMode
        get() = readRoutingPolicyMode()
        set(value) {
            putString(KEY_ROUTING_POLICY_MODE, value.name)
            _routingPolicyModeFlow.value = value
        }

    var reverseMcpLanEnabled: Boolean
        get() = getBoolean(KEY_REVERSE_MCP_LAN_ENABLED, false)
        set(value) {
            putBoolean(KEY_REVERSE_MCP_LAN_ENABLED, value)
            _reverseMcpLanEnabledFlow.value = value
        }

    var wakeWordEnabled: Boolean
        get() = getBoolean(KEY_WAKE_WORD_ENABLED, false)
        set(value) {
            putBoolean(KEY_WAKE_WORD_ENABLED, value)
            _wakeWordEnabledFlow.value = value
        }

    /**
     * Audit log head anchor stored inside the encrypted vault to detect tail truncation
     * in addition to per-row Keystore HMAC verification.
     */
    var auditHeadHash: String
        get() = getString(KEY_AUDIT_HEAD_HASH).ifBlank { GENESIS_HASH }
        set(value) = putString(KEY_AUDIT_HEAD_HASH, value)

    var auditHeadCount: Int
        get() = getString(KEY_AUDIT_HEAD_COUNT).toIntOrNull() ?: 0
        set(value) = putString(KEY_AUDIT_HEAD_COUNT, value.toString())

    fun rotateReverseMcpBearerToken(): String {
        val fresh = generateHexToken(32)
        putString(KEY_REVERSE_MCP_BEARER_TOKEN, fresh)
        return fresh
    }

    fun rotateArchDaemonHmacSecret(): String {
        val fresh = generateHexToken(32)
        putString(KEY_ARCH_DAEMON_HMAC_SECRET, fresh)
        return fresh
    }

    fun isHardwareKeystoreBacked(): Boolean = hardwareKeystoreBacked

    fun hasAnyCloudProviderKey(): Boolean =
        geminiApiKey.isNotBlank() ||
            anthropicApiKey.isNotBlank() ||
            grokApiKey.isNotBlank() ||
            (openaiCompatBaseUrl.isNotBlank() && openaiCompatApiKey.isNotBlank())

    fun clearApiKeys() {
        putString(KEY_GEMINI_API_KEY, "")
        putString(KEY_OPENAI_COMPAT_API_KEY, "")
        putString(KEY_ANTHROPIC_API_KEY, "")
        putString(KEY_GROK_API_KEY, "")
    }

    /**
     * Computes a lowercase hex HMAC-SHA256 digest using an Android Keystore key identified
     * by [keyAlias]. Falls back to a persisted vault-protected HMAC key in unit-test environments
     * where `AndroidKeyStore` is unavailable.
     */
    fun hmacSha256(keyAlias: String, data: String): String =
        hmacSha256(keyAlias, data.toByteArray(Charsets.UTF_8))

    fun hmacSha256(keyAlias: String, data: ByteArray): String {
        val key = getOrCreateKeystoreHmacKey(keyAlias)
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(key)
        return mac.doFinal(data).toHex()
    }

    /**
     * Constant-time verification of an HMAC-SHA256 hex signature produced by [hmacSha256].
     */
    fun verifyHmacSha256(keyAlias: String, data: String, expectedHex: String): Boolean {
        if (expectedHex.isBlank()) return false
        val actual = hmacSha256(keyAlias, data).toByteArray(Charsets.UTF_8)
        val expected = expectedHex.lowercase().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(actual, expected)
    }

    /**
     * Signs [data] with an explicit shared secret (such as [archDaemonHmacSecret]) so external
     * daemons like the Omalauncher Arch proot bridge can verify the signature with the same secret.
     */
    fun signWithSecret(secret: String, data: String): String {
        val keyBytes = secret.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(keyBytes, HMAC_ALGORITHM))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).toHex()
    }

    fun verifyWithSecret(secret: String, data: String, expectedHex: String): Boolean {
        if (secret.isBlank() || expectedHex.isBlank()) return false
        val actual = signWithSecret(secret, data).toByteArray(Charsets.UTF_8)
        val expected = expectedHex.lowercase().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(actual, expected)
    }

    /**
     * Canonical request signature for the Omalauncher Arch daemon (`127.0.0.1:8766`).
     * Payload format: `"<timestampMs>.<METHOD>.<path>.<sha256(body)>"`.
     */
    fun signArchDaemonRequest(
        timestampMs: Long,
        method: String,
        path: String,
        body: String
    ): String {
        val bodyHash = MessageDigest.getInstance("SHA-256")
            .digest(body.toByteArray(Charsets.UTF_8))
            .toHex()
        val canonical = "$timestampMs.${method.uppercase()}.$path.$bodyHash"
        return signWithSecret(archDaemonHmacSecret, canonical)
    }

    private fun getOrCreateKeystoreHmacKey(keyAlias: String): SecretKey {
        // Prefer Android Keystore hardware-backed HMAC key on device.
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(keyAlias, null) as? SecretKey
            if (existing != null) return existing

            val keyGen = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_HMAC_SHA256,
                ANDROID_KEYSTORE
            )
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            ).build()
            keyGen.init(spec)
            return keyGen.generateKey()
        } catch (_: Throwable) {
            // Fallback for headless JVM unit tests / environments without AndroidKeyStore.
            val fallbackBytes = fallbackHmacKeys.computeIfAbsent(keyAlias) { alias ->
                val prefKey = "$KEY_FALLBACK_HMAC_PREFIX$alias"
                val stored = getString(prefKey)
                if (stored.length >= 64) {
                    stored.hexToBytes()
                } else {
                    val fresh = ByteArray(32).also { secureRandom.nextBytes(it) }
                    putString(prefKey, fresh.toHex())
                    fresh
                }
            }
            return SecretKeySpec(fallbackBytes, HMAC_ALGORITHM)
        }
    }

    private fun createEncryptedPrefs(): SharedPreferences? {
        return try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            val encrypted = EncryptedSharedPreferences.create(
                appContext,
                PREFS_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            hardwareKeystoreBacked = true
            encrypted
        } catch (_: Throwable) {
            // Safe fallback for unit tests or devices experiencing transient Keystore issues.
            hardwareKeystoreBacked = false
            try {
                appContext.getSharedPreferences(FALLBACK_PREFS_FILE_NAME, Context.MODE_PRIVATE)
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun readRoutingPolicyMode(): RoutingPolicyMode {
        val raw = getString(KEY_ROUTING_POLICY_MODE)
        return RoutingPolicyMode.entries.firstOrNull { it.name == raw }
            ?: RoutingPolicyMode.LOCAL_FIRST_SMART_ESCALATE
    }

    private fun getString(key: String): String {
        val sp = prefs ?: return (fallbackMemoryStore[key] as? String) ?: ""
        return try {
            sp.getString(key, "") ?: ""
        } catch (_: Throwable) {
            (fallbackMemoryStore[key] as? String) ?: ""
        }
    }

    private fun putString(key: String, value: String) {
        val sp = prefs
        if (sp == null) {
            fallbackMemoryStore[key] = value
            return
        }
        try {
            sp.edit().putString(key, value).apply()
        } catch (_: Throwable) {
            fallbackMemoryStore[key] = value
        }
    }

    private fun getBoolean(key: String, defaultValue: Boolean): Boolean {
        val sp = prefs ?: return (fallbackMemoryStore[key] as? Boolean) ?: defaultValue
        return try {
            sp.getBoolean(key, defaultValue)
        } catch (_: Throwable) {
            (fallbackMemoryStore[key] as? Boolean) ?: defaultValue
        }
    }

    private fun putBoolean(key: String, value: Boolean) {
        val sp = prefs
        if (sp == null) {
            fallbackMemoryStore[key] = value
            return
        }
        try {
            sp.edit().putBoolean(key, value).apply()
        } catch (_: Throwable) {
            fallbackMemoryStore[key] = value
        }
    }

    private fun generateHexToken(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return bytes.toHex()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val PREFS_FILE_NAME = "nexus_core_vault_v1"
        private const val FALLBACK_PREFS_FILE_NAME = "nexus_core_vault_fallback_v1"

        const val AUDIT_HMAC_KEY_ALIAS = "nexus_audit_chain_hmac_v1"
        const val ARCH_DAEMON_HMAC_KEY_ALIAS = "nexus_arch_daemon_hmac_v1"
        const val GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000"

        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_OPENAI_COMPAT_BASE_URL = "openai_compat_base_url"
        private const val KEY_OPENAI_COMPAT_API_KEY = "openai_compat_api_key"
        private const val KEY_OPENAI_COMPAT_MODEL = "openai_compat_model"
        private const val KEY_ANTHROPIC_API_KEY = "anthropic_api_key"
        private const val KEY_GROK_API_KEY = "grok_api_key"
        private const val KEY_REVERSE_MCP_BEARER_TOKEN = "reverse_mcp_bearer_token"
        private const val KEY_ARCH_DAEMON_HMAC_SECRET = "arch_daemon_hmac_secret"
        private const val KEY_ROUTING_POLICY_MODE = "routing_policy_mode"
        private const val KEY_REVERSE_MCP_LAN_ENABLED = "reverse_mcp_lan_enabled"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        private const val KEY_AUDIT_HEAD_HASH = "audit_head_hash"
        private const val KEY_AUDIT_HEAD_COUNT = "audit_head_count"
        private const val KEY_FALLBACK_HMAC_PREFIX = "fallback_hmac_key_"

        internal fun ByteArray.toHex(): String {
            val hexChars = "0123456789abcdef"
            val result = CharArray(size * 2)
            for (i in indices) {
                val v = this[i].toInt() and 0xFF
                result[i * 2] = hexChars[v ushr 4]
                result[i * 2 + 1] = hexChars[v and 0x0F]
            }
            return String(result)
        }

        internal fun String.hexToBytes(): ByteArray {
            val clean = if (length % 2 == 0) this else "0$this"
            val out = ByteArray(clean.length / 2)
            for (i in out.indices) {
                out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }

        fun sha256Hex(data: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(data.toByteArray(Charsets.UTF_8))
            return digest.toHex()
        }
    }
}
