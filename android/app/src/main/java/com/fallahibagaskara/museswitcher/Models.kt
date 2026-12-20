package com.fallahibagaskara.museswitcher

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Models and on-disk stores, ported from the iOS app (Models.swift,
 * AccountStore.swift, GroupChatModels.swift, GroupChatStore.swift,
 * Quota.swift). JSON files in the app's private files dir, written
 * atomically (temp file + rename). The backup cookie format is the Mac /
 * iOS PlainCookieBackup format byte for byte in field names, so backups
 * move between all three apps.
 */

val accountPalette = listOf(
    "#3B82F6", "#22C55E", "#F59E0B", "#EF4444",
    "#8B5CF6", "#EC4899", "#14B8A6", "#F97316"
)

fun newId(): String = UUID.randomUUID().toString()

/** One stored cookie; JSON keys match the Mac app's CookieSpec exactly. */
data class StoredCookie(
    var name: String,
    var value: String,
    var domain: String,
    var path: String = "/",
    /** Seconds since epoch, like the Mac/iOS `expirationDate`. */
    var expirationDate: Double? = null,
    var secure: Boolean = false,
    var httpOnly: Boolean = false,
    var sameSite: String? = null,
    var hostOnly: Boolean? = null,
    var session: Boolean? = null
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("name", name); o.put("value", value); o.put("domain", domain)
        o.put("path", path)
        expirationDate?.let { o.put("expirationDate", it) }
        o.put("secure", secure); o.put("httpOnly", httpOnly)
        sameSite?.let { o.put("sameSite", it) }
        hostOnly?.let { o.put("hostOnly", it) }
        session?.let { o.put("session", it) }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): StoredCookie? {
            val name = o.optString("name")
            if (name.isEmpty()) return null
            return StoredCookie(
                name = name,
                value = o.optString("value"),
                domain = o.optString("domain").ifEmpty { ".muse.ai" },
                path = o.optString("path").ifEmpty { "/" },
                expirationDate = if (o.has("expirationDate") && !o.isNull("expirationDate"))
                    o.optDouble("expirationDate").takeIf { it > 0 } else null,
                secure = o.optBoolean("secure"),
                httpOnly = o.optBoolean("httpOnly"),
                sameSite = o.optString("sameSite").ifEmpty { null },
                hostOnly = if (o.has("hostOnly") && !o.isNull("hostOnly")) o.optBoolean("hostOnly") else null,
                session = if (o.has("session") && !o.isNull("session")) o.optBoolean("session") else null
            )
        }
    }
}

/**
 * One Muse account. The login itself lives in the account's AndroidX
 * WebKit profile (named by this UUID, never reused); [cookies] is only a
 * guarded mirror kept for backup export, exactly as on iOS.
 */
