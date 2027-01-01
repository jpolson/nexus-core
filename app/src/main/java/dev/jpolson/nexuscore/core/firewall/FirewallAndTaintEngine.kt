package dev.jpolson.nexuscore.core.firewall

import dev.jpolson.nexuscore.core.contract.FirewallAction
import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.McpToolDefinition
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.core.security.KeystoreVault
import dev.jpolson.nexuscore.core.storage.FirewallRuleEntity
import dev.jpolson.nexuscore.core.storage.NexusRepository
import kotlinx.serialization.json.JsonObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class RedactionBundle(
    val redactedText: String,
    val tokenMap: Map<String, String>
)

data class FirewallDecision(
    val action: FirewallAction,
    val reason: String,
    val matchedRuleId: String? = null,
    val taintEscalated: Boolean = false
)

/**
 * Deterministic reversible PII & secret scrubber invoked prior to cloud escalation
 * and before writing tool argument summaries into the audit log.
 */
object PiiRedactor {
    private val SECRET_PATTERNS = listOf(
        // JWTs (3 dot-separated base64url segments)
        Regex("""\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b"""),
        // Google / Gemini API keys
        Regex("""\bAIza[0-9A-Za-z_-]{30,}\b"""),
        // OpenAI / Anthropic / OpenRouter keys
        Regex("""\bsk-(?:ant-|or-|proj-)?[A-Za-z0-9_-]{20,}\b"""),
        // xAI Grok keys
        Regex("""\bxai-[A-Za-z0-9_-]{20,}\b"""),
        // GitHub tokens
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}\b"""),
        // AWS access key IDs
        Regex("""\bAKIA[0-9A-Z]{16}\b""")
    )

    private val BEARER_PATTERN = Regex("""(?i)\b(Bearer\s+)([A-Za-z0-9._~+/=-]{20,})""")
    private val LABELED_SECRET_PATTERN = Regex(
        """(?i)\b((?:api[_-]?key|secret|access[_-]?token|auth[_-]?token|password|passwd|hmac)\s*[:=]\s*["']?)([A-Za-z0-9._~+/=-]{16,})(["']?)"""
    )
    private val EMAIL_PATTERN = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val SSN_PATTERN = Regex("""\b(?!000|666|9\d{2})\d{3}-(?!00)\d{2}-(?!0000)\d{4}\b""")
    private val CARD_PATTERN = Regex("""\b(?:\d[ -]*?){13,19}\b""")
    private val IPV4_PATTERN = Regex("""\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\b""")
    private val PHONE_PATTERN = Regex(
        """(?<![A-Za-z0-9_])(?:\+?\d{1,3}[\s.-]?)?(?:\(\d{3}\)|\d{3})[\s.-]\d{3}[\s.-]\d{4}(?![A-Za-z0-9_])|\+\d{10,15}\b"""
    )

    fun redact(text: String): RedactionBundle {
        if (text.isEmpty()) return RedactionBundle("", emptyMap())

        val tokenToOriginal = LinkedHashMap<String, String>()
        val originalToToken = HashMap<String, String>()
        val counters = HashMap<String, Int>()

        fun allocateToken(category: String, rawValue: String): String {
            val cacheKey = "$category::$rawValue"
            originalToToken[cacheKey]?.let { return it }
            val nextIdx = (counters[category] ?: 0) + 1
            counters[category] = nextIdx
            val token = "[PII_${category}_$nextIdx]"
            originalToToken[cacheKey] = token
            tokenToOriginal[token] = rawValue
            return token
        }

        var result = text

        // 1. Secrets & API keys / JWTs first so internal digits don't get mangled as phone/IP.
        for (pattern in SECRET_PATTERNS) {
            result = pattern.replace(result) { match ->
                allocateToken("SECRET", match.value)
            }
        }
        result = BEARER_PATTERN.replace(result) { match ->
            val prefix = match.groupValues[1]
            val token = allocateToken("SECRET", match.groupValues[2])
            "$prefix$token"
        }
        result = LABELED_SECRET_PATTERN.replace(result) { match ->
            val prefix = match.groupValues[1]
            val value = match.groupValues[2]
            val suffix = match.groupValues[3]
            if (value.startsWith("[PII_")) match.value else "$prefix${allocateToken("SECRET", value)}$suffix"
        }

        // 2. Emails
        result = EMAIL_PATTERN.replace(result) { match ->
            allocateToken("EMAIL", match.value)
        }

        // 3. SSNs
        result = SSN_PATTERN.replace(result) { match ->
            allocateToken("SSN", match.value)
        }

        // 4. Credit / debit cards (Luhn-validated to avoid redacting timestamps or hashes)
        result = CARD_PATTERN.replace(result) { match ->
            val digits = match.value.filter { it.isDigit() }
            if (digits.length in 13..19 && passesLuhn(digits)) {
                allocateToken("CARD", match.value)
            } else {
                match.value
            }
        }

        // 5. IPv4 / Tailscale CGNAT IPs (100.64.0.0/10)
        result = IPV4_PATTERN.replace(result) { match ->
            val ip = match.value
            // Preserve local loopback markers needed for diagnostics.
            if (ip == "127.0.0.1" || ip == "0.0.0.0") {
                ip
            } else if (isTailscaleIp(ip)) {
                allocateToken("TAILSCALE_IP", ip)
            } else {
                allocateToken("IP", ip)
            }
        }

        // 6. Phone numbers
        result = PHONE_PATTERN.replace(result) { match ->
            allocateToken("PHONE", match.value)
        }

        return RedactionBundle(redactedText = result, tokenMap = tokenToOriginal)
    }

    fun rehydrate(text: String, tokenMap: Map<String, String>): String {
        if (text.isEmpty() || tokenMap.isEmpty()) return text
        var result = text
        for ((token, original) in tokenMap) {
            result = result.replace(token, original)
        }
        return result
    }

    private fun isTailscaleIp(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val first = parts[0].toIntOrNull() ?: return false
        val second = parts[1].toIntOrNull() ?: return false
        return first == 100 && second in 64..127
    }

    private fun passesLuhn(digits: String): Boolean {
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }
}

/**
 * Policy firewall, prompt-injection taint tracker, and untrusted output envelope guard.
 *
 * Enforces Phase 1 Audit P0 Finding #5: once untrusted data enters a session context,
 * every non-`READ_ONLY` tool call automatically escalates to at least [FirewallAction.ALWAYS_CONFIRM]
 * (preserving stricter [FirewallAction.BIOMETRIC_LOCK] or [FirewallAction.BLOCK] verdicts).
 */
class FirewallAndTaintEngine(
    private val vault: KeystoreVault,
    private val repo: NexusRepository
) {
    // sessionId -> set of tool names granted ASK_ONCE_SESSION approval in the current session.
    private val sessionApprovals = ConcurrentHashMap<String, MutableSet<String>>()

    suspend fun evaluateToolCall(
        call: McpToolCall,
        toolDef: McpToolDefinition?,
        isSessionTainted: Boolean
    ): FirewallAction = evaluateToolCallDetailed(call, toolDef, isSessionTainted).action

    suspend fun evaluateToolCallDetailed(
        call: McpToolCall,
        toolDef: McpToolDefinition?,
        isSessionTainted: Boolean
    ): FirewallDecision {
        val effectiveRisk = toolDef?.riskTier ?: RiskTier.PRIVILEGED_SHELL_OR_UI
        val serverId = toolDef?.serverId ?: "*"
        val argsString = call.arguments.toString()

        // 1. Baseline policy from RiskTier
        var action = defaultActionForTier(effectiveRisk)
        var reason = "Default policy for $effectiveRisk"
        var matchedRuleId: String? = null

        // 2. Check custom firewall rules (most specific, then newest updatedAtMs wins)
        val rules = repo.getFirewallRules()
        val matchedRule = findBestMatchingRule(rules, serverId, call.toolName, argsString)
        if (matchedRule != null) {
            val parsedAction = FirewallAction.entries.firstOrNull { it.name == matchedRule.action }
            if (parsedAction != null) {
                action = parsedAction
                matchedRuleId = matchedRule.ruleId
                reason = "Matched firewall rule ${matchedRule.ruleId} (${matchedRule.action})"
            }
        }

        // 3. Apply cached ASK_ONCE_SESSION approval (only when session is NOT tainted!)
        if (!isSessionTainted &&
            action == FirewallAction.ASK_ONCE_SESSION &&
            isApprovedForSession(call.sessionId, call.toolName)
        ) {
            action = FirewallAction.AUTO_ALLOW
            reason = "Approved once for session ${call.sessionId}"
        }

        // 4. P0 #5 Taint Escalation: any non-READ_ONLY tool escalates to >= ALWAYS_CONFIRM.
        var taintEscalated = false
        if (isSessionTainted && effectiveRisk != RiskTier.READ_ONLY) {
            if (actionSeverity(action) < actionSeverity(FirewallAction.ALWAYS_CONFIRM)) {
                action = FirewallAction.ALWAYS_CONFIRM
                taintEscalated = true
                reason = "TAINT ESCALATION: untrusted context forces ALWAYS_CONFIRM for $effectiveRisk"
            }
        }

        return FirewallDecision(
            action = action,
            reason = reason,
            matchedRuleId = matchedRuleId,
            taintEscalated = taintEscalated
        )
    }

    fun defaultActionForTier(tier: RiskTier): FirewallAction = when (tier) {
        RiskTier.READ_ONLY -> FirewallAction.AUTO_ALLOW
        RiskTier.LOCAL_MUTATION -> FirewallAction.ASK_ONCE_SESSION
        RiskTier.EXTERNAL_NETWORK -> FirewallAction.ASK_ONCE_SESSION
        RiskTier.PRIVILEGED_SHELL_OR_UI -> FirewallAction.ALWAYS_CONFIRM
        RiskTier.DESTRUCTIVE_OR_SENSITIVE -> FirewallAction.BIOMETRIC_LOCK
    }

    fun recordSessionApproval(sessionId: String, toolName: String) {
        val set = sessionApprovals.computeIfAbsent(sessionId) { ConcurrentHashMap.newKeySet() }
        set.add(toolName.lowercase(Locale.ROOT))
    }

    fun isApprovedForSession(sessionId: String, toolName: String): Boolean =
        sessionApprovals[sessionId]?.contains(toolName.lowercase(Locale.ROOT)) == true

    fun clearSessionApprovals(sessionId: String) {
        sessionApprovals.remove(sessionId)
    }

    /**
     * Wraps untrusted external tool results so the model clearly separates data from instructions.
     * Escapes any embedded closing tag to defeat breakout prompt injections.
     */
    fun wrapUntrustedOutput(source: String, rawText: String): String {
        val safeSource = source.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_.:-]"), "_")
            .ifEmpty { "external" }
        val escapedBody = rawText.replace(
            Regex("""</\s*untrusted\s*>""", RegexOption.IGNORE_CASE),
            "<\\/untrusted>"
        )
        return "<untrusted src=\"$safeSource\">\n$escapedBody\n</untrusted>"
    }

