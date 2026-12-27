package id.junso.notapp

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var topProgress: ProgressBar
    private lateinit var statusBarScrim: View

    // Layar pembuka resmi Android tetap tampil sampai halaman NOT pertama siap, paling lama 8 detik.
    @Volatile
    private var keepSplash = true
    private val mainHandler = Handler(Looper.getMainLooper())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private lateinit var offlineOverlay: LinearLayout
    private lateinit var retryButton: Button

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingChooserParams: WebChromeClient.FileChooserParams? = null
    private var cameraOutputFile: File? = null
    private var cameraOutputUri: Uri? = null
    private var pendingWebPermission: PermissionRequest? = null
    private var firstLoadFinished = false
    private var hasMainFrameError = false
    private var lastBackPressMs = 0L
    private var askedCameraForChooser = false
    private var sawLoginPage = false
    private var lastRenderGoneMs = 0L

    // Cek detak ringan /live/pulse setiap 5 detik saat aplikasi dibuka agar popup banner
    // (NOT, Asisten Junso, LIVE, AI, pesanan) dan update APK baru langsung muncul di layar HP.
    private val foregroundPollIntervalMs = 5_000L
    private var promptedApkCode = BuildConfig.VERSION_CODE
    private val foregroundPollRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed && NotificationHelper.isInForeground()) {
                val currentUrl = try {
                    webView.url.orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                val readyForPoll = firstLoadFinished && !sawLoginPage && !currentUrl.contains("/login", ignoreCase = true)
                if (readyForPoll) {
                    val appCtx = applicationContext
                    Thread {
                        try {
                            val serverApkCode = NotificationHelper.checkRealtimePulse(appCtx)
                            if (serverApkCode > promptedApkCode) {
                                promptedApkCode = serverApkCode
                                mainHandler.post {
                                    if (!isFinishing && !isDestroyed) {
                                        AppUpdater.onResume(this@MainActivity, forced = false, bypassInterval = true)
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                            // Abaikan gangguan jaringan sementara.
                        }
                    }.start()
                }
                mainHandler.postDelayed(this, foregroundPollIntervalMs)
            }
        }
    }

    // Aplikasi membuka website utuh mulai dari Beranda sesuai akun, sama persis dengan website.
    // Fitur baru di website otomatis ikut tampil di aplikasi tanpa APK baru.
    private val startUrl = "${NotificationHelper.BASE_URL}/"

    // Tombol Cetak di website, misalnya slip packing dan laporan eksekutif: WebView tidak bisa
    // mencetak sendiri, jadi window.print diteruskan ke layar cetak Android, termasuk simpan PDF.
    // Hanya halaman crm.junso.id yang bisa memintanya.
    private val printShim =
        "(function(){if(window.JunsoAndroid&&!window.__junsoPrint){window.__junsoPrint=true;" +
            "window.print=function(){window.JunsoAndroid.postMessage('print');};}})();"
    private var printShimAtStart = false

    private val allowedExternalSchemes = setOf("https", "http", "mailto", "tel", "whatsapp")

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback ?: return@registerForActivityResult
            filePathCallback = null

            if (result.resultCode != Activity.RESULT_OK) {
                callback.onReceiveValue(null)
                cameraOutputUri = null
                cameraOutputFile = null
                return@registerForActivityResult
            }

            val data = result.data
            val uris = mutableListOf<Uri>()

            if (data?.clipData != null) {
                val clip = data.clipData!!
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { uris.add(it) }
                }
            } else if (data?.data != null) {
                uris.add(data.data!!)
            } else if (cameraOutputUri != null && cameraOutputFile?.exists() == true && (cameraOutputFile?.length() ?: 0L) > 0L) {
                uris.add(cameraOutputUri!!)
            }

            cameraOutputUri = null
            cameraOutputFile = null
            callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        }

    private val mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val req = pendingWebPermission ?: return@registerForActivityResult
            pendingWebPermission = null
            val grantedResources = mutableListOf<String>()
            for (res in req.resources) {
                if (res == PermissionRequest.RESOURCE_VIDEO_CAPTURE) {
                    if (grants[Manifest.permission.CAMERA] == true ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                    ) {
                        grantedResources.add(res)
                    }
                }
            }
            if (grantedResources.isNotEmpty()) {
                req.grant(grantedResources.toTypedArray())
            } else {
                req.deny()
            }
        }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val chooserCameraPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val params = pendingChooserParams
            pendingChooserParams = null
            if (params != null && filePathCallback != null) {
                launchFileChooserIntent(params, includeCamera = granted)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Satu layar pembuka saja: layar pembuka resmi Android, ditahan sampai halaman NOT siap.
        installSplashScreen().setKeepOnScreenCondition { keepSplash }
        mainHandler.postDelayed({ keepSplash = false }, 8_000L)

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val rootContainer = findViewById<FrameLayout>(R.id.rootContainer)
        val contentContainer = findViewById<FrameLayout>(R.id.contentContainer)
        statusBarScrim = findViewById(R.id.statusBarScrim)
        // Bar atas putih seperti header website dan bar bawah putih seperti tab bawah, keduanya dengan ikon gelap.
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.ime() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            contentContainer.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            statusBarScrim.layoutParams = statusBarScrim.layoutParams.apply { height = bars.top }
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (::webView.isInitialized) {
                webView.post {
                    webView.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('junso:android-ime',{detail:{open:$imeVisible}}));",
                        null
                    )
                }
            }
            WindowInsetsCompat.CONSUMED
        }

        webView = findViewById(R.id.webView)
        topProgress = findViewById(R.id.topProgress)
        offlineOverlay = findViewById(R.id.offlineOverlay)
        retryButton = findViewById(R.id.retryButton)

        cleanupOldCaptures()
        NotificationHelper.ensureChannel(this)
        NotificationPollWorker.ensureScheduled(this)
        requestNotificationPermissionIfNeeded()

        configureWebView()
        configureBackNavigation()

        retryButton.setOnClickListener { retryLoad() }

        val restored = if (savedInstanceState != null) webView.restoreState(savedInstanceState) else null
        if (restored != null) {
            firstLoadFinished = true
            keepSplash = false
        } else {
            webView.loadUrl(resolveInitialUrl(intent))
        }
    }

    private fun recoverFromRenderGone(dead: WebView) {
        val now = System.currentTimeMillis()
        val repeated = now - lastRenderGoneMs < 30_000L
        lastRenderGoneMs = now
        val lastUrl = dead.url
        val parent = dead.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(dead)
        val params = dead.layoutParams
        parent.removeView(dead)
        dead.destroy()

        val fresh = WebView(this).apply {
            id = R.id.webView
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        parent.addView(fresh, index, params)
        webView = fresh
        firstLoadFinished = false
        hasMainFrameError = false
        configureWebView()

        // Mogok dua kali berturut-turut di halaman yang sama: kembali ke Beranda agar tidak berulang.
        val target = if (repeated || !NotificationHelper.isTrustedCrmUrl(lastUrl ?: "")) {
            startUrl
        } else {
            lastUrl ?: startUrl
        }
        topProgress.visibility = View.VISIBLE
        webView.loadUrl(target)
        Toast.makeText(
            this,
            if (repeated) "Halaman terlalu berat untuk HP ini, kembali ke Beranda." else "Halaman dimuat ulang.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun retryLoad() {
        hasMainFrameError = false
        offlineOverlay.visibility = View.GONE
        topProgress.visibility = View.VISIBLE
        if (webView.url.isNullOrBlank() || webView.url == "about:blank") {
            webView.loadUrl(resolveInitialUrl(intent))
        } else {
            webView.reload()
        }
    }

    override fun onStart() {
        super.onStart()
        // Saat layar tanpa internet tampil, muat ulang otomatis begitu internet tersambung lagi.
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.postDelayed({
                    if (!isFinishing && offlineOverlay.isVisible) {
                        retryLoad()
                    }
                }, 800L)
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (_: Throwable) {
            networkCallback = null
        }
    }

    override fun onStop() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        networkCallback?.let { cb ->
            try {
                cm?.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
                // Sudah tidak terdaftar.
            }
        }
        networkCallback = null
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = resolveInitialUrl(intent)
        if (NotificationHelper.isTrustedCrmUrl(target)) {
            hasMainFrameError = false
            offlineOverlay.visibility = View.GONE
            webView.loadUrl(target)
        }
    }

    override fun onResume() {
        super.onResume()
        NotificationHelper.setForeground(true)
        NotificationHelper.setActiveUrl(webView.url)
        webView.onResume()
        // Mulai cek notifikasi langsung setiap 15 detik selama aplikasi tampil di layar.
        mainHandler.removeCallbacks(foregroundPollRunnable)
        mainHandler.postDelayed(foregroundPollRunnable, 3_000L)
        // Dibuka dari notifikasi "Versi baru" langsung menawarkan pemasangan.
        val forcedUpdate = intent?.getBooleanExtra(AppUpdater.EXTRA_SHOW_UPDATE, false) == true
        if (forcedUpdate) intent?.removeExtra(AppUpdater.EXTRA_SHOW_UPDATE)
        AppUpdater.onResume(this, forcedUpdate)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(foregroundPollRunnable)
        CookieManager.getInstance().flush()
        NotificationHelper.setForeground(false)
        NotificationPollWorker.enqueueQuickBackgroundCheck(this)
        webView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        pendingWebPermission?.deny()
        pendingWebPermission = null
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }

    private fun resolveInitialUrl(intent: Intent?): String {
        val fromNotif = intent?.getStringExtra(NotificationHelper.EXTRA_TARGET_URL)
        if (NotificationHelper.isTrustedCrmUrl(fromNotif)) {
            val target = NotificationHelper.normalizeTargetUrl(fromNotif)
            // Ruang yang dibuka dari notifikasi: notifikasi ruang itu dibersihkan.
            NotificationHelper.roomIdFromUrl(target)?.let { NotificationHelper.cancelRoom(this, it) }
            return target
        }
        val fromLink = intent?.dataString
        if (NotificationHelper.isTrustedCrmUrl(fromLink)) {
            return NotificationHelper.normalizeTargetUrl(fromLink)
        }
        return startUrl
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, false)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = "$userAgentString JunsoNotAndroid/${BuildConfig.VERSION_NAME}"
        }

        configurePrintBridge()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
                val host = uri.host?.lowercase(Locale.ROOT) ?: ""

                // Upgrade http://crm.junso.id ke https:// agar tidak gagal cleartext
                if (scheme == "http" && NotificationHelper.BASE_SCHEME == "https" && host == NotificationHelper.BASE_HOST) {
                    val upgraded = uri.buildUpon().scheme("https").build().toString()
                    view.loadUrl(NotificationHelper.normalizeTargetUrl(upgraded))
                    return true
                }

                // Semua halaman crm.junso.id boleh dibuka, sama seperti di website.
                // Alamat lama mode aplikasi NOT (app=not) dibuka sebagai halaman NOT website biasa.
                if (request.isForMainFrame && scheme == NotificationHelper.BASE_SCHEME && host == NotificationHelper.BASE_HOST) {
                    if (uri.getQueryParameter("app") == "not" || (uri.path ?: "").startsWith("/not-app")) {
                        view.loadUrl(NotificationHelper.normalizeTargetUrl(uri.toString()))
                        return true
                    }
                    return false
                }

                if (scheme == NotificationHelper.BASE_SCHEME && host == NotificationHelper.BASE_HOST) {
                    return false
                }

                // Tolak scheme berbahaya (file://, content://, javascript://, intent://, dll.)
                if (scheme !in allowedExternalSchemes) {
                    return true
                }

                // Tautan eksternal aman dibuka di aplikasi tujuan HP.
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Throwable) {
                    Toast.makeText(this@MainActivity, "Tidak ada aplikasi untuk membuka tautan ini.", Toast.LENGTH_SHORT).show()
                    true
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                hasMainFrameError = false
                topProgress.visibility = View.VISIBLE
                NotificationHelper.setActiveUrl(url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                NotificationHelper.setActiveUrl(url)
                NotificationHelper.roomIdFromUrl(url)?.let { NotificationHelper.cancelRoom(this@MainActivity, it) }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                CookieManager.getInstance().flush()
                topProgress.visibility = View.GONE
                NotificationHelper.setActiveUrl(url)
                NotificationHelper.roomIdFromUrl(url)?.let { NotificationHelper.cancelRoom(this@MainActivity, it) }
                if (!hasMainFrameError) {
                    offlineOverlay.visibility = View.GONE
                }
                val path = try {
                    (url ?: "").toUri().path?.lowercase(Locale.ROOT) ?: ""
                } catch (_: Throwable) {
                    ""
                }
                var justLoggedIn = false
                if (path.startsWith("/login")) {
                    if (!sawLoginPage) {
                        NotificationHelper.resetCursors(this@MainActivity)
                    }
                    sawLoginPage = true
                } else if (sawLoginPage) {
                    // Bersihkan riwayat /login agar tombol Back tidak berputar kembali ke /login
                    sawLoginPage = false
                    justLoggedIn = true
                    view?.clearHistory()
                }
                if (!firstLoadFinished) {
                    firstLoadFinished = true
                    keepSplash = false
                    NotificationHelper.syncBaselineAsync(this@MainActivity)
                } else if (justLoggedIn) {
                    NotificationHelper.syncBaselineAsync(this@MainActivity)
                }
                if (!printShimAtStart) {
                    view?.evaluateJavascript(printShim, null)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    hasMainFrameError = true
                    keepSplash = false
                    topProgress.visibility = View.GONE
                    offlineOverlay.visibility = View.VISIBLE
                }
            }

            // Mesin halaman WebView bisa mogok atau dimatikan Android saat memori HP penuh.
            // Tanpa penanganan ini seluruh aplikasi ikut tertutup paksa.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view !== webView) {
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                    return true
                }
                recoverFromRenderGone(view)
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                topProgress.progress = newProgress
                if (newProgress >= 98) {
                    topProgress.visibility = View.GONE
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val originScheme = request.origin?.scheme?.lowercase(Locale.ROOT) ?: ""
                val originHost = request.origin?.host?.lowercase(Locale.ROOT) ?: ""
                if (originScheme != NotificationHelper.BASE_SCHEME || originHost != NotificationHelper.BASE_HOST) {
                    request.deny()
                    return
                }
                val wantsVideo = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                if (!wantsVideo) {
                    request.deny()
                    return
                }
                val hasCamera = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (hasCamera) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                } else {
                    pendingWebPermission?.deny()
                    pendingWebPermission = request
                    mediaPermissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                }
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val acceptTypes = fileChooserParams.acceptTypes.filter { it.isNotBlank() }
                val wantsMediaOrAny = fileChooserParams.isCaptureEnabled ||
                    acceptTypes.isEmpty() ||
                    acceptTypes.any {
                        it.startsWith("image/") || it.startsWith("video/") || it == "*/*"
                    }
                val hasCameraPerm = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED

                if (wantsMediaOrAny && !hasCameraPerm && (!askedCameraForChooser || fileChooserParams.isCaptureEnabled)) {
                    askedCameraForChooser = true
                    pendingChooserParams = fileChooserParams
                    chooserCameraPermLauncher.launch(Manifest.permission.CAMERA)
                    return true
                }

                return launchFileChooserIntent(
                    fileChooserParams = fileChooserParams,
                    includeCamera = wantsMediaOrAny && hasCameraPerm
                )
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (!NotificationHelper.isTrustedCrmUrl(url)) {
                Toast.makeText(this, "Sumber unduhan tidak dikenal.", Toast.LENGTH_SHORT).show()
                return@setDownloadListener
            }
            try {
                val filename = URLUtil.guessFileName(url, contentDisposition, mimeType)
                val req = DownloadManager.Request(url.toUri()).apply {
                    setMimeType(mimeType)
                    val cookies = CookieManager.getInstance().getCookie(url)
                    if (!cookies.isNullOrBlank()) {
                        addRequestHeader("Cookie", cookies)
                    }
                    addRequestHeader("User-Agent", userAgent)
                    setTitle(filename)
                    setDescription("Mengunduh file dari CRM Junso...")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                }
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(req)
                Toast.makeText(this, "Mengunduh $filename...", Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
                Toast.makeText(this, "Gagal mengunduh file. Pastikan penyimpanan HP tersedia.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun configurePrintBridge() {
        val origin = setOf(NotificationHelper.BASE_URL)
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        try {
            WebViewCompat.addWebMessageListener(webView, "JunsoAndroid", origin) { _, message, _, isMainFrame, replyProxy ->
                if (!isMainFrame) return@addWebMessageListener
                val data = message.data.orEmpty()
                when {
                    data == "print" -> printCurrentPage()
                    // Ikon suara di halaman CRM: baca atau ubah mode notifikasi HP ini.
                    data == "notif-mode" -> {
                        replyProxy.postMessage("notif-mode:" + NotificationHelper.muteMode(this))
                        replyProxy.postMessage("battery-opt:" + if (isIgnoringBatteryOptimizations()) "exempt" else "restricted")
                    }
                    data.startsWith("notif-mode:") -> {
                        val saved = NotificationHelper.setMuteMode(this, data.removePrefix("notif-mode:"))
                        replyProxy.postMessage("notif-mode:$saved")
                    }
                    data == "test-notif" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            replyProxy.postMessage("test-notif:perm")
                        } else {
                            val ok = NotificationHelper.showTestNotification(this)
                            replyProxy.postMessage(if (ok) "test-notif:ok" else "test-notif:denied")
                        }
                    }
                    data == "battery-opt" -> requestIgnoreBatteryOptimizations()
                    data == "notif-settings" -> openNotificationSettings()
                    data == "check-update" -> {
                        replyProxy.postMessage("update-check:started")
                        AppUpdater.onResume(this, forced = true, bypassInterval = true, manualCheck = true)
                    }
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(webView, printShim, origin)
                printShimAtStart = true
            }
        } catch (_: Throwable) {
            printShimAtStart = false
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (_: Throwable) {
            true
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            if (!isIgnoringBatteryOptimizations()) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri())
                )
                return
            }
            Toast.makeText(this, "CRM Junso sudah bebas dari pembatasan baterai.", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
            } catch (_: Throwable) {
                Toast.makeText(this, "Buka Pengaturan HP > Aplikasi > CRM Junso > Baterai > Tidak dibatasi.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openNotificationSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())
            }
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "Buka Pengaturan HP > Aplikasi > CRM Junso > Notifikasi.", Toast.LENGTH_LONG).show()
        }
    }

    private fun printCurrentPage() {
        try {
            val manager = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val name = "Junso - " + (webView.title?.ifBlank { null } ?: "Cetak")
            manager.print(name, webView.createPrintDocumentAdapter(name), PrintAttributes.Builder().build())
        } catch (_: Throwable) {
            Toast.makeText(this, "Layar cetak tidak tersedia di HP ini.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveMimeTypes(rawTypes: List<String>): List<String> {
        val mimeMap = MimeTypeMap.getSingleton()
        val resolved = linkedSetOf<String>()
        for (raw in rawTypes) {
            val item = raw.trim().lowercase(Locale.ROOT)
            if (item.isEmpty()) continue
            if (item.contains("/")) {
                resolved.add(item)
            } else if (item.startsWith(".")) {
                val ext = item.removePrefix(".")
                val mapped = when (ext) {
                    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    "xls" -> "application/vnd.ms-excel"
                    "csv" -> "text/csv"
                    "txt" -> "text/plain"
                    else -> mimeMap.getMimeTypeFromExtension(ext)
                }
                if (!mapped.isNullOrBlank()) {
                    resolved.add(mapped)
                    if (ext == "csv") {
                        resolved.add("text/comma-separated-values")
                        resolved.add("application/csv")
                    }
                }
            }
        }
        return resolved.toList()
    }

    private fun launchFileChooserIntent(
        fileChooserParams: WebChromeClient.FileChooserParams,
        includeCamera: Boolean
    ): Boolean {
        // Jika tombol meminta kamera langsung (capture="environment") & izin kamera aktif, buka kamera langsung.
        if (fileChooserParams.isCaptureEnabled && includeCamera) {
            val camIntent = createCameraPhotoIntent()
            if (camIntent != null) {
                return try {
                    fileChooserLauncher.launch(camIntent)
                    true
                } catch (_: Throwable) {
                    launchFileChooserIntent(fileChooserParams, includeCamera = false)
                }
            }
        }

        val allowMultiple = fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val rawAccept = fileChooserParams.acceptTypes.filter { it.isNotBlank() }
        val mimeTypes = resolveMimeTypes(rawAccept)

        val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimeTypes.size == 1) mimeTypes[0] else "*/*"
            if (mimeTypes.size > 1) {
                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
            }
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
        }

        val extraIntents = mutableListOf<Intent>()
        if (includeCamera) {
            createCameraPhotoIntent()?.let { extraIntents.add(it) }
            if (mimeTypes.any { it.startsWith("video/") || it == "*/*" }) {
                extraIntents.add(Intent(MediaStore.ACTION_VIDEO_CAPTURE))
            }
        }

        val chooser = Intent.createChooser(contentIntent, "Pilih file atau kamera").apply {
            if (extraIntents.isNotEmpty()) {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toTypedArray())
            }
        }

        return try {
            fileChooserLauncher.launch(chooser)
            true
        } catch (_: Throwable) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
            Toast.makeText(this, "Pemilih file tidak tersedia di perangkat ini.", Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun createCameraPhotoIntent(): Intent? {
        return try {
            val captureDir = File(cacheDir, "captures").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val photoFile = File(captureDir, "JUNSO_$stamp.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", photoFile)
            cameraOutputFile = photoFile
            cameraOutputUri = uri
            Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("photo", uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun cleanupOldCaptures() {
        try {
            val captureDir = File(cacheDir, "captures")
            if (!captureDir.isDirectory) return
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            captureDir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        } catch (_: Throwable) {
            // Abaikan kegagalan bersih-bersih cache.
        }
    }

    private fun configureBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val list = webView.copyBackForwardList()
                val prevIndex = list.currentIndex - 1
                val prevUrl = if (prevIndex >= 0) list.getItemAtIndex(prevIndex)?.url ?: "" else ""
                val prevIsLogin = prevUrl.lowercase(Locale.ROOT).contains("/login")

                if (webView.canGoBack() && !prevIsLogin) {
                    webView.goBack()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this@MainActivity, "Tekan kembali sekali lagi untuk keluar", Toast.LENGTH_SHORT).show()
                }
            }
        })
    }
}