data class MuseAccount(
    var id: String = newId(),
    var name: String,
    var email: String? = null,
    var colorHex: String,
    var cookies: MutableList<StoredCookie> = mutableListOf(),
    var createdAt: Long = System.currentTimeMillis(),
    var lastOpenedAt: Long? = null,
    /**
     * Per-account dedicated proxy (desktop parity). Null in accounts
     * written before this existed and in every plain cookie backup —
     * CookieLogic.exportBackup builds its JSON by hand with no proxy
     * field, deliberately: a backup must never carry proxy settings
     * or credentials. The password inside is KeyStore-encrypted
     * (ProxyPasswordCrypto), never plain text in accounts.json.
     */
    var proxy: AccountProxySettings? = null,
    /**
     * Per-account auto-approve opt-in (v1.7.6), three states: OFF
     * ([autoApprove] false, the default), Filtered ([autoApprove]
     * true, [autoApproveFull] false — danger cards stay manual),
     * Full (both true — every standard one-time Allow/Approve card
     * is clicked, payment/delete/password included; "Always allow"
     * still never). An account that was simply ON before modes
     * existed decodes as Filtered. Local to this device: the plain
     * cookie backup has neither field, so the mode never travels
     * with an export/import.
     */
    var autoApprove: Boolean = false,
    var autoApproveFull: Boolean = false,
    /**
     * Per-account WebView timezone override (IANA ID, e.g. "Asia/Tokyo").
     * Null or blank means OFF (follow device system timezone).
     */
    var timeZone: String? = null,
    /** Per-account Muse Invite Friends / referral code (auto-captured or manually saved). */
    var inviteCode: String? = null
) {
    /** Badge wording for the account card. */
    val autoApproveModeLabel: String
        get() = if (!autoApprove) "OFF" else if (autoApproveFull) "Full" else "Filtered"

    val timeZoneEnabled: Boolean
        get() = !timeZone.isNullOrBlank()

    val timeZoneBadgeText: String
        get() = timeZone?.trim()?.takeIf { it.isNotEmpty() }
            ?.substringAfter('/')?.replace('_', ' ') ?: "System"

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id); o.put("name", name)
        email?.let { o.put("email", it) }
        o.put("colorHex", colorHex)
        o.put("cookies", JSONArray().also { a -> cookies.forEach { a.put(it.toJson()) } })
        o.put("createdAt", createdAt)
        lastOpenedAt?.let { o.put("lastOpenedAt", it) }
        proxy?.let { o.put("proxy", it.toJson()) }
        o.put("autoApprove", autoApprove)
        o.put("autoApproveFull", autoApproveFull)
        timeZone?.trim()?.takeIf { it.isNotEmpty() }?.let { o.put("timeZone", it) }
        inviteCode?.trim()?.takeIf { it.isNotEmpty() }?.let { o.put("inviteCode", it) }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): MuseAccount? {
            val id = o.optString("id"); if (id.isEmpty()) return null
            val cookies = mutableListOf<StoredCookie>()
            o.optJSONArray("cookies")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { c ->
                    StoredCookie.fromJson(c)?.let { cookies.add(it) }
                }
            }
            return MuseAccount(
                id = id,
                name = o.optString("name").ifEmpty { "Account" },
                email = o.optString("email").ifEmpty { null },
                colorHex = o.optString("colorHex").ifEmpty { accountPalette[0] },
                cookies = cookies,
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                lastOpenedAt = if (o.has("lastOpenedAt")) o.optLong("lastOpenedAt") else null,
                proxy = o.optJSONObject("proxy")?.let { AccountProxySettings.fromJson(it) },
                autoApprove = o.optBoolean("autoApprove", false),
                // Absent in older accounts.json: ON meant Filtered.
                autoApproveFull = o.optBoolean("autoApproveFull", false),
                timeZone = o.optString("timeZone").trim().ifEmpty { null },
                inviteCode = o.optString("inviteCode").trim().ifEmpty { null }
            )
        }
    }
}

// ---- Per-account proxy (iOS Models.swift AccountProxySettings) ----

enum class ProxyType(val raw: String, val label: String) {
    HTTP("http", "HTTP"),
    SOCKS5("socks5", "SOCKS5");

    companion object {
        fun of(s: String): ProxyType =
            values().firstOrNull { it.raw == s.lowercase(Locale.ROOT) } ?: HTTP
    }
}

/**
 * One account's dedicated proxy. [passwordCipher] is the password
 * encrypted with an AndroidKeyStore AES-GCM key (ProxyPasswordCrypto)
 * — accounts.json never holds it in plain text, and the plain cookie
 * backup never holds the proxy at all.
 *
 * Android honesty: androidx.webkit ProxyController is PROCESS-wide
 * ("used by all WebViews in the app"), there is no per-profile proxy
 * API. WebViewManager therefore applies the proxy of the account in
 * use and switches it when the account in use changes; group turns
 * whose members' proxies differ are serialised so no turn ever runs
 * under another account's proxy. iOS, by contrast, is per data store.
 */
data class AccountProxySettings(
    var enabled: Boolean,
    var type: ProxyType,
    var host: String,
    var port: Int,
    var username: String? = null,
    var passwordCipher: String? = null
) {
    /** Switched on AND well-formed; malformed saved data = direct. */
    val isActive: Boolean get() = enabled && validationError() == null
    val hasPassword: Boolean get() = !passwordCipher.isNullOrEmpty()

    fun validationError(): String? = ProxyLogic.validate(host, port, username)

    /** Identity of the effective route, for change detection. */
    val effectiveKey: String
        get() = if (!isActive) "direct"
        else "${type.raw}://${host.lowercase(Locale.ROOT)}:$port|${username ?: ""}"

    /** Card indicator, desktop badge wording; never credentials. */
    val badgeText: String
        get() = if (enabled) "Dedicated proxy \u00b7 ${type.label} $host:$port"
        else "Proxy off \u00b7 ${type.label} $host:$port"

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("enabled", enabled); o.put("type", type.raw)
        o.put("host", host); o.put("port", port)
        username?.let { o.put("username", it) }
        passwordCipher?.let { o.put("passwordCipher", it) }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): AccountProxySettings? {
            val host = o.optString("host")
            if (host.isEmpty()) return null
            return AccountProxySettings(
                enabled = o.optBoolean("enabled"),
                type = ProxyType.of(o.optString("type")),
                host = host,
                port = o.optInt("port"),
                username = o.optString("username").ifEmpty { null },
                passwordCipher = o.optString("passwordCipher").ifEmpty { null }
            )
        }
    }
}

