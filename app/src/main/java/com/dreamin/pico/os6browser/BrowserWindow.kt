package com.dreamin.pico.os6browser

import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.pico.spatial.ui.foundation.dsl.DefaultWindowContainer
import com.pico.spatial.ui.foundation.dsl.Stage
import com.pico.spatial.ui.foundation.dsl.WindowContainer
import com.pico.spatial.ui.foundation.dsl.Placement
import com.pico.spatial.ui.foundation.dsl.launch
import com.pico.spatial.ui.platform.containers.LocalWindowContainerParamsUpdater
import com.pico.spatial.ui.platform.containers.LocalSpatialNavigator
import com.pico.spatial.ui.platform.containers.OpenStageResult
import com.pico.spatial.ui.platform.containers.SpatialNavigator
import com.pico.spatial.ui.platform.containers.StageStyle
import com.dreamin.pico.os6browser.wall.WALL_STAGE
import com.dreamin.pico.os6browser.wall.WallControls
import com.dreamin.pico.os6browser.wall.WallRoom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.pico.spatial.ui.platform.stub.SpatialLaunchActivity
import com.pico.spatial.ui.platform.containers.openWindowContainer
import org.json.JSONObject

private const val HOME = "https://ai.dreamin.cn/web/"
private const val SAVED_TAB = "browserTab"
private const val CHECK_ACTIVITY = "com.dreamin.pico.os6browser.TransparencyCheckActivity"
private const val CHECK_ACTION = "com.dreamin.pico.os6browser.CHECK_TRANSPARENCY"
private const val CHECK_DOCUMENT = "https://appassets.androidplatform.net/transparency/index.html"

// 共享空间里的库窗会遮住墙面。记录发起本次贴墙的窗口，离开时恢复同一扇窗。
private class WallOrigin(val navigator: SpatialNavigator, val activity: BrowserWindowActivity) {
    var minimized = false
    fun restore() {
        if (!minimized) return
        val restored = navigator.restoreWindowContainer()
        if (!restored) {
            val manager = activity.getSystemService(ActivityManager::class.java)
            val task = manager.appTasks.firstOrNull { it.taskInfo.taskId == activity.taskId }
            if (task != null) task.moveToFront()
            else activity.startActivity(Intent(activity, activity.javaClass).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        Log.i("DreaminWallpaper", "贴墙恢复库窗 task=${activity.taskId} sdk=$restored")
        minimized = false
    }
}
private var wallOrigin: WallOrigin? = null

class BrowserWindowApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        java.io.File(cacheDir,"wallpaper-models").listFiles()?.forEach { it.delete() }
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        launch {
            DefaultWindowContainer { WindowContents(bundle?.getString("wallpaperUrl")) }
            WindowContainer(id="Wallpaper", targetActivity=SingleWallpaperActivity::class.java,
                enableMaterialBackground=false, placement={
                    val library = containers.firstOrNull { it.id == "DreaminBrowser" }
                    val wallpapers = containers.filter { it.id == "Wallpaper" }
                    when {
                        library == null -> Placement.none()
                        wallpapers.isEmpty() -> Placement.right(library)
                        wallpapers.size == 1 -> Placement.left(library)
                        wallpapers.size == 2 -> Placement.top(library)
                        wallpapers.size == 3 -> Placement.bottom(library)
                        else -> Placement.right(wallpapers.first())
                    }
                }) { WindowContents(bundle?.getString("wallpaperUrl")) }
            WindowContainer(id="TransparencyCheck",targetActivity=TransparencyCheckActivity::class.java,
                enableMaterialBackground=false) { WindowContents(null) }
            Stage(id = WALL_STAGE) {
                val initial = bundle?.getString("wallpaperId")
                val controls = remember(initial) { WallControls(initial) }
                val navigator = LocalSpatialNavigator.current
                val scope = rememberCoroutineScope()
                val origin = remember { wallOrigin }
                DisposableEffect(Unit) {
                    origin?.let { it.minimized = it.navigator.minimizeWindowContainer() }
                    Log.i("DreaminWallpaper", "贴墙收起库窗=${origin?.minimized}")
                    onDispose {
                        origin?.restore()
                        if (wallOrigin === origin) wallOrigin = null
                    }
                }
                WallRoom(controls, onExit = { scope.launch { origin?.restore(); navigator.closeStage() } })
            }
        }
    }
}

@Composable
private fun WindowContents(initialUrl: String?) {
    val panel = LocalWindowContainerParamsUpdater.current
    val activity = LocalContext.current.windowActivity()
    val navigator = LocalSpatialNavigator.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(panel) { panel.toggleMaterialBackground(false) }
    Box(Modifier.fillMaxSize()) {
        activity.scene?.let { scene -> NativeWallpaper(scene, activity::nativeEvent) }
        AndroidView(factory = { context -> activity.createWebView(context, initialUrl) { id, requestId ->
            scope.launch {
                if (wallOrigin != null) {
                    activity.nativeEvent(JSONObject().put("type", "openWall").put("requestId", requestId).put("state", "error").put("message", "贴墙空间已打开。"))
                    return@launch
                }
                val origin = WallOrigin(navigator, activity)
                wallOrigin = origin
                val opened = try {
                    navigator.openStage(WALL_STAGE, StageStyle.Mixed, Bundle().apply { putString("wallpaperId", id) }) == OpenStageResult.Allowed
                } catch (e: CancellationException) { if (wallOrigin === origin) wallOrigin = null; throw e }
                catch (e: Exception) { Log.w("DreaminWallpaper", "无法打开贴墙空间", e); false }
                if (!opened && wallOrigin === origin) wallOrigin = null
                val reply = JSONObject().put("type", "openWall").put("requestId", requestId)
                    .put("state", if (opened) "opened" else "error")
                if (!opened) reply.put("message","系统未打开贴墙空间，请回到壁纸库后重试。")
                activity.nativeEvent(reply)
            }
        } }, modifier = Modifier.fillMaxSize())
    }
}