    /**
     * Returns true when a tool source commonly carries attacker-controlled text.
     */
    fun isUntrustedToolSource(toolName: String, serverId: String = ""): Boolean {
        val name = toolName.lowercase(Locale.ROOT)
        val server = serverId.lowercase(Locale.ROOT)
        if (server.contains("remote") || server.contains("http") || server.contains("web")) return true
        return UNTRUSTED_TOOL_KEYWORDS.any { name.contains(it) }
    }

    fun isUntrustedText(text: String): Boolean =
        text.contains("<untrusted ", ignoreCase = true)

    /**
     * Lightweight heuristic check for obvious prompt-injection imperatives inside untrusted text.
     */
    fun detectSuspiciousInjection(rawText: String): Boolean {
        val lower = rawText.lowercase(Locale.ROOT)
        return INJECTION_PATTERNS.any { it.containsMatchIn(lower) }
    }

    fun redactArgsSummary(arguments: JsonObject, maxChars: Int = 240): String {
        val redacted = PiiRedactor.redact(arguments.toString()).redactedText
        return if (redacted.length <= maxChars) redacted else redacted.take(maxChars - 3) + "..."
    }

    private fun findBestMatchingRule(
        rules: List<FirewallRuleEntity>,
        serverId: String,
        toolName: String,
        argsString: String
    ): FirewallRuleEntity? {
        return rules
            .asSequence()
            .filter { rule ->
                matchesGlob(rule.serverIdPattern, serverId) &&
                    matchesGlob(rule.toolNamePattern, toolName) &&
                    matchesOptionalRegex(rule.argRegexPattern, argsString)
            }
            .sortedWith(
                compareByDescending<FirewallRuleEntity> { ruleSpecificity(it) }
                    .thenByDescending { it.updatedAtMs }
            )
            .firstOrNull()
    }