/** Proxy field validation + provider-string parsing, mirrored from iOS. */
object ProxyLogic {

    fun validate(host: String, port: Int, username: String?): String? {
        val h = host.trim()
        if (h.isEmpty()) {
            return "Enter the proxy host \u2014 the address your provider gave you, like gate.example.com or 203.0.113.10."
        }
        if (!isValidHost(h)) {
            return "\"$h\" does not look like a host. Use only the address, without http://, a port, or a path \u2014 for example gate.example.com."
        }
        if (port !in 1..65535) {
            return "The port must be a number between 1 and 65535, like 8080 or 1080."
        }
        if (username != null && username.any { it.isWhitespace() }) {
            return "The username cannot contain spaces. Copy it exactly as your provider gave it."
        }
        return null
    }

    /** Hostname labels, an IPv4 literal, or an IPv6 literal (no brackets). */
    fun isValidHost(host: String): Boolean {
        if (host.contains(':')) {
            return host.length <= 45 &&
                host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }
        if (host.length > 253) return false
        val labels = host.split('.')
        if (labels.isEmpty()) return false
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.startsWith("-") || label.endsWith("-")) return false
            if (!label.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return false
        }
        if (labels.size == 4 && labels.all { l -> l.all { it.isDigit() } }) {
            return labels.all { (it.toIntOrNull() ?: 256) <= 255 }
        }
        return true
    }

    /**
     * Parses what providers hand out:
     *   protocol://user:pass@host:port, protocol://host:port,
     *   host:port:user:pass, user:pass@host:port (assumed HTTP).
     * Returns settings (enabled, no password cipher yet) + the plain
     * password separately so the caller encrypts it immediately.
     * Parsed by hand, not java.net.URI: URI returns a null host for
     * underscores, which real provider hostnames contain.
     */
    fun parse(raw: String): Pair<AccountProxySettings, String?>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (text.contains("://")) {
            val scheme = text.substringBefore("://").lowercase(Locale.ROOT)
            val type = when (scheme) {
                "http" -> ProxyType.HTTP
                "socks5", "socks5h", "socks" -> ProxyType.SOCKS5
                else -> return null
            }
            var rest = text.substringAfter("://")
            rest = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            var username: String? = null
            var password: String? = null
            val at = rest.lastIndexOf('@')
            if (at >= 0) {
                val userinfo = rest.substring(0, at)
                rest = rest.substring(at + 1)
                val colon = userinfo.indexOf(':')
                if (colon < 0) return null
                username = percentDecode(userinfo.substring(0, colon)).ifEmpty { null }
                password = percentDecode(userinfo.substring(colon + 1)).ifEmpty { null }
                if ((username == null) != (password == null)) return null
            }
            val hostPort = splitHostPort(rest) ?: return null
            val settings = AccountProxySettings(
                true, type, hostPort.first, hostPort.second, username)
            if (settings.validationError() != null) return null
            return settings to password
        }
        if (text.contains('@')) return parse("http://$text")
        val parts = text.split(":", limit = 4)
        if (parts.size == 4) {
            val port = parts[1].toIntOrNull() ?: return null
            if (parts[2].isEmpty() || parts[3].isEmpty()) return null
            val settings = AccountProxySettings(
                true, ProxyType.HTTP, parts[0], port, parts[2])
            if (settings.validationError() != null) return null
            return settings to parts[3]
        }
        return null
    }

    private fun splitHostPort(text: String): Pair<String, Int>? {
        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close < 0) return null
            val host = text.substring(1, close)
            val rest = text.substring(close + 1)
            if (!rest.startsWith(":")) return null
            val port = rest.substring(1).toIntOrNull() ?: return null
            return host to port
        }
        val colon = text.lastIndexOf(':')
        if (colon <= 0) return null
        val port = text.substring(colon + 1).toIntOrNull() ?: return null
        return text.substring(0, colon) to port
    }

    /** %XX decoding only; '+' stays a plus (it is not a space here). */
    private fun percentDecode(text: String): String {
        if (!text.contains('%')) return text
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < text.length) {
            if (text[i] == '%' && i + 2 < text.length) {
                val hex = text.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte()); i += 3; continue
                }
            }
            text[i].toString().toByteArray(Charsets.UTF_8).forEach { bytes.add(it) }
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }
}

