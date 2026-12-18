package bd.pro.tools

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.snackbar.Snackbar
import com.google.firebase.messaging.FirebaseMessaging
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        const val ASSET_HOST = "appassets.androidplatform.net"
        const val OFFLINE_URL = "https://$ASSET_HOST/assets/offline/index.html"
        const val UA_TAG = "ProToolsBDApp"
    }

    private lateinit var web: WebView
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var offlineBar: TextView
    private lateinit var progress: ProgressBar
    private lateinit var assetLoader: WebViewAssetLoader
    private val siteHost: String by lazy { Uri.parse(BuildConfig.SITE_URL).host ?: "" }
    private val main = Handler(Looper.getMainLooper())

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermission: PermissionRequest? = null
    private var pendingSave: Triple<ByteArray, String, String>? = null
    private var printWebView: WebView? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var docStartScriptAdded = false

    /* ---------------- result launchers ---------------- */
    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cb = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        val data = result.data
        var uris: Array<Uri>? = null
        if (result.resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            uris = if (clip != null && clip.itemCount > 0) {
                Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
            } else {
                data.data?.let { arrayOf(it) }
            }
        }
        cb.onReceiveValue(uris)
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val req = pendingPermission ?: return@registerForActivityResult
        pendingPermission = null
        if (granted) req.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) else req.deny()
    }

    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val p = pendingSave ?: return@registerForActivityResult
        pendingSave = null
        if (granted) saveBytes(p.first, p.second, p.third) else toast("ফাইল সেভ করতে অনুমতি দরকার")
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /* ---------------- lifecycle ---------------- */
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)
        swipe = findViewById(R.id.swipe)
        offlineBar = findViewById(R.id.offlineBar)
        progress = findViewById(R.id.progress)

        // Android 15+ পুরো স্ক্রিন — স্ট্যাটাস বার ও নিচের বারের জায়গা ছেড়ে দেওয়া
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        assetLoader = WebViewAssetLoader.Builder()
            .setDomain(ASSET_HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        setupWebView()
        setupSwipe()
        setupBack()
        offlineBar.setOnClickListener { web.loadUrl(OFFLINE_URL) }

        if (savedInstanceState != null) {
            web.restoreState(savedInstanceState)
        } else {
            val start = intentUrl(intent) ?: BuildConfig.SITE_URL
            web.loadUrl(if (isOnline() || isAsset(start)) start else OFFLINE_URL)
        }

        watchNetwork()
        setupPush()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intentUrl(intent)?.let { web.loadUrl(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() { super.onResume(); web.onResume() }
    override fun onPause() { web.onPause(); super.onPause(); CookieManager.getInstance().flush() }

    override fun onDestroy() {
        networkCallback?.let {
            try { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        printWebView?.destroy()
        web.destroy()
        super.onDestroy()
    }

    /* ---------------- WebView ---------------- */
    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            setSupportZoom(false)
            textZoom = 100
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            userAgentString = "$userAgentString $UA_TAG/${BuildConfig.VERSION_NAME}"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.addJavascriptInterface(AppBridge(), "ProToolsApp")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(web, HOOK_JS, setOf("*"))
                docStartScriptAdded = true
            } catch (_: Exception) {}
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                assetLoader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                handleUrl(request.url)

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                progress.visibility = View.VISIBLE
                showOfflineBar(isAsset(url), false)
            }

            override fun onPageFinished(view: WebView, url: String) {
                progress.visibility = View.GONE
                swipe.isRefreshing = false
                if (!docStartScriptAdded) view.evaluateJavascript(HOOK_JS, null)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && !isAsset(request.url.toString())) {
                    view.loadUrl(OFFLINE_URL)
                }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                if (newProgress >= 100) progress.visibility = View.GONE
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    val intent = params.createIntent().apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        val types = params.acceptTypes.flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() }
                        val mimes = types.mapNotNull { t ->
                            if (t.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.substring(1)) else t
                        }.distinct()
                        if (mimes.size == 1) type = mimes[0]
                        else if (mimes.size > 1) { type = "*/*"; putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray()) }
                        else type = "*/*"
                    }
                    fileChooser.launch(Intent.createChooser(intent, "ফাইল নির্বাচন করুন"))
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    toast("ফাইল খোলা যায়নি")
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    if (!request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) { request.deny(); return@runOnUiThread }
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    } else {
                        pendingPermission = request
                        cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                }
            }

            // window.open — প্রিন্ট পেজ বা নতুন ট্যাবের লিংক
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val child = WebView(this@MainActivity)
                child.settings.javaScriptEnabled = true
                child.settings.domStorageEnabled = true
                child.webViewClient = object : WebViewClient() {
                    var handled = false
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        handled = true
                        routeFromChild(request.url, v)
                        return true
                    }

                    override fun onPageStarted(v: WebView, url: String, favicon: Bitmap?) {
                        if (!handled && (url.startsWith("http://") || url.startsWith("https://"))) {
                            handled = true
                            v.stopLoading()
                            routeFromChild(Uri.parse(url), v)
                        }
                    }

                    override fun onPageFinished(v: WebView, url: String) {
                        if (!handled && (url.startsWith("blob:") || url.startsWith("data:"))) {
                            handled = true
                            main.postDelayed({ printWebViewContent(v) }, 900)
                        }
                    }
                }
                printWebView?.destroy()
                printWebView = child
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = child
                resultMsg.sendToTarget()
                return true
            }
        }

        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                web.evaluateJavascript("window.__ptSave && window.__ptSave(${jsString(url)}, ${jsString(name)})", null)
            } else {
                try {
                    val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val req = DownloadManager.Request(Uri.parse(url))
                        .setMimeType(mimeType)
                        .addRequestHeader("User-Agent", userAgent)
                        .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                    (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                    toast("⬇️ ডাউনলোড শুরু হয়েছে: $name")
                } catch (e: Exception) {
                    openExternal(Uri.parse(url))
                }
            }
        }
    }

    private fun routeFromChild(uri: Uri, child: WebView) {
        if (uri.host == siteHost || uri.host == ASSET_HOST) web.loadUrl(uri.toString()) else openExternal(uri)
        child.post { child.destroy() }
        if (printWebView === child) printWebView = null
    }

    private fun printWebViewContent(v: WebView) {
        try {
            val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
            val name = "ProToolsBD-" + System.currentTimeMillis()
            pm.print(name, v.createPrintDocumentAdapter(name), PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build())
        } catch (e: Exception) {
            toast("প্রিন্ট করা যায়নি")
        }
    }

    private fun handleUrl(uri: Uri): Boolean {
        val scheme = uri.scheme ?: return false
        if (scheme == "http" || scheme == "https") {
            if (uri.host == siteHost || uri.host == ASSET_HOST) {
                // অফলাইন প্যাক থেকে সাইটের লিংকে গেলে নেট না থাকলে অফলাইনেই থাকি
                if (uri.host == siteHost && !isOnline()) { toast("ইন্টারনেট নেই"); return true }
                return false
            }
            openExternal(uri); return true
        }
        if (scheme == "blob" || scheme == "data" || scheme == "about" || scheme == "javascript") return false
        if (scheme == "intent") {
            try {
                val intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                try { startActivity(intent) } catch (e: ActivityNotFoundException) {
                    intent.getStringExtra("browser_fallback_url")?.let { openExternal(Uri.parse(it)) }
                }
            } catch (_: Exception) {}
            return true
        }
        openExternal(uri) // mailto:, tel:, tg:, whatsapp: ইত্যাদি
        return true
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            toast("এই লিংক খোলার মত অ্যাপ নেই")
        }
    }

    private fun setupSwipe() {
        swipe.setColorSchemeResources(R.color.brand)
        swipe.setOnChildScrollUpCallback { _, _ -> web.scrollY > 0 }
        swipe.setOnRefreshListener {
            if (isAsset(web.url) && isOnline()) web.loadUrl(BuildConfig.SITE_URL) else web.reload()
        }
    }

    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
    }

    /* ---------------- online / offline ---------------- */
    private fun isAsset(url: String?): Boolean = url != null && Uri.parse(url).host == ASSET_HOST

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun showOfflineBar(offlineMode: Boolean, lost: Boolean) {
        when {
            offlineMode -> { offlineBar.setText(R.string.offline_bar); offlineBar.visibility = View.VISIBLE; offlineBar.isClickable = false }
            lost -> { offlineBar.setText(R.string.lost_bar); offlineBar.visibility = View.VISIBLE; offlineBar.isClickable = true }
            else -> offlineBar.visibility = View.GONE
        }
    }

    private fun watchNetwork() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.postDelayed({
                    if (isAsset(web.url)) {
                        Snackbar.make(swipe, "✅ আবার অনলাইন", Snackbar.LENGTH_LONG)
                            .setAction("সাইটে যান") { web.loadUrl(BuildConfig.SITE_URL) }.show()
                    } else showOfflineBar(false, false)
                }, 800)
            }

            override fun onLost(network: Network) {
                main.postDelayed({ if (!isOnline() && !isAsset(web.url)) showOfflineBar(false, true) }, 800)
            }
        }
        try { cm.registerDefaultNetworkCallback(cb); networkCallback = cb } catch (_: Exception) {}
    }

    /* ---------------- downloads ---------------- */
    private fun saveBytes(bytes: ByteArray, mimeIn: String, nameIn: String) {
        val name = nameIn.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "download" }
        val mime = mimeIn.ifBlank {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ProToolsBD")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException()
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IllegalStateException()
                values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                Snackbar.make(swipe, "✅ সেভ হয়েছে: Download/ProToolsBD/$name", Snackbar.LENGTH_LONG)
                    .setAction("খুলুন") { openFile(uri, mime) }.show()
            } else {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    pendingSave = Triple(bytes, mime, name)
                    storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    return
                }
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ProToolsBD")
                dir.mkdirs()
                var f = File(dir, name)
                var i = 1
                while (f.exists()) { f = File(dir, name.substringBeforeLast('.') + "($i)." + name.substringAfterLast('.', "bin")); i++ }
                f.writeBytes(bytes)
                MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), arrayOf(mime), null)
                toast("✅ সেভ হয়েছে: Download/ProToolsBD/${f.name}")
            }
        } catch (e: Exception) {
            toast("❌ ফাইল সেভ করা যায়নি")
        }
    }

    private fun openFile(uri: Uri, mime: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) {
            toast("এই ফাইল খোলার মত অ্যাপ নেই")
        }
    }

    inner class AppBridge {
        @JavascriptInterface
        fun saveFile(base64: String, mime: String, name: String) {
            val bytes = try { Base64.decode(base64, Base64.DEFAULT) } catch (e: Exception) { null }
            runOnUiThread { if (bytes != null) saveBytes(bytes, mime, name) else toast("❌ ফাইল সেভ করা যায়নি") }
        }

        @JavascriptInterface
        fun printPage() { runOnUiThread { printWebViewContent(web) } }

        @JavascriptInterface
        fun isApp(): Boolean = true

        @JavascriptInterface
        fun version(): String = BuildConfig.VERSION_NAME
    }

    /* ---------------- push notifications ---------------- */
    private fun setupPush() {
        try {
            FirebaseMessaging.getInstance().subscribeToTopic("all")
        } catch (_: Exception) {
            // google-services.json না থাকলে push বন্ধ থাকবে, অ্যাপ স্বাভাবিক চলবে
        }
        PushService.createChannel(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = getSharedPreferences("app", MODE_PRIVATE)
            if (!prefs.getBoolean("asked_notif", false)) {
                prefs.edit().putBoolean("asked_notif", true).apply()
                main.postDelayed({ notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }, 4000)
            }
        }
    }

    private fun intentUrl(intent: Intent?): String? {
        if (intent == null) return null
        intent.getStringExtra("url")?.takeIf { it.startsWith("http") }?.let { return it }
        val data = intent.data ?: return null
        return if (data.host == siteHost) data.toString() else null
    }

    /* ---------------- helpers ---------------- */
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun jsString(s: String): String =
        "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"
}

