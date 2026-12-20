package com.fallahibagaskara.museswitcher

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.CookieManagerCompat
import androidx.webkit.Profile
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Per-account isolation on Android: the AndroidX WebKit Multi-Profile API.
 * One profile named by the account UUID per account, set on the WebView
 * before anything else happens to it; one WebView instance belongs to one
 * account for its whole life and is never recycled across accounts. The
 * default profile and CookieManager.getInstance() are never used for
 * accounts, and there is deliberately no cookie-swapping fallback — if
 * MULTI_PROFILE is missing the app shows a blocking screen instead
 * (MainActivity), because a silent fallback would mix logins.
 */
class WebViewManager(
    private val context: Context,
    private val store: AppStore,
    val scripts: Scripts,
    private val scope: CoroutineScope
) {
    companion object {
        const val MUSE_URL = "https://muse.ai"
        // Same desktop UA as iOS, so muse.ai serves the real desktop UI.
        // User-Agent Client Hints metadata (WebSettingsCompat
        // .setUserAgentMetadata) is deliberately NOT set: its builder
        // surface could not be verified signature-exact for this build,
        // and a mismatched UA-CH set is worse than Chromium's default.
        const val DESKTOP_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Safari/605.1.15"
        /** Diagnostic log tag: host + decision only, never a full URL. */
        const val NAV_TAG = "MuseSwitcherNav"
        /** JavascriptInterface name for blob downloads (token-gated). */
        const val BLOB_BRIDGE_NAME = "MuseSwitcherDownload"
        /** Blob downloads bigger than this are refused, never OOM'd. */
        const val BLOB_MAX_BYTES = 200L * 1024 * 1024
        /** No chunk for this long = dead page; abort and clean up. */
        const val BLOB_TIMEOUT_MS = 5 * 60_000L
        /** Serialises temporary-Authenticator installs (proxy test/download). */
        private val PROXY_AUTH_LOCK = Any()

        /**
         * Blob capture, installed at document start (see newAccountWebView).
         *
         * Why: muse.ai chat attachments download through a blob: URL the
         * page creates on click, and fetching that URL back from injected
         * JS is refused in the field ("Failed to fetch", emulator
         * 2026-12-13 — the page CSP connect-src does not allow blob:).
         * So keep the Blob object itself: wrap URL.createObjectURL /
         * revokeObjectURL and remember blobUrl -> Blob in page memory.
         * The download script then streams the remembered Blob directly,
         * no fetch of the URL involved. Revoke only schedules removal
         * after a 60 s grace period (pages routinely revoke right after
         * the click that starts the download), and the store is capped
         * (5 blobs / 200 MB, oldest evicted) so a busy page cannot pin
         * unbounded memory. Oversize blobs are remembered by size only,
         * so the download can still refuse them honestly. Idempotent,
         * and the original functions always run with their original
         * receiver and return value — the page sees no behaviour change.
         */
        val BLOB_CAPTURE_SCRIPT = """
            (() => {
              try {
                if (window.__msBlobCaptureInstalled) return;
                if (!window.URL || typeof URL.createObjectURL !== 'function') return;
                window.__msBlobCaptureInstalled = true;
                const MAX_BLOBS = 5;
                const MAX_BYTES = 200 * 1024 * 1024;
                const GRACE_MS = 60000;
                const store = { map: new Map(), total: 0 };
                window.__msBlobStore = store;
                const evict = () => {
                  while (store.map.size > MAX_BLOBS || store.total > MAX_BYTES) {
                    const oldest = store.map.keys().next().value;
                    if (oldest === undefined) break;
                    const entry = store.map.get(oldest);
                    store.map.delete(oldest);
                    if (entry && entry.blob) store.total -= entry.blob.size;
                  }
                };
                const originalCreate = URL.createObjectURL;
                const originalRevoke = URL.revokeObjectURL;
                URL.createObjectURL = function (object) {
                  const url = originalCreate.call(URL, object);
                  try {
                    if (object instanceof Blob) {
                      if (object.size > MAX_BYTES) {
                        store.map.set(url, { blob: null, size: object.size, type: object.type || '' });
                      } else {
                        store.map.set(url, { blob: object, size: object.size, type: object.type || '' });
                        store.total += object.size;
                      }
                      evict();
                    }
                  } catch (_) {}
                  return url;
                };
                if (typeof originalRevoke === 'function') {
                  URL.revokeObjectURL = function (url) {
                    try {
                      if (store.map.has(url)) {
                        setTimeout(() => {
                          const entry = store.map.get(url);
                          if (entry) {
                            store.map.delete(url);
                            if (entry.blob) store.total -= entry.blob.size;
                          }
                        }, GRACE_MS);
                      }
                    } catch (_) {}
                    return originalRevoke.call(URL, url);
                  };
                }
              } catch (_) {}
            })();
        """.trimIndent()

        fun isMuseHost(host: String?): Boolean {
            val h = host?.lowercase(Locale.ROOT).orEmpty()
            return h == "muse.ai" || h.endsWith(".muse.ai")
        }

        /**
         * Hosts that may START an in-app navigation from the account's main
         * view. Base rule is the desktop macOS popup rule verbatim
         * (AppController.createWebViewWith): muse.ai, meta.com, facebook.com
         * (exact + subdomains) and any host CONTAINING google.com / apple.com
         * (desktop uses contains, not a suffix — kept exactly, not loosened:
         * accounts.google.com, appleid.apple.com, idmsa.apple.com, and the
         * same contains() quirk desktop has, e.g. a host like
         * google.com.evil.com also matches there).
         *
         * Added on evidence, not guesswork: meta.ai, instagram.com, fb.com
         * (exact + subdomains) are in the desktop app's own Muse session
         * domain list (MUSE_ALLOWED_COOKIE_DOMAINS, CookieAndCrypto.swift)
         * alongside meta.com/facebook.com — i.e. desktop already treats them
         * as part of the Muse login/session ecosystem, but its popup gate
         * never needed them because desktop NEVER ejects a main-frame
         * navigation (decidePolicyFor always allows; only window.open is
         * gated). Android/iOS ejecting every non-listed main-frame hop is
         * stricter than desktop and is what threw sign-in to the browser.
         * The CDN/user-content domains from that same list (fbcdn.net,
         * fbsbx.com, metaaiusercontent.com, ecto1usercontent.com,
         * meta-agents-apps.workers.dev, cdninstagram.com) are deliberately
         * NOT added: they serve content, not login pages, and the auth-flow
         * containment below already keeps them in-app if a login reaches
         * them mid-flow.
         */
        fun isInAppHost(host: String?): Boolean {
            val h = host?.lowercase(Locale.ROOT).orEmpty()
            if (h.isEmpty()) return false
            return isMuseHost(h)
                || h == "meta.com" || h.endsWith(".meta.com")
                || h == "meta.ai" || h.endsWith(".meta.ai")
                || h == "facebook.com" || h.endsWith(".facebook.com")
                || h == "fb.com" || h.endsWith(".fb.com")
                || h == "instagram.com" || h.endsWith(".instagram.com")
                || h.contains("google.com") || h.contains("apple.com")
        }
        /** Extensions that are files, not pages (same list as iOS). */
        val DOWNLOAD_EXTENSIONS = setOf(
            "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "csv", "txt", "md", "json", "xml", "ics",
            "png", "jpg", "jpeg", "gif", "webp", "heic", "svg",
            "mp3", "wav", "m4a", "mp4", "mov", "m4v",
            "dmg", "pkg", "ipa", "apk", "exe", "msi"
        )
        fun isDownloadUrl(url: Uri): Boolean {
            val path = url.path?.lowercase(Locale.ROOT) ?: return false
            val ext = path.substringAfterLast('.', "")
            return ext in DOWNLOAD_EXTENSIONS
        }
        /**
         * Media that belongs in the gallery, not just Download:
         * images go to Pictures/Muse Switcher (MediaStore.Images),
         * videos to Movies/Muse Switcher (MediaStore.Video) — the
         * Android counterpart of iOS saving to Photos. Everything
         * else (ZIP, PDF, SVG, …) stays in Download as before.
         */
        val IMAGE_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff"
        )
        val VIDEO_EXTENSIONS = setOf("mp4", "mov", "m4v", "webm")
        val MIME_FOR_EXTENSION = mapOf(
            "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
            "gif" to "image/gif", "webp" to "image/webp", "heic" to "image/heic",
            "heif" to "image/heif", "bmp" to "image/bmp", "tif" to "image/tiff",
            "tiff" to "image/tiff", "mp4" to "video/mp4", "mov" to "video/quicktime",
            "m4v" to "video/x-m4v", "webm" to "video/webm",
            "zip" to "application/zip", "pdf" to "application/pdf"
        )
        fun extensionOf(nameOrPath: String?): String {
            val last = nameOrPath?.substringAfterLast('/')?.substringAfterLast('\\')
                ?: return ""
            val dot = last.lastIndexOf('.')
            return if (dot > 0) last.substring(dot + 1).lowercase(Locale.ROOT) else ""
        }
        /**
         * Reconcile a guessed file name with its MIME type: fill the
         * MIME from the extension when missing/generic, and append the
         * extension the MIME implies when the name has none (or only
         * the placeholder .bin), so media lands in the gallery with a
         * name Android recognises.
         */
        fun normalizedNameMime(name: String, mimeType: String?): Pair<String, String?> {
            var mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            if (mime.isNullOrEmpty() || mime == "application/octet-stream") {
                mime = MIME_FOR_EXTENSION[extensionOf(name)] ?: mime
            }
            var fileName = name
            val ext = extensionOf(fileName)
            val implied = MIME_FOR_EXTENSION.entries
                .firstOrNull { it.value == mime }?.key
            if (implied != null && (ext.isEmpty() || ext == "bin")) {
                fileName = fileName.removeSuffix(".bin") + "." + implied
            }
            return fileName to mime
        }
        fun isMediaUrl(url: Uri): Boolean {
            val ext = extensionOf(url.path)
            return ext in IMAGE_EXTENSIONS || ext in VIDEO_EXTENSIONS
        }
        /** Live manual-switch WebViews kept at most; group waves are protected. */
        const val MAX_CACHED = 10
        /**
         * URLs queried for cookie export. getCookieInfo answers per URL, so
         * this is every muse.ai host/path the Mac/iOS code knows: home,
         * the API base and logout, settings, spaces, and the thread URL
         * patterns from the site adapter (/c/ /chat/ /thread/ /s/).
         * Mirror-derived host/path URLs are added at export time.
         */
        val COOKIE_EXPORT_URLS = listOf(
            "https://muse.ai/",
            "https://muse.ai/api/",
            "https://muse.ai/api/logout",
            "https://muse.ai/settings",
            "https://muse.ai/spaces",
            "https://muse.ai/c/",
            "https://muse.ai/chat/",
            "https://muse.ai/thread/",
            "https://muse.ai/s/"
        )
    }

    lateinit var quota: QuotaService
    /** Set by MainActivity so muse.ai file uploads can open a picker. */
    var fileChooserHandler: ((ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Boolean)? = null
    /** Accounts whose WebView must not be evicted (on screen / in a group wave). */
    var protectedIds: () -> Set<String> = { emptySet() }
    var onRendererGone: ((String) -> Unit)? = null
    /**
     * MainActivity shows the current host in the account bar and the popup
     * bar (anti-phishing: containment keeps unknown hosts in-app, so the
     * user must always be able to see WHICH host they are typing a
     * password into). Host only — never a full URL.
     */
    var onHostChanged: ((String, WebView, String?) -> Unit)? = null

    /**
     * Accounts with an explicitly armed sign-in flow (auth-flow
     * containment): the user asked to sign in (add-account), a login popup
     * opened, or the main view already visited an auth host. While armed —
     * or while the account has no session cookies in the mirror at all
     * (fresh / logged-out account, the reported direct-sign-in case) — a
     * main-frame http(s) navigation that starts on muse.ai stays in-app
     * even to a host nobody listed, because that first hop IS the login
     * leaving for its IdP. Once off muse.ai, containment keeps every
     * further hop in-app until the flow lands back on muse.ai; ordinary
     * external links from a logged-in muse.ai page still go to the real
     * browser. Disarmed when a live session syncs into the mirror.
     */
    private val authArmed = mutableSetOf<String>()

    fun armAuthFlow(accountId: String) {
        authArmed.add(accountId)
        Log.d(NAV_TAG, "decision=auth-armed")
    }

    private fun isAuthArmed(accountId: String): Boolean =
        accountId in authArmed || store.account(accountId)?.cookies.isNullOrEmpty()

    private val webViews = mutableMapOf<String, WebView>()
    private val lastUsed = mutableMapOf<String, Long>()
    private val ready = mutableSetOf<String>()

    // ---- Per-account proxy, Android-global reality ----
    // androidx.webkit ProxyController is process-wide: its config is
    // "used by all WebViews in the app" and there is no per-profile
    // proxy API (Profile has cookies/storage, no network route). So
    // the proxy that is applied is the proxy of the account currently
    // in use, switched (and awaited) before that account loads or
    // sends, and group turns with differing proxies are serialised
    // by GroupEngine's permit. [appliedProxyKey] is the route the
    // process is on right now (null = not applied yet this process,
    // "direct" = override cleared); [loadedProxyKey] is the route
    // each account's live page was loaded under, so a page loaded
    // under another account's proxy is reloaded before use.
    private var appliedProxyKey: String? = null
    private var appliedProxyAccountId: String? = null
    private var appliedProxySettings: AccountProxySettings? = null
    private val loadedProxyKey = mutableMapOf<String, String>()
    private val proxyAuthAttempts = mutableMapOf<String, Int>()

    fun proxySupported(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    /** The route [account] should be on: its proxy key, or "direct". */
    fun effectiveProxyKey(account: MuseAccount): String =
        account.proxy?.effectiveKey ?: "direct"

    fun appliedProxyKey(): String? = appliedProxyKey

    /** True when [accountId]'s live page was loaded under its own route. */
    fun proxyRouteReady(accountId: String): Boolean {
        val account = store.account(accountId) ?: return false
        val key = effectiveProxyKey(account)
        return appliedProxyKey == key && loadedProxyKey[accountId] == key
    }

    /**
     * Applies [account]'s proxy (or clears the override for a direct
     * account) and WAITS for ProxyController's listener, because the
     * docs are explicit that connections are not guaranteed to use
     * the new setting until it fires — loading before that is how a
     * request leaks out on the previous account's proxy or direct.
     * Returns false only when a wanted proxy could not be applied
     * (unsupported WebView or timeout); callers must not load then.
     * No fallback rule is ever added: a dead proxy fails the load
     * instead of silently using the phone's real IP.
     */
    suspend fun prepareProxyFor(account: MuseAccount): Boolean {
        val settings = account.proxy?.takeIf { it.isActive }
        val key = settings?.effectiveKey ?: "direct"
        if (appliedProxyKey == key) {
            appliedProxyAccountId = account.id
            appliedProxySettings = settings
            return true
        }
        if (!proxySupported()) {
            // Direct accounts still work; a wanted proxy honestly
            // cannot be honoured on this WebView.
            if (settings == null) {
                appliedProxyKey = key
                appliedProxyAccountId = account.id
                appliedProxySettings = null
                return true
            }
            Log.d(NAV_TAG, "decision=proxy-unsupported")
            return false
        }
        val executor = Executor { runnable -> runnable.run() }
        val applied = withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val listener = Runnable { if (cont.isActive) cont.resume(true) }
                try {
                    if (settings == null) {
                        ProxyController.getInstance().clearProxyOverride(executor, listener)
                    } else {
                        val host = if (settings.host.contains(':')) {
                            "[${settings.host}]"
                        } else settings.host
                        val rule = "${settings.type.raw}://$host:${settings.port}"
                        val config = ProxyConfig.Builder().addProxyRule(rule).build()
                        ProxyController.getInstance().setProxyOverride(config, executor, listener)
                    }
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
        if (applied) {
            appliedProxyKey = key
            appliedProxyAccountId = account.id
            appliedProxySettings = settings
            Log.d(NAV_TAG, "decision=proxy-applied type=${settings?.type?.raw ?: "direct"}")
        } else {
            Log.d(NAV_TAG, "decision=proxy-apply-failed")
        }
        return applied
    }

    /**
     * After a proxy save: the account's live page (if any) was loaded
     * under the old route, so forget its loaded key — the next open
     * reloads it under the new one. If this account owns the applied
     * route right now, re-apply immediately so background quota reads
     * do not keep using the old proxy.
     */
    fun onProxySaved(account: MuseAccount) {
        loadedProxyKey.remove(account.id)
        proxyAuthAttempts.remove(account.id)
        if (appliedProxyAccountId == account.id) {
            appliedProxyKey = null
            scope.launch { prepareProxyFor(account) }
        }
    }

    fun onTimeZoneSaved(account: MuseAccount) {
        discard(account.id)
    }

    /** Desktop-parity "Test connection" for the entered settings. */
    suspend fun testProxy(settings: AccountProxySettings, password: String?): String {
        val start = System.currentTimeMillis()
        return try {
            val code = withContext(Dispatchers.IO) {
                val connection = openProxiedConnection(
                    URL(MUSE_URL), settings, password, "HEAD")
                try {
                    connection.responseCode
                } finally {
                    connection.disconnect()
                }
            }
            val ms = System.currentTimeMillis() - start
            "Proxy reachable \u00b7 $ms ms (HTTP $code)"
        } catch (e: Exception) {
            val ms = System.currentTimeMillis() - start
            "Proxy unavailable (${e.message ?: e.javaClass.simpleName}, took $ms ms)"
        }
    }

    /**
     * Opens an HttpURLConnection through [settings] (used by the
     * proxy test and by non-blob downloads, which DownloadManager
     * would otherwise fetch direct, bypassing the WebView proxy).
     * Credentials go through a temporary Authenticator that only
     * answers challenges from this proxy host — never a website —
     * and is restored afterwards under a lock, so the proxy password
     * cannot be offered anywhere else.
     */
    private fun openProxiedConnection(
        url: URL,
        settings: AccountProxySettings,
        password: String?,
        method: String,
        headers: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        val proxyType = if (settings.type == ProxyType.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val proxy = Proxy(proxyType, InetSocketAddress(settings.host, settings.port))
        val username = settings.username.orEmpty()
        val pass = password.orEmpty()
        // Authenticator.getDefault() is not in the Android SDK, and
        // this app never installs a default authenticator anywhere
        // else, so restoring means clearing it again.
        val connection = synchronized(PROXY_AUTH_LOCK) {
            if (username.isNotEmpty() && pass.isNotEmpty()) {
                Authenticator.setDefault(object : Authenticator() {
                    override fun getPasswordAuthentication(): PasswordAuthentication? {
                        return if (requestorType == Authenticator.RequestorType.PROXY &&
                            requestingHost?.equals(settings.host, ignoreCase = true) == true
                        ) {
                            PasswordAuthentication(username, pass.toCharArray())
                        } else null
                    }
                })
            }
            try {
                (url.openConnection(proxy) as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    headers.forEach { (name, value) -> setRequestProperty(name, value) }
                    // Force the CONNECT / SOCKS handshake now, while
                    // the temporary Authenticator is still installed.
                    connect()
                }
            } finally {
                Authenticator.setDefault(null)
            }
        }
        return connection
    }

    fun profile(accountId: String): Profile =
        ProfileStore.getInstance().getOrCreateProfile(accountId)

    fun existing(accountId: String): WebView? = webViews[accountId]
    fun liveIds(): List<String> = webViews.keys.toList()

    /** Flips the auto-approve mode flags in the account's live page. */
    fun applyAutoApprove(accountId: String, enabled: Boolean, full: Boolean = false) {
        webViews[accountId]?.evaluateJavascript(
            "window.__museAutoApprove = ${if (enabled) "true" else "false"};" +
            "window.__museAutoApproveFull = " +
            "${if (enabled && full) "true" else "false"};", null)
    }

    /**
     * One native watcher tick: re-assert the stored mode, tell the
     * page whether the user is looking at it (only a hidden watcher
     * page may open the Approvals panel itself), and scan now — JS
     * timers in a detached/hidden WebView can be throttled. Never
     * navigates or reloads the page.
     */
    fun scanAutoApprove(accountId: String, hidden: Boolean) {
        val account = store.account(accountId) ?: return
        if (!account.autoApprove) return
        // Last chat URL, same hand-off the background service does:
        // the foreground hidden page used to get none, so its
        // root -> last-chat fallback depended on a sidebar link
        // being rendered and clickable in the hidden page.
        val lastChat = AutoApproveService.lastUrl(context, accountId)
        webViews[accountId]?.evaluateJavascript(
            "window.__museAutoApprove = true;" +
            "window.__museAutoApproveFull = " +
            "${if (account.autoApproveFull) "true" else "false"};" +
            "window.__museAutoApproveHidden = ${if (hidden) "true" else "false"};" +
            "window.__museAutoApproveLastChatUrl = " +
            org.json.JSONObject.quote(lastChat) + ";" +
            "if (typeof window.__museScanAutoApprove === 'function')" +
            " window.__museScanAutoApprove();", null)
    }

    /**
     * Drains the page-side auto-approve click queue into the audit log.
     * Entries carry time + button label only; the account is added here.
     */
    fun drainAutoApproveLog(accountId: String) {
        val view = webViews[accountId] ?: return
        val account = store.account(accountId) ?: return
        if (!account.autoApprove) return
        val js = "JSON.stringify((typeof window.__museAutoApproveDrainLog === 'function') " +
            "? window.__museAutoApproveDrainLog() : [])"
        scope.launch {
            val raw = view.evalJs(js) ?: return@launch
            val text = JsResult.asString(raw) ?: return@launch
            val arr = try { org.json.JSONArray(text) } catch (e: Exception) { return@launch }
            if (arr.length() == 0) return@launch
            val entries = mutableListOf<AutoApproveLogEntry>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                entries.add(AutoApproveLogEntry(
                    accountId = accountId,
                    accountName = account.name,
                    at = item.optLong("at", System.currentTimeMillis()),
                    label = item.optString("label", "Allow").take(32)
                ))
            }
            store.appendAutoApproveLog(entries)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun webView(account: MuseAccount): WebView {
        webViews[account.id]?.let { existing ->
            lastUsed[account.id] = System.currentTimeMillis()
            // The process-wide proxy may currently be another
            // account's. Switch it back (awaited) and, if this page
            // was loaded under a different route, reload it — its
            // existing connections/websocket belong to the old exit
            // IP. Same route = no reload, switching stays instant.
            scope.launch {
                if (webViews[account.id] !== existing) return@launch
                val key = effectiveProxyKey(account)
                if (!prepareProxyFor(account)) {
                    toastOnMain(
                        "This account's proxy could not be applied on this device, " +
                            "so its page was not loaded. Check the proxy settings.")
                    existing.stopLoading()
                    return@launch
                }
                if (webViews[account.id] === existing &&
                    loadedProxyKey[account.id] != key && existing.url != null
                ) {
                    loadedProxyKey[account.id] = key
                    existing.stopLoading()
                    existing.reload()
                } else if (loadedProxyKey[account.id] == null) {
                    loadedProxyKey[account.id] = key
                }
            }
            return existing
        }
        val view = newAccountWebView(account.id)
        webViews[account.id] = view
        lastUsed[account.id] = System.currentTimeMillis()
        evictIfNeeded(keep = account.id)
        scope.launch {
            // Proxy first, awaited: the first request (sign-in
            // included) must already leave via this account's route.
            val routeOk = prepareProxyFor(account)
            // Seed only cookies MISSING from the profile (a live, possibly
            // rotated session is never overwritten by the mirror), then load.
            val live = readProfileCookies(account.id, includeMirrorUrls = true)
                .map { CookieLogic.cookieKey(it) }.toSet()
            val missing = account.cookies.filter {
                !CookieLogic.isExpired(it) && CookieLogic.cookieKey(it) !in live
            }
            if (missing.isNotEmpty()) importCookies(account.id, missing)
            if (webViews[account.id] === view) {
                ready.add(account.id)
                if (view.url == null) {
                    if (routeOk) {
                        loadedProxyKey[account.id] = effectiveProxyKey(account)
                        view.loadUrl(MUSE_URL)
                    } else {
                        toastOnMain(
                            "This account's proxy could not be applied on this device, " +
                                "so its page was not loaded. Check the proxy settings.")
                    }
                }
            }
        }
        return view
    }

    /**
     * Builds a WebView bound to one account's profile — the SINGLE construction
     * path for both the account's main view and any login popup (window.open).
     * The profile is bound FIRST, before settings/clients/scripts/any load,
     * and the accountId comes from the caller (the Client/Chrome that owns
     * this view), never from a URL or a "current account" global — so a popup
     * can only ever share the profile of the account that opened it.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun newAccountWebView(accountId: String, isPopup: Boolean = false): WebView {
        val profile = profile(accountId)
        val view = WebView(context)
        // Before settings, clients, scripts or any load: bind the profile.
        WebViewCompat.setProfile(view, accountId)
        val s = view.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.userAgentString = DESKTOP_UA
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = false
        // Popups on: Muse login opens the IdP in a new window (window.open /
        // target=_blank). With these off, onCreateWindow never fires and the
        // login tap silently does nothing.
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = true
        profile.cookieManager.setAcceptCookie(true)
        profile.cookieManager.setAcceptThirdPartyCookies(view, true)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Quota runtime at document start, like the WKUserScript on iOS.
            // The script itself also refuses non-muse.ai / non-https pages.
            WebViewCompat.addDocumentStartJavaScript(
                view, scripts.quota,
                setOf("https://muse.ai", "https://*.muse.ai")
            )
            // Auto-approve watcher with THIS account's opt-in baked in.
            // Login popups never auto-approve. Toggling the setting later
            // flips the flag live (applyAutoApprove) and every page finish
            // re-applies the stored value, so a stale baked-in value can
            // never outlive a toggle.
            val aaAccount = store.account(accountId)
            val autoApproveOn = !isPopup && (aaAccount?.autoApprove ?: false)
            WebViewCompat.addDocumentStartJavaScript(
                view, scripts.autoApprove(autoApproveOn,
                    aaAccount?.autoApproveFull ?: false),
                setOf("https://muse.ai", "https://*.muse.ai")
            )
            // Blob capture BEFORE any page script can create a download
            // blob. All origins: a blob download can start on any page
            // this account view shows (popup included, same construction
            // path), and the wrapper is inert apart from remembering
            // Blobs the page itself created. Without DOCUMENT_START_SCRIPT
            // support, Client.onPageStarted injects it as a fallback —
            // later, but still before a user tap creates an attachment
            // blob in the normal chat flow.
            WebViewCompat.addDocumentStartJavaScript(
                view, BLOB_CAPTURE_SCRIPT, setOf("*")
            )
            // Per-account timezone override BEFORE any page script runs
            // (applied to both main account view and login popups).
            val accountTz = aaAccount?.timeZone?.trim()?.takeIf { it.isNotEmpty() }
            if (accountTz != null) {
                WebViewCompat.addDocumentStartJavaScript(
                    view, TimeZoneLogic.buildOverrideScript(accountTz), setOf("*")
                )
            }
        }
        view.webViewClient = Client(accountId)
        view.webChromeClient = Chrome(accountId)
        // Blob-download bridge. It is inert without a one-time session
        // token that native creates only when THIS view's DownloadListener
        // fires, so a page cannot write files to Download on its own.
        view.addJavascriptInterface(BlobDownloadBridge(), BLOB_BRIDGE_NAME)
        // Downloads: WebView has no built-in handling, so tapping a ZIP
        // attachment in a chat used to do nothing at all. The system
        // DownloadManager saves to the public Download folder (no storage
        // permission needed on Android 10+; minSdk is 26 but the public
        // Downloads collection via DownloadManager is permission-free
        // there too) and posts its own progress/completion notification.
        // The account's own profile cookies ride along so muse.ai
        // attachment URLs that need the login still work — the cookie
        // string comes from THIS account's profile CookieManager, never
        // the global one. Set here so main view and popup both get it.
        view.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            // Pass the exact view: a blob: URL is only fetchable in the
            // page context that created it (main view or popup alike).
            startDownload(accountId, view, url, userAgent, contentDisposition, mimeType)
        }
        // Long-press an image to save it, like iOS's "Save to Photos".
        // WebView has no built-in image context menu, so without this
        // a hold on a chat image did nothing. Only an image hit is
        // consumed; every other long-press (text selection, links)
        // falls through untouched. Saving reuses startDownload, so
        // http(s) images keep this account's profile cookies and
        // blob:/data: images take the captured-blob path.
        view.setOnLongClickListener {
            val hit = view.hitTestResult
            val imageUrl = hit.extra
            if ((hit.type == WebView.HitTestResult.IMAGE_TYPE ||
                    hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) &&
                !imageUrl.isNullOrEmpty()
            ) {
                showSaveImageDialog(accountId, view, imageUrl)
                true
            } else {
                false
            }
        }
        return view
    }

    private fun showSaveImageDialog(accountId: String, view: WebView, imageUrl: String) {
        try {
            AlertDialog.Builder(context)
                .setTitle(L10n.tr("Save image?"))
                .setMessage(L10n.tr("Save this image to the gallery (Pictures/Muse Switcher)?"))
                .setPositiveButton(L10n.tr("Save")) { _, _ ->
                    startDownload(
                        accountId, view, imageUrl,
                        view.settings.userAgentString, null,
                        MIME_FOR_EXTENSION[extensionOf(Uri.parse(imageUrl).path)]
                    )
                }
                .setNegativeButton(L10n.tr("Cancel"), null)
                .show()
        } catch (e: Exception) {
            // Activity finishing / dialog refused: never crash on a hold.
            toastOnMain("Could not show the save dialog")
        }
    }

    private fun startDownload(
        accountId: String,
        view: WebView,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        fun toast(message: String) = Toast.makeText(
            context.applicationContext, L10n.tr(message), Toast.LENGTH_LONG).show()
        if (url.isNullOrEmpty()) {
            toast("Download failed: empty URL")
            return
        }
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
        if (scheme == "blob" || scheme == "data") {
            // muse.ai chat attachments ARE blob: URLs (verified on the
            // emulator 2026-12-13; iOS WKDownload handles them natively).
            // DownloadManager cannot fetch them — they live inside the
            // page — so read the bytes in-page and stream them to native
            // in base64 chunks (see startBlobDownload).
            startBlobDownload(view, url, contentDisposition, mimeType)
            return
        }
        if (scheme != "http" && scheme != "https") {
            toast("Download failed: unsupported link")
            return
        }
        val (fileName, mime) = normalizedNameMime(
            sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, mimeType)),
            mimeType)
        // Gallery for media, Download for everything else (ZIP path
        // unchanged). DownloadManager indexes Pictures/Movies into
        // the gallery on Android 10+ with no storage permission.
        val ext = extensionOf(fileName)
        val (directory, subPath) = when (ext) {
            in IMAGE_EXTENSIONS ->
                Environment.DIRECTORY_PICTURES to "Muse Switcher/$fileName"
            in VIDEO_EXTENSIONS ->
                Environment.DIRECTORY_MOVIES to "Muse Switcher/$fileName"
            else -> Environment.DIRECTORY_DOWNLOADS to fileName
        }
        val proxySettings = store.account(accountId)?.proxy?.takeIf { it.isActive }
        if (proxySettings != null) {
            // DownloadManager is a system process: it would fetch
            // this direct, bypassing the account's proxy and leaking
            // the real IP with the account's cookies attached. Fetch
            // it ourselves through the proxy instead. (Chat
            // attachments are blob: and already travel in-page.)
            startProxiedDownload(
                accountId, url, userAgent, fileName, mime, directory, proxySettings)
            return
        }
        try {
            val request = DownloadManager.Request(uri)
                .setTitle(fileName)
                .setDescription("Muse Switcher")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(directory, subPath)
                .setMimeType(mime)
            if (!userAgent.isNullOrEmpty()) request.addRequestHeader("User-Agent", userAgent)
            // This account's profile cookies only (see listener comment).
            val cookies = try {
                profile(accountId).cookieManager.getCookie(url)
            } catch (e: Exception) { null }
            if (!cookies.isNullOrEmpty()) request.addRequestHeader("Cookie", cookies)
            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.enqueue(request)
            Log.d(NAV_TAG, "decision=download-started host=${uri.host ?: ""}")
            toast("Downloading $fileName…")
        } catch (e: Exception) {
            Log.d(NAV_TAG, "decision=download-failed host=${uri.host ?: ""}")
            toast("Download failed: ${e.message ?: "unknown error"}")
        }
    }

    // ---- Blob / data downloads (chat attachments) ----
    //
    // Protocol, all calls carrying the one-time token native minted when
    // the DownloadListener fired:
    //   begin(token, totalBytes, mimeType, suggestedName) -> Boolean
    //   chunk(token, base64)                              -> Boolean
    //   finish(token) / fail(token, message)
    // The injected script reads the Blob captured at createObjectURL
    // time in the page that created it (fetching the blob: URL back is
    // refused by muse.ai's CSP — verified in the field),
    // slices it (512 KB), and base64s each slice in 32 KB sub-pieces so
    // neither side ever holds the whole file as one string. Native
    // writes straight to the public Download collection (MediaStore on
    // Android 10+, no permission; app-specific Downloads folder on
    // Android 8/9, where public Download would need a storage
    // permission this app deliberately does not ask for).

    /**
     * Non-blob download for a proxied account, streamed through the
     * account's proxy into the same Download destination the blob
     * path uses. Cookies come from this account's profile only.
     */
    private fun startProxiedDownload(
        accountId: String,
        url: String,
        userAgent: String?,
        fileName: String,
        mimeType: String?,
        directory: String,
        settings: AccountProxySettings
    ) {
        val session = BlobSession(
            token = UUID.randomUUID().toString(),
            fallbackName = sanitizeFileName(fileName),
            fallbackMime = mimeType
        )
        session.fileName = session.fallbackName
        synchronized(blobSessions) { blobSessions[session.token] = session }
        toastOnMain("Downloading ${session.fileName} via this account's proxy\u2026")
        scope.launch(Dispatchers.IO) {
            try {
                val headers = mutableMapOf<String, String>()
                if (!userAgent.isNullOrEmpty()) headers["User-Agent"] = userAgent
                val cookies = try {
                    profile(accountId).cookieManager.getCookie(url)
                } catch (e: Exception) { null }
                if (!cookies.isNullOrEmpty()) headers["Cookie"] = cookies
                val password = ProxyPasswordCrypto.decrypt(settings.passwordCipher)
                val connection = openProxiedConnection(
                    URL(url), settings, password, "GET", headers)
                try {
                    val code = connection.responseCode
                    if (code !in 200..299) {
                        abortBlobSession(session, "Download failed: HTTP $code")
                        return@launch
                    }
                    val opened = synchronized(session) {
                        session.begun = true
                        try { openBlobOutput(session, mimeType, directory) } catch (e: Exception) { false }
                    }
                    if (!opened) {
                        abortBlobSession(
                            session, "Download failed: could not create ${session.fileName}")
                        return@launch
                    }
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            synchronized(session) {
                                if (session.writtenBytes + read > BLOB_MAX_BYTES) {
                                    throw IllegalStateException("too large")
                                }
                                session.output?.write(buffer, 0, read)
                                session.writtenBytes += read
                                session.lastActivityAt = System.currentTimeMillis()
                            }
                        }
                    }
                    synchronized(session) { session.totalBytes = session.writtenBytes }
                    BlobDownloadBridge().finish(session.token)
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                abortBlobSession(
                    session,
                    if (e.message == "too large") {
                        "File is too large to download in-app. Open the chat on desktop to save it."
                    } else {
                        "Download failed via this account's proxy: " +
                            (e.message ?: e.javaClass.simpleName)
                    })
            }
        }
    }

    private class BlobSession(
        val token: String,
        val fallbackName: String,
        val fallbackMime: String?
    ) {
        var fileName: String = fallbackName
        var totalBytes: Long = -1
        var writtenBytes: Long = 0
        var output: OutputStream? = null
        var mediaUri: Uri? = null
        var file: File? = null
        /** Where the finished file landed, for the Saved toast. */
        var savedWhere: String = "in the Download folder"
        var begun: Boolean = false
        @Volatile var lastActivityAt: Long = System.currentTimeMillis()
    }

    private val blobSessions = mutableMapOf<String, BlobSession>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun toastOnMain(message: String) {
        mainHandler.post {
            Toast.makeText(
                context.applicationContext, L10n.tr(message), Toast.LENGTH_LONG).show()
        }
    }

    private fun startBlobDownload(
        view: WebView,
        url: String,
        contentDisposition: String?,
        mimeType: String?
    ) {
        val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val session = BlobSession(
            token = UUID.randomUUID().toString(),
            fallbackName = sanitizeFileName(guessed),
            fallbackMime = mimeType
        )
        synchronized(blobSessions) { blobSessions[session.token] = session }
        Log.d(NAV_TAG, "decision=blob-download-started")
        toastOnMain("Downloading ${session.fallbackName}…")
        // Inactivity watchdog: a dead page must not leak a pending
        // MediaStore row or a half-written file forever.
        scope.launch {
            while (true) {
                delay(30_000)
                val alive = synchronized(blobSessions) { blobSessions[session.token] === session }
                if (!alive) break
                if (System.currentTimeMillis() - session.lastActivityAt > BLOB_TIMEOUT_MS) {
                    abortBlobSession(session, "Download timed out: ${session.fileName}")
                    break
                }
            }
        }
        view.evaluateJavascript(blobDownloadScript(session.token, url), null)
    }

    private fun blobDownloadScript(token: String, url: String): String = """
        (async () => {
          const bridge = window.$BLOB_BRIDGE_NAME;
          const token = ${JSONObject.quote(token)};
          const url = ${JSONObject.quote(url)};
          const MAX = $BLOB_MAX_BYTES;
          const CHUNK = 512 * 1024;
          // Order matters. 1) The Blob captured at createObjectURL time
          // (document-start wrapper) — no URL fetch, so page CSP cannot
          // refuse it; this is the path that works on muse.ai, where
          // fetch(blob:) is blocked. 2) data: URLs decoded directly.
          // 3) XHR, then fetch, for blobs created before the wrapper was
          // installed — both may be refused, hence last.
          async function resolveBlob(target) {
            try {
              const store = window.__msBlobStore;
              const entry = store && store.map ? store.map.get(target) : null;
              if (entry) {
                if (entry.blob) return entry.blob;
                // Remembered oversize: report size without holding bytes.
                return { size: entry.size, type: entry.type || '',
                         slice: () => { throw new Error('oversize'); } };
              }
            } catch (_) {}
            if (target.indexOf('data:') === 0) {
              try {
                const comma = target.indexOf(',');
                if (comma > 0) {
                  const meta = target.slice(5, comma);
                  const isBase64 = /;base64$/i.test(meta);
                  const mime = meta.replace(/;base64$/i, '') || 'text/plain';
                  const data = target.slice(comma + 1);
                  let bytes;
                  if (isBase64) {
                    const binary = atob(data);
                    bytes = new Uint8Array(binary.length);
                    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
                  } else {
                    bytes = new TextEncoder().encode(decodeURIComponent(data));
                  }
                  return new Blob([bytes], { type: mime });
                }
              } catch (_) {}
            }
            try {
              const viaXhr = await new Promise((resolve, reject) => {
                const xhr = new XMLHttpRequest();
                xhr.open('GET', target, true);
                xhr.responseType = 'blob';
                xhr.onload = () => resolve(xhr.response);
                xhr.onerror = () => reject(new Error('xhr failed'));
                xhr.send();
              });
              if (viaXhr) return viaXhr;
            } catch (_) {}
            try {
              const response = await fetch(target);
              return await response.blob();
            } catch (_) {}
            return null;
          }
          try {
            if (!bridge) throw new Error('download bridge missing');
            const blob = await resolveBlob(url);
            if (!blob) {
              bridge.fail(token, 'Download failed: this file could not be read in-app. ' +
                'Open the chat on desktop to save it.');
              return;
            }
            if (blob.size > MAX) {
              bridge.fail(token, 'File is too large to download in-app (' +
                Math.round(blob.size / 1048576) + ' MB, limit ' +
                Math.round(MAX / 1048576) + ' MB). Open the chat on desktop to save it.');
              return;
            }
            let suggested = '';
            try {
              const anchors = document.querySelectorAll('a[download]');
              for (const a of anchors) {
                if (a.href === url && a.getAttribute('download')) {
                  suggested = a.getAttribute('download');
                  break;
                }
              }
            } catch (_) {}
            if (!bridge.begin(token, blob.size, blob.type || '', suggested)) return;
            for (let offset = 0; offset < blob.size; offset += CHUNK) {
              const slice = blob.slice(offset, Math.min(offset + CHUNK, blob.size));
              const bytes = new Uint8Array(await slice.arrayBuffer());
              let binary = '';
              for (let i = 0; i < bytes.length; i += 32768) {
                binary += String.fromCharCode.apply(
                  null, bytes.subarray(i, Math.min(i + 32768, bytes.length)));
              }
              if (!bridge.chunk(token, btoa(binary))) return;
              if ((offset / CHUNK) % 8 === 7) {
                await new Promise((resolve) => setTimeout(resolve, 0));
              }
            }
            bridge.finish(token);
          } catch (e) {
            try { bridge.fail(token, 'Download failed: ' + (e && e.message ? e.message : e)); } catch (_) {}
          }
        })();
    """.trimIndent()

    /** Strip any path/control characters; never empty, never a dotfile. */
    private fun sanitizeFileName(raw: String?): String {
        var name = raw.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            .trim()
            .trimStart('.')
        if (name.isEmpty()) name = "download.bin"
        if (name.length > 180) {
            val dot = name.lastIndexOf('.')
            name = if (dot > 0) {
                val ext = name.substring(dot)
                name.substring(0, 180 - ext.length) + ext
            } else name.substring(0, 180)
        }
        return name
    }

    /** "name.ext" -> "name (2).ext" until [exists] says free. */
    private fun uniqueFileName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (exists("$base ($n)$ext")) n++
        return "$base ($n)$ext"
    }

    /**
     * Opens the destination for a streamed download. [directory] is
     * the same Environment directory the DownloadManager path would
     * use (Pictures/Movies for media, Downloads otherwise) so a
     * proxied download lands exactly where a direct one would; the
     * blob path keeps the Downloads default.
     */
    private fun openBlobOutput(
        session: BlobSession,
        mimeType: String?,
        directory: String = Environment.DIRECTORY_DOWNLOADS
    ): Boolean {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = when (directory) {
                Environment.DIRECTORY_PICTURES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                Environment.DIRECTORY_MOVIES -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            }
            val relativePath = when (directory) {
                Environment.DIRECTORY_PICTURES ->
                    Environment.DIRECTORY_PICTURES + "/Muse Switcher"
                Environment.DIRECTORY_MOVIES ->
                    Environment.DIRECTORY_MOVIES + "/Muse Switcher"
                else -> Environment.DIRECTORY_DOWNLOADS
            }
            session.savedWhere = when (directory) {
                Environment.DIRECTORY_PICTURES -> "in the gallery (Pictures/Muse Switcher)"
                Environment.DIRECTORY_MOVIES -> "in the gallery (Movies/Muse Switcher)"
                else -> "in the Download folder"
            }
            session.fileName = uniqueFileName(session.fileName) { candidate ->
                try {
                    resolver.query(
                        collection,
                        arrayOf(MediaStore.MediaColumns._ID),
                        "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                        arrayOf(candidate), null
                    )?.use { it.moveToFirst() } ?: false
                } catch (e: Exception) { false }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, session.fileName)
                if (!mimeType.isNullOrEmpty()) put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: return false
            session.mediaUri = uri
            session.output = resolver.openOutputStream(uri) ?: run {
                try { resolver.delete(uri, null, null) } catch (e: Exception) { }
                session.mediaUri = null
                return false
            }
            return true
        }
        // Android 8/9 (minSdk 26): public Download needs a storage
        // permission; use the app-specific Downloads folder instead —
        // no permission, visible in Files under Android/data.
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: context.filesDir
        dir.mkdirs()
        session.fileName = uniqueFileName(session.fileName) { File(dir, it).exists() }
        val file = File(dir, session.fileName)
        session.file = file
        session.output = FileOutputStream(file)
        return true
    }

    private fun abortBlobSession(session: BlobSession, message: String?) {
        val removed = synchronized(blobSessions) {
            if (blobSessions[session.token] === session) {
                blobSessions.remove(session.token); true
            } else false
        }
        if (!removed) return
        try { session.output?.close() } catch (e: Exception) { }
        session.output = null
        session.mediaUri?.let { uri ->
            try { context.contentResolver.delete(uri, null, null) } catch (e: Exception) { }
        }
        session.file?.let { try { it.delete() } catch (e: Exception) { } }
        Log.d(NAV_TAG, "decision=blob-download-aborted")
        if (!message.isNullOrEmpty()) toastOnMain(message)
    }

    inner class BlobDownloadBridge {
        @JavascriptInterface
        fun begin(token: String?, totalBytes: Long, mimeType: String?, suggestedName: String?): Boolean {
            val session = synchronized(blobSessions) { blobSessions[token] } ?: return false
            synchronized(session) {
                if (session.begun) return false
                if (totalBytes < 0 || totalBytes > BLOB_MAX_BYTES) {
                    abortBlobSession(session,
                        "File is too large to download in-app. Open the chat on desktop to save it.")
                    return false
                }
                // Prefer a real name from the page's download attribute
                // when the listener only gave us a generic guess.
                val suggested = sanitizeFileName(suggestedName)
                if (suggested != "download.bin" &&
                    (session.fallbackName == "download.bin" ||
                        session.fallbackName.startsWith("downloadfile"))
                ) {
                    session.fileName = suggested
                }
                session.totalBytes = totalBytes
                val mime = mimeType?.ifEmpty { null } ?: session.fallbackMime
                val opened = try {
                    openBlobOutput(session, mime)
                } catch (e: Exception) { false }
                if (!opened) {
                    abortBlobSession(session, "Download failed: could not create ${session.fileName}")
                    return false
                }
                session.begun = true
                session.lastActivityAt = System.currentTimeMillis()
                return true
            }
        }

        @JavascriptInterface
        fun chunk(token: String?, base64: String?): Boolean {
            val session = synchronized(blobSessions) { blobSessions[token] } ?: return false
            synchronized(session) {
                val out = session.output ?: return false
                if (base64.isNullOrEmpty()) return true
                return try {
                    val bytes = Base64.decode(base64, Base64.DEFAULT)
                    if (session.writtenBytes + bytes.size > BLOB_MAX_BYTES) {
                        abortBlobSession(session,
                            "File is too large to download in-app. Open the chat on desktop to save it.")
                        return false
                    }
                    out.write(bytes)
                    session.writtenBytes += bytes.size
                    session.lastActivityAt = System.currentTimeMillis()
                    true
                } catch (e: Exception) {
                    abortBlobSession(session, "Download failed: ${session.fileName}")
                    false
                }
            }
        }

        @JavascriptInterface
        fun finish(token: String?) {
            val session = synchronized(blobSessions) { blobSessions[token] } ?: return
            synchronized(session) {
                if (session.totalBytes >= 0 && session.writtenBytes != session.totalBytes) {
                    abortBlobSession(session,
                        "Download incomplete: ${session.fileName} " +
                            "(${session.writtenBytes} of ${session.totalBytes} bytes)")
                    return
                }
                try {
                    session.output?.flush()
                    session.output?.close()
                } catch (e: Exception) {
                    abortBlobSession(session, "Download failed: ${session.fileName}")
                    return
                }
                session.output = null
                session.mediaUri?.let { uri ->
                    try {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                        context.contentResolver.update(uri, values, null, null)
                    } catch (e: Exception) { /* file is written either way */ }
                }
                synchronized(blobSessions) { blobSessions.remove(session.token) }
                Log.d(NAV_TAG, "decision=blob-download-finished bytes=${session.writtenBytes}")
                val where = if (session.mediaUri != null) session.savedWhere
                    else "in Files \u203a Android/data \u203a Muse Switcher \u203a Download"
                toastOnMain("Saved ${session.fileName} $where")
            }
        }

        @JavascriptInterface
        fun fail(token: String?, message: String?) {
            val session = synchronized(blobSessions) { blobSessions[token] } ?: return
            abortBlobSession(session,
                message?.take(300)?.ifEmpty { null } ?: "Download failed: ${session.fileName}")
        }
    }

    /** Active login popup per account (at most one — a second window.open replaces it). */
    private val popups = mutableMapOf<String, WebView>()
    /** MainActivity shows/hides the popup overlay; null until it wires up. */
    var onPopupOpened: ((String, WebView) -> Unit)? = null
    var onPopupClosed: ((String, WebView) -> Unit)? = null

    /** The account's live login popup, if one is open. */
    fun popupFor(accountId: String): WebView? = popups[accountId]

    /**
     * Creates the login popup for [accountId] on the SAME profile as the
     * account's main view: newAccountWebView binds setProfile with the
     * identical accountId string before anything loads, so the popup's
     * cookies land in this account's profile — never the default / global
     * profile (which this app never uses for accounts) and never another
     * account's. Proof is structural: there is exactly one setProfile call
     * site (newAccountWebView) and both callers pass the accountId captured
     * by their owning Client/Chrome — no URL, no global, no parameter the
     * page can influence.
     */
    private fun createPopup(accountId: String): WebView {
        closePopup(accountId) // at most one popup per account; replace, don't stack
        val popup = newAccountWebView(accountId, isPopup = true)
        popups[accountId] = popup
        return popup
    }

    /** Closes and destroys the account's popup; the profile (the login) is untouched. */
    fun closePopup(accountId: String) {
        val popup = popups.remove(accountId) ?: return
        onPopupClosed?.invoke(accountId, popup)
        try {
            popup.stopLoading()
            (popup.parent as? android.view.ViewGroup)?.removeView(popup)
            popup.destroy()
        } catch (e: Exception) { /* already gone */ }
    }

    private fun evictIfNeeded(keep: String) {
        val protectedSet = protectedIds() + keep
        while (webViews.size > MAX_CACHED) {
            val victim = webViews.keys.filter { it !in protectedSet }
                .minByOrNull { lastUsed[it] ?: 0L } ?: return
            discard(victim)
        }
    }

    /** Drops the WebView from memory; the profile (the login) is untouched. */
    fun discard(accountId: String) {
        closePopup(accountId) // a popup must never outlive its account's view
        loadedProxyKey.remove(accountId)
        proxyAuthAttempts.remove(accountId)
        val view = webViews.remove(accountId) ?: return
        ready.remove(accountId)
        lastUsed.remove(accountId)
        try {
            view.stopLoading()
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.destroy()
        } catch (e: Exception) { /* already gone */ }
    }

    /**
     * Account deletion, step one (this process): destroy the WebView, wipe
     * cookies and web storage now, and record the UUID for
     * ProfileStore.deleteProfile at next startup — deleteProfile is only
     * clean when the profile has not been touched this process. UUIDs are
     * never reused, so nothing can inherit the remains.
     */
    fun purgeAccount(accountId: String) {
        authArmed.remove(accountId)
        discard(accountId)
        if (appliedProxyAccountId == accountId) {
            // The deleted account owned the process route; clear it
            // so nothing keeps leaving via its proxy.
            appliedProxyKey = null
            appliedProxyAccountId = null
            appliedProxySettings = null
            if (proxySupported()) {
                try {
                    ProxyController.getInstance().clearProxyOverride(
                        Executor { it.run() }, Runnable { })
                } catch (e: Exception) { /* next prepare re-applies */ }
            }
        }
        try {
            val p = ProfileStore.getInstance().getProfile(accountId)
            p?.cookieManager?.removeAllCookies(null)
            p?.cookieManager?.flush()
            p?.webStorage?.deleteAllData()
        } catch (e: Exception) { /* recorded below either way */ }
        store.addPendingProfileDeletions(listOf(accountId))
    }

    // ---- Cookies in / out of a profile ----

    data class ImportReport(val accepted: Int, val rejected: List<String>, val expired: List<String>) {
        fun summary(): String {
            val bits = mutableListOf("$accepted cookies accepted")
            if (expired.isNotEmpty()) bits.add("${expired.size} already expired (${expired.joinToString(", ")})")
            if (rejected.isNotEmpty()) bits.add("${rejected.size} rejected by WebView (${rejected.joinToString(", ")})")
            return bits.joinToString("; ") { L10n.tr(it) } + "."
        }
    }

    suspend fun importCookies(accountId: String, cookies: List<StoredCookie>): ImportReport {
        val cm: CookieManager = profile(accountId).cookieManager
        var accepted = 0
        val rejected = mutableListOf<String>()
        val expired = mutableListOf<String>()
        for (c in cookies) {
            // Chromium ignores expired cookies silently; report them ourselves.
            if (CookieLogic.isExpired(c)) { expired.add(c.name); continue }
            val (url, header) = CookieLogic.setCookiePair(c)
            val ok = suspendCancellableCoroutine<Boolean> { cont ->
                try {
                    cm.setCookie(url, header) { value -> if (cont.isActive) cont.resume(value == true) }
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(false)
                }
            }
            if (ok) accepted++ else rejected.add(c.name)
        }
        cm.flush()
        return ImportReport(accepted, rejected, expired)
    }

    /**
     * Live cookies out of the profile via getCookieInfo over the known
     * muse.ai URLs (plus any host/path the mirror knows), deduplicated by
     * (name, domain, path). Empty when GET_COOKIE_INFO is unsupported —
     * callers then fall back to the mirror and say so.
     */
    fun readProfileCookies(accountId: String, includeMirrorUrls: Boolean = false): List<StoredCookie> {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) return emptyList()
        val cm = profile(accountId).cookieManager
        val urls = COOKIE_EXPORT_URLS.toMutableList()
        if (includeMirrorUrls) {
            store.account(accountId)?.cookies?.forEach { c ->
                val host = c.domain.trimStart('.')
                if (host.isNotEmpty()) urls.add("https://$host${c.path.ifEmpty { "/" }}")
            }
        }
        val byKey = linkedMapOf<String, StoredCookie>()
        for (url in urls.distinct()) {
            val host = Uri.parse(url).host ?: "muse.ai"
            val infos = try {
                CookieManagerCompat.getCookieInfo(cm, url)
            } catch (e: Exception) { emptyList() }
            for (info in infos) {
                val c = CookieLogic.parseSetCookie(info, host) ?: continue
                byKey.putIfAbsent(CookieLogic.cookieKey(c), c)
            }
        }
        return byKey.values.toList()
    }

    /** Refreshes the guarded mirror from the profile; true when live data was read. */
    fun syncMirror(accountId: String): Boolean {
        val live = readProfileCookies(accountId, includeMirrorUrls = true)
        if (live.isEmpty()) return false
        store.updateCookieMirror(accountId, live)
        // A live session exists now: the sign-in flow is over, so ordinary
        // external links from muse.ai go back to the real browser.
        if (authArmed.remove(accountId)) Log.d(NAV_TAG, "decision=auth-disarmed")
        return true
    }

    private inner class Chrome(private val accountId: String) : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            val handler = fileChooserHandler
            return if (handler != null && filePathCallback != null && fileChooserParams != null) {
                handler(filePathCallback, fileChooserParams)
            } else false
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
        ): Boolean {
            // Android hands us NO target URL here (unlike macOS
            // createWebViewWith, which gets navigationAction.request.url),
            // so the popup cannot be pre-gated by host. It is created
            // unconditionally on this account's profile and contained:
            // every http(s) navigation inside it stays in-app until it
            // lands back on muse.ai or the user closes it (host shown in
            // the popup bar). Ejecting a popup hop to the browser — the
            // old behaviour — is exactly what broke direct sign-in when
            // the IdP chain crossed a host nobody had listed.
            val msg = resultMsg ?: run {
                Log.d(NAV_TAG, "decision=popup-refused reason=no-message")
                return false
            }
            val transport = msg.obj as? WebView.WebViewTransport ?: run {
                Log.d(NAV_TAG, "decision=popup-refused reason=no-transport")
                return false
            }
            armAuthFlow(accountId)
            Log.d(NAV_TAG, "decision=popup-open gesture=$isUserGesture")
            val popup = createPopup(accountId)
            transport.webView = popup
            msg.sendToTarget()
            onPopupOpened?.invoke(accountId, popup)
            return true
        }

        override fun onCloseWindow(view: WebView?) {
            // JS window.close() from the popup (e.g. the IdP closing itself
            // after redirecting back). Only ever closes this account's popup.
            if (view != null && popups[accountId] === view) closePopup(accountId)
        }
    }

    private inner class Client(private val accountId: String) : WebViewClient() {
        /**
         * Auth-flow containment. Desktop never ejects a main-frame
         * navigation at all (decidePolicyFor always allows; only
         * window.open to a non-auth host is sent outside), which is why
         * desktop sign-in survives whatever IdP host chain muse.ai uses.
         * Android keeps the ordinary-link-to-browser behaviour, but only
         * for a plain external link on a logged-in muse.ai page:
         *
         * - subframes NEVER eject (an IdP/captcha iframe navigating is
         *   not the user leaving; the old code threw those to the browser
         *   too, since it never checked isForMainFrame);
         * - inside the login popup every http(s) host stays in-app until
         *   muse.ai or Close (host shown in the popup bar);
         * - in the main view, a hop to a known auth host, a hop while a
         *   sign-in is armed / the account has no session yet, and any
         *   hop while already off muse.ai (mid-flow, e.g. arrived via a
         *   server redirect, which Android never reports here) all stay
         *   in-app;
         * - non-http(s) schemes (intent://, fb://, market://) are
         *   blocked, never handed to another app mid-login: an IdP
         *   "open in app" bounce would strand the flow outside the
         *   account's profile. about:/blob:/data: load as before.
         *
         * Server-side redirects and POST form submits never reach this
         * callback on Android, so they already stayed in-app; an ejection
         * to the browser could only ever come from a client-side GET
         * navigation (link, JS location, GET form, meta refresh) or the
         * old popup onPageStarted backstop. Both are contained above.
         * Logging is host + decision only, never path/query/token.
         */
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url ?: return false
            val host = url.host?.lowercase(Locale.ROOT) ?: ""
            val scheme = url.scheme?.lowercase(Locale.ROOT) ?: ""
            if (request.isForMainFrame == false) {
                Log.d(NAV_TAG, "decision=in-app-subframe host=$host")
                return false
            }
            if (scheme == "about" || scheme == "blob" || scheme == "data") return false
            if (scheme != "http" && scheme != "https") {
                Log.d(NAV_TAG, "decision=blocked-scheme scheme=$scheme host=$host")
                return true
            }
            val inPopup = view != null && popups[accountId] === view
            if (inPopup) {
                Log.d(NAV_TAG, "decision=in-app-popup host=$host")
                return false
            }
            if (isInAppHost(host)) {
                if (!isMuseHost(host)) armAuthFlow(accountId)
                Log.d(NAV_TAG, "decision=in-app-auth host=$host")
                return false
            }
            val currentHost = view?.url?.let { Uri.parse(it).host }
                ?.lowercase(Locale.ROOT) ?: ""
            if (currentHost.isNotEmpty() && !isMuseHost(currentHost)) {
                // Already off muse.ai: mid auth-flow (however we got here,
                // including a server redirect this callback never saw).
                // Contain until the flow lands back on muse.ai.
                Log.d(NAV_TAG, "decision=in-app-containment from=$currentHost host=$host")
                return false
            }
            if (isAuthArmed(accountId)) {
                // First hop of a sign-in the user asked for (or a fresh /
                // logged-out account): this IS the login leaving for its
                // IdP, whatever host that is this month.
                Log.d(NAV_TAG, "decision=in-app-armed host=$host")
                return false
            }
            if (isDownloadUrl(url)) {
                // A file, not a page: let WebView load it so the
                // DownloadListener fires and DownloadManager saves it,
                // instead of ejecting it to the browser.
                Log.d(NAV_TAG, "decision=in-app-download-link host=$host")
                return false
            }
            // Ordinary external link on a logged-in muse.ai page.
            Log.d(NAV_TAG, "decision=external host=$host")
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, url)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { /* no browser */ }
            return true
        }

        /**
         * HTTP proxy authentication (407). ProxyConfig rules carry
         * only [scheme://]host[:port] — no credentials — so Chromium
         * challenges here and the account's username/password are
         * answered ONLY when the challenging host is exactly the
         * applied proxy's host. Answering any other host would hand
         * the proxy password to a website doing basic auth. SOCKS5
         * username/password is not supported by Chromium at all
         * (documented upstream), so no challenge ever arrives for it;
         * the proxy form warns about that and suggests the provider's
         * HTTP endpoint or IP whitelist instead.
         */
        override fun onReceivedHttpAuthRequest(
            view: WebView?,
            handler: HttpAuthHandler?,
            host: String?,
            realm: String?
        ) {
            val settings = appliedProxySettings
            val username = settings?.username
            val attempts = (proxyAuthAttempts[accountId] ?: 0) + 1
            proxyAuthAttempts[accountId] = attempts
            if (settings != null && settings.isActive &&
                settings.type == ProxyType.HTTP &&
                !username.isNullOrEmpty() &&
                host != null && host.equals(settings.host, ignoreCase = true) &&
                attempts <= 10
            ) {
                val password = ProxyPasswordCrypto.decrypt(settings.passwordCipher)
                if (!password.isNullOrEmpty()) {
                    handler?.proceed(username, password)
                    return
                }
            }
            handler?.cancel()
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            // No ejection backstop any more: the popup's first
            // window.open() URL may bypass shouldOverrideUrlLoading, and
            // under containment that is fine: it loads in the popup,
            // whose bar shows the host. This callback now only reports
            // the host (bar + log) so a contained page is never anonymous.
            if (view == null || url == null) return
            val host = Uri.parse(url).host?.lowercase(Locale.ROOT)
            val where = if (popups[accountId] === view) "popup" else "main"
            Log.d(NAV_TAG, "decision=page-started where=$where host=${host ?: ""}")
            onHostChanged?.invoke(accountId, view, host)
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                // Fallback blob capture (see newAccountWebView): later
                // than document start, but attachment blobs are created
                // on the user's Download tap, long after page start, so
                // the wrapper is in place by then in the normal flow.
                // Idempotent, so repeat page starts are harmless.
                view.evaluateJavascript(BLOB_CAPTURE_SCRIPT, null)
                store.account(accountId)?.timeZone?.trim()?.takeIf { it.isNotEmpty() }?.let { tz ->
                    view.evaluateJavascript(TimeZoneLogic.buildOverrideScript(tz), null)
                }
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (view != null && popups[accountId] === view) {
                // Login popup landed back on muse.ai: the OAuth round-trip is
                // done and the session cookies are already in this account's
                // profile (popup and main view share it). Close the popup and
                // bring the main view to the same place so the login shows
                // there. Posted so the popup is not destroyed inside its own
                // callback. A plain "/" landing keeps the main view where it
                // was (reload); any other muse.ai path loads there instead.
                val host = url?.let { Uri.parse(it).host }.orEmpty()
                if (host == "muse.ai" || host.endsWith(".muse.ai")) {
                    view.post {
                        val main = webViews[accountId]
                        closePopup(accountId)
                        if (main != null && webViews[accountId] === main) {
                            val dest = url ?: MUSE_URL
                            val path = Uri.parse(dest).path
                            if (main.url == null) main.loadUrl(MUSE_URL)
                            else if (path.isNullOrEmpty() || path == "/") main.reload()
                            else main.loadUrl(dest)
                        }
                        scope.launch { delay(1000); syncMirror(accountId) }
                    }
                }
                return
            }
            if (view == null || webViews[accountId] !== view) return
            // Remember the last CHAT this account was on (chat paths
            // only — saveLastUrl enforces it) for the hidden
            // watcher's root fallback, foreground and background.
            AutoApproveService.saveLastUrl(context, accountId, url)
            proxyAuthAttempts.remove(accountId)
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                // Old WebView without document-start scripts: inject late.
                // The quota runtime's fetch hook may miss early traffic, so
                // quota can stay blank there — degraded, never invented.
                view.evaluateJavascript(scripts.quota, null)
                val aa = store.account(accountId)
                view.evaluateJavascript(
                    scripts.autoApprove(aa?.autoApprove ?: false,
                        aa?.autoApproveFull ?: false), null)
            }
            // Re-apply the stored opt-in (document-start may carry a value
            // baked in before a toggle) and collect queued clicks.
            val aaNow = store.account(accountId)
            applyAutoApprove(accountId, aaNow?.autoApprove ?: false,
                aaNow?.autoApproveFull ?: false)
            drainAutoApproveLog(accountId)
            scope.launch {
                delay(2000)
                if (webViews[accountId] === view && accountId in ready) syncMirror(accountId)
            }
            quota.refresh(accountId, view)
            scope.launch {
                delay(6000)
                if (webViews[accountId] === view) quota.refresh(accountId, view)
            }
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            // A dead renderer must not take the app down with it. The
            // WebView is unusable afterwards, so drop it; reopening the
            // account builds a fresh one on the same profile.
            if (view != null && webViews[accountId] === view) {
                webViews.remove(accountId); ready.remove(accountId)
                try {
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.destroy()
                } catch (e: Exception) { }
                onRendererGone?.invoke(accountId)
            }
            return true
        }
    }
}