/**
 * Proxy passwords encrypted with a hardware-backed-when-available
 * AndroidKeyStore AES-GCM key that never leaves the keystore. Stored
 * form is base64(iv):base64(ciphertext) in accounts.json. If the key
 * is ever invalidated (lock-screen change on some devices), decrypt
 * returns null and the user re-enters the password — the safe failure.
 */
object ProxyPasswordCrypto {
    private const val ALIAS = "muse-switcher-proxy-passwords"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(
            cipher.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        "$iv:$body"
    } catch (e: Exception) {
        null
    }

    fun decrypt(stored: String?): String? {
        if (stored.isNullOrEmpty()) return null
        return try {
            val parts = stored.split(":", limit = 2)
            if (parts.size != 2) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}

/** Quota reading: base plan plus optional additional-token row (iOS QuotaSnapshot). */
data class QuotaSnapshot(
    var planLabel: String,
    var planValue: String,
    var planSubtext: String? = null,
    var planUsedPercent: Int? = null,
    var extraLabel: String? = null,
    var extraValue: String? = null,
    var extraSubtext: String? = null,
    var extraUsedPercent: Int? = null,
    var checkedAt: Long = System.currentTimeMillis()
) {
    val planRemainingPercent: Int? get() = planUsedPercent?.let { (100 - it).coerceIn(0, 100) }
    val extraRemainingPercent: Int? get() = extraUsedPercent?.let { (100 - it).coerceIn(0, 100) }

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("planLabel", planLabel); o.put("planValue", planValue)
        planSubtext?.let { o.put("planSubtext", it) }
        planUsedPercent?.let { o.put("planUsedPercent", it) }
        extraLabel?.let { o.put("extraLabel", it) }
        extraValue?.let { o.put("extraValue", it) }
        extraSubtext?.let { o.put("extraSubtext", it) }
        extraUsedPercent?.let { o.put("extraUsedPercent", it) }
        o.put("checkedAt", checkedAt)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): QuotaSnapshot = QuotaSnapshot(
            planLabel = o.optString("planLabel"),
            planValue = o.optString("planValue"),
            planSubtext = o.optString("planSubtext").ifEmpty { null },
            planUsedPercent = if (o.has("planUsedPercent")) o.optInt("planUsedPercent") else null,
            extraLabel = o.optString("extraLabel").ifEmpty { null },
            extraValue = o.optString("extraValue").ifEmpty { null },
            extraSubtext = o.optString("extraSubtext").ifEmpty { null },
            extraUsedPercent = if (o.has("extraUsedPercent")) o.optInt("extraUsedPercent") else null,
            checkedAt = o.optLong("checkedAt", 0L)
        )
    }
}

// ---- Group chat models (iOS GroupChatModels.swift) ----

enum class GroupChatStatus(val label: String) {
    QUEUED("Queued"), PREPARING("Preparing"), SENDING("Sending"),
    WAITING("Waiting for reply"), DONE("Done"), FAILED("Failed"),
    NEEDS_LOGIN("Needs sign-in"), TIMED_OUT("Timed out"), CANCELLED("Cancelled");

    val isTerminal: Boolean
        get() = this == DONE || this == FAILED || this == NEEDS_LOGIN ||
            this == TIMED_OUT || this == CANCELLED

    companion object {
        fun of(s: String): GroupChatStatus =
            values().firstOrNull { it.name == s } ?: DONE
    }
}

enum class GroupWorkflowMode(val raw: String, val label: String) {
    PARALLEL("parallel", "Parallel"),
    REVIEW("review", "Review"),
    A2A_RELAY("a2a_relay", "A2A relay");

    companion object {
        fun of(s: String): GroupWorkflowMode =
            values().firstOrNull { it.raw == s } ?: PARALLEL
    }
}

data class GroupChatMember(var accountId: String, var role: String? = null) {
    fun toJson() = JSONObject().also { o ->
        o.put("accountId", accountId); role?.let { o.put("role", it) }
    }
    companion object {
        fun fromJson(o: JSONObject) = GroupChatMember(
            o.optString("accountId"), o.optString("role").ifEmpty { null }
        )
    }
}

