package com.fallahibagaskara.museswitcher

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.Uri
import android.Manifest
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.animation.DecelerateInterpolator
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Single-activity app: dashboard, account WebViews, account management,
 * cookie tutorial, group chats. Screens are built programmatically (Ui.kt)
 * and swapped into one container; group-chat WebViews live in a layer
 * behind the UI while a round runs, attached at real size so Chromium
 * does not throttle them.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var ui: Ui
    private lateinit var store: AppStore
    private lateinit var webViews: WebViewManager
    private lateinit var engine: GroupEngine

    private lateinit var webLayer: FrameLayout
    private lateinit var uiLayer: FrameLayout

    private sealed class Screen {
        /** Bottom tabs: Akun / Monitor / + / Sesi / Pengaturan.
         *  Dashboard = Akun tab, Groups = Sesi tab. */
        object Dashboard : Screen()
        object Monitor : Screen()
        object Settings : Screen()
        data class AccountDetail(val id: String) : Screen()
        object AddAccount : Screen()
        object Manage : Screen()
        object Tutorial : Screen()
        object ProxyTutorial : Screen()
        data class Proxy(val id: String) : Screen()
        object Groups : Screen()
        data class Account(val id: String) : Screen()
        data class Thread(val groupId: String) : Screen()
        data class GroupSettings(val groupId: String?) : Screen() // null = new
    }

    private var screen: Screen = Screen.Dashboard
    private var manageSelected = mutableSetOf<String>()
    // Thread screen pieces kept across streaming updates, so the composer
    // draft and scroll position are never rebuilt under the user.
    private var threadMessages: LinearLayout? = null
    private var threadScroll: ScrollView? = null
    private var threadComposer: EditText? = null
    private var threadChips: LinearLayout? = null
    private var threadActions: LinearLayout? = null
    private val chipTargets = mutableSetOf<String>()
    private var chipAuto = false
    private var chipGroupId: String? = null

    private var pendingExport: String? = null
    private var pendingExportName: String = "muse-switcher-cookies.json"
    private var pendingExportMime: String = "application/json"
    private var rootView: FrameLayout? = null
    /** Where Manage / Proxy return to (Settings, Akun, or Detail). */
    private var manageReturn: Screen = Screen.Settings
    private var proxyReturn: Screen = Screen.Manage
    /** Akun chip filter: false = Semua, true = Aktif (logged in). */
    private var accountFilterActiveOnly: Boolean = false
    /** Where the proxy tutorial returns to (proxy form or add-account). */
    private var proxyTutorialReturn: Screen = Screen.Manage
    private var webFileCallback: ValueCallback<Array<Uri>>? = null
    // Login popup overlay (window.open / target=_blank, BUG 2): the layer and
    // the one popup currently shown in it, if any.
    private var popupLayer: FrameLayout? = null
    private var activePopupAccountId: String? = null
    private var activePopupView: WebView? = null
    // Anti-phishing host labels (auth-flow containment keeps unknown IdP
    // hosts in-app, so the current host is always on screen): one in the
    // popup bar, one under the account bar. Host only, never a full URL.
    private var popupHostLabel: TextView? = null
    private var accountHostLabel: TextView? = null
    private var accountHostAccountId: String? = null
    // Update check (UpdateCheck.kt): cached banner state, the
    // DownloadManager completion receiver, and the round-trip to the
    // "install unknown apps" setting. mainReady guards onResume when
    // onCreate stopped at the blocking WebView screen.
    private var mainReady = false
    private var currentVersion: String? = null
    private var updateInfo: UpdateInfo? = null
    private var updateDownloading = false
    // Manual "Check for updates" row: in-flight flag (loading state
    // + anti double-tap), the last result line shown under the
    // button, and the version a manual check resurfaced after it
    // had been dismissed with Later. The override is in-memory
    // only: the dismissal stays in prefs, so the automatic banner
    // keeps hiding that version on later opens, but the banner the
    // user just asked for is not taken away again by the
    // once-a-day check on the next onResume.
    private var updateChecking = false
    private var updateCheckMessage: String? = null
    private var manualUpdateOverride: String? = null
    private var accountSearchQuery: String = ""
    // Window width the dashboard cards were sized for; rotation /
    // split-screen does not recreate the activity (configChanges),
    // so a width change rebuilds the dashboard (see below).
    private var dashboardWidthDp: Int = 0
    private var updateCheckButton: Button? = null
    private var updateCheckStatus: TextView? = null
    private var updateReceiver: BroadcastReceiver? = null
    private var updateReceiverRegistered = false
    // Foreground auto-approve watcher: accounts whose hidden pages are
    // mounted behind the UI right now (max 4, rotating every 60s).
    private var aaWatchedIds: List<String> = emptyList()
    private var aaRotation = 0
    private var aaTickCount = 0
    private var awaitingInstallPermission = false
    private var updateAfterPermission: UpdateInfo? = null
    private var activityResumed = false

    companion object {
        private const val REQ_IMPORT_FILE = 41
        private const val REQ_EXPORT_FILE = 42
        private const val REQ_WEB_FILE = 43
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        store = AppStore(this)

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            setContentView(blockingScreen())
            return
        }
        // Finish last process's account deletions BEFORE touching any
        // profile: deleteProfile is only clean for untouched profiles.
        val pending = store.pendingProfileDeletions()
        if (pending.isNotEmpty()) {
            val remaining = mutableListOf<String>()
            for (id in pending) {
                try {
                    ProfileStore.getInstance().deleteProfile(id)
                } catch (e: IllegalStateException) {
                    remaining.add(id) // try again next startup
                } catch (e: Exception) { /* gone or unknown: drop it */ }
            }
            store.setPendingProfileDeletions(remaining)
        }

        webViews = WebViewManager(this, store, Scripts(this), scope)
        webViews.quota = QuotaService(store, scope) { refreshSoft() }
        engine = GroupEngine(store, webViews, scope) { refreshSoft() }
        engine.onMountChanged = { syncWebLayer() }
        webViews.protectedIds = {
            val ids = mutableSetOf<String>()
            (screen as? Screen.Account)?.let { ids.add(it.id) }
            // Watched auto-approve accounts stay cached (foreground
            // hidden pages; the background service has its own views).
            ids.addAll(aaWatchedIds)
            store.accounts.forEach { acc ->
                val v = webViews.existing(acc.id)
                if (v != null && engine.mountedWebViews.any { it === v }) ids.add(acc.id)
            }
            ids
        }
        webViews.onRendererGone = { id ->
            if ((screen as? Screen.Account)?.id == id) {
                toast("That account's page was reclaimed by Android. Reopening it…")
                show(Screen.Account(id))
            }
        }
        webViews.fileChooserHandler = { callback, params -> openWebFileChooser(callback, params) }
        webViews.onPopupOpened = { accountId, popup -> showPopup(accountId, popup) }
        webViews.onPopupClosed = { accountId, popup -> hidePopup(accountId, popup) }
        webViews.onHostChanged = { accountId, view, host ->
            if (view === activePopupView) {
                popupHostLabel?.text = L10n.tr(host?.let { "Sign in \u00b7 $it" } ?: "Sign in")
            } else if (accountId == accountHostAccountId) {
                val acc = store.account(accountId)
                val route = acc?.proxy?.takeIf { it.isActive }?.let {
                    " \u00b7 proxy ${it.type.label} ${it.host}:${it.port}"
                } ?: " \u00b7 direct"
                val tzText = acc?.timeZone?.takeIf { it.isNotBlank() }?.let { " \u00b7 TZ $it" } ?: ""
                accountHostLabel?.text = L10n.tr((host ?: "") + route) + tzText
            }
        }

        webLayer = FrameLayout(this)
        uiLayer = FrameLayout(this).apply { setBackgroundColor(ui.bg) }
        popupLayer = FrameLayout(this).apply { visibility = View.GONE }
        val root = FrameLayout(this)
        rootView = root
        root.setBackgroundColor(ui.bg)
        applyAppearanceToWindow()
        root.addView(webLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(uiLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(popupLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        setContentView(root)
        // Update banner from the cached check (no network yet), then
        // the once-a-day check itself. A pending update download from
        // a previous process is picked up again here; one for a
        // version that is no longer newer (update already installed)
        // is forgotten instead of offering the old .apk again.
        currentVersion = UpdateCheck.installedVersion(this)
        updateInfo = UpdateCheck.cachedInfo(this)
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            val pendingVersion = UpdateCheck.pendingDownloadVersion(this)
            if (pendingVersion == null ||
                !UpdateCheck.isNewer(pendingVersion, currentVersion)
            ) {
                UpdateCheck.clearPendingDownload(this)
            } else {
                registerUpdateReceiver()
                val status = downloadStatus(pendingId)
                updateDownloading = status == DownloadManager.STATUS_PENDING ||
                    status == DownloadManager.STATUS_RUNNING ||
                    status == DownloadManager.STATUS_PAUSED
            }
        }
        mainReady = true
        show(Screen.Dashboard)
        maybeCheckForUpdate()
        // Foreground auto-approve watcher tick: keep hidden pages for
        // ON accounts mounted behind the UI (dashboard included, no
        // need to open each chat), scan them natively every 5s, and
        // collect clicks into the audit log.
        scope.launch {
            while (true) {
                delay(5000)
                aaTickCount++
                if (aaTickCount % 12 == 0) aaRotation++ // rotate / 60s
                refreshAutoApproveWatch()
                val onScreenId = (screen as? Screen.Account)?.id
                for (id in webViews.liveIds()) {
                    val acc = store.account(id)
                    if (acc?.autoApprove == true) {
                        webViews.scanAutoApprove(id, hidden = id != onScreenId)
                    }
                    webViews.drainAutoApproveLog(id)
                    if (id == onScreenId) {
                        AutoApproveService.saveLastUrl(
                            this@MainActivity, id, webViews.existing(id)?.url)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (!mainReady) return
        handleUpdateResume()
        // Cheap when not due: UpdateCheck returns without network
        // traffic unless a day has passed since the last attempt.
        maybeCheckForUpdate()
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The manifest keeps the activity across rotation/split-screen
        // (WebViews must not reload), but the dashboard's swipe-card
        // widths are computed from the window width at build time.
        // Rebuild only the dashboard when that width changed, so a
        // landscape-sized card never sits clipped in portrait (or
        // vice versa). Other screens (forms, WebViews) are untouched;
        // the account search query survives in its field.
        if (!mainReady) return
        // System light/dark flipped while open (uiMode is handled,
        // not recreated): rebuild the palette when following system.
        if (Appearance.mode == "system" && ui.dark != Appearance.isDark(this)) {
            ui = Ui(this)
            rootView?.setBackgroundColor(ui.bg)
            applyAppearanceToWindow()
            // Form screens keep their typed input; the new palette
            // applies on the next screen build instead.
            if (screen !is Screen.Account && screen !is Screen.Thread &&
                screen != Screen.AddAccount && screen !is Screen.Proxy &&
                screen !is Screen.GroupSettings
            ) show(screen)
            return
        }
        if ((screen == Screen.Dashboard || screen == Screen.Monitor) &&
            newConfig.screenWidthDp > 0 &&
            newConfig.screenWidthDp != dashboardWidthDp
        ) {
            show(screen)
        }
    }

    override fun onDestroy() {
        updateReceiver?.let { receiver ->
            if (updateReceiverRegistered) {
                try { unregisterReceiver(receiver) } catch (e: Exception) { }
            }
        }
        updateReceiver = null
        updateReceiverRegistered = false
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // A login popup closes first; only then does Back mean "leave the page".
        val popupId = activePopupAccountId
        if (popupId != null) { webViews.closePopup(popupId); return }
        when (val s = screen) {
            Screen.Dashboard -> super.onBackPressed()
            Screen.Monitor, Screen.Groups, Screen.Settings -> show(Screen.Dashboard)
            is Screen.AccountDetail -> show(Screen.Dashboard)
            Screen.Manage -> show(manageReturn)
            is Screen.Account -> {
                val view = webViews.existing(s.id)
                if (view != null && view.canGoBack()) view.goBack() else show(Screen.Dashboard)
            }
            is Screen.Thread -> show(Screen.Groups)
            is Screen.GroupSettings ->
                if (s.groupId != null) show(Screen.Thread(s.groupId)) else show(Screen.Groups)
            Screen.Tutorial -> show(Screen.AddAccount)
            is Screen.Proxy -> show(proxyReturn)
            Screen.ProxyTutorial -> show(proxyTutorialReturn)
            else -> show(Screen.Dashboard)
        }
    }

    // ---- Blocking screen: no multi-profile, no app (never cookie-swap) ----

    private fun blockingScreen(): View {
        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val version = pkg?.versionName ?: "unknown"
        val name = pkg?.packageName ?: "unknown"
        return ui.page(
            ui.spacer(48),
            ui.title("WebView update needed"),
            ui.spacer(14),
            ui.label(
                "Muse Switcher keeps every account in its own isolated browser " +
                    "profile, which needs the Multi-Profile API in a current " +
                    "Android System WebView. This device's WebView does not " +
                    "support it, and the app will not fall back to swapping " +
                    "cookies — that is exactly how logins get mixed up."
            ),
            ui.spacer(14),
            ui.cardView(ui.column(
                ui.mutedLabel("Current WebView package"),
                ui.label(name, 15f, ui.text, true),
                ui.spacer(6),
                ui.mutedLabel("Version"),
                ui.label(version, 15f, ui.text, true)
            )),
            ui.spacer(18),
            ui.button("Update Android System WebView", primary = true) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=com.google.android.webview")))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview")))
                    } catch (e2: Exception) { toast("No store or browser found on this device.") }
                }
            },
            ui.spacer(12),
            ui.mutedLabel(
                "On some phones WebView comes from Chrome instead — update Chrome " +
                    "if the store says WebView is already current. Emulators need a " +
                    "recent Google APIs / Play system image; old images ship an old " +
                    "WebView. Then reopen Muse Switcher."
            )
        )
    }

    // ---- Screen plumbing ----

    private fun show(sIn: Screen) {
        var s = sIn
        // Android's proxy is process-wide (WebViewManager): opening
        // an account whose route differs while a group round runs
        // would either switch the proxy under the round or load this
        // account through the round's proxy. Refuse honestly instead;
        // same-route accounts open normally.
        if (s is Screen.Account && ::engine.isInitialized && engine.isRunning) {
            val acc = store.account(s.id)
            val applied = webViews.appliedProxyKey()
            if (acc != null && applied != null &&
                webViews.effectiveProxyKey(acc) != applied
            ) {
                alert("Group round running",
                    "A group chat round is running through a different proxy route. " +
                        "Android applies one proxy to the whole app at a time, so this " +
                        "account cannot open until the round finishes (or you cancel it) " +
                        "\u2014 opening it now would send it through the wrong proxy.")
                s = Screen.Dashboard
            }
        }
        screen = s
        threadMessages = null; threadScroll = null; threadComposer = null
        threadChips = null; threadActions = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uiLayer.removeAllViews()
        val content = when (s) {
            Screen.Dashboard -> dashboardScreen()
            Screen.Monitor -> monitorScreen()
            Screen.Settings -> settingsScreen()
            is Screen.AccountDetail -> accountDetailScreen(s.id)
            Screen.AddAccount -> addAccountScreen()
            Screen.Manage -> manageScreen()
            Screen.Tutorial -> tutorialScreen()
            Screen.ProxyTutorial -> proxyTutorialScreen()
            is Screen.Proxy -> proxyScreen(s.id)
            Screen.Groups -> groupsScreen()
            is Screen.Account -> accountScreen(s.id)
            is Screen.Thread -> threadScreen(s.groupId)
            is Screen.GroupSettings -> groupSettingsScreen(s.groupId)
        }
        // The four tab roots get the bottom tab bar (Akun · Monitor ·
        // + · Sesi · Pengaturan); pushed screens (account WebView,
        // thread, forms) stay full-screen like before.
        val view = if (s == Screen.Dashboard || s == Screen.Monitor ||
            s == Screen.Groups || s == Screen.Settings
        ) {
            val shell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(ui.bg)
            }
            shell.addView(content, LinearLayout.LayoutParams(ui.match, 0, 1f))
            shell.addView(bottomTabBar(s), LinearLayout.LayoutParams(ui.match, ui.wrap))
            shell
        } else content
        uiLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
        refreshAutoApproveWatch()
        syncWebLayer()
    }

    /**
     * Foreground watcher: mount hidden pages (behind the UI, in
     * webLayer) for auto-approve accounts so approvals are clicked
     * from the dashboard / another account, without opening each
     * chat. Max 4 at a time; when more are ON the batch rotates
     * every 60 seconds (aaRotation, advanced by the tick loop).
     *
     * Android's proxy is process-wide, so only accounts sharing one
     * route can be watched together: with an account on screen that
     * is its route (other-route accounts are paused, never fetched
     * through the wrong proxy); on the dashboard the batch is one
     * route group at a time and the proxy is applied (awaited)
     * before any page in the batch loads. Existing pages are never
     * navigated or reloaded here; a never-opened account loads
     * muse.ai root, whose global Approvals panel the hidden watcher
     * opens itself. Group rounds own the route while they run, so
     * the watcher does not create pages or switch proxy then.
     */
    private fun refreshAutoApproveWatch() {
        if (!::webViews.isInitialized || !::engine.isInitialized) return
        val aa = store.accounts.filter { it.autoApprove }
        if (aa.isEmpty()) {
            if (aaWatchedIds.isNotEmpty()) { aaWatchedIds = emptyList(); syncWebLayer() }
            return
        }
        if (engine.isRunning) return
        val onScreenId = (screen as? Screen.Account)?.id
        val onScreen = onScreenId?.let { store.account(it) }
        val batch: List<MuseAccount> = if (onScreen != null) {
            val key = webViews.effectiveProxyKey(onScreen)
            aa.filter { webViews.effectiveProxyKey(it) == key }.take(4)
        } else {
            // Route groups in account order, chunked to 4; rotate.
            val groups = aa.groupBy { webViews.effectiveProxyKey(it) }
                .values.flatMap { it.chunked(4) }
            groups[aaRotation % groups.size]
        }
        val batchIds = batch.map { it.id }
        // Pause ON accounts outside the batch (wrong route / rotated
        // out) so their pages cannot fetch through another route;
        // resume the batch. The on-screen page is never paused.
        for (acc in aa) {
            val v = webViews.existing(acc.id) ?: continue
            if (acc.id == onScreenId) continue
            try {
                if (acc.id in batchIds) v.onResume() else v.onPause()
            } catch (e: Exception) { }
        }
        if (batchIds == aaWatchedIds &&
            batch.all { webViews.existing(it.id) != null }) {
            syncWebLayer()
            return
        }
        aaWatchedIds = batchIds
        if (onScreen != null) {
            // Route already applied for the on-screen account; batch
            // shares it, so creating pages cannot leak routes.
            batch.forEach { webViews.webView(it) }
            syncWebLayer()
        } else {
            val first = batch.firstOrNull() ?: return
            scope.launch {
                if (webViews.prepareProxyFor(first)) {
                    // Still the wanted batch and still no account open?
                    if (aaWatchedIds == batchIds && screen !is Screen.Account) {
                        batch.forEach { webViews.webView(it) }
                        syncWebLayer()
                    }
                }
            }
        }
    }

    /** Streaming/quota updates: patch the thread in place, redraw simple screens. */
    private fun refreshSoft() {
        when (val s = screen) {
            is Screen.Thread -> updateThread(s.groupId)
            Screen.Dashboard, Screen.Monitor ->
                if (!engine.isRunning) show(screen)
            else -> { }
        }
        if (engine.isRunning) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncWebLayer() {
        // Keep all live cached account WebViews (matching active route),
        // group waves, and auto-approve watcher pages attached behind
        // the opaque UI layer so Chromium never suspends/freezes them
        // when switching accounts. Switching back is instant.
        val onScreen = (screen as? Screen.Account)?.let { webViews.existing(it.id) }
        val watched = aaWatchedIds.mapNotNull { webViews.existing(it) }
        val liveAwake = webViews.liveIds().mapNotNull { id ->
            if (webViews.proxyRouteReady(id)) webViews.existing(id) else null
        }
        val wanted = (engine.mountedWebViews + watched + liveAwake)
            .distinct().filter { it !== onScreen }
        val current = (0 until webLayer.childCount).map { webLayer.getChildAt(it) }
        for (child in current) if (wanted.none { it === child }) webLayer.removeView(child)
        for (view in wanted) {
            if (view.parent !== webLayer) {
                (view.parent as? ViewGroup)?.removeView(view)
                webLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
            }
            view.clearFocus()
            view.visibility = View.VISIBLE
            try { view.onResume() } catch (_: Exception) { }
        }
    }

    // ---- Login popup (window.open / target=_blank), same-profile ----

    private fun showPopup(accountId: String, popup: WebView) {
        val layer = popupLayer ?: return
        // One popup visible at a time; a replaced popup is destroyed by the
        // manager, which calls hidePopup first, so detach anything stale.
        layer.removeAllViews()
        activePopupAccountId = accountId
        activePopupView = popup
        (popup.parent as? ViewGroup)?.removeView(popup)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        val hostLabel = ui.label("Sign in", 16f, ui.text, true)
        popupHostLabel = hostLabel
        bar.addView(hostLabel, ui.lp(0, weight = 1f))
        bar.addView(ui.button("Close") { webViews.closePopup(accountId) }, ui.lp(ui.wrap))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(popup, LinearLayout.LayoutParams(ui.match, 0, 1f))
        layer.addView(col, FrameLayout.LayoutParams(ui.match, ui.match))
        layer.visibility = View.VISIBLE
    }

    private fun hidePopup(accountId: String, popup: WebView) {
        if (activePopupView !== popup) return
        activePopupAccountId = null
        activePopupView = null
        popupHostLabel = null
        popupLayer?.removeAllViews()
        popupLayer?.visibility = View.GONE
    }

    private fun toast(s: String) =
        Toast.makeText(this, L10n.tr(s), Toast.LENGTH_LONG).show()

    private fun alert(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(L10n.tr(title)).setMessage(L10n.tr(message))
            .setPositiveButton("OK", null).show()
    }

    private fun confirm(title: String, message: String, action: String, onYes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(L10n.tr(title)).setMessage(L10n.tr(message))
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr(action)) { _, _ -> onYes() }
            .show()
    }

    /** iOS inline navigation bar: 44 tall, centred headline
     *  semibold title, plain accent back button on the left. */
    private fun header(title: String, back: (() -> Unit)? = null): View {
        val row = ui.row()
        row.minimumHeight = ui.dp(44)
        if (back != null) {
            val backBtn = ui.textButton("\u2039 Back") { back() }
            backBtn.contentDescription = L10n.tr("Back")
            row.addView(backBtn, ui.lp(ui.wrap))
            // Balance the back button so the title stays centred.
            val titleView = ui.label(title, 17f, ui.text, semibold = true)
            titleView.gravity = Gravity.CENTER
            titleView.maxLines = 1
            titleView.ellipsize = android.text.TextUtils.TruncateAt.END
            row.addView(titleView, ui.lp(0, weight = 1f))
            row.addView(ui.spacer(0), ui.lp(ui.dp(64), 0))
        } else {
            val titleView = ui.label(title, 17f, ui.text, semibold = true)
            titleView.gravity = Gravity.CENTER
            row.addView(titleView, ui.lp(0, weight = 1f))
        }
        return row
    }

    /** Inline nav title for the four tab roots (Accounts / Monitor /
     *  Sessions / Settings on iOS), with an optional trailing plain
     *  icon button like the iOS toolbar refresh. */
    private fun tabHeader(title: String, trailing: View? = null): View {
        val row = ui.row()
        row.minimumHeight = ui.dp(44)
        row.addView(ui.spacer(0), ui.lp(ui.dp(40), 0))
        val titleView = ui.label(title, 17f, ui.text, semibold = true)
        titleView.gravity = Gravity.CENTER
        row.addView(titleView, ui.lp(0, weight = 1f))
        if (trailing != null) row.addView(trailing)
        else row.addView(ui.spacer(0), ui.lp(ui.dp(40), 0))
        return row
    }

    /** AUTO-APPROVE / PROXY capsules, iOS AccountBadgesView order
     *  and wording; proxy only badges while actually enabled. */
    private fun accountBadges(acc: MuseAccount, onDark: Boolean = false): View {
        val row = ui.row()
        var first = true
        if (acc.autoApprove) {
            row.addView(ui.accountBadge(
                "✓ AUTO-APPROVE · ${acc.autoApproveModeLabel}",
                ui.warn, onDark))
            first = false
        }
        if (acc.proxy?.isActive == true) {
            row.addView(ui.accountBadge("◎ PROXY", ui.indigo, onDark),
                ui.lp(ui.wrap, start = if (first) 0 else 6))
            first = false
        }
        if (acc.timeZoneEnabled) {
            row.addView(ui.accountBadge("🕒 ${acc.timeZoneBadgeText}", ui.green, onDark),
                ui.lp(ui.wrap, start = if (first) 0 else 6))
        }
        return row
    }

    // ---- Dashboard ----

    /** The two quota lines, iOS QuotaTwoLinesView + QuotaMeter:
     *  label + "% left" (subheadline semibold/bold), bar, detail
     *  caption; bar and detail are always present (empty track /
     *  blank caption when unknown) so the height never changes
     *  when quota loads. Never merged into one number. */
    private fun quotaRows(acc: MuseAccount): View {
        val snap = store.quota[acc.id]
        val col = ui.column()
        fun addRow(label: String, labelIsUserText: Boolean, value: String?,
                   sub: String?, remaining: Int?, first: Boolean) {
            if (!first) col.addView(ui.spacer(12))
            val r = ui.row()
            r.addView(ui.label(label, 15f, ui.text, semibold = true,
                translate = !labelIsUserText).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(0, weight = 1f))
            when {
                remaining != null -> r.addView(
                    ui.label("$remaining% left", 15f, ui.quotaColor(remaining), true),
                    ui.lp(ui.wrap, start = 8))
                !value.isNullOrEmpty() -> r.addView(
                    ui.label(value, 15f, ui.text, semibold = true, translate = false),
                    ui.lp(ui.wrap, start = 8))
            }
            col.addView(r)
            col.addView(ui.spacer(6))
            col.addView(ui.quotaBar(remaining ?: 0))
            val detail = listOfNotNull(
                if (remaining != null) value?.takeIf { it.isNotBlank() } else null,
                sub?.takeIf { it.isNotBlank() }
            ).joinToString(" \u00b7 ")
            col.addView(ui.spacer(6))
            col.addView(ui.mutedLabel(detail.ifEmpty { " " }, 12f, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        if (snap == null) {
            val lastOpened = acc.lastOpenedAt?.let {
                " \u00b7 last opened " + ui.relativeTime(it)
            } ?: ""
            addRow("Free plan", false, "\u2014",
                L10n.tr("Open to check quota" + lastOpened), null, first = true)
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
            return col
        }
        addRow(snap.planLabel, true, snap.planValue, snap.planSubtext,
            snap.planRemainingPercent, first = true)
        if (snap.extraLabel == null && snap.extraValue == null &&
            snap.extraRemainingPercent == null
        ) {
            // Placeholder meter, exactly as tall as a loaded one.
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
        } else {
            addRow(snap.extraLabel ?: "Additional tokens", snap.extraLabel != null,
                snap.extraValue, snap.extraSubtext, snap.extraRemainingPercent,
                first = false)
        }
        col.addView(ui.spacer(12))
        col.addView(ui.mutedLabel(
            "\u25f7 " + (if (webViews.quota.isRefreshing(acc.id)) "Refreshing\u2026 \u00b7 " else "") +
                "Checked " + ui.relativeTime(snap.checkedAt), 12f
        ))
        return col
    }

    // ---- Bottom tab bar: Akun · Monitor · + · Sesi · Pengaturan ----

    /** iOS tab bar: five equal items, SF-symbol-sized glyph over a
     *  10pt label, selected item in accent on a soft accent pill
     *  (the iOS glass selection), the rest secondary. The centre
     *  item is plus.circle.fill + "Add account" like iOS, never a
     *  selected state — it opens the add-account screen. Glyphs
     *  stand in for SF Symbols (person.2 / gauge / plus.circle /
     *  person.3 / gearshape); the glass material cannot match. */
    private fun bottomTabBar(current: Screen): View {
        val wrap = ui.column()
        wrap.addView(ui.hairline(ui.line))
        val bar = ui.row()
        bar.setBackgroundColor(ui.card)
        bar.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(6))
        fun tab(glyph: String, label: String, target: Screen?, glyphSize: Float = 22f) {
            val selected = target != null && current == target
            val item = ui.column()
            item.gravity = Gravity.CENTER_HORIZONTAL
            item.setPadding(ui.dp(2), ui.dp(5), ui.dp(2), ui.dp(5))
            if (selected) {
                item.background = ui.rounded(
                    Color.argb(31, Color.red(ui.accent), Color.green(ui.accent),
                        Color.blue(ui.accent)), 100)
            }
            val color = if (selected) ui.accent else ui.muted
            val icon = ui.label(glyph, glyphSize, color, translate = false)
            icon.gravity = Gravity.CENTER
            if (glyph == "+") {
                // plus.circle: ring drawn, not a glyph that may
                // be missing from the device font.
                icon.textSize = 20f
                icon.layoutParams = LinearLayout.LayoutParams(ui.dp(26), ui.dp(26))
                icon.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(ui.dp(2), color)
                }
            }
            val text = ui.label(label, 10f, color, semibold = selected)
            text.gravity = Gravity.CENTER
            text.maxLines = 1
            text.ellipsize = android.text.TextUtils.TruncateAt.END
            item.addView(icon)
            item.addView(text, ui.lp(ui.match, top = 2))
            item.isClickable = true
            item.contentDescription = L10n.tr(label)
            item.setOnClickListener {
                if (target == null) show(Screen.AddAccount)
                else if (current != target) show(target)
            }
            bar.addView(item, ui.lp(0, weight = 1f, start = 2, end = 2))
        }
        tab("⌂", "Accounts", Screen.Dashboard)
        tab("≋", "Monitor", Screen.Monitor)
        tab("+", "Add account", null, glyphSize = 26f)
        tab("▦", "Sessions", Screen.Groups)
        tab("⚙", "Settings", Screen.Settings)
        wrap.addView(bar)
        return wrap
    }

    /** Status/navigation bars follow the chosen appearance. */
    private fun applyAppearanceToWindow() {
        window.statusBarColor = ui.bg
        window.navigationBarColor = ui.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (ui.dark) 0
            else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }

    private fun setAppearance(mode: String) {
        if (Appearance.mode == mode) return
        Appearance.setMode(this, mode)
        // Fresh palette, same screen: applies immediately, saved in
        // prefs, account WebViews behind the UI untouched.
        ui = Ui(this)
        rootView?.setBackgroundColor(ui.bg)
        applyAppearanceToWindow()
        show(Screen.Settings)
    }

    // ---- Quota two-row renderers (Free plan + Additional tokens,
    // always separate, never merged into one number) ----

    /** White-on-account-colour quota rows for the big card: the
     *  same two QuotaMeters as quotaRows, onDark. Placeholder
     *  wording matches iOS exactly (plan detail is "Open to check
     *  quota", additional detail blank), and every row keeps its
     *  bar + detail line so the card height never changes. */
    private fun quotaRowsOnColor(acc: MuseAccount, darkText: Boolean): View {
        val snap = store.quota[acc.id]
        val col = ui.column()
        val main = if (darkText) Color.BLACK else Color.WHITE
        val sub = if (darkText) Color.argb(153, 60, 60, 67)
            else Color.argb(217, 255, 255, 255)
        fun addRow(label: String, labelIsUserText: Boolean, value: String?,
                   subtext: String?, remaining: Int?, first: Boolean) {
            if (!first) col.addView(ui.spacer(12))
            val r = ui.row()
            r.addView(ui.label(label, 15f, main, semibold = true,
                translate = !labelIsUserText).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(0, weight = 1f))
            val right = when {
                remaining != null -> "$remaining% left"
                !value.isNullOrEmpty() -> value
                else -> "\u2014"
            }
            r.addView(ui.label(right, 15f, main, true,
                translate = remaining != null), ui.lp(ui.wrap, start = 8))
            col.addView(r)
            col.addView(ui.spacer(6))
            col.addView(if (darkText) ui.quotaBar(remaining ?: 0)
                else ui.quotaBarOnColor(remaining ?: 0))
            val detail = listOfNotNull(
                if (remaining != null) value?.takeIf { it.isNotBlank() } else null,
                subtext?.takeIf { it.isNotBlank() }
            ).joinToString(" \u00b7 ")
            col.addView(ui.spacer(6))
            col.addView(ui.label(detail.ifEmpty { " " }, 12f, sub,
                translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        if (snap == null) {
            val lastOpened = acc.lastOpenedAt?.let {
                " \u00b7 last opened " + ui.relativeTime(it)
            } ?: ""
            addRow("Free plan", false, "\u2014",
                L10n.tr("Open to check quota" + lastOpened), null, first = true)
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
            return col
        }
        addRow(snap.planLabel, true, snap.planValue, snap.planSubtext,
            snap.planRemainingPercent, first = true)
        if (snap.extraLabel == null && snap.extraValue == null &&
            snap.extraRemainingPercent == null
        ) {
            addRow("Additional tokens", false, "\u2014", null, null, first = false)
        } else {
            addRow(snap.extraLabel ?: "Additional tokens", snap.extraLabel != null,
                snap.extraValue, snap.extraSubtext, snap.extraRemainingPercent,
                first = false)
        }
        return col
    }

    /** Compact two quota lines for the grid card, iOS
     *  gridQuotaLines: left-aligned, plan label + coloured
     *  "% left" over a 5dp bar, then Additional tokens with
     *  coloured "% left \u00b7 amount" over its own bar. Still two
     *  lines, never combined, never centre-aligned text. */
    private fun gridQuotaLines(acc: MuseAccount): View {
        val snap = store.quota[acc.id]
        val col = ui.column()
        if (snap == null) {
            col.addView(ui.mutedLabel("Open to check quota", 12f))
            return col
        }
        // Plan line.
        val planRow = ui.row()
        planRow.addView(ui.label(snap.planLabel, 12f, ui.text, semibold = true,
            translate = false).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, ui.lp(0, weight = 1f))
        val planRem = snap.planRemainingPercent
        if (planRem != null) {
            planRow.addView(ui.label("$planRem% left", 12f,
                ui.quotaColor(planRem), true), ui.lp(ui.wrap, start = 4))
        } else if (snap.planValue.isNotEmpty()) {
            planRow.addView(ui.label(snap.planValue, 12f, ui.text,
                semibold = true, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(ui.wrap, start = 4))
        }
        col.addView(planRow)
        if (planRem != null) {
            col.addView(ui.spacer(3))
            col.addView(ui.quotaBar(planRem, heightDp = 5))
        }
        snap.planSubtext?.takeIf { it.isNotBlank() }?.let { sub ->
            col.addView(ui.spacer(3))
            col.addView(ui.mutedLabel(sub, 11f, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        col.addView(ui.spacer(8))
        // Additional tokens line.
        col.addView(ui.label(snap.extraLabel ?: "Additional tokens", 12f,
            ui.text, semibold = true,
            translate = snap.extraLabel == null).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val extraRem = snap.extraRemainingPercent
        val extraValue = snap.extraValue?.takeIf { it.isNotBlank() }
        when {
            extraRem != null -> {
                col.addView(ui.spacer(3))
                col.addView(ui.label(
                    if (extraValue != null) "$extraRem% left \u00b7 $extraValue"
                    else "$extraRem% left",
                    12f, ui.quotaColor(extraRem), true,
                    translate = true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                col.addView(ui.spacer(3))
                col.addView(ui.quotaBar(extraRem, heightDp = 5))
            }
            extraValue != null -> {
                col.addView(ui.spacer(3))
                col.addView(ui.label(extraValue, 12f, ui.text,
                    semibold = true, translate = false).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            else -> {
                col.addView(ui.spacer(3))
                col.addView(ui.mutedLabel("\u2014", 12f, translate = false))
            }
        }
        return col
    }

    // ---- Tab Akun ----

    private fun dashboardScreen(): View {
        val col = ui.column()
        val n = store.accounts.size
        val loggedIn = store.accounts.count { it.cookies.isNotEmpty() }

        // Inline nav title, like iOS DashboardView.
        col.addView(tabHeader("Accounts"))

        // Header: 48 logo (radius 12), title3 bold name, green dot +
        // subheadline "Online \u00b7 n accounts" (logged-in count, as
        // iOS), plain refresh icon button. Add account is the
        // centre + tab.
        val head = ui.row()
        // Same brand mark as the Mac/Windows app icon
        // (icons/icon512.png in the repo), not a generic tile.
        // getIdentifier keeps the no-R.* rule of this codebase.
        val brandLogo = ImageView(this).apply {
            val resId = resources.getIdentifier(
                "brand_logo", "drawable", packageName)
            if (resId != 0) setImageResource(resId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ui.rounded(Color.TRANSPARENT, 12)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(ui.dp(48), ui.dp(48))
            contentDescription = "Muse Switcher"
        }
        head.addView(brandLogo)
        val headCol = ui.column()
        headCol.addView(ui.title("Muse Switcher", 20f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val onlineRow = ui.row()
        val onlineDot = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(ui.green)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(8), ui.dp(8))
        }
        onlineRow.addView(onlineDot)
        onlineRow.addView(ui.mutedLabel(
            if (loggedIn == 1) "Online \u00b7 1 account"
            else "Online \u00b7 $loggedIn accounts", 15f).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, ui.lp(ui.wrap, start = 5))
        headCol.addView(onlineRow, ui.lp(ui.match, top = 1))
        head.addView(headCol, ui.lp(0, weight = 1f, start = 12))
        val refreshing = store.accounts.any { webViews.quota.isRefreshing(it.id) }
        val refreshBtn = ui.iconButton(
            if (refreshing) "\u2026" else "\u21bb", glyphSize = 20f
        ) { refreshLiveQuota() }
        refreshBtn.contentDescription = L10n.tr("Refresh quota")
        if (refreshing) { refreshBtn.isEnabled = false; refreshBtn.alpha = 0.6f }
        head.addView(refreshBtn)
        col.addView(head)
        col.addView(ui.spacer(16))

        if (store.accounts.isEmpty()) {
            val empty = ui.column()
            empty.gravity = Gravity.CENTER_HORIZONTAL
            empty.addView(ui.gradientTile("\ud83d\udc65", 84, 34f, 42))
            empty.addView(ui.spacer(16))
            empty.addView(ui.label("No accounts yet", 22f, ui.text, true))
            empty.addView(ui.spacer(6))
            val desc = ui.mutedLabel(
                "Add your first Muse account and switch between accounts without logging in again. " +
                    "Each one keeps its own isolated session, with the real desktop muse.ai.", 15f)
            desc.gravity = Gravity.CENTER
            empty.addView(desc)
            empty.addView(ui.spacer(16))
            empty.addView(ui.button("+ Add account", primary = true) {
                show(Screen.AddAccount)
            }, ui.lp(ui.match))
            empty.addView(ui.spacer(8))
            empty.addView(ui.textButton("Import a backup instead") { pickImportFile() })
            val emptyCard = ui.cardView(empty)
            emptyCard.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24))
            col.addView(ui.spacer(8))
            col.addView(emptyCard)
            val page = ui.column(col)
            page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
            return ui.scroll(page)
        }

        // Chips: All / Active (no counts, iOS) + Manage on the right.
        val chipRow = ui.row()
        chipRow.addView(ui.chip("All", !accountFilterActiveOnly) {
            if (accountFilterActiveOnly) {
                accountFilterActiveOnly = false; show(Screen.Dashboard)
            }
        }, ui.lp(ui.wrap, end = 8))
        chipRow.addView(ui.chip("Active", accountFilterActiveOnly) {
            if (!accountFilterActiveOnly) {
                accountFilterActiveOnly = true; show(Screen.Dashboard)
            }
        }, ui.lp(ui.wrap))
        chipRow.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
        chipRow.addView(ui.textButton("Manage") {
            manageReturn = Screen.Dashboard
            manageSelected.clear()
            show(Screen.Manage)
        })
        col.addView(chipRow)
        // Update chip on its own row, iOS green capsule + Later.
        // Tapping still goes to Settings, where Android downloads
        // and installs the .apk (iOS opens the release page).
        updateInfo?.let { info ->
            col.addView(ui.spacer(16))
            val updateRow = ui.row()
            val updateChip = ui.label(
                "⬇ Update v${info.version} available", 15f, Color.WHITE,
                semibold = true)
            updateChip.background = ui.rounded(ui.green, 100)
            updateChip.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9))
            updateChip.maxLines = 1
            updateChip.ellipsize = android.text.TextUtils.TruncateAt.END
            updateChip.isClickable = true
            updateChip.setOnClickListener { show(Screen.Settings) }
            updateRow.addView(updateChip, ui.lp(ui.wrap, end = 10))
            updateRow.addView(ui.textButton("Later") { dismissUpdate(info) })
            col.addView(updateRow)
        }
        col.addView(ui.spacer(16))

        val visible = store.accounts.filter {
            !accountFilterActiveOnly || it.cookies.isNotEmpty()
        }
        dashboardWidthDp = resources.configuration.screenWidthDp

        // Vertical card deck like the reference: ONE front card with
        // the top edges of the next two accounts peeking out above
        // it, swiping UP/DOWN on the card brings the next/previous
        // account to the front (wrapping). Not a horizontal carousel
        // and not just a stacked look — the gesture is the
        // navigation. The deck claims the touch on DOWN
        // (requestDisallowInterceptTouchEvent) so the page ScrollView
        // never scrolls under the card; taps on Open / the card and
        // long-press detail still work because interception only
        // starts after 16dp of mostly-vertical travel.
        var deckAccounts = visible
        var deckIndex = 0
        var deckAnimating = false
        val gridCardViews = mutableListOf<Pair<View, String>>()
        val dotsRow = ui.row()
        val indicator = ui.label("1/${visible.size}", 12f, ui.muted, true, translate = false)
        var deckOffset = 0f
        var indicatorShown = -1
        var indicatorCount = -1
        fun refreshIndicator() {
            val shown = if (deckAccounts.isEmpty()) 0
                else if (deckOffset < -ui.dp(70)) (deckIndex + 1) % deckAccounts.size
                else if (deckOffset > ui.dp(70))
                    (deckIndex - 1 + deckAccounts.size) % deckAccounts.size
                else deckIndex
            // Called per drag frame: do nothing unless the shown
            // index actually changed. Rebuilding the dots every
            // frame was the deck's main jank source.
            if (shown == indicatorShown &&
                deckAccounts.size == indicatorCount) return
            indicatorShown = shown
            indicatorCount = deckAccounts.size
            indicator.text = if (deckAccounts.isEmpty()) "0/0"
                else "${shown + 1}/${deckAccounts.size}"
            if (dotsRow.childCount != deckAccounts.size) {
                dotsRow.removeAllViews()
                deckAccounts.forEach { _ ->
                    val dot = View(this)
                    dot.layoutParams = LinearLayout.LayoutParams(
                        ui.dp(7), ui.dp(7)).apply { marginEnd = ui.dp(5) }
                    dotsRow.addView(dot)
                }
            }
            for (i in 0 until dotsRow.childCount) {
                val dot = dotsRow.getChildAt(i)
                dot.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(if (i == shown) ui.accent
                        else Color.argb(89, Color.red(ui.muted),
                            Color.green(ui.muted), Color.blue(ui.muted)))
                }
            }
        }

        fun buildDeckCard(acc: MuseAccount, deckIdx: Int): View {
            val darkText = ui.isLightColor(acc.colorHex)
            val inner = ui.column()
            // Header row: 52 gradient avatar with white ring, name
            // headline semibold, email subheadline white 85%.
            val top = ui.row()
            val avatarFrame = FrameLayout(this)
            avatarFrame.layoutParams =
                LinearLayout.LayoutParams(ui.dp(52), ui.dp(52))
            avatarFrame.addView(ui.avatar(acc.name, acc.colorHex, 52),
                FrameLayout.LayoutParams(ui.dp(52), ui.dp(52)))
            avatarFrame.addView(View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(ui.dp(2), Color.argb(128, 255, 255, 255))
                }
            }, FrameLayout.LayoutParams(ui.dp(52), ui.dp(52)))
            top.addView(avatarFrame)
            val names = ui.column()
            val nameColor = if (darkText) Color.BLACK else Color.WHITE
            val subColor = if (darkText) Color.argb(153, 60, 60, 67)
                else Color.argb(217, 255, 255, 255)
            names.addView(ui.label(acc.name, 17f, nameColor, semibold = true,
                translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            names.addView(ui.label(
                acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in" else "Not logged in",
                15f, subColor, translate = acc.email == null).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(ui.match, top = 2))
            top.addView(names, ui.lp(0, weight = 1f, start = 12))
            if (webViews.quota.isRefreshing(acc.id)) {
                top.addView(ui.label("\u2026", 17f, nameColor, true,
                    translate = false), ui.lp(ui.wrap, start = 8))
            }
            inner.addView(top)
            inner.addView(ui.spacer(14))
            // Reserved badge row: same height with or without badges.
            val badgeRow = ui.row()
            badgeRow.minimumHeight = ui.dp(24)
            badgeRow.addView(accountBadges(acc, onDark = !darkText))
            inner.addView(badgeRow, ui.lp(ui.match, ui.dp(24)))
            inner.addView(ui.spacer(14))
            // Reserved quota height (iOS 124) so every deck card is
            // exactly as tall before its quota loads as after.
            inner.addView(quotaRowsOnColor(acc, darkText),
                ui.lp(ui.match, ui.dp(124)))
            inner.addView(ui.spacer(14))
            val openRow = ui.row()
            openRow.addView(ui.whitePillButton(
                "Open", textColor = ui.scaledColor(acc.colorHex, 0.75)
            ) { show(Screen.Account(acc.id)) }.apply { tag = "deck-open" })
            openRow.addView(ui.ghostPillButton("Details", darkText = darkText) {
                show(Screen.AccountDetail(acc.id))
            }.apply { tag = "deck-details" }, ui.lp(ui.wrap, start = 10))
            val invitePillText = acc.inviteCode?.takeIf { it.isNotBlank() }?.let {
                val shortCode = it.substringAfterLast('/').take(12)
                "🎁 $shortCode"
            } ?: "🎁 Invite"
            openRow.addView(ui.ghostPillButton(invitePillText, darkText = darkText) {
                showInviteCodeDialog(acc, Screen.Dashboard)
            }.apply { tag = "deck-invite" }, ui.lp(ui.wrap, start = 10))
            inner.addView(openRow)
            val card = ui.colorCard(inner, acc.colorHex) { show(Screen.Account(acc.id)) }
            card.contentDescription = acc.name
            card.setOnLongClickListener { show(Screen.AccountDetail(acc.id)); true }
            return card
        }

        lateinit var deckContainer: FrameLayout
        var deckFront: View? = null
        var deckNext: View? = null
        var deckNext2: View? = null
        var deckPrev: View? = null
        val deckCardHeight = ui.dp(318)
        var deckAnimator: ValueAnimator? = null

        // One offset drives the whole stack: front follows the
        // finger 1:1 going up, previous card follows 1:1 coming
        // from the top going down, behind cards interpolate
        // scale/offset continuously. No jump on release.
        fun applyDeckOffset(dy: Float) {
            deckOffset = dy
            val h = deckCardHeight
            val progress = (abs(dy) / (h * 0.6f)).coerceIn(0f, 1f)
            val up = dy < 0
            deckNext2?.apply {
                val sc = if (up) 0.92f + 0.04f * progress else 0.92f - 0.02f * progress
                scaleX = sc; scaleY = sc
                translationY = if (up) ui.dp(-20) + ui.dp(10) * progress
                    else ui.dp(-20) - ui.dp(6) * progress
                alpha = if (up) 1f else 1f - 0.4f * progress
            }
            deckNext?.apply {
                val sc = if (up) 0.96f + 0.04f * progress else 0.96f - 0.04f * progress
                scaleX = sc; scaleY = sc
                translationY = if (up) ui.dp(-10) + ui.dp(10) * progress
                    else ui.dp(-10) - ui.dp(10) * progress
            }
            deckFront?.apply {
                val sc = if (up) 1f else 1f - 0.04f * progress
                scaleX = sc; scaleY = sc
                translationY = if (up) dy else -ui.dp(10) * progress
            }
            deckPrev?.apply {
                visibility = if (dy > 0) View.VISIBLE else View.GONE
                translationY = dy - h - ui.dp(24)
            }
            refreshIndicator()
        }

        fun showDeck() {
            deckAnimator?.cancel()
            deckContainer.removeAllViews()
            deckFront = null; deckNext = null; deckNext2 = null; deckPrev = null
            if (deckAccounts.isEmpty()) {
                deckContainer.visibility = View.GONE
                deckOffset = 0f
                refreshIndicator()
                return
            }
            deckContainer.visibility = View.VISIBLE
            deckIndex = deckIndex.coerceIn(0, deckAccounts.size - 1)
            val n = deckAccounts.size
            // Every deck card is exactly deckCardHeight tall from
            // the first frame (quota placeholder rows included),
            // so nothing resizes when info loads or cards swap.
            deckContainer.layoutParams =
                (deckContainer.layoutParams ?: FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    deckCardHeight + ui.dp(24))).apply {
                    height = deckCardHeight + ui.dp(24)
                }
            fun addCard(idx: Int): View {
                val card = buildDeckCard(deckAccounts[idx], idx)
                // Flat: elevation shadows re-render on every
                // scale/translate frame of the swipe.
                card.elevation = 0f
                card.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    deckCardHeight
                ).apply { gravity = Gravity.BOTTOM }
                deckContainer.addView(card)
                return card
            }
            if (n > 2) deckNext2 = addCard((deckIndex + 2) % n)
            if (n > 1) deckNext = addCard((deckIndex + 1) % n)
            deckFront = addCard(deckIndex)
            if (n > 1) deckPrev = addCard((deckIndex - 1 + n) % n)
            deckPrev?.visibility = View.GONE
            fun disableTree(v: View) {
                v.isClickable = false; v.isLongClickable = false
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) disableTree(v.getChildAt(i))
                }
            }
            listOfNotNull(deckNext, deckNext2, deckPrev).forEach { disableTree(it) }
            deckOffset = 0f
            indicatorShown = -1
            applyDeckOffset(0f)
            refreshIndicator()
        }

        // After a settle, rotate the existing card views instead
        // of rebuilding all four: building ~40 TextViews in the
        // swap frame dropped frames right at the landing. Only
        // the one card entering the window is built.
        fun rotateDeck(step: Int) {
            val n = deckAccounts.size
            if (n <= 3 || deckFront == null) { showDeck(); return }
            fun disableTree(v: View) {
                v.isClickable = false; v.isLongClickable = false
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) disableTree(v.getChildAt(i))
                }
            }
            fun enableTree(v: View, root: Boolean = true) {
                // Only the card itself and its Open button take
                // taps; other children must not swallow them.
                v.isClickable = root || v.tag == "deck-open" || v.tag == "deck-details"
                v.isLongClickable = root
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) enableTree(v.getChildAt(i), false)
                }
            }
            fun entering(idx: Int): View {
                val card = buildDeckCard(deckAccounts[idx], idx)
                card.elevation = 0f
                card.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    deckCardHeight
                ).apply { gravity = Gravity.BOTTOM }
                deckContainer.addView(card)
                disableTree(card)
                return card
            }
            if (step > 0) {
                deckPrev?.let { deckContainer.removeView(it) }
                deckPrev = deckFront
                deckFront = deckNext
                deckNext = deckNext2
                deckNext2 = entering((deckIndex + 2) % n)
            } else {
                deckNext2?.let { deckContainer.removeView(it) }
                deckNext2 = deckNext
                deckNext = deckFront
                deckFront = deckPrev
                deckPrev = entering((deckIndex - 1 + n) % n)
            }
            listOfNotNull(deckNext2, deckNext, deckFront, deckPrev)
                .forEach { it.bringToFront() }
            listOfNotNull(deckNext, deckNext2, deckPrev)
                .forEach { disableTree(it) }
            deckFront?.let { enableTree(it) }
            deckPrev?.visibility = View.GONE
            deckOffset = 0f
            indicatorShown = -1
            applyDeckOffset(0f)
            refreshIndicator()
        }

        // Animate the drag to completion, then swap the front
        // account with no animation: the card visible at the end
        // IS the new front card.
        fun settleDeck(step: Int) {
            if (deckAccounts.size <= 1 || deckAnimating) return
            deckAnimating = true
            val h = deckCardHeight
            val target = if (step > 0) -(h + ui.dp(24)).toFloat()
                else (h + ui.dp(24)).toFloat()
            deckAnimator = ValueAnimator.ofFloat(deckOffset, target).apply {
                duration = 280
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { applyDeckOffset(it.animatedValue as Float) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        deckAnimating = false
                        deckIndex = (deckIndex + step + deckAccounts.size) %
                            deckAccounts.size
                        rotateDeck(step)
                    }
                })
                start()
            }
        }
        fun advanceDeck(step: Int) {
            if (deckOffset == 0f) settleDeck(step)
        }
        fun springDeckBack() {
            deckAnimator = ValueAnimator.ofFloat(deckOffset, 0f).apply {
                duration = 220
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { applyDeckOffset(it.animatedValue as Float) }
                start()
            }
        }
        deckContainer = object : FrameLayout(this) {
            private var downX = 0f
            private var downY = 0f
            private var claimed = false
            private var tracker: VelocityTracker? = null
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x; downY = ev.y; claimed = false
                        tracker?.recycle()
                        tracker = VelocityTracker.obtain()
                        tracker?.addMovement(ev)
                        // Claim before the page ScrollView can move:
                        // it must never scroll under the deck.
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        tracker?.addMovement(ev)
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (!claimed && abs(dy) > ui.dp(8) && abs(dy) > abs(dx)) {
                            claimed = true
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        parent?.requestDisallowInterceptTouchEvent(false)
                }
                return false
            }
            override fun onTouchEvent(ev: MotionEvent): Boolean {
                tracker?.addMovement(ev)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        if (claimed && !deckAnimating) {
                            applyDeckOffset(ev.y - downY)
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        val dy = ev.y - downY
                        tracker?.computeCurrentVelocity(1000)
                        val vy = tracker?.yVelocity ?: 0f
                        if (claimed && (dy < -ui.dp(70) || vy < -1200f)) {
                            settleDeck(1)
                        } else if (claimed && (dy > ui.dp(70) || vy > 1200f)) {
                            settleDeck(-1)
                        } else if (claimed) {
                            springDeckBack()
                        }
                        claimed = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (claimed) springDeckBack()
                        claimed = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                return true
            }
        }
        deckContainer.clipChildren = true
        deckContainer.clipToPadding = true
        showDeck()
        col.addView(deckContainer)
        if (visible.isEmpty()) {
            col.addView(ui.cardView(ui.mutedLabel(
                "No active accounts yet. Open an account and sign in, or switch to All.", 14f)))
            col.addView(ui.spacer(8))
        }
        col.addView(ui.spacer(16))
        val indRow = ui.row()
        indRow.addView(dotsRow)
        indRow.addView(indicator, ui.lp(ui.wrap, start = 3))
        indRow.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
        // Same navigation as the swipe: down = previous, up = next.
        // iOS chevron capsules, 32x28 on the card surface.
        fun chevron(glyph: String, step: Int): TextView =
            ui.label(glyph, 12f, ui.accent, true, translate = false).apply {
                gravity = Gravity.CENTER
                background = ui.rounded(ui.card, 100, ui.line)
                layoutParams = LinearLayout.LayoutParams(ui.dp(32), ui.dp(28))
                isClickable = true
                setOnClickListener { advanceDeck(step) }
            }
        indRow.addView(chevron("\u2304", -1))
        indRow.addView(chevron("\u2303", 1), ui.lp(ui.wrap, start = 8))
        col.addView(indRow)
        col.addView(ui.spacer(16))

        // Search filters big cards + grid in place (focus/keyboard
        // untouched, same as the old dashboard).
        val noSearchLabel = ui.mutedLabel("", 13f)
        noSearchLabel.gravity = Gravity.CENTER
        val noSearchResults = ui.cardView(noSearchLabel)
        noSearchResults.visibility = View.GONE
        val noSearchSpacer = ui.spacer(16)
        noSearchSpacer.visibility = View.GONE
        val allCardsTitle = ui.title("All cards", 20f)
        val allCardsCount = ui.countPill("${visible.size}")
        fun applyAccountSearch() {
            val query = accountSearchQuery.trim().lowercase()
            deckAccounts = visible.filter { acc ->
                query.isEmpty() ||
                    (acc.name + " " + (acc.email ?: "")).lowercase().contains(query)
            }
            deckIndex = 0
            showDeck()
            val shown = deckAccounts.size
            for ((card, haystack) in gridCardViews) {
                val match = query.isEmpty() || haystack.contains(query)
                card.visibility = if (match) View.VISIBLE else View.GONE
            }
            allCardsCount.text = if (shown == n) "$n" else L10n.tr("$shown of $n")
            if (shown == 0 && query.isNotEmpty()) {
                noSearchLabel.text = L10n.tr(
                    "No accounts match \"${accountSearchQuery.trim()}\". " +
                        "Try a different name or email, or clear the search " +
                        "to see all $n accounts.")
                noSearchResults.visibility = View.VISIBLE
            } else {
                noSearchResults.visibility = View.GONE
            }
            noSearchSpacer.visibility = noSearchResults.visibility
        }
        // iOS searchBar: card surface radius 20, padding 12x10,
        // magnifier, placeholder, clear circle only with text.
        val searchRow = ui.row()
        searchRow.background = ui.rounded(ui.card, 20, ui.line)
        searchRow.elevation = ui.dp(1).toFloat()
        searchRow.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4))
        searchRow.addView(ui.searchIcon())
        val searchInput = ui.input(
            "Search accounts by name or email", accountSearchQuery)
        searchInput.background = null
        searchInput.textSize = 17f
        searchInput.setPadding(ui.dp(8), ui.dp(6), ui.dp(4), ui.dp(6))
        searchInput.imeOptions = EditorInfo.IME_ACTION_SEARCH
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                    as InputMethodManager
                imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
                searchInput.clearFocus()
                true
            } else false
        }
        val clearSearchBtn = ui.label("\u2715", 10f, Color.WHITE, true,
            translate = false).apply {
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(ui.muted)
            }
            layoutParams = LinearLayout.LayoutParams(ui.dp(18), ui.dp(18))
            isClickable = true
            contentDescription = L10n.tr("Clear search")
            setOnClickListener { searchInput.setText("") }
        }
        clearSearchBtn.visibility =
            if (accountSearchQuery.isEmpty()) View.GONE else View.VISIBLE
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                accountSearchQuery = s?.toString() ?: ""
                clearSearchBtn.visibility =
                    if (accountSearchQuery.isEmpty()) View.GONE
                    else View.VISIBLE
                applyAccountSearch()
            }
        })
        searchRow.addView(searchInput, ui.lp(0, weight = 1f))
        searchRow.addView(clearSearchBtn)
        col.addView(searchRow)
        col.addView(ui.spacer(16))
        col.addView(noSearchResults)
        col.addView(noSearchSpacer)

        // All cards grid: two columns like iOS, tap opens,
        // long-press = detail.
        val gridHead = ui.row()
        gridHead.addView(allCardsTitle)
        gridHead.addView(allCardsCount, ui.lp(ui.wrap, start = 8))
        col.addView(gridHead)
        col.addView(ui.spacer(12))
        var gridRow: LinearLayout? = null
        visible.forEachIndexed { index, acc ->
            if (index % 2 == 0) {
                gridRow = ui.row()
                gridRow!!.gravity = Gravity.TOP
                col.addView(gridRow)
                col.addView(ui.spacer(12))
            }
            val cellInner = ui.column()
            val headRow = ui.row()
            headRow.addView(ui.avatarWithStatus(
                acc.name, acc.colorHex, 36, acc.cookies.isNotEmpty()))
            val names = ui.column()
            names.addView(ui.label(acc.name, 15f, ui.text, semibold = true,
                translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            names.addView(ui.mutedLabel(
                acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in"
                else "Not logged in",
                11f, translate = acc.email == null).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(ui.match, top = 1))
            headRow.addView(names, ui.lp(0, weight = 1f, start = 8))
            if (webViews.quota.isRefreshing(acc.id)) {
                headRow.addView(ui.label("\u2026", 15f, ui.muted, true,
                    translate = false), ui.lp(ui.wrap, start = 4))
            }
            cellInner.addView(headRow)
            if (acc.autoApprove || acc.proxy?.isActive == true || acc.timeZoneEnabled) {
                cellInner.addView(ui.spacer(10))
                cellInner.addView(accountBadges(acc))
            }
            cellInner.addView(ui.spacer(10))
            cellInner.addView(gridQuotaLines(acc))
            acc.inviteCode?.takeIf { it.isNotBlank() }?.let { code ->
                cellInner.addView(ui.spacer(6))
                cellInner.addView(ui.label(
                    "🎁 ${code.substringAfterLast('/')}",
                    11f, ui.accent, semibold = true, translate = false
                ).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = ui.rounded(ui.card, 20, ui.line)
                setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14))
                elevation = ui.dp(1).toFloat()
                addView(cellInner)
                isClickable = true
                setOnClickListener { show(Screen.Account(acc.id)) }
                setOnLongClickListener { show(Screen.AccountDetail(acc.id)); true }
                contentDescription = acc.name
            }
            // Height must be WRAP_CONTENT, never MATCH_PARENT: in a
            // wrap-height horizontal LinearLayout, Android defers
            // MATCH_PARENT-height children and sizes them to the
            // tallest non-MATCH_PARENT sibling, so grid cells
            // measured 0 tall and "All cards" rendered as empty
            // space (emulator screenshot 2026-12-17).
            cell.layoutParams = LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index % 2 == 0) marginEnd = ui.dp(12)
            }
            gridRow!!.addView(cell)
            gridCardViews.add(Pair(cell,
                (acc.name + " " + (acc.email ?: "")).lowercase()))
            if (index == visible.size - 1 && index % 2 == 0) {
                // Pad the last row so the cell keeps its half width.
                gridRow!!.addView(ui.spacer(0),
                    LinearLayout.LayoutParams(0, 0, 1f))
            }
        }
        applyAccountSearch()
        refreshIndicator()

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Tab Monitor ----

    private fun monitorScreen(): View {
        val col = ui.column()
        val refreshing = store.accounts.any { webViews.quota.isRefreshing(it.id) }
        val refreshBtn = ui.iconButton(
            if (refreshing) "\u2026" else "\u21bb", glyphSize = 20f
        ) { refreshLiveQuota() }
        refreshBtn.contentDescription = L10n.tr("Refresh quota")
        if (refreshing) { refreshBtn.isEnabled = false; refreshBtn.alpha = 0.6f }
        col.addView(tabHeader("Monitor", refreshBtn))
        col.addView(ui.spacer(16))

        if (store.accounts.isEmpty()) {
            col.addView(ui.cardView(
                ui.label("No accounts yet", 17f, ui.text, semibold = true)))
            col.addView(ui.spacer(16))
        } else {
            // Most quota left hero (iOS mostQuotaCard): bolt circle,
            // caption + name, Open pill, then the two quota lines.
            val best = store.accounts.mapNotNull { acc ->
                store.quota[acc.id]?.planRemainingPercent?.let { acc to it }
            }.maxByOrNull { it.second }
            val heroInner = ui.column()
            val r = ui.row()
            r.addView(ui.ghostCircle("\u26a1", 36, 15f))
            val bestCol = ui.column()
            bestCol.addView(ui.whiteLabel("Most quota left", 12f, alpha = 217, bold = true))
            bestCol.addView(ui.label(best?.first?.name ?: "\u2014", 17f,
                Color.WHITE, semibold = true, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(ui.match, top = 1))
            r.addView(bestCol, ui.lp(0, weight = 1f, start = 12))
            if (best != null) {
                r.addView(ui.whitePillButton("Open", padH = 14, padV = 7) {
                    show(Screen.Account(best.first.id))
                })
            }
            heroInner.addView(r)
            heroInner.addView(ui.spacer(12))
            if (best != null) {
                heroInner.addView(quotaRowsOnColor(best.first, darkText = false))
            } else {
                heroInner.addView(ui.whiteLabel(
                    "Open an account and its quota will show up here.",
                    15f, alpha = 230))
            }
            col.addView(ui.heroCard(heroInner))
            col.addView(ui.spacer(16))
            col.addView(ui.mutedLabel(
                "Sorted by Free plan remaining. Additional tokens are shown separately per account, never merged into one number.", 12f))
            col.addView(ui.spacer(16))

            // Per account: two quota rows, Free plan order.
            val sorted = store.accounts.sortedByDescending {
                store.quota[it.id]?.planRemainingPercent ?: -1
            }
            for (acc in sorted) {
                val inner = ui.column()
                val row = ui.row()
                row.addView(ui.avatarWithStatus(
                    acc.name, acc.colorHex, 44, acc.cookies.isNotEmpty()))
                val names = ui.column()
                names.addView(ui.label(acc.name, 17f, ui.text, semibold = true,
                    translate = false).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                names.addView(ui.mutedLabel(
                    acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in"
                    else "Not logged in",
                    15f, translate = acc.email == null).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, ui.lp(ui.match, top = 2))
                row.addView(names, ui.lp(0, weight = 1f, start = 12))
                row.addView(ui.label(
                    if (webViews.quota.isRefreshing(acc.id)) "\u2026" else "\u203a",
                    15f, ui.muted, true, translate = false),
                    ui.lp(ui.wrap, start = 8))
                inner.addView(row)
                if (acc.autoApprove || acc.proxy?.isActive == true || acc.timeZoneEnabled) {
                    inner.addView(ui.spacer(12))
                    inner.addView(accountBadges(acc))
                }
                inner.addView(ui.spacer(12))
                inner.addView(quotaRows(acc))
                val card = ui.cardView(inner) { show(Screen.Account(acc.id)) }
                card.setOnLongClickListener { show(Screen.AccountDetail(acc.id)); true }
                col.addView(card)
                col.addView(ui.spacer(16))
            }
        }

        // Auto-approve status + background service + log (moved
        // verbatim from the old dashboard card).
        val aaInner = ui.column()
        aaInner.addView(ui.title("Auto-approve status", 20f))
        aaInner.addView(ui.spacer(10))
        aaInner.addView(ui.mutedLabel(
            "${store.accounts.count { it.autoApprove }} of ${store.accounts.size} accounts have auto-approve on", 15f))
        aaInner.addView(ui.spacer(10))
        aaInner.addView(ui.mutedLabel(
            "Off by default, per account (Manage accounts): Filtered clicks one-time “Allow” " +
                "buttons but keeps payment, sending email/messages to people, delete-purpose, " +
                "password/security and “Always allow” cards manual — publish/post/upload/schedule " +
                "content is allowed. Full clicks every standard one-time “Allow”/“Approve” card " +
                "whatever the task, payment/delete/password included; only “Always allow” is never " +
                "clicked. While the app is in front, up to 4 auto-approve accounts are watched in " +
                "hidden pages (rotating every 60 seconds when more are on), so you do not need to " +
                "open each chat. The setting is local to this phone and is not included in cookie backups.", 13f))
        aaInner.addView(ui.spacer(10))
        val bgOn = AutoApproveService.isEnabled(this)
        val aaAccounts = store.accounts.filter { it.autoApprove }
        aaInner.addView(ui.label(
            if (bgOn) "🌙 Background mode ON — approvals keep working with the app closed"
            else "🌙 Background mode OFF", 14f, if (bgOn) ui.warn else ui.text, true))
        aaInner.addView(ui.spacer(4))
        aaInner.addView(ui.mutedLabel(
            "Keeps the pages of auto-approve accounts alive in a foreground service " +
                "(persistent notification, Stop button included), so approvals are clicked " +
                "while you are away — even after closing the app from recents. It loads the " +
                "muse.ai home page and opens the Approvals panel itself. Accounts with an active " +
                "proxy are skipped in background mode (Android proxy is app-wide; their " +
                "page is never fetched direct). Max ${AutoApproveService.MAX_ACCOUNTS} accounts. " +
                "Uses some battery while on.", 13f))
        aaInner.addView(ui.spacer(8))
        aaInner.addView(ui.button(
            if (bgOn) "Turn off background mode" else "Turn on background mode"
        ) { toggleBackgroundAutoApprove() }, ui.lp(ui.match))
        if (aaAccounts.isEmpty()) {
            aaInner.addView(ui.spacer(6))
            aaInner.addView(ui.mutedLabel(
                "No account has auto-approve on yet — turn it on per account in Manage first.", 13f))
        } else {
            aaInner.addView(ui.spacer(6))
            for (acc in aaAccounts) {
                aaInner.addView(ui.label(
                    "🛡 Auto-approve ${acc.autoApproveModeLabel} — ${acc.name}",
                    13f, ui.warn, true))
                aaInner.addView(ui.spacer(4))
            }
        }
        if (store.autoApproveLog.isEmpty()) {
            aaInner.addView(ui.spacer(8))
            aaInner.addView(ui.mutedLabel("No auto-approvals logged yet.", 13f))
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            for (entry in store.autoApproveLog.takeLast(10).reversed()) {
                aaInner.addView(ui.spacer(8))
                aaInner.addView(ui.label(
                    "🛡 ${entry.accountName} · “${entry.label}” · ${fmt.format(Date(entry.at))}",
                    13f, ui.text, translate = false))
            }
        }
        col.addView(ui.cardView(aaInner))

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Detail akun (long-press grid / big card) ----

    private fun accountDetailScreen(id: String): View {
        val acc = store.account(id) ?: return dashboardScreen()
        val col = ui.column()
        col.addView(header("Account detail") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))
        val detailHead = ui.column()
        val r = ui.row()
        r.addView(ui.avatarWithStatus(
            acc.name, acc.colorHex, 60, acc.cookies.isNotEmpty()))
        val names = ui.column()
        names.addView(ui.label(acc.name, 20f, ui.text, true, translate = false).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        names.addView(ui.mutedLabel(
            acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in" else "Not logged in",
            15f, translate = acc.email == null).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, ui.lp(ui.match, top = 2))
        names.addView(ui.mutedLabel(
            acc.lastOpenedAt?.let { "Last opened " + ui.relativeTime(it) }
                ?: "Never opened on this phone", 12f),
            ui.lp(ui.match, top = 2))
        r.addView(names, ui.lp(0, weight = 1f, start = 14))
        detailHead.addView(r)
        if (acc.autoApprove || acc.proxy?.isActive == true || acc.timeZoneEnabled) {
            detailHead.addView(ui.spacer(12))
            detailHead.addView(accountBadges(acc))
        }
        acc.proxy?.let { proxy ->
            detailHead.addView(ui.spacer(10))
            detailHead.addView(ui.badge(proxy.badgeText, proxy.enabled),
                ui.lp(ui.wrap))
        }
        col.addView(ui.cardView(detailHead))
        col.addView(ui.spacer(16))
        col.addView(ui.cardView(quotaRows(acc)))
        col.addView(ui.spacer(16))
        col.addView(ui.button("Open account", primary = true) {
            show(Screen.Account(acc.id))
        }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        col.addView(ui.button(
            if (acc.autoApprove) "Auto-approve ${acc.autoApproveModeLabel} — change…"
            else "Turn on auto-approve…"
        ) { toggleAutoApprove(acc, Screen.AccountDetail(acc.id)) }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        col.addView(ui.button("Proxy") {
            proxyReturn = Screen.AccountDetail(acc.id)
            show(Screen.Proxy(acc.id))
        }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        col.addView(ui.button(
            if (acc.timeZoneEnabled) "Time zone: ${acc.timeZone} (ON)"
            else "Time zone: System default (OFF)"
        ) { showTimeZoneDialog(acc, Screen.AccountDetail(acc.id)) }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        col.addView(ui.button(
            acc.inviteCode?.takeIf { it.isNotBlank() }?.let { "🎁 Invite code: $it" }
                ?: "🎁 Invite code: Belum diisi"
        ) { showInviteCodeDialog(acc, Screen.AccountDetail(acc.id)) }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        col.addView(ui.button("Manage accounts") {
            manageReturn = Screen.AccountDetail(acc.id)
            manageSelected.clear()
            show(Screen.Manage)
        }, ui.lp(ui.match))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Tab Pengaturan ----

    private fun settingsScreen(): View {
        val col = ui.column()
        col.addView(tabHeader("Settings"))
        col.addView(ui.spacer(16))
        col.addView(ui.mutedLabel("Muse Switcher v${currentVersion ?: ""} · Android", 12f))
        col.addView(ui.spacer(16))

        updateInfo?.let { info ->
            col.addView(updateBanner(info))
            col.addView(ui.spacer(16))
        }

        col.addView(languageCard())
        col.addView(ui.spacer(16))
        col.addView(appearanceCard())
        col.addView(ui.spacer(16))

        col.addView(ui.label("Updates", 17f, ui.text, semibold = true))
        col.addView(ui.spacer(8))
        col.addView(updateCheckCard())
        col.addView(ui.spacer(16))

        // Encrypted backup (.musebackup, desktop format).
        val encInner = ui.column()
        encInner.addView(ui.label("Encrypted backup", 17f, ui.text, semibold = true))
        encInner.addView(ui.spacer(4))
        encInner.addView(ui.mutedLabel(
            "Password-protected backup, same format as Mac/Windows. Auto-approve and proxy settings stay on this phone and are not included.", 13f))
        encInner.addView(ui.spacer(10))
        val encRow = ui.row()
        encRow.addView(ui.button("Export .musebackup…", primary = true) {
            exportEncryptedDialog()
        }, ui.lp(0, weight = 1f, end = 8))
        encRow.addView(ui.button("Import .musebackup…") { pickImportFile() },
            ui.lp(0, weight = 1f))
        encInner.addView(encRow)
        col.addView(ui.cardView(encInner))
        col.addView(ui.spacer(16))

        // Plain JSON backup (existing format, kept as its own choice).
        val plainInner = ui.column()
        plainInner.addView(ui.label("Backup cookies (JSON)", 17f, ui.text, semibold = true))
        plainInner.addView(ui.spacer(4))
        plainInner.addView(ui.mutedLabel(
            "Plain, unprotected backup. Treat the file like a password.", 13f))
        plainInner.addView(ui.spacer(10))
        val plainRow = ui.row()
        plainRow.addView(ui.button("Export all") { exportBackup() },
            ui.lp(0, weight = 1f, end = 8))
        plainRow.addView(ui.button("Import file…") { pickImportFile() },
            ui.lp(0, weight = 1f))
        plainInner.addView(plainRow)
        col.addView(ui.cardView(plainInner))
        col.addView(ui.spacer(16))

        // Kelola akun.
        val manageInner = ui.column()
        val manageRow = ui.row()
        val manageCol = ui.column()
        manageCol.addView(ui.label("Manage accounts", 17f, ui.text, semibold = true))
        manageCol.addView(ui.mutedLabel("Sort, select, delete accounts", 13f))
        manageRow.addView(manageCol, ui.lp(0, weight = 1f))
        manageRow.addView(ui.label("›", 22f, ui.muted))
        manageInner.addView(manageRow)
        col.addView(ui.cardView(manageInner) {
            manageReturn = Screen.Settings
            manageSelected.clear()
            show(Screen.Manage)
        })
        col.addView(ui.spacer(16))

        // Tentang & lisensi.
        val aboutInner = ui.column()
        aboutInner.addView(ui.label("About & licence", 17f, ui.text, semibold = true))
        aboutInner.addView(ui.spacer(4))
        aboutInner.addView(ui.mutedLabel(
            "Open-source fork · MIT · upstream credited", 13f))
        aboutInner.addView(ui.spacer(8))
        aboutInner.addView(ui.mutedLabel(
            "Muse Switcher is an open-source fork of lucaisgrowing/muse-switcher (MIT licence, original copyright kept). This fork adds per-account proxy, auto-approve modes, Bahasa Indonesia, and the Android/iOS apps.", 13f))
        aboutInner.addView(ui.spacer(10))
        aboutInner.addView(ui.button("Open GitHub repository") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/fallahibagaskara/muse-switcher")))
            } catch (e: Exception) { toast("No browser found on this device.") }
        }, ui.lp(ui.match))
        col.addView(ui.cardView(aboutInner))

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun appearanceCard(): View {
        val inner = ui.column()
        inner.addView(ui.label("Appearance", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "Follow the phone's light/dark setting, or force one. Applies immediately and is saved on this phone.", 13f))
        inner.addView(ui.spacer(10))
        val row = ui.row()
        row.addView(ui.chip("Light", Appearance.mode == "light") {
            setAppearance("light")
        }, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.chip("Dark", Appearance.mode == "dark") {
            setAppearance("dark")
        }, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.chip("System", Appearance.mode == "system") {
            setAppearance("system")
        }, ui.lp(0, weight = 1f))
        inner.addView(row)
        // Preview like iOS appearanceSection: 36 avatar + name,
        // then the two quota lines on the neutral surface.
        val previewAcc = store.accounts.firstOrNull()
        if (previewAcc != null) {
            inner.addView(ui.spacer(14))
            val previewHead = ui.row()
            previewHead.addView(ui.avatarWithStatus(
                previewAcc.name, previewAcc.colorHex, 36,
                previewAcc.cookies.isNotEmpty()))
            previewHead.addView(ui.label(previewAcc.name, 15f, ui.text,
                semibold = true, translate = false).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, ui.lp(0, weight = 1f, start = 10))
            inner.addView(previewHead)
            inner.addView(ui.spacer(10))
            inner.addView(quotaRows(previewAcc))
        }
        return ui.cardView(inner)
    }

    // ---- Encrypted backup dialogs (.musebackup) ----

    private fun exportEncryptedDialog() {
        if (store.accounts.isEmpty()) { toast("No accounts to export yet."); return }
        val password = ui.passwordInput("Backup password")
        val confirmPw = ui.passwordInput("Repeat password")
        val includeGroups = ui.check("Include group chats", true)
        val box = ui.column(
            ui.mutedLabel(
                "Password-protected backup, same format as Mac/Windows. Auto-approve and proxy settings stay on this phone and are not included.", 13f),
            ui.spacer(10), password, ui.spacer(10), confirmPw,
            ui.spacer(6), includeGroups)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Export encrypted backup"))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Export .musebackup…")) { _, _ ->
                val pass = password.text.toString()
                if (pass != confirmPw.text.toString()) {
                    toast("Passwords do not match.")
                    return@setPositiveButton
                }
                exportEncryptedBackup(pass, includeGroups.isChecked)
            }.show()
    }

    private fun exportEncryptedBackup(password: String, includeGroups: Boolean) {
        var live = 0
        for (acc in store.accounts) if (webViews.syncMirror(acc.id)) live++
        toast("Working…")
        scope.launch {
            try {
                val payload = EncryptedBackup.buildPayload(store, includeGroups)
                // PBKDF2 150k off the main thread.
                val text = withContext(Dispatchers.Default) {
                    EncryptedBackup.encrypt(payload, password)
                }
                pendingExport = text
                pendingExportName = "muse-switcher-backup.musebackup"
                pendingExportMime = "application/octet-stream"
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = pendingExportMime
                    putExtra(Intent.EXTRA_TITLE, pendingExportName)
                }
                if (live > 0) toast("Read live cookies for $live account(s).")
                try { startActivityForResult(intent, REQ_EXPORT_FILE) }
                catch (e: Exception) { toast("No file picker on this device.") }
            } catch (e: EncryptedBackup.BackupException) {
                alert("Encrypted backup", e.message ?: "Backup file data is corrupted")
            }
        }
    }

    private fun importEncryptedDialog(text: String) {
        val password = ui.passwordInput("Backup password")
        val box = ui.column(
            ui.mutedLabel(
                "Enter the backup password. Accounts already on this phone (same name or email) are skipped; auto-approve and proxy stay as set on this phone.", 13f),
            ui.spacer(10), password)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Import encrypted backup"))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Import")) { _, _ ->
                importEncryptedBackup(text, password.text.toString())
            }.show()
    }

    private fun importEncryptedBackup(text: String, password: String) {
        toast("Working…")
        scope.launch {
            try {
                val payload = withContext(Dispatchers.Default) {
                    EncryptedBackup.decrypt(text, password)
                }
                val result = EncryptedBackup.mergePayload(store, payload)
                store.saveAccounts(); store.saveGroups(); store.saveQuota()
                var accepted = 0; var expired = 0; var rejected = 0
                for (acc in result.added + result.updated) {
                    if (acc.cookies.isEmpty()) continue
                    val r = webViews.importCookies(acc.id, acc.cookies)
                    accepted += r.accepted; expired += r.expired.size
                    rejected += r.rejected.size
                }
                alert("Backup imported",
                    "${result.added.size} account(s) added, ${result.updated.size} updated, " +
                        "${result.skipped} duplicate(s) skipped, ${result.groupsAdded} group(s) added. " +
                        "$accepted cookies accepted, $expired already expired, $rejected rejected by WebView.")
                show(Screen.Dashboard)
            } catch (e: EncryptedBackup.BackupException) {
                alert("Encrypted backup", e.message ?: "Backup file data is corrupted")
            }
        }
    }

    // ---- Language (English / Bahasa Indonesia, L10n in Ui.kt) ----

    private fun languageCard(): View {
        val inner = ui.column()
        inner.addView(ui.label("Language", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "App language. Applies immediately, no restart needed.", 13f))
        inner.addView(ui.spacer(10))
        val row = ui.row()
        row.addView(ui.chip("English", !L10n.isIndonesian) {
            setAppLanguage("en")
        }, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.chip("Bahasa Indonesia", L10n.isIndonesian) {
            setAppLanguage("id")
        }, ui.lp(0, weight = 1f))
        inner.addView(row)
        return ui.cardView(inner)
    }

    private fun setAppLanguage(lang: String) {
        if (L10n.language == lang) return
        L10n.setLanguage(this, lang)
        // A result line worded in the previous language would linger.
        updateCheckMessage = null
        // Rebuild the current screen in place: no process restart,
        // and the account WebViews behind the UI are not touched.
        show(screen)
        toast(if (lang == "id") "Language set to Bahasa Indonesia"
            else "Language set to English")
    }

    // ---- Update check banner, download, install (UpdateCheck.kt) ----

    private fun updateBanner(info: UpdateInfo): View {
        val inner = ui.column()
        inner.addView(ui.label("Update v${info.version} available", 17f, ui.text, semibold = true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "You have v${currentVersion ?: "?"}." +
                if (info.apkUrl != null) {
                    " Tap Update to download the Android .apk from GitHub Releases " +
                        "and install it over this copy \u2014 your accounts stay on this phone."
                } else {
                    " No .apk was found in that release, so Update opens the release page instead."
                }, 13f))
        inner.addView(ui.spacer(10))
        val row = ui.row()
        val updateButton = ui.button(
            if (updateDownloading) "Downloading\u2026" else "Update",
            primary = true
        ) { startUpdate(info) }
        if (updateDownloading) {
            updateButton.isEnabled = false
            updateButton.alpha = 0.6f
        }
        row.addView(updateButton, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.button("Later") { dismissUpdate(info) }, ui.lp(0, weight = 1f))
        inner.addView(row)
        return ui.cardView(inner)
    }

    /** Once-a-day check; redraws the dashboard only if the banner changed. */
    private fun maybeCheckForUpdate() {
        scope.launch {
            val before = updateInfo
            UpdateCheck.checkIfDue(this@MainActivity)
            val after = UpdateCheck.cachedInfo(this@MainActivity)
            // cachedInfo hides a dismissed version; a banner the
            // user resurfaced with a manual check stays until they
            // dismiss it again or a different version takes over.
            val override = manualUpdateOverride
            if (after == null && override != null &&
                before?.version == override &&
                UpdateCheck.isNewer(override, currentVersion)
            ) {
                return@launch
            }
            if (after?.version != override) manualUpdateOverride = null
            updateInfo = after
            if (after != before &&
                (screen == Screen.Dashboard || screen == Screen.Settings)) show(screen)
        }
    }

    /**
     * Settings "Check for updates" card: installed version, the
     * button, and the last manual result. The button/status views
     * are kept in fields so a check can update them in place —
     * rebuilding the whole screen would reset the scroll
     * position and take this row (and its result) off screen.
     */
    private fun updateCheckCard(): View {
        // Compact single row: tile, title + installed version, and
        // the check button beside them (full width, so the button
        // text never squeezes the labels off the card). The result
        // line appears under the row only when there is one.
        val inner = ui.column()
        val row = ui.row()
        row.addView(ui.colorTile("↻", "#34C759", 36, 18f, 9))
        val textCol = ui.column()
        textCol.addView(ui.label("Check for updates", 15f, ui.text, true))
        textCol.addView(ui.mutedLabel(
            "Installed version v${currentVersion ?: "?"}", 12f))
        row.addView(textCol, ui.lp(0, weight = 1f, start = 12))
        val button = ui.button(
            if (updateChecking) "Checking…" else "Check"
        ) { manualCheckForUpdate() }
        if (updateChecking) {
            button.isEnabled = false
            button.alpha = 0.6f
        }
        updateCheckButton = button
        row.addView(button, ui.lp(ui.wrap, start = 12))
        inner.addView(row)
        val status = ui.mutedLabel(updateCheckMessage ?: "", 13f)
        status.visibility =
            if (updateCheckMessage.isNullOrEmpty()) View.GONE else View.VISIBLE
        updateCheckStatus = status
        inner.addView(status, ui.lp(ui.match, top = 8))
        return ui.cardView(inner)
    }

    /** Refreshes the check row in place (no dashboard rebuild). */
    private fun refreshUpdateCheckRow() {
        updateCheckButton?.let { button ->
            button.text = L10n.tr(if (updateChecking) "Checking…" else "Check")
            button.isEnabled = !updateChecking
            button.alpha = if (updateChecking) 0.6f else 1f
        }
        updateCheckStatus?.let { status ->
            status.text = L10n.tr(updateCheckMessage ?: "")
            status.visibility =
                if (updateCheckMessage.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    /**
     * Manual check: bypasses the once-a-day throttle (same public
     * GitHub endpoint, no token/cookies/account proxy — see
     * UpdateCheck). A newer release shows the existing banner at
     * the top of the dashboard, including a version previously
     * dismissed with Later; its Update button follows the existing
     * download/install flow. Up-to-date and failure are reported
     * on the row itself (and by toast if the user navigated away
     * while the check ran).
     */
    private fun manualCheckForUpdate() {
        if (updateChecking) return
        updateChecking = true
        updateCheckMessage = null
        refreshUpdateCheckRow()
        scope.launch {
            try {
                when (val result = UpdateCheck.checkNow(this@MainActivity)) {
                    is UpdateCheck.ManualResult.UpdateAvailable -> {
                        updateInfo = result.info
                        manualUpdateOverride = result.info.version
                        updateCheckMessage =
                            "Update v${result.info.version} available — see the Accounts tab."
                        toast("Update v${result.info.version} available")
                        // Banner is on this Settings screen; the chip
                        // appears on the Akun tab. Rebuild either.
                        if (screen == Screen.Settings || screen == Screen.Dashboard) {
                            show(screen)
                        }
                    }
                    UpdateCheck.ManualResult.UpToDate -> {
                        updateInfo = null
                        manualUpdateOverride = null
                        updateCheckMessage =
                            "You're on the latest version (v${currentVersion ?: "?"})"
                        if (screen != Screen.Settings) toast(updateCheckMessage!!)
                    }
                    UpdateCheck.ManualResult.Failed -> {
                        updateCheckMessage =
                            "Couldn't check for updates. Check your connection and try again."
                        if (screen != Screen.Settings) toast(updateCheckMessage!!)
                    }
                    UpdateCheck.ManualResult.Busy -> {
                        updateCheckMessage =
                            "A check is already in progress — try again in a moment."
                    }
                }
            } finally {
                updateChecking = false
                if (screen == Screen.Settings) refreshUpdateCheckRow()
            }
        }
    }

    private fun dismissUpdate(info: UpdateInfo) {
        // Later also stops an in-flight update download: dismissing
        // the version and then being offered its installer anyway
        // would contradict the tap.
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            try {
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager)
                    .remove(pendingId)
            } catch (e: Exception) { }
            UpdateCheck.clearPendingDownload(this)
        }
        updateDownloading = false
        UpdateCheck.dismiss(this, info.version)
        if (manualUpdateOverride == info.version) manualUpdateOverride = null
        if (updateInfo?.version == info.version) updateInfo = null
        toast("Update v${info.version} hidden. The next version will show again.")
        if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
    }

    private fun canInstallPackages(): Boolean =
        packageManager.canRequestPackageInstalls()

    private fun startUpdate(info: UpdateInfo) {
        // A download from an earlier tap (or a previous process) may
        // already be running or finished: reuse it, never queue the
        // same .apk twice.
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            when (downloadStatus(pendingId)) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    tryInstallDownloaded(pendingId, info)
                    return
                }
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PAUSED -> {
                    updateDownloading = true
                    toast("Update v${info.version} is already downloading\u2026")
                    if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
                    return
                }
                else -> {
                    UpdateCheck.clearPendingDownload(this)
                    updateDownloading = false
                }
            }
        }
        if (info.apkUrl == null) {
            openReleasePage(info)
            return
        }
        // Ask for the install permission before downloading, so the
        // user is not left holding an .apk Android will not install.
        // It is checked again at install time in case it was revoked
        // while the download ran.
        if (!canInstallPackages()) {
            requestInstallPermission(info, afterDownload = false)
            return
        }
        startUpdateDownload(info)
    }

    /**
     * Android 8+ "install unknown apps" is per app: send the user to
     * this app's setting and continue automatically on return
     * (handleUpdateResume) once it is granted.
     */
    private fun requestInstallPermission(info: UpdateInfo, afterDownload: Boolean) {
        confirm(
            "Allow installing updates?",
            "Android asks once per app before it may install an update. " +
                "On the next screen, allow Muse Switcher to install unknown apps, " +
                "then come back \u2014 the update continues from here. " +
                "Your accounts are not touched.",
            "Open setting"
        ) {
            awaitingInstallPermission = true
            updateAfterPermission = if (afterDownload) null else info
            try {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                awaitingInstallPermission = false
                updateAfterPermission = null
                toast("Could not open that setting \u2014 opening the release page instead.")
                openReleasePage(info)
            }
        }
    }

    private fun startUpdateDownload(info: UpdateInfo) {
        val url = info.apkUrl
        if (url == null) {
            openReleasePage(info)
            return
        }
        registerUpdateReceiver()
        try {
            val fileName = info.apkName ?: "MuseSwitcher-${info.version}.apk"
            // DownloadManager is a system process fetching direct: it
            // does not use the WebView ProxyController account proxy,
            // and no account cookies are attached \u2014 this is a
            // public GitHub asset. Same public Downloads destination
            // as chat downloads, no storage permission needed.
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setDescription(L10n.tr("Muse Switcher update v${info.version}"))
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName)
                .setMimeType(UpdateCheck.APK_MIME)
            request.addRequestHeader("User-Agent", "MuseSwitcher-Android")
            val manager =
                getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = manager.enqueue(request)
            UpdateCheck.setPendingDownload(this, id, info.version)
            updateDownloading = true
            Log.d(UpdateCheck.TAG,
                "decision=update-download-started version=${info.version}")
            toast("Downloading update v${info.version}\u2026")
            if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
        } catch (e: Exception) {
            updateDownloading = false
            toast("Update download could not start \u2014 opening the release page.")
            openReleasePage(info)
        }
    }

    private fun registerUpdateReceiver() {
        if (updateReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val id = intent?.getLongExtra(
                    DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
                if (id != -1L) handleUpdateDownloadFinished(id)
            }
        }
        updateReceiver = receiver
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // DownloadManager broadcasts from the system process,
                // so the receiver must be exported on Android 13+.
                // A spoofed broadcast gains nothing: the handler only
                // trusts DownloadManager's own status query and the
                // pending id this app recorded.
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            updateReceiverRegistered = true
        } catch (e: Exception) {
            // Registration refused: handleUpdateResume still notices
            // the finished download when the user returns to the app.
            updateReceiver = null
            updateReceiverRegistered = false
        }
    }

    private fun downloadStatus(id: Long): Int? = try {
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor: Cursor? = manager.query(
            DownloadManager.Query().setFilterById(id))
        cursor?.use {
            if (it.moveToFirst()) {
                it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            } else {
                null
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun handleUpdateDownloadFinished(id: Long) {
        if (id != UpdateCheck.pendingDownloadId(this)) return
        if (!activityResumed) {
            // Finished while the user is in another app: do not pop
            // the installer (or a dialog/browser) from the
            // background. The pending id stays recorded and
            // handleUpdateResume offers the installer on return.
            // A failed download is forgotten and the banner's
            // Update button retries; anything still running (only
            // reachable via a spoofed broadcast) is left alone.
            val status = downloadStatus(id)
            if (status == DownloadManager.STATUS_FAILED || status == null) {
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
            } else if (status == DownloadManager.STATUS_SUCCESSFUL) {
                updateDownloading = false
            }
            return
        }
        when (downloadStatus(id)) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                updateDownloading = false
                val info = updateInfo
                if (info != null) {
                    tryInstallDownloaded(id, info)
                } else {
                    // Banner state is gone (dismissed or already
                    // updated): do not offer an installer for it.
                    UpdateCheck.clearPendingDownload(this)
                }
            }
            DownloadManager.STATUS_PENDING,
            DownloadManager.STATUS_RUNNING,
            DownloadManager.STATUS_PAUSED -> updateDownloading = true
            else -> {
                // FAILED, or the download vanished (removed in the
                // Downloads app): fall back to the release page.
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
                toast("Update download failed \u2014 opening the release page.")
                if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
                updateInfo?.let { openReleasePage(it) }
            }
        }
    }

    private fun tryInstallDownloaded(id: Long, info: UpdateInfo) {
        if (!canInstallPackages()) {
            // Keep the pending download: granting the permission and
            // coming back installs this file, no re-download.
            requestInstallPermission(info, afterDownload = true)
            return
        }
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val uri = try {
            manager.getUriForDownloadedFile(id)
        } catch (e: Exception) {
            null
        }
        // Claim before opening anything, so the receiver and the
        // on-resume recovery cannot both open the installer, and so
        // cancelling the installer does not re-offer it on resume.
        if (!UpdateCheck.claimPendingDownload(this, id)) return
        updateDownloading = false
        if (screen == Screen.Dashboard || screen == Screen.Settings) show(screen)
        if (uri == null) {
            toast("Downloaded update could not be opened \u2014 opening the release page.")
            openReleasePage(info)
            return
        }
        try {
            // content:// URI from DownloadManager plus the read grant
            // is what the package installer needs on modern Android;
            // installing over this copy keeps accounts and settings
            // (same applicationId, same release signing key).
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, UpdateCheck.APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Log.d(UpdateCheck.TAG,
                "decision=update-install-opened version=${info.version}")
            startActivity(intent)
        } catch (e: Exception) {
            toast("Could not open the installer \u2014 opening the release page.")
            openReleasePage(info)
        }
    }

    /**
     * Returning to the app: continue an update that was waiting on
     * the install permission, or notice a download that finished
     * while the app was closed (the receiver dies with the process,
     * the pending download id in preferences does not).
     */
    private fun handleUpdateResume() {
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val next = updateAfterPermission
            updateAfterPermission = null
            if (canInstallPackages()) {
                if (next != null) {
                    startUpdateDownload(next)
                    return
                }
                val pendingId = UpdateCheck.pendingDownloadId(this)
                val info = updateInfo
                if (pendingId != -1L && info != null &&
                    downloadStatus(pendingId) == DownloadManager.STATUS_SUCCESSFUL
                ) {
                    tryInstallDownloaded(pendingId, info)
                    return
                }
            } else {
                toast("Install permission not granted yet. Tap Update again when ready.")
                return
            }
        }
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId == -1L) return
        when (downloadStatus(pendingId)) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                updateDownloading = false
                val info = updateInfo
                if (info != null) tryInstallDownloaded(pendingId, info)
                else UpdateCheck.clearPendingDownload(this)
            }
            DownloadManager.STATUS_PENDING,
            DownloadManager.STATUS_RUNNING,
            DownloadManager.STATUS_PAUSED -> {
                registerUpdateReceiver()
                updateDownloading = true
            }
            else -> {
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
            }
        }
    }

    private fun openReleasePage(info: UpdateInfo) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.releaseUrl)))
        } catch (e: Exception) {
            toast("No browser found. Release page: ${info.releaseUrl}")
        }
    }

    private fun toggleBackgroundAutoApprove() {
        if (AutoApproveService.isEnabled(this)) {
            AutoApproveService.stop(this)
            toast("Background auto-approve off.")
            show(Screen.Monitor)
            return
        }
        if (store.accounts.none { it.autoApprove }) {
            toast("Turn on auto-approve for at least one account first (Manage accounts).")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 51)
        }
        AutoApproveService.start(this)
        toast("Background auto-approve on. A persistent notification shows it is running.")
        // Battery optimisation can still kill the service on some phones.
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            confirm(
                "Allow unrestricted battery?",
                "Android may stop background auto-approve to save battery. " +
                    "Allow Muse Switcher to ignore battery optimisation so approvals " +
                    "keep working while you are away?",
                "Open setting"
            ) {
                try {
                    startActivity(Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    toast("Could not open the battery setting on this phone.")
                }
            }
        }
        show(Screen.Monitor)
    }

    private fun refreshLiveQuota() {
        // Only live WebViews, like iOS: the dashboard never opens pages itself.
        val live = webViews.liveIds()
        if (live.isEmpty()) {
            toast("No account page is open yet. Open an account once and its quota fills in.")
            return
        }
        // Android's proxy is app-wide: refreshing an account whose
        // page is not on its own route would fetch its quota through
        // another account's proxy. Skip those honestly instead.
        // Draining the auto-approve log is local-only, so it still
        // runs for every live account, skipped or not.
        var skipped = 0
        for (id in live) {
            webViews.drainAutoApproveLog(id)
            if (webViews.proxyRouteReady(id)) {
                webViews.existing(id)?.let { webViews.quota.refresh(id, it, force = true) }
            } else skipped++
        }
        if (skipped > 0) {
            toast("$skipped account(s) skipped: open the account to refresh its quota " +
                "through its own proxy.")
        }
        if (screen == Screen.Dashboard || screen == Screen.Monitor) show(screen)
    }

    // ---- Account WebView + quick switch ----

    private fun accountScreen(id: String): View {
        val acc = store.account(id) ?: return dashboardScreen()
        acc.lastOpenedAt = System.currentTimeMillis(); store.saveAccounts()
        val view = webViews.webView(acc)
        try { view.onResume() } catch (e: Exception) { }
        (view.parent as? ViewGroup)?.removeView(view)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        bar.addView(ui.button("‹") { show(Screen.Dashboard) }, ui.lp(ui.wrap, end = 8))
        val snap = store.quota[acc.id]
        val pillText = acc.name + (snap?.planRemainingPercent?.let { " · $it%" } ?: "") + "  ▾"
        bar.addView(ui.chip(pillText, true, translate = false) { quickSwitch(acc.id) },
            ui.lp(0, weight = 1f, end = 8))
        bar.addView(ui.button("↻") {
            // Make sure this account's route is the applied one
            // before its page fetches quota through it.
            scope.launch {
                if (webViews.prepareProxyFor(acc)) {
                    webViews.quota.refresh(acc.id, view, force = true)
                }
            }
            toast("Checking quota…")
        }, ui.lp(ui.wrap, end = 8))
        bar.addView(ui.button("⌂") { view.loadUrl(WebViewManager.MUSE_URL) }, ui.lp(ui.wrap))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        // Current host, always visible: a contained sign-in may be on an
        // IdP host inside this view, and the user must see which one.
        val routeText = acc.proxy?.takeIf { it.isActive }?.let {
            " \u00b7 proxy ${it.type.label} ${it.host}:${it.port}"
        } ?: " \u00b7 direct"
        val tzText = acc.timeZone?.takeIf { it.isNotBlank() }?.let { " \u00b7 TZ $it" } ?: ""
        val hostLabel = ui.mutedLabel(
            (view.url?.let { Uri.parse(it).host } ?: "muse.ai") + routeText + tzText, 11f, translate = false)
        hostLabel.setPadding(ui.dp(12), ui.dp(2), ui.dp(12), ui.dp(4))
        hostLabel.setBackgroundColor(ui.card)
        accountHostLabel = hostLabel
        accountHostAccountId = acc.id
        col.addView(hostLabel, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(view, LinearLayout.LayoutParams(ui.match, 0, 1f))
        return col
    }

    private fun quickSwitch(currentId: String) {
        // Dashboard first (iOS switcher parity), then every account.
        // show() swaps the whole screen, so the tapped account really
        // replaces the open one — no navigation stack to fight.
        val names = listOf("Dashboard") + store.accounts.map { acc ->
            val q = store.quota[acc.id]?.planRemainingPercent?.let { " · $it% left" } ?: ""
            (if (acc.id == currentId) "● " else "") + acc.name + q
        }
        AlertDialog.Builder(this).setTitle(L10n.tr("Switch account"))
            .setItems(names.map { L10n.tr(it) }.toTypedArray()) { _, which ->
                if (which == 0) show(Screen.Dashboard)
                else show(Screen.Account(store.accounts[which - 1].id))
            }
            .setNegativeButton(L10n.tr("Cancel"), null).show()
    }

    // ---- Add account ----

    private fun addAccountScreen(): View {
        val nameInput = ui.input("Account name (e.g. Main, Work 2)")
        val emailInput = ui.input("Email (optional, only a label)")
        val proxyInput = ui.input("Proxy (optional) protocol://user:pass@host:port")
        val tzCheck = ui.check("Override time zone (ON/OFF)", false)
        val tzInput = ui.input("Time zone (e.g. Asia/Tokyo)", "Asia/Tokyo")
        val cookieInput = ui.input("Paste cookies…", multiline = true, minLines = 5)

        fun parsedTimeZone(): Pair<Boolean, String?> {
            if (!tzCheck.isChecked) return true to null
            val tz = tzInput.text.toString().trim()
            if (!TimeZoneLogic.isValid(tz)) {
                alert("Time zone not recognised",
                    "Use a valid IANA time zone like Asia/Tokyo, Asia/Singapore, America/New_York, or turn off the toggle.")
                return false to null
            }
            return true to tz
        }

        // Optional dedicated proxy, desktop create-account parity:
        // set it here and even the first sign-in uses it. Returns
        // (settings, password), (null, null) for an empty field, or
        // null after alerting when the text does not parse.
        fun parsedProxy(): Pair<AccountProxySettings?, String?>? {
            val text = proxyInput.text.toString().trim()
            if (text.isEmpty()) return null to null
            val parsed = ProxyLogic.parse(text)
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5) " +
                        "or host:port:user:pass \u2014 or clear the field to use your " +
                        "normal connection. The proxy tutorial shows examples.")
                return null
            }
            return parsed.first to parsed.second
        }
        fun withProxy(acc: MuseAccount, parsed: Pair<AccountProxySettings?, String?>) {
            val settings = parsed.first ?: return
            val password = parsed.second
            if (!password.isNullOrEmpty()) {
                settings.passwordCipher = ProxyPasswordCrypto.encrypt(password)
            }
            acc.proxy = settings
        }

        fun named(): String? {
            val n = nameInput.text.toString().trim()
            if (n.isEmpty()) { toast("Give the account a name first."); return null }
            if (store.accounts.any { it.name.equals(n, true) }) {
                toast("An account with that name already exists."); return null
            }
            return n
        }

        val col = ui.column()
        col.addView(header("Add account") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))
        col.addView(nameInput); col.addView(ui.spacer(10)); col.addView(emailInput)
        col.addView(ui.spacer(10)); col.addView(proxyInput)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Optional dedicated proxy for this account only. Leave empty for your normal " +
                "connection. Never use a free proxy for a logged-in account.", 12f))
        col.addView(ui.spacer(6))
        col.addView(ui.button("How do I get a proxy?") {
            proxyTutorialReturn = Screen.AddAccount
            show(Screen.ProxyTutorial)
        }, ui.lp(ui.match))
        col.addView(ui.spacer(14))
        col.addView(tzCheck)
        col.addView(ui.spacer(6))
        col.addView(tzInput)
        col.addView(ui.spacer(6))
        val tzRow1 = ui.row()
        val tzRow2 = ui.row()
        TimeZoneLogic.presets.forEachIndexed { idx, (iana, label) ->
            val chip = ui.chip(label, false) {
                tzCheck.isChecked = true
                tzInput.setText(iana)
            }
            val targetRow = if (idx < 3) tzRow1 else tzRow2
            val endMargin = if (idx % 3 < 2) 6 else 0
            targetRow.addView(chip, ui.lp(0, weight = 1f, end = endMargin))
        }
        col.addView(tzRow1)
        col.addView(ui.spacer(6))
        col.addView(tzRow2)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "When ON, this account's WebView reports the chosen time zone before muse.ai loads (useful to match your VPN/VPS region).", 12f))
        col.addView(ui.spacer(20))
        col.addView(ui.label("Sign in here", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("After creating the account, muse.ai opens in its own isolated view. Sign in once — your session is saved automatically."))
        col.addView(ui.spacer(10))
        col.addView(ui.button("Create and sign in", primary = true) {
            val n = named() ?: return@button
            val parsed = parsedProxy() ?: return@button
            val (tzOk, tzVal) = parsedTimeZone()
            if (!tzOk) return@button
            val acc = MuseAccount(
                name = n, email = emailInput.text.toString().trim().ifEmpty { null },
                colorHex = accountPalette[store.accounts.size % accountPalette.size],
                timeZone = tzVal
            )
            withProxy(acc, parsed)
            store.accounts.add(acc); store.saveAccounts()
            // The user explicitly asked to sign in: arm auth-flow
            // containment so the login's first hop stays in-app whatever
            // IdP host muse.ai sends it to.
            webViews.armAuthFlow(acc.id)
            show(Screen.Account(acc.id))
        })
        col.addView(ui.spacer(24))
        col.addView(ui.label("Or import cookies", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("JSON array, Netscape cookies.txt, or a raw name=value; header. Cookies are your login — never send them to anyone."))
        col.addView(ui.spacer(10))
        col.addView(cookieInput)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Import cookies", primary = true) {
            val n = named() ?: return@button
            val cookies = CookieLogic.parseCookieInput(cookieInput.text.toString())
            if (cookies.isEmpty()) {
                alert("No cookies found",
                    "That text did not contain cookies in JSON, Netscape, or raw header form. The tutorial shows exactly what to copy.")
                return@button
            }
            val parsed = parsedProxy() ?: return@button
            val (tzOk, tzVal) = parsedTimeZone()
            if (!tzOk) return@button
            createImportedAccount(
                n, emailInput.text.toString().trim().ifEmpty { null }, cookies, parsed, tzVal)
        })
        col.addView(ui.spacer(10))
        val r = ui.row()
        r.addView(ui.button("Choose a file…") { pickImportFile() }, ui.lp(0, weight = 1f, end = 8))
        r.addView(ui.button("How do I get cookies?") { show(Screen.Tutorial) }, ui.lp(0, weight = 1f))
        col.addView(r)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Import a backup file…") { pickImportFile() }, ui.lp(ui.match))
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("A file can be an encrypted .musebackup (Mac/Windows/Android), a plain Muse Switcher backup (all accounts, duplicates skipped), or one account's cookies."))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun createImportedAccount(
        name: String, email: String?, cookies: List<StoredCookie>,
        proxy: Pair<AccountProxySettings?, String?> = null to null,
        timeZone: String? = null
    ) {
        val acc = MuseAccount(
            name = name, email = email,
            colorHex = accountPalette[store.accounts.size % accountPalette.size],
            cookies = cookies.toMutableList(),
            timeZone = timeZone
        )
        proxy.first?.let { settings ->
            if (!proxy.second.isNullOrEmpty()) {
                settings.passwordCipher = ProxyPasswordCrypto.encrypt(proxy.second!!)
            }
            acc.proxy = settings
        }
        store.accounts.add(acc); store.saveAccounts()
        scope.launch {
            val report = webViews.importCookies(acc.id, cookies)
            alert("Account added", report.summary() +
                if (report.accepted == 0) "\n\nNothing usable was imported — the cookies may be expired. Copy fresh ones or sign in here once."
                else "\n\nOpening the account now.")
            if (report.accepted > 0) show(Screen.Account(acc.id)) else show(Screen.Dashboard)
        }
    }

    // ---- Manage: rename, reorder, multi-select delete ----

    private fun manageScreen(): View {
        val col = ui.column()
        col.addView(header("Manage accounts") { show(manageReturn) })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Rename, set a dedicated proxy, move accounts up or down, or tick several and delete them together. Deleting wipes that account's isolated profile on this phone; the Muse account itself is untouched."))
        col.addView(ui.spacer(14))
        val top = ui.row()
        top.addView(ui.button(if (manageSelected.size == store.accounts.size && store.accounts.isNotEmpty()) "Select none" else "Select all") {
            manageSelected = if (manageSelected.size == store.accounts.size) mutableSetOf()
            else store.accounts.map { it.id }.toMutableSet()
            show(Screen.Manage)
        }, ui.lp(0, weight = 1f, end = 8))
        top.addView(ui.button("Delete selected (${manageSelected.size})", dangerBtn = true) {
            if (manageSelected.isEmpty()) { toast("Tick at least one account first."); return@button }
            val names = store.accounts.filter { it.id in manageSelected }.joinToString(", ") { it.name }
            confirm("Delete ${manageSelected.size} account(s)?",
                "$names\n\nTheir saved sessions on this phone are wiped. The Muse accounts and chats themselves stay. This cannot be undone.",
                "Delete") { deleteAccounts(manageSelected.toSet()) }
        }, ui.lp(0, weight = 1f))
        col.addView(top)
        col.addView(ui.spacer(14))

        store.accounts.forEachIndexed { index, acc ->
            val inner = ui.column()
            val r = ui.row()
            val box = ui.check("", acc.id in manageSelected)
            box.setOnCheckedChangeListener { _, checked ->
                if (checked) manageSelected.add(acc.id) else manageSelected.remove(acc.id)
            }
            r.addView(box)
            r.addView(ui.avatar(acc.name, acc.colorHex, 38))
            val nameCol = ui.column()
            nameCol.addView(ui.label("  ${acc.name}", 16f, ui.text, true, translate = false))
            acc.proxy?.let { proxy ->
                nameCol.addView(ui.badge(proxy.badgeText, proxy.enabled), ui.lp(ui.wrap, start = 6, top = 3))
            }
            r.addView(nameCol, ui.lp(0, weight = 1f))
            r.addView(ui.button("↑") { moveAccount(index, -1) }, ui.lp(ui.wrap, end = 6))
            r.addView(ui.button("↓") { moveAccount(index, 1) }, ui.lp(ui.wrap))
            inner.addView(r)
            inner.addView(ui.spacer(8))
            if (acc.autoApprove) {
                inner.addView(ui.spacer(8))
                inner.addView(ui.label(
                    "🛡 Auto-approve ${acc.autoApproveModeLabel}", 13f, ui.warn, true))
            }
            inner.addView(ui.spacer(8))
            inner.addView(ui.button(
                if (acc.autoApprove) "Auto-approve ${acc.autoApproveModeLabel} — change…"
                else "Turn on auto-approve…"
            ) { toggleAutoApprove(acc) }, ui.lp(ui.match))
            inner.addView(ui.spacer(8))
            inner.addView(ui.button(
                if (acc.timeZoneEnabled) "🕒 Time zone: ${acc.timeZone} (ON)"
                else "🕒 Time zone: System default (OFF)"
            ) { showTimeZoneDialog(acc, Screen.Manage) }, ui.lp(ui.match))
            inner.addView(ui.spacer(8))
            inner.addView(ui.button(
                acc.inviteCode?.takeIf { it.isNotBlank() }?.let { "🎁 Invite code: $it" }
                    ?: "🎁 Invite code: Belum diisi"
            ) { showInviteCodeDialog(acc, Screen.Manage) }, ui.lp(ui.match))
            inner.addView(ui.spacer(8))
            val r2 = ui.row()
            r2.addView(ui.button("Rename") { renameAccount(acc) }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Proxy") {
                proxyReturn = Screen.Manage; show(Screen.Proxy(acc.id))
            }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Delete", dangerBtn = true) {
                confirm("Delete ${acc.name}?",
                    "Its saved session on this phone is wiped. The Muse account itself stays.",
                    "Delete") { deleteAccounts(setOf(acc.id)) }
            }, ui.lp(0, weight = 1f))
            inner.addView(r2)
            col.addView(ui.cardView(inner))
            col.addView(ui.spacer(10))
        }
        if (store.accounts.isEmpty()) col.addView(ui.mutedLabel("No accounts yet."))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun toggleAutoApprove(acc: MuseAccount, returnTo: Screen = Screen.Manage) {
        val items = if (acc.autoApprove) {
            arrayOf("Filtered — danger cards stay manual",
                "Full — allow everything", "Turn off")
        } else {
            arrayOf("Filtered — danger cards stay manual",
                "Full — allow everything")
        }
        AlertDialog.Builder(this)
            .setTitle(L10n.tr("Auto-approve for ${acc.name}?"))
            .setMessage(L10n.tr(
                "Filtered: one-time tool “Allow” buttons for this account are clicked " +
                "automatically, including publish/post/upload/schedule content. " +
                "Payment/purchase, sending email or messages to people, cards whose main " +
                "purpose is deleting, password/credential/security changes, “Always allow”, " +
                "and anything ambiguous stay manual.\n\n" +
                "Full: EVERY standard one-time “Allow”/“Approve” card is clicked " +
                "automatically, whatever the task — including payment, deleting and " +
                "password cards. Only “Always allow” (permanent permission) is never " +
                "clicked. Full is dangerous: only choose it for an account where that is " +
                "really what you want. Detection is text-based and cannot be perfect " +
                "in either mode."))
            .setItems(items.map { L10n.tr(it) }.toTypedArray()) { _, which ->
                when {
                    acc.autoApprove && which == 2 -> {
                        acc.autoApprove = false
                        acc.autoApproveFull = false
                        store.saveAccounts()
                        webViews.applyAutoApprove(acc.id, false)
                        toast("Auto-approve off for ${acc.name}. Approvals wait for you again.")
                    }
                    else -> {
                        acc.autoApprove = true
                        acc.autoApproveFull = which == 1
                        store.saveAccounts()
                        webViews.applyAutoApprove(acc.id, true, acc.autoApproveFull)
                        toast("Auto-approve ${acc.autoApproveModeLabel} for ${acc.name}.")
                    }
                }
                refreshAutoApproveWatch()
                show(returnTo)
            }
            .setNegativeButton(L10n.tr("Cancel"), null)
            .show()
    }


    private fun showTimeZoneDialog(acc: MuseAccount, returnTo: Screen = Screen.Manage) {
        val col = ui.column()
        col.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(8))
        val enabledCheck = ui.check(
            "Override time zone for this account", acc.timeZoneEnabled)
        val tzInput = ui.input(
            "IANA time zone (e.g. Asia/Tokyo)",
            acc.timeZone ?: "Asia/Tokyo")
        col.addView(enabledCheck)
        col.addView(ui.spacer(10))
        col.addView(tzInput)
        col.addView(ui.spacer(10))
        val row1 = ui.row()
        val row2 = ui.row()
        TimeZoneLogic.presets.forEachIndexed { idx, (iana, label) ->
            val chip = ui.chip(label, acc.timeZone == iana) {
                enabledCheck.isChecked = true
                tzInput.setText(iana)
            }
            val targetRow = if (idx < 3) row1 else row2
            val endMargin = if (idx % 3 < 2) 6 else 0
            targetRow.addView(chip, ui.lp(0, weight = 1f, end = endMargin))
        }
        col.addView(row1)
        col.addView(ui.spacer(6))
        col.addView(row2)
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "ON: WebView injects this time zone before muse.ai loads (reloads this account cleanly). OFF: uses your phone's system time zone.", 12f))

        AlertDialog.Builder(this)
            .setTitle("Time zone — ${acc.name}")
            .setView(ui.scroll(col))
            .setPositiveButton(L10n.tr("Save")) { _, _ ->
                if (!enabledCheck.isChecked) {
                    acc.timeZone = null
                    store.saveAccounts()
                    webViews.onTimeZoneSaved(acc)
                    toast("Time zone override OFF for ${acc.name} (using system time zone).")
                    show(returnTo)
                } else {
                    val tz = tzInput.text.toString().trim()
                    if (!TimeZoneLogic.isValid(tz)) {
                        alert("Time zone not recognised",
                            "Use a valid IANA time zone like Asia/Tokyo, Asia/Singapore, America/New_York, or turn OFF the switch.")
                    } else {
                        acc.timeZone = tz
                        store.saveAccounts()
                        webViews.onTimeZoneSaved(acc)
                        toast("Time zone set to $tz for ${acc.name}.")
                        show(returnTo)
                    }
                }
            }
            .setNegativeButton(L10n.tr("Cancel"), null)
            .show()
    }


    private fun showInviteCodeDialog(acc: MuseAccount, returnTo: Screen = Screen.Dashboard) {
        val col = ui.column()
        col.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(8))
        val input = ui.input(
            "Kode atau link Invite Friends (mis. MUSE-XXXX)",
            acc.inviteCode ?: ""
        )
        col.addView(input)
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel(
            "Kode otomatis tertangkap saat Anda menekan Copy di ikon hadiah (🎁) Muse, atau bisa ditempel manual di sini agar mudah disalin kapan saja.", 12f))

        val builder = AlertDialog.Builder(this)
            .setTitle("🎁 Invite Friends — ${acc.name}")
            .setView(ui.scroll(col))
            .setPositiveButton(L10n.tr("Save")) { _, _ ->
                acc.inviteCode = input.text.toString().trim().ifEmpty { null }
                store.saveAccounts()
                toast(if (acc.inviteCode != null) "Kode invite disimpan untuk ${acc.name}." else "Kode invite dihapus.")
                show(returnTo)
            }
            .setNegativeButton(L10n.tr("Cancel"), null)

        val currentCode = acc.inviteCode?.trim()?.takeIf { it.isNotEmpty() }
        if (currentCode != null) {
            builder.setNeutralButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Muse Invite Code", currentCode))
                toast("Kode invite disalin: $currentCode")
            }
        }
        builder.show()
    }

    private fun moveAccount(index: Int, delta: Int) {
        val target = index + delta
        if (target !in store.accounts.indices) return
        val acc = store.accounts.removeAt(index)
        store.accounts.add(target, acc)
        store.saveAccounts()
        show(Screen.Manage)
    }

    private fun renameAccount(acc: MuseAccount) {
        val input = ui.input("Name", acc.name)
        val email = ui.input("Email (optional)", acc.email ?: "")
        val box = ui.column(input, ui.spacer(10), email)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Rename account")).setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Save")) { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    acc.name = n
                    acc.email = email.text.toString().trim().ifEmpty { null }
                    store.saveAccounts()
                }
                show(Screen.Manage)
            }.show()
    }

    private fun deleteAccounts(ids: Set<String>) {
        for (id in ids) webViews.purgeAccount(id)
        webViews.quota.forget(ids)
        store.accounts.removeAll { it.id in ids }
        // Group members are left in place on purpose, like iOS: the engine
        // skips accounts that no longer exist and transcripts keep names.
        manageSelected.removeAll(ids)
        store.saveAccounts()
        toast("Deleted. Profile data finishes clearing at next app start.")
        show(Screen.Manage)
    }

    // ---- Dedicated proxy (per account; Android route is process-wide) ----

    private fun proxyScreen(id: String): View {
        val acc = store.account(id) ?: return manageScreen()
        val existing = acc.proxy
        var type = existing?.type ?: ProxyType.HTTP

        val col = ui.column()
        col.addView(header("Proxy \u2014 ${acc.name}") { show(proxyReturn) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "Only this account uses this proxy \u2014 sign-in, chats, quota, downloads and " +
                "group chats included. If the proxy is down, this account will not load " +
                "instead of silently using your real IP."))
        col.addView(ui.spacer(8))
        col.addView(ui.cardView(ui.mutedLabel(
            "Honest Android limit: Android applies one proxy to the whole app at a time, " +
                "not per account profile. This app switches it to the account in use " +
                "before that account loads or sends, reloads a page that was loaded " +
                "under another route, and runs group turns with different proxies one " +
                "at a time so no account ever sends through another's proxy. On iPhone " +
                "and desktop each account truly has its own.", 13f)))
        col.addView(ui.spacer(14))

        val enabledCheck = ui.check(
            "Use a dedicated proxy for this account", existing?.enabled ?: false)
        col.addView(enabledCheck)
        col.addView(ui.spacer(12))

        val typeRow = ui.row()
        lateinit var httpChip: android.widget.Button
        lateinit var socksChip: android.widget.Button
        fun drawTypeChips() {
            httpChip.background = if (type == ProxyType.HTTP) {
                ui.rounded(ui.accent, 20)
            } else ui.rounded(ui.card, 20, ui.line)
            httpChip.setTextColor(
                if (type == ProxyType.HTTP) android.graphics.Color.WHITE else ui.text)
            socksChip.background = if (type == ProxyType.SOCKS5) {
                ui.rounded(ui.accent, 20)
            } else ui.rounded(ui.card, 20, ui.line)
            socksChip.setTextColor(
                if (type == ProxyType.SOCKS5) android.graphics.Color.WHITE else ui.text)
        }
        httpChip = ui.chip("HTTP", type == ProxyType.HTTP) {
            type = ProxyType.HTTP; drawTypeChips()
        }
        socksChip = ui.chip("SOCKS5", type == ProxyType.SOCKS5) {
            type = ProxyType.SOCKS5; drawTypeChips()
        }
        typeRow.addView(httpChip, ui.lp(0, weight = 1f, end = 8))
        typeRow.addView(socksChip, ui.lp(0, weight = 1f))
        col.addView(typeRow)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Android note: SOCKS5 with a username/password cannot be sent by Android's " +
                "WebView (a Chromium limit) \u2014 such a proxy will fail to load. Use the " +
                "provider's HTTP endpoint for password proxies, or IP whitelist for " +
                "SOCKS5. HTTP username/password works.", 12f))
        col.addView(ui.spacer(12))

        val hostInput = ui.input("Host (gate.example.com)", existing?.host ?: "")
        val portInput = ui.input(
            "Port (8080)", existing?.let { it.port.toString() } ?: "")
        portInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        val userInput = ui.input("Username (optional)", existing?.username ?: "")
        val passInput = ui.passwordInput(
            if (existing?.hasPassword == true) {
                "Password (saved \u2014 leave blank to keep)"
            } else "Password (optional)")
        col.addView(hostInput); col.addView(ui.spacer(10))
        col.addView(portInput); col.addView(ui.spacer(10))
        col.addView(userInput); col.addView(ui.spacer(10))
        col.addView(passInput)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Leave username and password empty if your provider whitelists your IP. " +
                "The password is stored encrypted with a key in this phone's keystore " +
                "\u2014 never in the cookie backup.", 12f))
        col.addView(ui.spacer(16))

        val pasteInput = ui.input("Paste protocol://user:pass@host:port")
        col.addView(pasteInput)
        col.addView(ui.spacer(8))
        val pasteRow = ui.row()
        pasteRow.addView(ui.button("Fill the fields from this") {
            val parsed = ProxyLogic.parse(pasteInput.text.toString())
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5) " +
                        "or host:port:user:pass \u2014 the tutorial shows examples.")
            } else {
                enabledCheck.isChecked = true
                type = parsed.first.type; drawTypeChips()
                hostInput.setText(parsed.first.host)
                portInput.setText(parsed.first.port.toString())
                userInput.setText(parsed.first.username ?: "")
                passInput.setText(parsed.second ?: "")
                pasteInput.setText("")
                toast("Filled in. Test the connection, then Save.")
            }
        }, ui.lp(0, weight = 1f, end = 8))
        pasteRow.addView(ui.button("How do I get a proxy?") {
            proxyTutorialReturn = Screen.Proxy(acc.id)
            show(Screen.ProxyTutorial)
        }, ui.lp(0, weight = 1f))
        col.addView(pasteRow)
        col.addView(ui.spacer(16))

        val testLabel = ui.mutedLabel("", 14f)
        // Validates the fields; null after alerting. [forTest] ignores
        // the on/off switch. Returns settings + effective password.
        fun validated(forTest: Boolean): Pair<AccountProxySettings?, String?>? {
            val host = hostInput.text.toString().trim()
            val portText = portInput.text.toString().trim()
            val username = userInput.text.toString().trim()
            val password = passInput.text.toString()
            if (!enabledCheck.isChecked && !forTest && host.isEmpty() &&
                portText.isEmpty() && username.isEmpty() && password.isEmpty()
            ) {
                return null to null
            }
            val port = portText.toIntOrNull()
            if (port == null) {
                alert("Check the proxy", "The port must be a number between 1 and 65535, like 8080 or 1080.")
                return null
            }
            val problem = ProxyLogic.validate(
                host, port, username.ifEmpty { null })
            if (problem != null) {
                alert("Check the proxy", problem)
                return null
            }
            if (username.isEmpty() && password.isNotEmpty()) {
                alert("Check the proxy",
                    "You typed a password but no username. Fill in both, or clear both " +
                        "if your provider whitelists your IP.")
                return null
            }
            if (username.isNotEmpty() && password.isEmpty() &&
                existing?.hasPassword != true
            ) {
                alert("Check the proxy",
                    "You typed a username but no password. Fill in both, or clear both " +
                        "if your provider whitelists your IP.")
                return null
            }
            val settings = AccountProxySettings(
                enabled = if (forTest) true else enabledCheck.isChecked,
                type = type, host = host, port = port,
                username = username.ifEmpty { null },
                passwordCipher = existing?.passwordCipher)
            val effectivePassword = when {
                password.isNotEmpty() -> password
                username.isNotEmpty() -> ProxyPasswordCrypto.decrypt(existing?.passwordCipher)
                else -> null
            }
            return settings to effectivePassword
        }

        col.addView(ui.button("Test connection") {
            val checked = validated(forTest = true) ?: return@button
            val settings = checked.first ?: return@button
            testLabel.text = L10n.tr("Testing\u2026")
            scope.launch {
                var message = webViews.testProxy(settings, checked.second)
                if (settings.type == ProxyType.SOCKS5 && !settings.username.isNullOrEmpty()) {
                    message += L10n.tr(
                        "\nNote: this test can pass while the account page still " +
                            "fails \u2014 Android's WebView cannot send a SOCKS5 password. " +
                            "Use the provider's HTTP endpoint instead.")
                }
                if (!webViews.proxySupported()) {
                    message += L10n.tr(
                        "\nWarning: this device's WebView does not support proxy " +
                            "override, so the account page cannot use any proxy here.")
                }
                testLabel.text = L10n.tr(message)
            }
        }, ui.lp(ui.match))
        col.addView(ui.spacer(8))
        col.addView(testLabel)
        col.addView(ui.spacer(16))

        col.addView(ui.button("Save", primary = true) {
            if (engine.isRunning) {
                alert("Group round running",
                    "Wait for the group round to finish (or cancel it) before changing " +
                        "a proxy \u2014 Android's proxy is app-wide while it runs.")
                return@button
            }
            val checked = validated(forTest = false) ?: return@button
            val settings = checked.first
            if (settings != null) {
                val typedPassword = passInput.text.toString()
                settings.passwordCipher = when {
                    settings.username.isNullOrEmpty() -> null
                    typedPassword.isNotEmpty() -> {
                        val cipher = ProxyPasswordCrypto.encrypt(typedPassword)
                        if (cipher == null) {
                            alert("Could not save",
                                "The password could not be encrypted with this phone's " +
                                    "keystore, so nothing was changed.")
                            return@button
                        }
                        cipher
                    }
                    else -> existing?.passwordCipher
                }
            }
            acc.proxy = settings
            store.saveAccounts()
            webViews.onProxySaved(acc)
            toast(
                if (settings?.enabled == true) {
                    "Proxy saved. The account reloads under it next time it opens."
                } else if (settings != null) {
                    "Proxy saved but off. The account uses your normal connection."
                } else {
                    "Proxy removed. The account uses your normal connection."
                })
            show(proxyReturn)
        }, ui.lp(ui.match))
        if (existing != null) {
            col.addView(ui.spacer(10))
            col.addView(ui.button("Remove proxy from this account", dangerBtn = true) {
                if (engine.isRunning) {
                    alert("Group round running",
                        "Wait for the group round to finish (or cancel it) before " +
                            "changing a proxy.")
                    return@button
                }
                confirm("Remove this account's proxy?",
                    "The saved password is deleted too, and the account goes back to " +
                        "your normal connection.",
                    "Remove") {
                    acc.proxy = null
                    store.saveAccounts()
                    webViews.onProxySaved(acc)
                    toast("Proxy removed.")
                    show(proxyReturn)
                }
            }, ui.lp(ui.match))
        }
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "Saving reloads this account's page next time you open it, so the new route " +
                "applies to everything. The login itself is kept.", 12f))

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Backup / files ----

    private fun exportBackup() {
        if (store.accounts.isEmpty()) { toast("No accounts to export yet."); return }
        var live = 0
        for (acc in store.accounts) if (webViews.syncMirror(acc.id)) live++
        pendingExport = CookieLogic.exportBackup(store.accounts)
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        pendingExportName = "muse-switcher-cookies-$stamp.json"
        pendingExportMime = "application/json"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = pendingExportMime
            putExtra(Intent.EXTRA_TITLE, pendingExportName)
        }
        toast(if (live > 0) "Read live cookies for $live account(s)."
              else "WebView gave no live cookies; exporting the saved mirror.")
        try { startActivityForResult(intent, REQ_EXPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun pickImportFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try { startActivityForResult(intent, REQ_IMPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun handleImportedText(text: String) {
        val trimmed = text.trim()
        if (EncryptedBackup.isEnvelope(trimmed)) {
            importEncryptedDialog(trimmed)
            return
        }
        if (trimmed.startsWith("{")) {
            val result = CookieLogic.importBackup(trimmed, store.accounts)
            if (!result.valid) {
                alert("Not a backup file",
                    "That JSON has no accounts list. A Muse Switcher plain backup, an encrypted .musebackup, or one account's cookies works here.")
                return
            }
            store.accounts.addAll(result.added); store.saveAccounts()
            scope.launch {
                var accepted = 0; var expired = 0; var rejected = 0
                for (acc in result.added) {
                    val r = webViews.importCookies(acc.id, acc.cookies)
                    accepted += r.accepted; expired += r.expired.size; rejected += r.rejected.size
                }
                alert("Backup imported",
                    "${result.added.size} account(s) added, ${result.skipped} duplicate(s) skipped. " +
                        "$accepted cookies accepted, $expired already expired, $rejected rejected by WebView.")
                show(Screen.Dashboard)
            }
            return
        }
        val cookies = CookieLogic.parseCookieInput(trimmed)
        if (cookies.isEmpty()) {
            alert("No cookies found", "That file did not contain cookies in JSON, Netscape, or raw header form.")
            return
        }
        val input = ui.input("Account name")
        val box = ui.column(input)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        AlertDialog.Builder(this).setTitle(L10n.tr("Name this account"))
            .setMessage(L10n.tr("${cookies.size} cookies found in the file."))
            .setView(box)
            .setNegativeButton(L10n.tr("Cancel"), null)
            .setPositiveButton(L10n.tr("Import")) { _, _ ->
                val n = input.text.toString().trim()
                if (n.isEmpty() || store.accounts.any { it.name.equals(n, true) }) {
                    toast("That name is empty or already used.")
                } else createImportedAccount(n, null, cookies)
            }.show()
    }

    private fun openWebFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ): Boolean {
        webFileCallback?.onReceiveValue(null)
        webFileCallback = callback
        return try {
            startActivityForResult(params.createIntent(), REQ_WEB_FILE); true
        } catch (e: Exception) {
            webFileCallback = null; false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_IMPORT_FILE -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                val text = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (e: Exception) { null }
                if (text.isNullOrEmpty()) toast("That file could not be read.") else handleImportedText(text)
            }
            REQ_EXPORT_FILE -> {
                val uri = data?.data; val text = pendingExport
                pendingExport = null
                if (resultCode != RESULT_OK || uri == null || text == null) return
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    toast(if (pendingExportName.endsWith(".musebackup"))
                        "Encrypted backup saved. Keep the password safe — without it the file cannot be opened."
                    else "Backup saved. Keep it like a password, delete copies you do not need.")
                } catch (e: Exception) { toast("The backup could not be written.") }
            }
            REQ_WEB_FILE -> {
                val callback = webFileCallback; webFileCallback = null
                val uris = when {
                    resultCode != RESULT_OK -> null
                    data?.clipData != null -> Array(data.clipData!!.itemCount) { data.clipData!!.getItemAt(it).uri }
                    data?.data != null -> arrayOf(data.data!!)
                    else -> null
                }
                callback?.onReceiveValue(uris)
            }
        }
    }

    // ---- Cookie tutorial (iOS text, phone wording adapted to Android) ----

    private fun tutorialScreen(): View {
        val col = ui.column()
        fun section(title: String) {
            col.addView(ui.spacer(20)); col.addView(ui.label(L10n.tr(title), 17f, ui.text, true)); col.addView(ui.spacer(8))
        }
        fun step(n: Int, s: String) { col.addView(ui.label("$n.  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(8)) }
        fun bullet(s: String) { col.addView(ui.label("•  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(6)) }
        fun note(s: String) {
            col.addView(ui.cardView(ui.label(L10n.tr(s), 13f, ui.muted))); col.addView(ui.spacer(8))
        }
        col.addView(header("How to get cookies") { show(Screen.AddAccount) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("Cookies are what keep you logged in. Copy them from a place where the account already works, paste them here once, and this phone is logged in too. Signing in directly in the app also works and needs none of this."))

        section("Easiest: from Muse Switcher on your Mac")
        step(1, "Open Muse Switcher on your Mac. Click the account you want, so it opens and its card expands. Check that it is logged in — you can see its chats.")
        step(2, "On that account's card, click the small cookie icon in the bottom row. When you hover over it, it says “Copy Cookie (Netscape)”. The cookies are now copied — you will not see them yet.")
        step(3, "Get the copy to your phone in a way only you control: paste it into a text file and move that file to your own phone (USB, or your own private storage), then open it and copy everything. Do not send cookies through chats or websites.")
        step(4, "Back here: type a name for the account, tap the “Paste cookies” box, and paste. Long lines of gibberish are normal. Do not edit or shorten them.")
        step(5, "Tap “Import cookies”. The account is added and opened.")
        note("The cookie icon only shows on the account that is currently open, so always click the right account first.")

        section("All accounts at once: the backup file")
        step(1, "In Muse Switcher on your Mac, click the cloud icon at the top (“Encrypted backup & WebDAV sync”).")
        step(2, "Find “Plain cookies backup (JSON)” and click “Export all cookies”. Save the file.")
        step(3, "Move that file to your own phone.")
        step(4, "Back here, tap “Choose a file…” and pick it. Every account in the file is added, and accounts you already have are skipped.")
        note("Do not paste a backup file into the text box — always use “Choose a file…”. Note: the encrypted .musebackup file also works here — use “Choose a file…” and enter its password. The plain JSON file is unprotected, so treat it like a password and delete it when you are done.")

        section("From a desktop browser")
        step(1, "On your computer, open muse.ai in your browser and log in. Check that your chats load. Make sure it is the account you want.")
        step(2, "Install a cookie exporter extension, for example Cookie Editor. Only get it from your browser's official extension store.")
        step(3, "Keep the muse.ai tab open and in front, then open the extension. Export or copy ALL cookies for this site, as JSON.")
        step(4, "Move the text or file to your own phone, then paste it into the “Paste cookies” box here — or, if it is a .json file, use “Choose a file…”.")
        step(5, "Type a name and tap “Import cookies”.")
        note("Export while you are on muse.ai, not on another site. One browser profile holds one Muse account, so repeat this per account.")

        section("What the paste box accepts")
        bullet("A JSON array — text that starts with [ — like a browser extension export.")
        bullet("Netscape cookies.txt — lines separated by tabs. This is what the Mac app's cookie icon copies.")
        bullet("A raw cookie header, like name=value; name2=value2. This works, but it leaves out details, so JSON or Netscape is better.")

        section("If it still asks you to log in")
        bullet("The cookies were expired or cut off in the middle — copy fresh ones, or just sign in once in this app.")
        bullet("The cookies came from a different account or browser profile. On the Mac, click the right account before the cookie icon.")
        bullet("The import report tells you how many cookies were accepted, expired, or rejected — if the login cookie expired, fresh cookies are the only fix.")
        note("Important: cookies are your login. Anyone who has them can enter your account without a password, so never send them to anyone and never paste them into a website or chat.")

        // Indonesian summary for English mode; in Indonesian mode
        // the full tutorial above is already translated.
        if (!L10n.isIndonesian) {
            section("Ringkasan (Bahasa Indonesia)")
            step(1, "Paling gampang dari Muse Switcher di Mac: klik akun yang mau dipindah sampai kartunya terbuka dan pastikan sudah login, lalu klik ikon cookie kecil di kartu itu (“Copy Cookie (Netscape)”). Cookies langsung ter-copy.")
            step(2, "Pindahkan ke HP sendiri lewat cara yang cuma kamu yang pegang — file teks via USB atau penyimpanan pribadi sendiri. Jangan lewat chat atau website.")
            step(3, "Di app ini: isi nama, paste ke kotak “Paste cookies” tanpa diedit, lalu tap “Import cookies”. Teks panjang kayak acak-acakan itu normal.")
            bullet("Semua akun sekaligus: di Mac klik ikon awan di atas, cari “Plain cookies backup (JSON)”, klik “Export all cookies”, pindahkan file .json-nya ke HP, lalu di sini pakai “Choose a file…” — jangan di-paste ke kotak teks.")
            bullet("Dari browser: login dulu di muse.ai, lalu pakai ekstensi cookie exporter (misalnya Cookie Editor) untuk ekspor SEMUA cookie situs itu sebagai JSON, baru paste di sini.")
            bullet("Kalau tetap diminta login, cookies-nya sudah kedaluwarsa atau kepotong — login sekali di app ini, atau copy ulang yang masih segar.")
            note("Penting: cookies itu sama dengan login kamu. Siapa pun yang punya bisa masuk akunmu tanpa password, jadi jangan kirim ke siapa pun dan jangan paste ke website atau chat.")
        }

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Proxy tutorial (iOS text, Android limits stated honestly) ----

    private fun proxyTutorialScreen(): View {
        val col = ui.column()
        fun section(title: String) {
            col.addView(ui.spacer(20)); col.addView(ui.label(L10n.tr(title), 17f, ui.text, true)); col.addView(ui.spacer(8))
        }
        fun step(n: Int, s: String) { col.addView(ui.label("$n.  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(8)) }
        fun bullet(s: String) { col.addView(ui.label("\u2022  ${L10n.tr(s)}", 14f)); col.addView(ui.spacer(6)) }
        fun note(s: String) {
            col.addView(ui.cardView(ui.label(L10n.tr(s), 13f, ui.muted))); col.addView(ui.spacer(8))
        }
        col.addView(header("How to get a proxy") { show(proxyTutorialReturn) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "A dedicated proxy is a go-between server for one account: that account's " +
                "traffic leaves through the proxy's address (its IP) instead of your " +
                "phone's, like the account is sitting in another city or country. Give " +
                "each account its own proxy and they no longer share one IP. Accounts " +
                "without a proxy keep using your normal connection."))
        col.addView(ui.spacer(10))
        note("Never use a free proxy for a logged-in account. Whoever runs it can see " +
            "which sites the account connects to and when, a dishonest one can tamper " +
            "with unencrypted traffic or harvest sessions, and free IPs are shared by " +
            "thousands of strangers so they are usually already flagged, slow, or banned.")

        section("Buying one (residential is the usual choice)")
        step(1, "Pick a proxy provider and a plan. For Muse accounts most people buy residential proxies \u2014 addresses that look like normal home internet \u2014 ideally static (the same IP every day) rather than rotating, so the account's location does not jump around.")
        step(2, "Choose the country or city you want the account to appear from, and how many proxies you need \u2014 one per account you want to separate.")
        step(3, "The provider gives you a host, a port, and usually a username and password, often as one line:")
        bullet("http://user:pass@gate.example.com:8080")
        bullet("socks5://user:pass@gate.example.com:1080")
        bullet("gate.example.com:8080:user:pass")
        step(4, "On Android, prefer the HTTP endpoint when the proxy has a username/password: Android's WebView cannot send a SOCKS5 password (a Chromium limit), so a password-protected SOCKS5 proxy will not load here. SOCKS5 without a password (IP whitelist) works, and HTTP with a password works.")
        note("Some providers authenticate by IP whitelist instead of a password: you register your own IP with them and leave username and password empty here. That breaks when your IP changes (mobile data changes it often), so username + password over HTTP is easier on a phone.")

        section("Putting it on an account")
        step(1, "Tap Manage on the dashboard, then Proxy on the account's row. You can also paste a proxy address while adding a new account, so even the first sign-in uses it.")
        step(2, "Paste the whole line from your provider into the paste box and tap \u201cFill the fields from this\u201d. Check the filled host, port, type and username look right.")
        step(3, "Tap \u201cTest connection\u201d. \u201cProxy reachable\u201d with a time in ms means the address and password work. Anything else, fix the fields before saving.")
        step(4, "Make sure the switch at the top is ticked, then Save. The account's card now shows a \u201cDedicated proxy\u201d badge with the endpoint.")
        step(5, "Open the account. Its page reloads once so everything \u2014 sign-in, chats, quota, downloads, group chats \u2014 goes through the proxy from then on. Your login is kept.")
        note("The password is stored encrypted with a key in this phone's keystore. It is not in the cookie backup file, so after moving accounts to another device you type the proxy password there once more.")

        section("The Android limit, honestly")
        bullet("Android applies one proxy to the whole app at a time; there is no per-account-profile proxy like on iPhone or desktop.")
        bullet("This app switches the proxy to the account in use before that account loads or sends, and reloads a page that was loaded under another route \u2014 so switching accounts with different proxies can take a reload.")
        bullet("Group chats still work: members whose proxies differ take their turns one at a time (the rest show Queued) so nobody sends through another account's proxy. Members on the same proxy, or all direct, still run in parallel.")
        bullet("While a group round runs, opening an account on a different route waits until the round finishes.")

        section("If something goes wrong")
        bullet("Test says \u201cProxy unavailable\u201d: the host, port, username or password is wrong, the plan expired, or the provider only allows whitelisted IPs. Copy the line again exactly and check the type matches the port.")
        bullet("The account page will not load at all: the app refuses to fall back to your real IP when the proxy is down, by design. Fix the proxy, or untick its switch to use your normal connection.")
        bullet("SOCKS5 with a password tests OK but the page fails: that is the Android WebView limit above. Switch to the provider's HTTP host/port.")
        bullet("It asks you to sign in again: a new IP can look like a new location, so one fresh sign-in or security check is normal. Avoid switching one account between many IPs.")
        bullet("Everything is slow: pick a proxy city closer to you, or static residential instead of rotating. The test button's ms number compares quickly.")

        // Indonesian summary for English mode; in Indonesian mode
        // the full tutorial above is already translated.
        if (!L10n.isIndonesian) {
            section("Ringkasan (Bahasa Indonesia)")
            step(1, "Proxy itu server perantara buat satu akun: trafik akun itu keluar lewat IP proxy, bukan IP HP kamu. Tiap akun bisa punya proxy sendiri, jadi IP-nya nggak campur.")
            step(2, "Beli di provider proxy, biasanya yang residential dan static (IP tetap), pilih negara/kota dan jumlahnya sesuai akun yang mau dipisah.")
            step(3, "Provider ngasih host, port, username, password \u2014 sering dalam satu baris kayak http://user:pass@gate.example.com:8080 atau gate.example.com:8080:user:pass. Di Android pilih endpoint HTTP kalau pakai password; SOCKS5 ber-password nggak bisa dikirim WebView Android.")
            step(4, "Di app: Manage \u2192 Proxy di baris akun, paste baris itu, tap \u201cFill the fields from this\u201d, lalu \u201cTest connection\u201d. Kalau \u201cProxy reachable\u201d, tap Save.")
            step(5, "Buka akunnya, halamannya reload sekali, setelah itu semua trafik akun itu lewat proxy. Login tetap aman.")
            bullet("Jangan pakai proxy gratis buat akun yang sudah login: yang punya proxy bisa lihat kamu connect ke mana, IP-nya dipakai ribuan orang dan biasanya sudah kena flag/banned.")
            bullet("Limit Android: proxy berlaku buat seluruh app, jadi app ini ganti proxy mengikuti akun yang lagi dipakai, dan group chat yang proxynya beda-beda jalan gantian (Queued), bukan barengan \u2014 biar nggak ada akun yang nyasar lewat proxy akun lain.")
            note("Kalau proxy mati, akunnya sengaja tidak bisa load daripada diam-diam pakai IP asli kamu. Perbaiki proxynya, atau matikan switch-nya buat balik ke koneksi biasa.")
        }

        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Group chats ----

    private fun groupsScreen(): View {
        val col = ui.column()
        col.addView(tabHeader("Sessions"))
        col.addView(ui.spacer(16))
        col.addView(ui.label("Group chats", 17f, ui.text, semibold = true))
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("One prompt to several accounts, answers side by side. Prompts go into each account's chat that is already open, like the Mac app — a group does not start new muse.ai chats. At most ${GroupEngine.MAX_CONCURRENT} accounts run at once; the rest queue."))
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Mention @all for everyone, @Name for one member, or @Muse to let the app pick the account with the most quota left."))
        col.addView(ui.spacer(14))
        col.addView(ui.button("+ New group", primary = true) {
            if (store.accounts.isEmpty()) toast("Add at least one account first.")
            else show(Screen.GroupSettings(null))
        })
        col.addView(ui.spacer(16))
        if (store.groups.isEmpty()) col.addView(ui.mutedLabel("No groups yet."))
        for (group in store.groups) {
            val inner = ui.column()
            val r = ui.row()
            r.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true,
                translate = group.name.isEmpty()), ui.lp(0, weight = 1f))
            r.addView(ui.chip(group.workflowMode.label, false) { show(Screen.Thread(group.id)) })
            inner.addView(r)
            inner.addView(ui.spacer(6))
            val names = group.members.mapNotNull { store.account(it.accountId)?.name }
            inner.addView(ui.mutedLabel(
                "${names.size} member(s)" + if (names.isNotEmpty()) ": " + names.joinToString(", ") else ""))
            inner.addView(ui.mutedLabel("${group.messages.size} message(s)" +
                if (engine.runningGroupId == group.id) " · round running…" else "", 12f))
            col.addView(ui.cardView(inner) { show(Screen.Thread(group.id)) })
            col.addView(ui.spacer(12))
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun threadScreen(groupId: String): View {
        val group = store.group(groupId) ?: return groupsScreen()
        if (chipGroupId != groupId) {
            chipGroupId = groupId; chipTargets.clear(); chipAuto = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(ui.bg)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card); setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        bar.addView(ui.button("‹") { show(Screen.Groups) }, ui.lp(ui.wrap, end = 8))
        val titles = ui.column()
        titles.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true,
            translate = group.name.isEmpty()))
        titles.addView(ui.mutedLabel(
            "${group.workflowMode.label} · ${group.members.count { store.account(it.accountId) != null }} members · max ${GroupEngine.MAX_CONCURRENT} at once", 11f))
        bar.addView(titles, ui.lp(0, weight = 1f))
        bar.addView(ui.button("Settings") { show(Screen.GroupSettings(groupId)) }, ui.lp(ui.wrap))
        col.addView(bar)

        val messages = ui.column()
        messages.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        threadMessages = messages
        val scroll = ScrollView(this).apply { addView(messages); isFillViewport = true }
        threadScroll = scroll
        col.addView(scroll, LinearLayout.LayoutParams(ui.match, 0, 1f))

        val chips = ui.row()
        threadChips = chips
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(2))
            addView(chips)
        }
        col.addView(chipScroll)

        val composer = ui.input("Message…  @all, @name, or @Muse", multiline = true, minLines = 2)
        threadComposer = composer
        val inputRow = ui.row()
        inputRow.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4))
        inputRow.addView(ui.button("@") { mentionPicker(groupId) }, ui.lp(ui.wrap, end = 8))
        inputRow.addView(composer, ui.lp(0, weight = 1f))
        col.addView(inputRow)

        val actions = ui.row()
        actions.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(14))
        threadActions = actions
        col.addView(actions)

        updateThread(groupId, scrollToBottom = true)
        return col
    }

    private fun updateThread(groupId: String, scrollToBottom: Boolean = false) {
        val group = store.group(groupId) ?: return
        val messages = threadMessages ?: return
        messages.removeAllViews()
        if (group.messages.isEmpty()) {
            messages.addView(ui.mutedLabel(
                "No rounds yet. Write a prompt below. No mention sends to everyone; @name picks members, @Muse picks the account with the healthiest quota."))
        }
        for (m in group.messages) {
            messages.addView(messageView(groupId, m))
            messages.addView(ui.spacer(10))
        }
        // Chips: targets used only when the text names nobody (iOS rule).
        threadChips?.let { chips ->
            chips.removeAllViews()
            chips.addView(ui.chip("@Muse auto", chipAuto) {
                chipAuto = !chipAuto; if (chipAuto) chipTargets.clear(); updateThread(groupId)
            }, ui.lp(ui.wrap, end = 6))
            for (member in group.members) {
                val acc = store.account(member.accountId) ?: continue
                chips.addView(ui.chip(acc.name, acc.id in chipTargets, translate = false) {
                    if (acc.id in chipTargets) chipTargets.remove(acc.id) else chipTargets.add(acc.id)
                    chipAuto = false; updateThread(groupId)
                }, ui.lp(ui.wrap, end = 6))
            }
        }
        threadActions?.let { actions ->
            actions.removeAllViews()
            if (engine.isRunning) {
                actions.addView(ui.button("Cancel round", dangerBtn = true) { engine.cancel() },
                    ui.lp(0, weight = 1f))
            } else {
                actions.addView(ui.button("Send", primary = true) {
                    val text = threadComposer?.text?.toString() ?: ""
                    val refusal = engine.send(groupId, text, chipTargets.toList(), chipAuto)
                    if (refusal != null) alert("Not sent", refusal)
                    else {
                        threadComposer?.setText("")
                        updateThread(groupId, scrollToBottom = true)
                    }
                }, ui.lp(0, weight = 1f))
            }
        }
        if (scrollToBottom || engine.isRunning) {
            threadScroll?.post { threadScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun messageView(groupId: String, m: GroupChatMessage): View {
        val inner = ui.column()
        val r = ui.row()
        if (m.isUser) {
            r.addView(ui.label("Me", 14f, ui.accent, true), ui.lp(0, weight = 1f))
        } else {
            r.addView(ui.avatar(m.senderName, m.colorHex ?: "#2462EA", 30))
            var head = "  " + m.senderName
            m.stageLabel?.let { head += " · " + L10n.tr(it) }
            if (m.autoRouted) head += " · @Muse"
            r.addView(ui.label(head, 14f, ui.text, true, translate = false), ui.lp(0, weight = 1f))
            val statusColor = when (m.status) {
                GroupChatStatus.DONE -> ui.muted
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN,
                GroupChatStatus.TIMED_OUT -> ui.danger
                else -> ui.accent
            }
            r.addView(ui.label(m.status.label, 12f, statusColor, true))
        }
        inner.addView(r)
        val progress = engine.progressByMessage[m.id]
        if (m.content.isNotEmpty()) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label(m.content, 14f, translate = false)
                .apply { setTextIsSelectable(true) })
        } else if (!m.isUser && !m.status.isTerminal) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.mutedLabel(progress ?: when (m.status) {
                GroupChatStatus.QUEUED -> "Queued — starts when a slot frees up."
                else -> "Working…"
            }, 13f))
        }
        m.error?.let {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label(it, 13f, ui.danger))
        }
        val card = ui.cardView(inner)
        card.setOnLongClickListener { messageMenu(groupId, m); true }
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) {
            val wrapCol = ui.column()
            wrapCol.addView(card)
            wrapCol.addView(ui.spacer(6))
            val r2 = ui.row()
            r2.addView(ui.button("Retry") {
                engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
            }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Open account") {
                m.accountId?.let { if (store.account(it) != null) show(Screen.Account(it)) }
            }, ui.lp(0, weight = 1f))
            wrapCol.addView(r2)
            return wrapCol
        }
        return card
    }

    private fun messageMenu(groupId: String, m: GroupChatMessage) {
        val options = mutableListOf("Copy text")
        if (!m.isUser && store.account(m.accountId) != null) options.add("Continue in account")
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) options.add("Retry")
        AlertDialog.Builder(this)
            .setTitle(m.senderName.ifEmpty { L10n.tr("Message") })
            .setItems(options.map { L10n.tr(it) }.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Copy text" -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Muse Switcher", m.content))
                        toast("Copied.")
                    }
                    "Continue in account" -> m.accountId?.let { show(Screen.Account(it)) }
                    "Retry" -> engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
                }
            }.show()
    }

    private fun mentionPicker(groupId: String) {
        val group = store.group(groupId) ?: return
        val options = mutableListOf("@all — everyone", "@Muse — healthiest quota")
        val tokens = mutableListOf("@all ", "@Muse ")
        for (member in group.members) {
            val acc = store.account(member.accountId) ?: continue
            options.add("@" + acc.name); tokens.add("@" + acc.name + " ")
        }
        AlertDialog.Builder(this).setTitle(L10n.tr("Mention"))
            .setItems(options.map { L10n.tr(it) }.toTypedArray()) { _, which ->
                val composer = threadComposer ?: return@setItems
                val at = composer.selectionStart.coerceAtLeast(0)
                composer.text.insert(at, tokens[which])
                composer.requestFocus()
            }.show()
    }

    // ---- Group settings: members, roles, context, skills, mode ----

    private fun groupSettingsScreen(groupId: String?): View {
        val existing = groupId?.let { store.group(it) }
        val group = existing ?: GroupChatGroup()
        val col = ui.column()
        col.addView(header(if (existing == null) "New group" else "Group settings") {
            if (existing != null) show(Screen.Thread(group.id)) else show(Screen.Groups)
        })
        col.addView(ui.spacer(14))
        val nameInput = ui.input("Group name", group.name)
        col.addView(nameInput)
        col.addView(ui.spacer(18))
        col.addView(ui.label("Workflow", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("Parallel: everyone answers the same prompt. Review: draft, cross-review, final synthesis. A2A relay: members can hand off to each other by @mention."))
        col.addView(ui.spacer(8))
        var mode = group.workflowMode
        val modeRow = ui.row()
        fun drawModes() {
            modeRow.removeAllViews()
            for (m in GroupWorkflowMode.values()) {
                modeRow.addView(ui.chip(m.label, mode == m) { mode = m; drawModes() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawModes()
        col.addView(modeRow)
        col.addView(ui.spacer(10))
        var hops = group.maxRelayHops
        val hopRow = ui.row()
        fun drawHops() {
            hopRow.removeAllViews()
            hopRow.addView(ui.mutedLabel("A2A hops:  "), ui.lp(ui.wrap))
            for (h in 1..3) {
                hopRow.addView(ui.chip(h.toString(), hops == h) { hops = h; drawHops() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawHops()
        col.addView(hopRow)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Members", 16f, ui.text, true))
        col.addView(ui.mutedLabel("No upper limit — but every member is a full desktop muse.ai, run in waves of ${GroupEngine.MAX_CONCURRENT}, and every account spends its own quota. Two to five is the sweet spot on a phone.", 12f))
        col.addView(ui.spacer(8))
        val memberBoxes = mutableListOf<Triple<MuseAccount, android.widget.CheckBox, EditText>>()
        for (acc in store.accounts) {
            val member = group.members.firstOrNull { it.accountId == acc.id }
            val box = ui.check(acc.name, member != null, translate = false)
            val role = ui.input("Role (optional, e.g. skeptical reviewer)", member?.role ?: "")
            col.addView(box)
            col.addView(role)
            col.addView(ui.spacer(8))
            memberBoxes.add(Triple(acc, box, role))
        }

        col.addView(ui.spacer(10))
        col.addView(ui.label("Shared context", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Sent with a member's first turn (and again when it changes). Up to 8000 characters.", 12f))
        col.addView(ui.spacer(8))
        val contextInput = ui.input("What this group should know…", group.sharedContext,
            multiline = true, minLines = 4)
        col.addView(contextInput)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Skills (this group)", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Manual snippets shared with the group, like iOS — there is no skill library on the phone yet.", 12f))
        col.addView(ui.spacer(8))
        val skillsCol = ui.column()
        col.addView(skillsCol)
        fun drawSkills() {
            skillsCol.removeAllViews()
            for (skill in group.skills) {
                val r = ui.row()
                val box = ui.check(skill.name.ifEmpty { "Skill" }, skill.enabled,
                    translate = skill.name.isEmpty())
                box.setOnCheckedChangeListener { _, checked -> skill.enabled = checked }
                r.addView(box, ui.lp(0, weight = 1f))
                r.addView(ui.button("Edit") { editSkill(skill) { drawSkills() } }, ui.lp(ui.wrap, end = 6))
                r.addView(ui.button("✕", dangerBtn = true) {
                    group.skills.remove(skill); drawSkills()
                }, ui.lp(ui.wrap))
                skillsCol.addView(r)
                skillsCol.addView(ui.spacer(6))
            }
            if (group.skills.isEmpty()) skillsCol.addView(ui.mutedLabel("No skills yet."))
        }
        drawSkills()
        col.addView(ui.spacer(6))
        col.addView(ui.button("+ Add skill") {
            val skill = GroupSharedSkill()
            editSkill(skill) {
                if (skill.name.isNotEmpty() || skill.content.isNotEmpty()) group.skills.add(skill)
                drawSkills()
            }
        })

        col.addView(ui.spacer(22))
        col.addView(ui.button(if (existing == null) "Create group" else "Save", primary = true) {
            val members = memberBoxes.filter { it.second.isChecked }.map {
                GroupChatMember(it.first.id, it.third.text.toString().trim().ifEmpty { null })
            }
            if (members.isEmpty()) { toast("Pick at least one member."); return@button }
            group.name = nameInput.text.toString().trim().ifEmpty { "Group" }
            group.workflowMode = mode
            group.maxRelayHops = hops.coerceIn(1, 3)
            group.members = members.toMutableList()
            group.sharedContext = contextInput.text.toString().take(8000)
            if (existing == null) store.groups.add(group)
            store.saveGroups()
            engine.invalidateKnowledge(group.id)
            show(Screen.Thread(group.id))
        })

        if (existing != null) {
            col.addView(ui.spacer(22))
            col.addView(ui.button("Add last round summary to shared context") {
                val summary = GroupLogic.summarizeLatestRound(group.messages)
                if (summary == null) toast("No finished round to summarize yet.")
                else {
                    group.sharedContext =
                        (group.sharedContext.trim() + "\n\n" + summary).trim().take(8000)
                    store.saveGroups(); engine.invalidateKnowledge(group.id)
                    toast("Summary added. Members get it on the next round.")
                    show(Screen.GroupSettings(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("New topic (clear messages)") {
                confirm("Clear this group's messages?",
                    "“${group.name}” starts over: its messages here are cleared and every member is re-briefed on the next send. Members, roles and skills stay. Nothing is deleted inside the accounts' own muse.ai chats.",
                    "Clear") {
                    group.messages.clear(); store.saveGroups()
                    engine.invalidateKnowledge(group.id)
                    show(Screen.Thread(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("Delete group", dangerBtn = true) {
                confirm("Delete “${group.name}”?",
                    "The group and its whole message history (${group.messages.size} message(s)), shared context and skills are removed from this phone. The accounts themselves, and the chats inside muse.ai, are untouched. This cannot be undone.",
                    "Delete") {
                    store.groups.remove(group); store.saveGroups()
                    show(Screen.Groups)
                }
            })
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun editSkill(skill: GroupSharedSkill, done: () -> Unit) {
        val name = ui.input("Skill name", skill.name)
        val desc = ui.input("Description (optional)", skill.description)
        val content = ui.input("Skill content…", skill.content, multiline = true, minLines = 5)
        val box = ui.column(name, ui.spacer(10), desc, ui.spacer(10), content)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this).setTitle(L10n.tr("Skill")).setView(scroll)
            .setNegativeButton(L10n.tr("Cancel")) { _, _ -> done() }
            .setPositiveButton(L10n.tr("Save")) { _, _ ->
                skill.name = name.text.toString().trim()
                skill.description = desc.text.toString().trim()
                skill.content = content.text.toString()
                done()
            }.show()
    }
}
