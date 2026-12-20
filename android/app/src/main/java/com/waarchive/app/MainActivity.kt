package com.waarchive.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.net.URI
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var contentRoot: FrameLayout
    private lateinit var webView: WebView
    private lateinit var webProgress: ProgressBar
    private lateinit var loginServerBar: LinearLayout
    private lateinit var loginServerHost: TextView
    private lateinit var errorView: View
    private lateinit var errorDetail: TextView
    private lateinit var setupView: View
    private lateinit var serverInput: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnCancelSetup: Button
    private lateinit var setupError: TextView
    private lateinit var fullscreenContainer: FrameLayout

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var currentServerUrl: String? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingMicRequest: PermissionRequest? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var webLoadedOnce = false

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = fileUploadCallback
        fileUploadCallback = null
        if (cb == null) return@registerForActivityResult
        if (result.resultCode != RESULT_OK || result.data == null) {
            cb.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data!!
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        }
        if (uris.isEmpty()) {
            data.data?.let { uris.add(it) }
        }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingMicRequest
        pendingMicRequest = null
        if (req == null) return@registerForActivityResult
        if (granted) req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else req.deny()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(Color.BLACK)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        contentRoot = findViewById(R.id.contentRoot)
        webView = findViewById(R.id.webView)
        webProgress = findViewById(R.id.webProgress)
        loginServerBar = findViewById(R.id.loginServerBar)
        loginServerHost = findViewById(R.id.loginServerHost)
        errorView = findViewById(R.id.errorView)
        errorDetail = findViewById(R.id.errorDetail)
        setupView = findViewById(R.id.setupView)
        serverInput = findViewById(R.id.serverInput)
        btnConnect = findViewById(R.id.btnConnect)
        btnCancelSetup = findViewById(R.id.btnCancelSetup)
        setupError = findViewById(R.id.setupError)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)

        ViewCompat.setOnApplyWindowInsetsListener(contentRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        configureWebView()
        setupListeners()
        setupBackNavigation()

        currentServerUrl = prefs.getString(KEY_SERVER_URL, null)?.takeIf { it.isNotBlank() }
        if (intent?.action == ACTION_CHANGE_SERVER || currentServerUrl == null) {
            showSetup(allowCancel = currentServerUrl != null)
        } else {
            openServer(currentServerUrl!!)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_CHANGE_SERVER) {
            showSetup(allowCancel = currentServerUrl != null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.setBackgroundColor(Color.BLACK)
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        webView.addJavascriptInterface(AndroidBridge(), "WAAndroid")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                val scheme = request.url.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    openExternal(request.url)
                    return true
                }
                if (ServerUrl.sameOrigin(url, currentServerUrl)) {
                    return false
                }
                openExternal(request.url)
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                errorView.visibility = View.GONE
                updateLoginBar(url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                webProgress.visibility = View.GONE
                CookieManager.getInstance().flush()
                updateLoginBar(url)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                updateLoginBar(url)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (!request.isForMainFrame) return
                if (error.errorCode == ERROR_UNKNOWN) return
                showError(error.description?.toString().orEmpty())
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress in 1..99 && setupView.visibility != View.VISIBLE) {
                    webProgress.visibility = View.VISIBLE
                    webProgress.progress = newProgress
                } else {
                    webProgress.visibility = View.GONE
                }
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    val types = fileChooserParams.acceptTypes.filter { it.isNotBlank() }
                    type = if (types.size == 1) types[0] else "*/*"
                    if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                    if (fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, null))
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val temp = WebView(this@MainActivity)
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                        val uri = req.url
                        if (ServerUrl.sameOrigin(uri.toString(), currentServerUrl)) {
                            webView.loadUrl(uri.toString())
                        } else {
                            openExternal(uri)
                        }
                        v.destroy()
                        return true
                    }
                }
                transport.webView = temp
                resultMsg.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                if (!ServerUrl.sameOrigin(request.origin.toString(), currentServerUrl)) {
                    request.deny()
                    return
                }
                if (PermissionRequest.RESOURCE_AUDIO_CAPTURE !in request.resources) {
                    request.deny()
                    return
                }
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    pendingMicRequest?.deny()
                    pendingMicRequest = request
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                fullscreenContainer.addView(view)
                fullscreenContainer.visibility = View.VISIBLE
                setSystemBarsHidden(true)
            }

            override fun onHideCustomView() {
                val view = customView ?: return
                fullscreenContainer.removeView(view)
                fullscreenContainer.visibility = View.GONE
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                setSystemBarsHidden(false)
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            downloadFile(url, userAgent, contentDisposition, mimetype)
        }
    }

    private fun setupListeners() {
        btnConnect.setOnClickListener { submitServerUrl() }
        serverInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submitServerUrl()
                true
            } else {
                false
            }
        }
        btnCancelSetup.setOnClickListener {
            hideKeyboard()
            setupView.visibility = View.GONE
            if (webLoadedOnce) {
                webView.visibility = View.VISIBLE
                updateLoginBar(webView.url)
            } else {
                currentServerUrl?.let { openServer(it) }
            }
        }
        loginServerBar.setOnClickListener { showSetup(allowCancel = true) }
        findViewById<Button>(R.id.btnRetry).setOnClickListener {
            errorView.visibility = View.GONE
            webView.visibility = View.VISIBLE
            if (webView.url.isNullOrBlank()) {
                currentServerUrl?.let { openServer(it) }
            } else {
                webView.reload()
            }
        }
        findViewById<Button>(R.id.btnErrorChangeServer).setOnClickListener {
            showSetup(allowCancel = true)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    webView.webChromeClient?.onHideCustomView()
                    return
                }
                if (setupView.visibility == View.VISIBLE && currentServerUrl != null) {
                    btnCancelSetup.performClick()
                    return
                }
                if (webView.visibility == View.VISIBLE && webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun showSetup(allowCancel: Boolean) {
        setupError.text = ""
        serverInput.setText(currentServerUrl.orEmpty())
        serverInput.setSelection(serverInput.text.length)
        btnConnect.isEnabled = true
        btnConnect.setText(R.string.btn_continue)
        btnCancelSetup.visibility = if (allowCancel) View.VISIBLE else View.GONE
        loginServerBar.visibility = View.GONE
        errorView.visibility = View.GONE
        setupView.visibility = View.VISIBLE
    }

    private fun submitServerUrl() {
        val normalized = ServerUrl.normalize(serverInput.text.toString())
        if (normalized == null) {
            setupError.setText(R.string.err_invalid_url)
            return
        }
        hideKeyboard()
        setupError.text = ""
        btnConnect.isEnabled = false
        btnConnect.setText(R.string.btn_connecting)

        ioExecutor.execute {
            val result = ServerUrl.probe(normalized)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnConnect.isEnabled = true
                btnConnect.setText(R.string.btn_continue)
                when (result) {
                    is ProbeResult.Ok -> {
                        val changed = currentServerUrl != result.resolvedUrl
                        currentServerUrl = result.resolvedUrl
                        prefs.edit().putString(KEY_SERVER_URL, result.resolvedUrl).apply()
                        setupView.visibility = View.GONE
                        if (changed) webView.clearHistory()
                        openServer(result.resolvedUrl)
                    }
                    is ProbeResult.Error -> {
                        val resId = when (result.kind) {
                            ProbeResult.ErrorKind.INVALID_URL -> R.string.err_invalid_url
                            ProbeResult.ErrorKind.NOT_WA_SERVER -> R.string.err_not_wa
                            ProbeResult.ErrorKind.TLS -> R.string.err_tls
                            ProbeResult.ErrorKind.TIMEOUT -> R.string.err_timeout
                            ProbeResult.ErrorKind.UNREACHABLE -> R.string.err_unreachable
                        }
                        setupError.setText(resId)
                    }
                }
            }
        }
    }

    private fun openServer(url: String) {
        webLoadedOnce = true
        setupView.visibility = View.GONE
        errorView.visibility = View.GONE
        webView.visibility = View.VISIBLE
        loginServerHost.text = ServerUrl.hostLabel(url)
        webView.loadUrl("$url/")
    }

    private fun showError(detail: String) {
        if (setupView.visibility == View.VISIBLE) return
        webProgress.visibility = View.GONE
        loginServerBar.visibility = View.GONE
        webView.visibility = View.GONE
        val host = currentServerUrl?.let { ServerUrl.hostLabel(it) }.orEmpty()
        errorDetail.text = if (detail.isNotBlank()) "$host\n$detail" else getString(R.string.err_unreachable)
        errorView.visibility = View.VISIBLE
    }

    private fun updateLoginBar(url: String?) {
        if (setupView.visibility == View.VISIBLE || errorView.visibility == View.VISIBLE) {
            loginServerBar.visibility = View.GONE
            return
        }
        val path = runCatching { URI(url ?: "").path }.getOrNull()
        val onLogin = path == "/login"
        if (onLogin && currentServerUrl != null) {
            loginServerHost.text = ServerUrl.hostLabel(currentServerUrl!!)
            loginServerBar.visibility = View.VISIBLE
        } else {
            loginServerBar.visibility = View.GONE
        }
    }

    private fun downloadFile(url: String, userAgent: String, contentDisposition: String, mimetype: String) {
        val uri = Uri.parse(url)
        if (uri.scheme !in setOf("http", "https")) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val filename = URLUtil.guessFileName(url, contentDisposition, mimetype)
            val request = DownloadManager.Request(uri).apply {
                setTitle(filename)
                setMimeType(mimetype)
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                if (userAgent.isNotBlank()) addRequestHeader("User-Agent", userAgent)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
            }
            val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            Toast.makeText(this, getString(R.string.download_started, filename), Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: Exception) {
        }
    }

    private fun setSystemBarsHidden(hidden: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hidden) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(serverInput.windowToken, 0)
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun changeServer() {
            runOnUiThread {
                if (ServerUrl.sameOrigin(webView.url, currentServerUrl)) {
                    showSetup(allowCancel = true)
                }
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "wa_archive_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val ACTION_CHANGE_SERVER = "com.waarchive.app.CHANGE_SERVER"
    }
}