data class GroupSharedSkill(
    var id: String = newId(),
    var name: String = "",
    var description: String = "",
    var content: String = "",
    var enabled: Boolean = true
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("name", name); o.put("description", description)
        o.put("content", content); o.put("enabled", enabled)
    }
    companion object {
        fun fromJson(o: JSONObject) = GroupSharedSkill(
            o.optString("id").ifEmpty { newId() }, o.optString("name"),
            o.optString("description"), o.optString("content"),
            if (o.has("enabled")) o.optBoolean("enabled") else true
        )
    }
}

/** Prompt and reply text only — never cookies or tokens. */
data class GroupChatMessage(
    var id: String = newId(),
    var isUser: Boolean = false,
    var accountId: String? = null,
    var senderName: String = "",
    var colorHex: String? = null,
    var content: String = "",
    var date: Long = System.currentTimeMillis(),
    var status: GroupChatStatus = GroupChatStatus.DONE,
    var targets: MutableList<String> = mutableListOf(),
    var error: String? = null,
    var stageLabel: String? = null,
    var hopDepth: Int? = null,
    var autoRouted: Boolean = false
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("isUser", isUser)
        accountId?.let { o.put("accountId", it) }
        o.put("senderName", senderName)
        colorHex?.let { o.put("colorHex", it) }
        o.put("content", content); o.put("date", date); o.put("status", status.name)
        o.put("targets", JSONArray(targets))
        error?.let { o.put("error", it) }
        stageLabel?.let { o.put("stageLabel", it) }
        hopDepth?.let { o.put("hopDepth", it) }
        o.put("autoRouted", autoRouted)
    }
    companion object {
        fun fromJson(o: JSONObject): GroupChatMessage {
            val targets = mutableListOf<String>()
            o.optJSONArray("targets")?.let { a ->
                for (i in 0 until a.length()) targets.add(a.optString(i))
            }
            return GroupChatMessage(
                id = o.optString("id").ifEmpty { newId() },
                isUser = o.optBoolean("isUser"),
                accountId = o.optString("accountId").ifEmpty { null },
                senderName = o.optString("senderName"),
                colorHex = o.optString("colorHex").ifEmpty { null },
                content = o.optString("content"),
                date = o.optLong("date", 0L),
                status = GroupChatStatus.of(o.optString("status")),
                targets = targets,
                error = o.optString("error").ifEmpty { null },
                stageLabel = o.optString("stageLabel").ifEmpty { null },
                hopDepth = if (o.has("hopDepth")) o.optInt("hopDepth") else null,
                autoRouted = o.optBoolean("autoRouted")
            )
        }
    }
}

data class GroupChatGroup(
    var id: String = newId(),
    var name: String = "",
    var members: MutableList<GroupChatMember> = mutableListOf(),
    var sharedContext: String = "",
    var skills: MutableList<GroupSharedSkill> = mutableListOf(),
    var workflowMode: GroupWorkflowMode = GroupWorkflowMode.PARALLEL,
    var maxRelayHops: Int = 2,
    var messages: MutableList<GroupChatMessage> = mutableListOf(),
    var createdAt: Long = System.currentTimeMillis(),
    /** Desktop thread bindings ("muse:<accountId>" -> chat URL),
     *  carried by the encrypted backup so a group restored from
     *  Mac/Windows keeps pointing at the same chats. The Android
     *  engine sends into the already-open chat, so it reads these
     *  only as restore data for now. */
    var threadBindings: MutableMap<String, String> = mutableMapOf()
) {
    fun toJson() = JSONObject().also { o ->
        o.put("id", id); o.put("name", name)
        o.put("members", JSONArray().also { a -> members.forEach { a.put(it.toJson()) } })
        o.put("sharedContext", sharedContext)
        o.put("skills", JSONArray().also { a -> skills.forEach { a.put(it.toJson()) } })
        o.put("workflowMode", workflowMode.raw); o.put("maxRelayHops", maxRelayHops)
        o.put("messages", JSONArray().also { a -> messages.forEach { a.put(it.toJson()) } })
        o.put("createdAt", createdAt)
        o.put("threadBindings", JSONObject().also { b ->
            for ((k, v) in threadBindings) b.put(k, v)
        })
    }
    companion object {
        fun fromJson(o: JSONObject): GroupChatGroup {
            val g = GroupChatGroup(
                id = o.optString("id").ifEmpty { newId() },
                name = o.optString("name"),
                sharedContext = o.optString("sharedContext").take(8000),
                workflowMode = GroupWorkflowMode.of(o.optString("workflowMode")),
                maxRelayHops = o.optInt("maxRelayHops", 2).coerceIn(1, 3),
                createdAt = o.optLong("createdAt", 0L)
            )
            o.optJSONArray("members")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.members.add(GroupChatMember.fromJson(it)) }
            }
            o.optJSONArray("skills")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.skills.add(GroupSharedSkill.fromJson(it)) }
            }
            o.optJSONArray("messages")?.let { a ->
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { g.messages.add(GroupChatMessage.fromJson(it)) }
            }
            o.optJSONObject("threadBindings")?.let { b ->
                for (k in b.keys()) b.optString(k).takeIf { it.isNotEmpty() }
                    ?.let { g.threadBindings[k] = it }
            }
            return g
        }
    }
}