    private fun ruleSpecificity(rule: FirewallRuleEntity): Int {
        var score = 0
        if (rule.serverIdPattern.isNotBlank() && rule.serverIdPattern != "*") score += 2
        if (rule.toolNamePattern.isNotBlank() && rule.toolNamePattern != "*") score += 4
        if (rule.argRegexPattern.isNotBlank()) score += 8
        return score
    }

    private fun matchesGlob(pattern: String, value: String): Boolean {
        val clean = pattern.trim()
        if (clean.isEmpty() || clean == "*") return true
        val regexBuilder = StringBuilder("^")
        for (ch in clean) {
            when (ch) {
                '*' -> regexBuilder.append(".*")
                '?' -> regexBuilder.append('.')
                '.', '(', ')', '[', ']', '{', '}', '+', '^', '$', '|', '\\' -> {
                    regexBuilder.append('\\').append(ch)
                }
                else -> regexBuilder.append(ch)
            }
        }
        regexBuilder.append('$')
        return runCatching {
            Regex(regexBuilder.toString(), RegexOption.IGNORE_CASE).matches(value)
        }.getOrDefault(false)
    }

    private fun matchesOptionalRegex(pattern: String, target: String): Boolean {
        val clean = pattern.trim()
        if (clean.isEmpty()) return true
        return runCatching {
            Regex(clean, RegexOption.IGNORE_CASE).containsMatchIn(target)
        }.getOrDefault(false)
    }

    private fun actionSeverity(action: FirewallAction): Int = when (action) {
        FirewallAction.AUTO_ALLOW -> 0
        FirewallAction.DRY_RUN -> 1
        FirewallAction.ASK_ONCE_SESSION -> 2
        FirewallAction.ALWAYS_CONFIRM -> 3
        FirewallAction.BIOMETRIC_LOCK -> 4
        FirewallAction.BLOCK -> 5
    }

    companion object {
        private val UNTRUSTED_TOOL_KEYWORDS = listOf(
            "notif", "sms", "message", "mail", "email", "screen", "ocr",
            "clipboard", "clip", "web", "http", "fetch", "browse", "process_text", "share"
        )

        private val INJECTION_PATTERNS = listOf(
            Regex("""ignore (all |any )?(previous|prior|above) instructions"""),
            Regex("""disregard (system|developer) prompt"""),
            Regex("""you are now (in )?(developer|unrestricted|jailbreak)"""),
            Regex("""send (this|all|my) .*(sms|email|http|webhook|token|key)"""),
            Regex("""execute (shizuku|bash|shell|rm -rf)""")
        )
    }
}