private tailrec fun Context.windowActivity(): BrowserWindowActivity = when (this) {
    is BrowserWindowActivity -> this
    is ContextWrapper -> baseContext.windowActivity()
    else -> error("未找到空间窗口所属的 Activity")
}

private fun Uri?.webAddress(): String? {
    if (this == null || host.isNullOrEmpty()) return null
    return when (scheme?.lowercase()) {
        "http", "https" -> toString()
        else -> null
    }
}

private fun Intent.opensTransparencyCheck(): Boolean =
    component?.className == CHECK_ACTIVITY || action == CHECK_ACTION

class SingleWallpaperActivity : BrowserWindowActivity()
class TransparencyCheckActivity : BrowserWindowActivity()

open class BrowserWindowActivity : SpatialLaunchActivity() {
    private var browser: WebView? = null
    internal var scene by mutableStateOf<WallpaperScene?>(null)
        private set
    private var bridge: WallpaperBridge? = null
    private var fileResult: ValueCallback<Array<Uri>>? = null
    private val chooseFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val files = if (result.resultCode == RESULT_OK) result.data?.let { intent ->
            val clips = intent.clipData
            (if (clips != null) (0 until clips.itemCount).mapNotNull { clips.getItemAt(it).uri }
                else listOfNotNull(intent.data)).filter { it.scheme == "content" }.distinct()
        } else null
        if (fileResult != null) bridge?.recordSelection(files.orEmpty())
        fileResult?.onReceiveValue(files?.toTypedArray()?.takeIf { it.isNotEmpty() })
        fileResult = null
    }
    private var pendingUrl: String = HOME
    private var transparencyCheck = false
    private var savedTab: Bundle? = null
    private val historyBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() { browser?.goBack() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        pendingUrl = intent.data.webAddress() ?: HOME
        transparencyCheck = intent.opensTransparencyCheck()
        if (!transparencyCheck) savedTab = savedInstanceState?.getBundle(SAVED_TAB)
        super.onCreate(savedInstanceState)
        window.setFormat(PixelFormat.TRANSLUCENT)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        onBackPressedDispatcher.addCallback(this, historyBack)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextCheck = intent.opensTransparencyCheck()
        val address = intent.data.webAddress()
        if (!nextCheck && !transparencyCheck && address == null) return
        transparencyCheck = nextCheck
        savedTab = null
        pendingUrl = address ?: HOME
        browser?.let(::loadPage)
    }

    private fun loadPage(view: WebView) {
        if (transparencyCheck) {
            // 读取同一份随包测试页；仅指定本页的本地来源，WebView 不获得文件访问权限。
            val html = assets.open("index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            view.loadDataWithBaseURL(CHECK_DOCUMENT, html, "text/html", "utf-8", CHECK_DOCUMENT)
        } else {
            view.loadUrl(pendingUrl)
        }
    }

    internal fun createWebView(context: Context, initialUrl: String?, openWall: (String, String) -> Unit): WebView = BrowserInputWebView(context).apply {
        browser = this
        if (initialUrl != null) pendingUrl = initialUrl
        bridge = WallpaperBridge(this@BrowserWindowActivity, this, openWall)
        // WebView 会从原生高度参数决定是否启用自适应内容高度；这里随系统窗口确定两轴视口。
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(Color.TRANSPARENT)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.useWideViewPort = true
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams): Boolean {
                fileResult?.onReceiveValue(null)
                fileResult = callback
                val types = params.acceptTypes.flatMap { it.split(',') }.map { it.trim() }
                    .filter { '/' in it }.distinct()
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(types.singleOrNull() ?: "*/*")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                if (types.size > 1) picker.putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                try { chooseFiles.launch(picker) }
                catch (_: android.content.ActivityNotFoundException) { callback.onReceiveValue(null); fileResult = null }
                return true
            }
        }
        webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                bridge?.detach()
                scene = null
                fileResult?.onReceiveValue(null)
                fileResult = null
            }
            override fun onPageFinished(view: WebView, url: String?) {
                bridge?.attach(url)
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && request.url.webAddress() == null

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                historyBack.isEnabled = view.canGoBack()
            }
        }
        // 还原同一窗口的页面历史，避免尺寸或配置变化时把用户送回主页。
        val previous = savedTab
        savedTab = null
        if (previous == null || restoreState(previous) == null) loadPage(this)
    }

    internal fun newWallpaper(url: String) {
        openWindowContainer("Wallpaper", tag = null, bundle = Bundle().apply { putString("wallpaperUrl", url) })
    }

    internal fun showWallpaper(newScene: WallpaperScene?) { scene = newScene }
    internal fun nativeEvent(message: JSONObject) {
        bridge?.send(message)
        if (message.optString("type") != "pose") Log.i("DreaminWallpaper", "task=$taskId ${message.optString("type")} ${message.optString("state")}")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        browser?.let { view ->
            val tab = Bundle()
            if (!transparencyCheck && view.saveState(tab) != null) outState.putBundle(SAVED_TAB, tab)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        fileResult?.onReceiveValue(null)
        fileResult = null
        bridge?.detach()
        scene = null
        val view = browser
        browser = null
        super.onDestroy()
        view?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
    }
}