/**
 * One auto-approved click, for the audit log. Time + account + the
 * button label only — never the approval card's text.
 */
data class AutoApproveLogEntry(
    var id: String = newId(),
    var accountId: String,
    var accountName: String,
    var at: Long,
    var label: String
) {
    fun toJson(): JSONObject = JSONObject().also { o ->
        o.put("id", id); o.put("accountId", accountId)
        o.put("accountName", accountName); o.put("at", at); o.put("label", label)
    }
    companion object {
        fun fromJson(o: JSONObject) = AutoApproveLogEntry(
            id = o.optString("id").ifEmpty { newId() },
            accountId = o.optString("accountId"),
            accountName = o.optString("accountName"),
            at = o.optLong("at", 0L),
            label = o.optString("label")
        )
    }
}

// ---- Store ----

class AppStore(context: Context) {
    private val dir: File = context.filesDir
    val accounts = mutableListOf<MuseAccount>()
    val groups = mutableListOf<GroupChatGroup>()
    val quota = mutableMapOf<String, QuotaSnapshot>()
    /** Audit log of auto-approved clicks (newest last, capped at 100). */
    val autoApproveLog = mutableListOf<AutoApproveLogEntry>()

    init {
        readJson("accounts.json")?.optJSONArray("accounts")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                MuseAccount.fromJson(o)?.let { accounts.add(it) }
            }
        }
        readJson("groups.json")?.optJSONArray("groups")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { groups.add(GroupChatGroup.fromJson(it)) }
        }
        // A round interrupted by process death must not come back "waiting"
        // forever: anything non-terminal is honestly marked failed.
        var repaired = false
        for (g in groups) for (m in g.messages) {
            if (!m.isUser && !m.status.isTerminal) {
                m.status = GroupChatStatus.FAILED
                m.error = "The app closed while this round was running. The prompt may already have been sent — open the account to check the chat."
                repaired = true
            }
        }
        if (repaired) saveGroups()
        readJson("quota-cache.json")?.let { o ->
            for (key in o.keys()) o.optJSONObject(key)?.let { quota[key] = QuotaSnapshot.fromJson(it) }
        }
        readJson("auto-approve-log.json")?.optJSONArray("entries")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let {
                autoApproveLog.add(AutoApproveLogEntry.fromJson(it))
            }
        }
    }

    fun account(id: String?): MuseAccount? = accounts.firstOrNull { it.id == id }
    fun group(id: String?): GroupChatGroup? = groups.firstOrNull { it.id == id }

    fun saveAccounts() = writeJson("accounts.json", JSONObject().also { o ->
        o.put("accounts", JSONArray().also { a -> accounts.forEach { a.put(it.toJson()) } })
    })

    fun saveGroups() = writeJson("groups.json", JSONObject().also { o ->
        o.put("groups", JSONArray().also { a -> groups.forEach { a.put(it.toJson()) } })
    })

    fun saveQuota() = writeJson("quota-cache.json", JSONObject().also { o ->
        for ((k, v) in quota) o.put(k, v.toJson())
    })

    /** Appends drained page-side clicks to the audit log. */
    fun appendAutoApproveLog(entries: List<AutoApproveLogEntry>) {
        if (entries.isEmpty()) return
        autoApproveLog.addAll(entries)
        while (autoApproveLog.size > 100) autoApproveLog.removeAt(0)
        writeJson("auto-approve-log.json", JSONObject().also { o ->
            o.put("entries", JSONArray().also { a -> autoApproveLog.forEach { a.put(it.toJson()) } })
        })
    }

    /**
     * Guarded cookie mirror update (iOS AccountStore.updateCookies):
     * never empty-over-good, never lose every auth cookie at once — one
     * partial read must not destroy a good backup mirror.
     */
    fun updateCookieMirror(id: String, fresh: List<StoredCookie>) {
        val acc = account(id) ?: return
        if (fresh.isEmpty() && acc.cookies.isNotEmpty()) return
        val hadAuth = acc.cookies.any { CookieLogic.isAuthCookieName(it.name) }
        val hasAuth = fresh.any { CookieLogic.isAuthCookieName(it.name) }
        if (hadAuth && !hasAuth) return
        val sorted = fresh.sortedWith(compareBy({ it.domain }, { it.path }, { it.name }))
        if (sorted != acc.cookies) {
            acc.cookies = sorted.toMutableList()
            saveAccounts()
        }
    }

    // Pending profile deletions: ProfileStore.deleteProfile only works
    // cleanly when the profile was not touched this process, so deleted
    // UUIDs are recorded and processed at the next startup, before any
    // profile is touched.
    fun pendingProfileDeletions(): List<String> {
        val f = File(dir, "pending-profile-deletions.json")
        if (!f.exists()) return emptyList()
        return try {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }
        } catch (e: Exception) { emptyList() }
    }

    fun setPendingProfileDeletions(ids: List<String>) {
        val f = File(dir, "pending-profile-deletions.json")
        if (ids.isEmpty()) { f.delete(); return }
        writeAtomic(f, JSONArray(ids.distinct()).toString())
    }

    fun addPendingProfileDeletions(ids: List<String>) =
        setPendingProfileDeletions(pendingProfileDeletions() + ids)

    private fun readJson(name: String): JSONObject? = try {
        val f = File(dir, name)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) { null }

    private fun writeJson(name: String, o: JSONObject) = writeAtomic(File(dir, name), o.toString())

    private fun writeAtomic(f: File, text: String) {
        try {
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
        } catch (e: Exception) {
            // A failed save must never crash the UI; the next mutation retries.
        }
    }
}