/**
 * Quota reads, ported from iOS QuotaService: trigger the in-page backend
 * fetch, wait for the in-flight flag, read the detail back. Failure leaves
 * the previous snapshot untouched; nothing is invented. 30 s auto throttle,
 * manual refresh forces, deleted accounts are tombstoned for the session.
 */
class QuotaService(
    private val store: AppStore,
    private val scope: CoroutineScope,
    private val onUpdate: () -> Unit
) {
    private val refreshing = mutableSetOf<String>()
    private val lastSuccessfulReadAt = mutableMapOf<String, Long>()
    private val forgotten = mutableSetOf<String>()

    fun isRefreshing(id: String) = id in refreshing

    fun refresh(accountId: String, webView: WebView, force: Boolean = false) {
        if (accountId in forgotten || accountId in refreshing) return
        if (!force && store.quota[accountId] != null) {
            val last = lastSuccessfulReadAt[accountId] ?: 0L
            if (System.currentTimeMillis() - last < 30_000) return
        }
        refreshing.add(accountId)
        scope.launch {
            try { perform(accountId, webView) } finally {
                refreshing.remove(accountId); onUpdate()
            }
        }
    }

    fun forget(ids: Set<String>) {
        if (ids.isEmpty()) return
        forgotten.addAll(ids)
        ids.forEach { store.quota.remove(it); lastSuccessfulReadAt.remove(it) }
        refreshing.removeAll(ids)
        store.saveQuota()
    }

    private suspend fun perform(accountId: String, webView: WebView) {
        webView.evalJs(
            """
            (() => {
              try {
                if (typeof window.__museVerifySession === 'function') window.__museVerifySession(true);
                if (typeof window.__museRefreshBackendQuota === 'function') window.__museRefreshBackendQuota(true);
              } catch (_) {}
            })();
            """.trimIndent()
        )
        for (i in 0 until 8) {
            delay(720)
            if (!JsResult.asBoolean(webView.evalJs("Boolean(window.__museQuotaInflight)"))) break
        }
        val result = webView.evalJson(READ_DETAIL_JS) ?: return
        if (accountId in forgotten) return
        val capturedInvite = result.optString("inviteCode").trim().ifEmpty { null }
        if (capturedInvite != null) {
            store.account(accountId)?.let { acc ->
                if (acc.inviteCode != capturedInvite) {
                    acc.inviteCode = capturedInvite
                    store.saveAccounts()
                }
            }
        }
        val detail = result.optJSONObject("detail") ?: return
        val snapshot = snapshotFrom(detail, result.optDouble("at", 0.0)) ?: return
        lastSuccessfulReadAt[accountId] = System.currentTimeMillis()
        val existing = store.quota[accountId]
        if (existing != null && existing.checkedAt > snapshot.checkedAt) return
        store.quota[accountId] = snapshot
        store.saveQuota()
    }

    private fun snapshotFrom(d: JSONObject, at: Double): QuotaSnapshot? {
        fun text(k: String): String? = d.optString(k).trim().ifEmpty { null }
        fun percent(k: String): Int? {
            if (!d.has(k) || d.isNull(k)) return null
            val v = d.opt(k)
            val n = when (v) {
                is Number -> v.toDouble()
                is String -> v.trim().trim('%').toDoubleOrNull()
                else -> null
            } ?: return null
            return if (n.isFinite()) n.roundToInt().coerceIn(0, 100) else null
        }
        val planLabel = text("planLabel") ?: return null
        val now = System.currentTimeMillis()
        var checkedAt = now
        if (at > 0) {
            checkedAt = at.toLong()
            if (checkedAt > now + 60_000) checkedAt = now
        }
        return QuotaSnapshot(
            planLabel = planLabel,
            planValue = text("planValue") ?: planLabel,
            planSubtext = text("planSubtext"),
            planUsedPercent = percent("planUsedPercent"),
            extraLabel = text("extraLabel"),
            extraValue = text("extraValue"),
            extraSubtext = text("extraSubtext"),
            extraUsedPercent = percent("extraUsedPercent"),
            checkedAt = checkedAt
        )
    }

    companion object {
        private val READ_DETAIL_JS = """
            (() => {
              try {
                let detail = window.__museQuotaDetail || null;
                let at = (typeof window.__museQuotaDetailAt === 'number') ? window.__museQuotaDetailAt : null;
                if (!detail) {
                  const c = localStorage.getItem('__muse_cached_quota_detail_v2__');
                  const ca = Number(localStorage.getItem('__muse_cached_quota_detail_v2_at__'));
                  if (c && ca > 0) { detail = JSON.parse(c); at = ca; }
                }
                let inviteCode = window.__museInviteCode || null;
                if (!inviteCode) {
                  try { inviteCode = localStorage.getItem('__muse_cached_invite_code__') || null; } catch (_) {}
                }
                if (!detail && !inviteCode) return null;
                return JSON.stringify({ detail: detail, at: at || Date.now(), inviteCode: inviteCode });
              } catch (_) { return null; }
            })();
        """.trimIndent()
    }
}