/** প্রতিটা পেজে বসানো স্ক্রিপ্ট: ব্লব/ডেটা ডাউনলোড অ্যাপে সেভ করা, window.print */
private const val HOOK_JS = """
(function(){
  if (window.__ptHook) return; window.__ptHook = 1;
  if (!window.ProToolsApp) return;
  function save(href, name){
    fetch(href).then(function(r){ return r.blob(); }).then(function(b){
      var fr = new FileReader();
      fr.onload = function(){ var s = String(fr.result); ProToolsApp.saveFile(s.slice(s.indexOf(',') + 1), b.type || '', name || 'download'); };
      fr.readAsDataURL(b);
    }).catch(function(){ alert('ফাইল সেভ করা যায়নি'); });
  }
  window.__ptSave = save;
  function isLocal(h){ return /^(blob:|data:)/.test(h || ''); }
  var oc = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function(){
    if (this.hasAttribute('download') && isLocal(this.href)) { save(this.href, this.getAttribute('download')); return; }
    return oc.apply(this, arguments);
  };
  document.addEventListener('click', function(e){
    var a = e.target && e.target.closest && e.target.closest('a[download]');
    if (a && isLocal(a.href)) { e.preventDefault(); e.stopPropagation(); save(a.href, a.getAttribute('download')); }
  }, true);
  window.print = function(){ ProToolsApp.printPage(); };
})();
"""