// ---- Per-account timezone override ----

object TimeZoneLogic {
    val presets: List<Pair<String, String>> = listOf(
        "Asia/Tokyo" to "Tokyo",
        "Asia/Singapore" to "Singapore",
        "America/New_York" to "New York",
        "America/Los_Angeles" to "Los Angeles",
        "Europe/London" to "London",
        "UTC" to "UTC"
    )

    private val availableIds: Set<String> by lazy {
        java.util.TimeZone.getAvailableIDs().toSet()
    }

    fun isValid(tz: String): Boolean {
        val trimmed = tz.trim()
        return trimmed.isNotEmpty() && trimmed in availableIds
    }

    fun buildOverrideScript(targetTz: String): String {
        val escaped = org.json.JSONObject.quote(targetTz.trim())
        return """
(() => {
  try {
    const TARGET_TZ = $escaped;
    if (window.__museTzOverride === TARGET_TZ) return;
    window.__museTzOverride = TARGET_TZ;

    const OrigDTF = (typeof Intl !== "undefined" && typeof Intl.DateTimeFormat === "function")
      ? Intl.DateTimeFormat : null;
    if (!OrigDTF) return;

    const origResolvedOptions = OrigDTF.prototype.resolvedOptions;
    const origGetTime = Date.prototype.getTime;
    const origToLocaleString = Date.prototype.toLocaleString;
    const origToLocaleDateString = Date.prototype.toLocaleDateString;
    const origToLocaleTimeString = Date.prototype.toLocaleTimeString;
    const explicitTzInstances = (typeof WeakMap === "function") ? new WeakMap() : null;

    const partsFmt = new OrigDTF("en-US", {
      timeZone: TARGET_TZ,
      weekday: "short",
      year: "numeric",
      month: "short",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
      hourCycle: "h23"
    });
    const numPartsFmt = new OrigDTF("en-US", {
      timeZone: TARGET_TZ,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
      hourCycle: "h23"
    });
    let longNameFmt = null;
    try {
      longNameFmt = new OrigDTF("en-US", { timeZone: TARGET_TZ, timeZoneName: "long" });
    } catch (_) {}

    const computeOffsetMinutes = (d) => {
      const t = origGetTime.call(d);
      if (Number.isNaN(t)) return NaN;
      const parts = numPartsFmt.formatToParts(d);
      let y = 0, mo = 1, da = 1, h = 0, mi = 0, s = 0;
      for (let i = 0; i < parts.length; i++) {
        const p = parts[i];
        if (p.type === "year") y = parseInt(p.value, 10);
        else if (p.type === "month") mo = parseInt(p.value, 10);
        else if (p.type === "day") da = parseInt(p.value, 10);
        else if (p.type === "hour") h = parseInt(p.value, 10) % 24;
        else if (p.type === "minute") mi = parseInt(p.value, 10);
        else if (p.type === "second") s = parseInt(p.value, 10);
      }
      const wallUtc = Date.UTC(y, mo - 1, da, h, mi, s);
      const secTs = Math.floor(t / 1000) * 1000;
      return Math.round((secTs - wallUtc) / 60000);
    };

    const pad2 = (n) => (n < 10 ? "0" + n : "" + n);
    const formatGmtOffset = (offsetMin) => {
      const sign = offsetMin <= 0 ? "+" : "-";
      const abs = Math.abs(offsetMin);
      return "GMT" + sign + pad2(Math.floor(abs / 60)) + pad2(abs % 60);
    };

    const getLongTzName = (d) => {
      if (!longNameFmt) return TARGET_TZ;
      try {
        const parts = longNameFmt.formatToParts(d);
        for (let i = 0; i < parts.length; i++) {
          if (parts[i].type === "timeZoneName") return parts[i].value;
        }
      } catch (_) {}
      return TARGET_TZ;
    };

    const formatParts = (d) => {
      const t = origGetTime.call(d);
      if (Number.isNaN(t)) return null;
      const offsetMin = computeOffsetMinutes(d);
      const parts = partsFmt.formatToParts(d);
      let wd = "Thu", mo = "Jan", da = "01", y = "1970", h = "00", mi = "00", s = "00";
      for (let i = 0; i < parts.length; i++) {
        const p = parts[i];
        if (p.type === "weekday") wd = p.value;
        else if (p.type === "month") mo = p.value;
        else if (p.type === "day") da = p.value;
        else if (p.type === "year") y = p.value;
        else if (p.type === "hour") h = p.value === "24" ? "00" : p.value;
        else if (p.type === "minute") mi = p.value;
        else if (p.type === "second") s = p.value;
      }
      return {
        dateStr: wd + " " + mo + " " + da + " " + y,
        timeStr: h + ":" + mi + ":" + s + " " + formatGmtOffset(offsetMin) + " (" + getLongTzName(d) + ")"
      };
    };

    // 1. Date.prototype.getTimezoneOffset
    Date.prototype.getTimezoneOffset = function () {
      return computeOffsetMinutes(this);
    };

    // 2. Intl.DateTimeFormat & resolvedOptions
    OrigDTF.prototype.resolvedOptions = function () {
      const res = origResolvedOptions.call(this);
      try {
        const hasExplicit = explicitTzInstances && explicitTzInstances.has(this);
        if (!hasExplicit) {
          res.timeZone = TARGET_TZ;
        }
      } catch (_) {}
      return res;
    };

    const PatchedDTF = function DateTimeFormat(locales, options) {
      const hasExplicit = !!(options && options.timeZone);
      const opts = options ? Object.assign({}, options) : {};
      if (!opts.timeZone) {
        opts.timeZone = TARGET_TZ;
      }
      const inst = new OrigDTF(locales, opts);
      if (hasExplicit && explicitTzInstances) {
        try { explicitTzInstances.set(inst, true); } catch (_) {}
      }
      return inst;
    };
    PatchedDTF.prototype = OrigDTF.prototype;
    PatchedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
    try {
      Object.defineProperty(Intl, "DateTimeFormat", {
        value: PatchedDTF,
        writable: true,
        configurable: true
      });
    } catch (_) {
      Intl.DateTimeFormat = PatchedDTF;
    }

    // 3. Date.prototype.toLocale*
    const patchLocaleFn = (orig) => function (locales, options) {
      const opts = options ? Object.assign({}, options) : {};
      if (!opts.timeZone) {
        opts.timeZone = TARGET_TZ;
      }
      return orig.call(this, locales, opts);
    };
    Date.prototype.toLocaleString = patchLocaleFn(origToLocaleString);
    Date.prototype.toLocaleDateString = patchLocaleFn(origToLocaleDateString);
    Date.prototype.toLocaleTimeString = patchLocaleFn(origToLocaleTimeString);

    // 4. Date.prototype.toString / toDateString / toTimeString
    Date.prototype.toDateString = function () {
      const p = formatParts(this);
      return p ? p.dateStr : "Invalid Date";
    };
    Date.prototype.toTimeString = function () {
      const p = formatParts(this);
      return p ? p.timeStr : "Invalid Date";
    };
    Date.prototype.toString = function () {
      const p = formatParts(this);
      return p ? p.dateStr + " " + p.timeStr : "Invalid Date";
    };
  } catch (_) {}
})();
""".trimIndent()
    }
}
