package dev.globalphpshell

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : BaseWebViewActivity() {

    private var currentPort: Int = 0
    private var currentUrl: String? = null
    private var allowExternalLinks: Boolean = true
    private var clearHistoryOnNextFinish: Boolean = false

    private val pendingProcessTexts = mutableListOf<String>()
    private val pendingOpenGpsFiles = mutableListOf<GpsFilePayload>()
    private var isLocalPageLoaded: Boolean = false

    private data class GpsFilePayload(
        val path: String,
        val name: String,
        val size: Long
    )

    private val importZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { zipUri ->
        if (zipUri != null) {
            performZipImport(zipUri)
        } else if (!ShellService.isWorkspaceInitialized(this)) {
            showFirstRunSetupDialog()
        }
    }

    private val exportZipLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { targetUri ->
        if (targetUri != null) {
            performZipExport(targetUri)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        handleStartupFlow(intent)
    }

    private val shellReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ShellService.ACTION_SERVER_READY -> {
                    val port = intent.getIntExtra(ShellService.EXTRA_PORT, 0)
                    val entry = intent.getStringExtra("entry")?.takeIf { it.isNotBlank() } ?: "app.php"
                    val title = intent.getStringExtra("title")?.takeIf { it.isNotBlank() } ?: "MyApp"
                    allowExternalLinks = intent.getBooleanExtra(
                        ShellService.EXTRA_ALLOW_EXTERNAL_LINKS,
                        true
                    )
                    val gpsMenu = intent.getBooleanExtra(ShellService.EXTRA_GPS_MENU, false)
                    updateExternalEntryPoints(hasRoot = true, gpsMenu = gpsMenu)

                    if (port > 0) {
                        val url = "http://127.0.0.1:$port/$entry"
                        val alreadyLoadedSameUrl = isLocalPageLoaded &&
                            currentPort == port &&
                            currentEntry == entry &&
                            webView?.url?.startsWith(url) == true

                        currentPort = port
                        currentEntry = entry
                        currentTitle = title
                        setTaskDescription(ActivityManager.TaskDescription(title))

                        if (!alreadyLoadedSameUrl) {
                            currentUrl = url
                            clearHistoryOnNextFinish = true
                            isLocalPageLoaded = false
                            ensureBaseWebView().loadUrl(url)
                        } else {
                            flushPendingEventsToWebView(ensureBaseWebView())
                        }
                    }
                }
                ShellService.ACTION_SERVER_ERROR -> {
                    val err = intent.getStringExtra(ShellService.EXTRA_ERROR) ?: "Unknown PHP server error"
                    showInlineError(err)
                }
                ShellService.ACTION_CLOSE_APP -> {
                    finishAndRemoveTask()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setupRootContainer()
        cleanupStaleCacheFilesAsync()
        ensureBaseWebView()
        initTts()
        registerShellReceiver()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })

        handleIncomingProcessText(intent)
        handleIncomingViewIntent(intent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            handleStartupFlow(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        if (currentPort > 0 && ShellService.isWorkspaceInitialized(this)) {
            startShellService(restart = false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingProcessText(intent)
        handleIncomingViewIntent(intent)

        val shortcutAction = intent.getStringExtra(ShellService.EXTRA_SHORTCUT_ACTION)
        if (!shortcutAction.isNullOrEmpty() || !ShellService.isWorkspaceInitialized(this)) {
            handleStartupFlow(intent)
        } else if (currentPort == 0) {
            startShellService(restart = false)
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(shellReceiver) }
        isLocalPageLoaded = false
        super.onDestroy()
    }

    override fun destroyBaseWebView() {
        isLocalPageLoaded = false
        super.destroyBaseWebView()
    }

    override fun createClientForWebView(): WebViewClient {
        return object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isLocalPageLoaded = false
                activeDownloadBatches.clear()
                abortAllChunkedTransfers()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
                if (scheme == "blob" || scheme == "data" || scheme == "about") {
                    return false
                }
                if (scheme == "http" || scheme == "https") {
                    val host = uri.host?.lowercase(Locale.ROOT) ?: ""
                    if (host == "127.0.0.1" || host == "localhost") {
                        return false
                    }
                    if (!allowExternalLinks) {
                        Toast.makeText(
                            this@MainActivity,
                            "External links are disabled in app.ini",
                            Toast.LENGTH_SHORT
                        ).show()
                        return true
                    }
                    showExternalLinkConfirmDialog(uri)
                    return true
                }

                if (!allowExternalLinks) {
                    Toast.makeText(
                        this@MainActivity,
                        "External links are disabled in app.ini",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }

                if (scheme == "intent") {
                    runCatching {
                        val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                            component = null
                            selector = null
                        }
                        try {
                            startActivity(parsed)
                        } catch (_: ActivityNotFoundException) {
                            val fallback = parsed.getStringExtra("browser_fallback_url")
                            if (!fallback.isNullOrBlank()) {
                                val fbUri = Uri.parse(fallback)
                                if (fbUri.scheme == "http" || fbUri.scheme == "https") {
                                    showExternalLinkConfirmDialog(fbUri)
                                }
                            } else {
                                Toast.makeText(
                                    this@MainActivity,
                                    "No app found to handle intent",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }.onFailure {
                        Toast.makeText(
                            this@MainActivity,
                            "Invalid intent URI",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return true
                }

                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                }.onFailure {
                    Toast.makeText(
                        this@MainActivity,
                        "No app found to handle $scheme:",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (polyfillJs.isNotEmpty()) {
                    view?.evaluateJavascript(polyfillJs, null)
                }
                if (url != null && url.startsWith("http://127.0.0.1:")) {
                    isLocalPageLoaded = true
                    if (clearHistoryOnNextFinish) {
                        clearHistoryOnNextFinish = false
                        view?.clearHistory()
                    }
                    if (view != null) {
                        flushPendingEventsToWebView(view)
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                mainHandler.post {
                    isLocalPageLoaded = false
                    activeDownloadBatches.clear()
                    abortAllChunkedTransfers()
                    val reloadUrl = currentUrl ?: if (currentPort > 0) {
                        "http://127.0.0.1:$currentPort/$currentEntry"
                    } else {
                        null
                    }
                    destroyBaseWebView()
                    val recreated = ensureBaseWebView()
                    if (!reloadUrl.isNullOrBlank()) {
                        clearHistoryOnNextFinish = true
                        recreated.loadUrl(reloadUrl)
                    } else if (ShellService.isWorkspaceInitialized(this@MainActivity)) {
                        startShellService(restart = false)
                    }
                    Toast.makeText(
                        this@MainActivity,
                        "Web view recovered after renderer restart",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return true
            }
        }
    }

    private fun handleStartupFlow(incoming: Intent?) {
        val shortcutAction = incoming?.getStringExtra(ShellService.EXTRA_SHORTCUT_ACTION)
        incoming?.removeExtra(ShellService.EXTRA_SHORTCUT_ACTION)

        when (shortcutAction) {
            "import_zip" -> {
                launchImportZipPicker()
                return
            }
            "export_zip" -> {
                if (!ShellService.isWorkspaceInitialized(this)) {
                    ensureDefaultProjectScaffold()
                    ShellService.setWorkspaceInitialized(this, true)
                }
                startShellService(restart = false)
                launchExportZipPicker()
                return
            }
        }

        if (!ShellService.isWorkspaceInitialized(this)) {
            updateExternalEntryPoints(hasRoot = false, gpsMenu = false)
            showFirstRunSetupDialog()
        } else {
            setComponentEnabled("dev.globalphpshell.HtmlViewerActivity", true)
            setComponentEnabled("dev.globalphpshell.OpenGpsAlias", true)
            startShellService(restart = false)
        }
    }

    private fun showFirstRunSetupDialog() {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Global PHP Shell")
            .setMessage("Select a ZIP archive to extract into the internal workspace, or start with a default project.")
            .setCancelable(false)
            .setPositiveButton("Import from ZIP") { _, _ ->
                launchImportZipPicker()
            }
            .setNegativeButton("Default project") { _, _ ->
                if (ensureDefaultProjectScaffold()) {
                    ShellService.setWorkspaceInitialized(this, true)
                    setComponentEnabled("dev.globalphpshell.HtmlViewerActivity", true)
                    setComponentEnabled("dev.globalphpshell.OpenGpsAlias", true)
                    startShellService(restart = true)
                } else {
                    showInlineError("Could not initialize default project in internal workspace.")
                }
            }
            .show()
    }

    private fun launchImportZipPicker() {
        importZipLauncher.launch(
            arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")
        )
    }

    private fun launchExportZipPicker() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val safeTitle = currentTitle.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "workspace" }
        exportZipLauncher.launch("${safeTitle}_$stamp.zip")
    }

    private fun performZipImport(zipUri: Uri) {
        showToast("Importing ZIP archive...")
        startService(Intent(this, ShellService::class.java).setAction(ShellService.ACTION_STOP))

        ioExecutor.execute {
            val workspace = ShellService.getWorkspaceDir(this)
            val result = WorkspaceZipManager.importZipToWorkspace(this, zipUri, workspace)
            mainHandler.post {
                result.onSuccess {
                    ShellService.setWorkspaceInitialized(this, true)
                    setComponentEnabled("dev.globalphpshell.HtmlViewerActivity", true)
                    setComponentEnabled("dev.globalphpshell.OpenGpsAlias", true)
                    showToast("ZIP imported successfully")
                    startShellService(restart = true)
                }.onFailure { err ->
                    val msg = err.message ?: "Failed to import ZIP archive"
                    if (!ShellService.isWorkspaceInitialized(this)) {
                        AlertDialog.Builder(this)
                            .setTitle("Import Failed")
                            .setMessage(msg)
                            .setPositiveButton("Try again") { _, _ -> launchImportZipPicker() }
                            .setNegativeButton("Default project") { _, _ ->
                                ensureDefaultProjectScaffold()
                                ShellService.setWorkspaceInitialized(this, true)
                                startShellService(restart = true)
                            }
                            .show()
                    } else {
                        showToast("Import failed: $msg")
                        startShellService(restart = true)
                    }
                }
            }
        }
    }

    private fun performZipExport(targetUri: Uri) {
        showToast("Exporting workspace to ZIP...")
        ioExecutor.execute {
            val workspace = ShellService.getWorkspaceDir(this)
            val result = WorkspaceZipManager.exportWorkspaceToZip(this, workspace, targetUri)
            mainHandler.post {
                result.onSuccess {
                    showToast("Exported to ZIP successfully")
                }.onFailure { err ->
                    showToast("Export failed: ${err.message ?: "Unknown error"}")
                }
            }
        }
    }

    private fun flushPendingEventsToWebView(view: WebView) {
        mainHandler.postDelayed({
            if (!isLocalPageLoaded) return@postDelayed
            val texts = synchronized(pendingProcessTexts) {
                pendingProcessTexts.toList().also { pendingProcessTexts.clear() }
            }
            for (t in texts) {
                dispatchProcessTextEvent(view, t)
            }

            val files = synchronized(pendingOpenGpsFiles) {
                pendingOpenGpsFiles.toList().also { pendingOpenGpsFiles.clear() }
            }
            for (f in files) {
                dispatchOpenGpsEvent(view, f)
            }
        }, 150L)
    }

    private fun handleIncomingProcessText(incoming: Intent?) {
        val text = incoming?.getStringExtra(ProcessTextActivity.EXTRA_GPS_PROCESS_TEXT) ?: return
        incoming.removeExtra(ProcessTextActivity.EXTRA_GPS_PROCESS_TEXT)
        if (text.isEmpty()) return

        if (!ShellService.isWorkspaceInitialized(this)) {
            synchronized(pendingProcessTexts) { pendingProcessTexts.clear() }
            return
        }

        val wv = webView
        if (isLocalPageLoaded && wv != null && wv.url?.startsWith("http://127.0.0.1:") == true) {
            dispatchProcessTextEvent(wv, text)
        } else {
            synchronized(pendingProcessTexts) { pendingProcessTexts.add(text) }
        }
    }

    private fun handleIncomingViewIntent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_VIEW) return
        val uri = incoming.data ?: return
        incoming.data = null

        if (!ShellService.isWorkspaceInitialized(this)) {
            synchronized(pendingOpenGpsFiles) { pendingOpenGpsFiles.clear() }
            return
        }

        val rawName = resolveUriDisplayName(uri).ifBlank { "shared_file" }
        val safeName = sanitizeFileName(rawName)

        val openedStream = runCatching {
            if (uri.scheme.equals("file", ignoreCase = true)) {
                uri.path?.let { FileInputStream(File(it)) }
            } else {
                contentResolver.openInputStream(uri)
            }
        }.getOrNull()

        if (openedStream == null) {
            showToast("Unable to open incoming file URI")
            return
        }

        ioExecutor.execute {
            val copiedFile = runCatching {
                val workspace = ShellService.getWorkspaceDir(this)
                val inboxDir = File(workspace, "inbox").apply { mkdirs() }
                val targetFile = File(inboxDir, safeName)
                if (targetFile.exists()) {
                    targetFile.delete()
                }
                BufferedInputStream(openedStream).use { bis ->
                    BufferedOutputStream(FileOutputStream(targetFile)).use { bos ->
                        bis.copyTo(bos)
                    }
                }
                targetFile
            }.getOrNull()

            if (copiedFile == null || !copiedFile.isFile) {
                showToast("Unable to copy incoming file to workspace/inbox")
                return@execute
            }

            val payload = GpsFilePayload(
                path = copiedFile.absolutePath,
                name = copiedFile.name,
                size = copiedFile.length()
            )

            mainHandler.post {
                val wv = webView
                if (isLocalPageLoaded && wv != null && wv.url?.startsWith("http://127.0.0.1:") == true) {
                    dispatchOpenGpsEvent(wv, payload)
                } else {
                    synchronized(pendingOpenGpsFiles) { pendingOpenGpsFiles.add(payload) }
                }
            }
        }
    }

    private fun sanitizeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[\\x00-\\x1F\\\\/:*?\"<>|]"), "_")
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "incoming_file" else cleaned
    }

    private fun dispatchProcessTextEvent(view: WebView, text: String) {
        val quoted = JSONObject.quote(text)
        val js = """
            (function() {
                window.__gpsLastProcessText = $quoted;
                var ev = new Event('gpsProcessText');
                ev.text = $quoted;
                window.dispatchEvent(ev);
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun dispatchOpenGpsEvent(view: WebView, payload: GpsFilePayload) {
        val quotedPath = JSONObject.quote(payload.path)
        val quotedName = JSONObject.quote(payload.name)
        val js = """
            (function() {
                var item = { path: $quotedPath, name: $quotedName, size: ${payload.size} };
                window.__gpsLastOpenFile = item;
                var ev = new Event('gpsOpenFile');
                ev.path = item.path;
                ev.name = item.name;
                ev.size = item.size;
                window.dispatchEvent(ev);
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun updateExternalEntryPoints(hasRoot: Boolean, gpsMenu: Boolean) {
        setComponentEnabled("dev.globalphpshell.HtmlViewerActivity", hasRoot)
        setComponentEnabled("dev.globalphpshell.OpenGpsAlias", hasRoot)
        setComponentEnabled("dev.globalphpshell.ProcessTextActivity", hasRoot && gpsMenu)
    }

    private fun setComponentEnabled(className: String, enabled: Boolean) {
        runCatching {
            val component = ComponentName(this, className)
            val targetState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (packageManager.getComponentEnabledSetting(component) != targetState) {
                packageManager.setComponentEnabledSetting(
                    component,
                    targetState,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
    }

    private fun cleanupStaleCacheFilesAsync() {
        ioExecutor.execute {
            val now = System.currentTimeMillis()
            for (subDirName in listOf("camera_captures", "clipboard_media")) {
                val dir = File(cacheDir, subDirName)
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && now - file.lastModified() > STALE_CACHE_AGE_MS) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
    }

    private fun startShellService(restart: Boolean) {
        val svc = Intent(this, ShellService::class.java).apply {
            action = if (restart) ShellService.ACTION_RESTART else ShellService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svc)
    }

    private fun registerShellReceiver() {
        val filter = IntentFilter().apply {
            addAction(ShellService.ACTION_SERVER_READY)
            addAction(ShellService.ACTION_SERVER_ERROR)
            addAction(ShellService.ACTION_CLOSE_APP)
        }
        ContextCompat.registerReceiver(
            this,
            shellReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun showExternalLinkConfirmDialog(uri: Uri) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Open External Link")
            .setMessage("Open in default browser?\n\n$uri")
            .setPositiveButton("Open") { _, _ ->
                openInDefaultBrowser(uri)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openInDefaultBrowser(uri: Uri) {
        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val probeUrl = String(Base64.decode("aHR0cHM6Ly9leGFtcGxlLmNvbQ==", Base64.DEFAULT), Charsets.UTF_8)
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse(probeUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val defaultBrowser = packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        val pkg = defaultBrowser?.activityInfo?.packageName
        if (!pkg.isNullOrBlank() && pkg != packageName && pkg != "android") {
            viewIntent.setPackage(pkg)
        }
        runCatching {
            startActivity(viewIntent)
        }.onFailure {
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    }
                )
            }
        }
    }

    private fun showInlineError(message: String) {
        val escaped = message
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val html = """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Server Error</title>
            </head>
            <body style="font-family:sans-serif;padding:16px;line-height:1.45;">
              <h2 style="margin-top:0;">Server Error</h2>
              <pre style="white-space:pre-wrap;word-break:break-word;">$escaped</pre>
            </body>
            </html>
        """.trimIndent()
        ensureBaseWebView().loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    private fun resolveUriDisplayName(uri: Uri): String {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val queried = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) return queried
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: ""
    }

    private fun ensureDefaultProjectScaffold(): Boolean {
        return runCatching {
            val workspace = ShellService.getWorkspaceDir(this)
            val myAppDir = File(workspace, "myapp")
            if (!myAppDir.exists() && !myAppDir.mkdirs()) {
                return false
            }
            if (!myAppDir.isDirectory) return false

            val appPhp = File(myAppDir, "app.php")
            if (!appPhp.exists()) {
                val defaultContent = runCatching {
                    assets.open("app.php").bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrElse {
                    "<?php\necho 'PHP ' . PHP_VERSION . ' is working';\n"
                }
                appPhp.writeText(defaultContent, Charsets.UTF_8)
            }
            true
        }.getOrDefault(false)
    }
}
