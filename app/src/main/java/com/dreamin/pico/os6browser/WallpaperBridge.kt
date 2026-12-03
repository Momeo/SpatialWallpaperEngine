package com.dreamin.pico.os6browser

import android.content.pm.ApplicationInfo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import com.dreamin.pico.os6browser.wall.works
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 端口只交给受信任的顶层文档，选取的媒体凭据按来源跨窗口共享。 */
internal class WallpaperBridge(private val activity: BrowserWindowActivity, private val view: WebView,
                               private val openWall: (String, String) -> Unit) {
    private var port: WebMessagePort? = null
    private var document: String? = null
    private val files = activity.getSharedPreferences("wallpaper-documents",Context.MODE_PRIVATE)
    private companion object {
        val sessionDocuments = mutableMapOf<String,Uri>()
    }
    private val debug = activity.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private fun trusted(uri: Uri): Boolean {
        val path = uri.path ?: return false
        if (uri.userInfo != null || !path.startsWith("/web/") ||
            path.split('/').any { it == "." || it == ".." || '\\' in it }) return false
        return (uri.scheme == "https" && uri.host == "ai.dreamin.cn" && uri.port in listOf(-1, 443)) ||
            (debug && uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == 18382)
    }

    fun detach() {
        document = null
        port?.close()
        port = null
    }

    fun attach(url: String?) {
        if (url == null || view.url != url || document == url) return
        val uri = Uri.parse(url)
        if (!trusted(uri)) return
        detach()
        val origin = uri.buildUpon().path(null).clearQuery().fragment(null).build()
        val id = UUID.randomUUID().toString()
        val pair = view.createWebMessageChannel()
        document = url
        port = pair[0]
        pair[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(sender: WebMessagePort, message: WebMessage) {
                if (sender !== port || !trusted(Uri.parse(view.url.orEmpty()))) return
                var requestId = ""
                var operation = "scene"
                try {
                    val data = message.data ?: return
                    require(data.length <= 9_000_000)
                    val request = JSONObject(data)
                    requestId = request.optString("requestId").take(120)
                    operation = request.getString("type")
                    when (operation) {
                        "openWall" -> {
                            val id = request.getString("id")
                            require(id in works) { "这件作品暂不支持贴墙。" }
                            openWall(id, requestId)
                        }
                        "openWindow" -> {
                            val dest = Uri.parse(request.getString("url"))
                            require(trusted(dest) && dest.host == uri.host && dest.port == uri.port)
                            require(dest.path == "/web/wallpapers/view.html" && !dest.getQueryParameter("id").isNullOrBlank())
                            activity.newWallpaper(dest.toString())
                            send(JSONObject().put("type","openWindow").put("state","opened").put("requestId",requestId))
                        }
                        "closeWindow" -> activity.finishAndRemoveTask()
                        "capabilities" -> send(capabilities())
                        "sceneVisibility" -> activity.scene?.takeIf { it.requestId == requestId }?.let { scene ->
                            val visible = request.getBoolean("visible")
                            if (scene.visible != visible) {
                                scene.visible = visible
                                Log.i("DreaminWallpaper", "task=${activity.taskId} ${scene.kind} visibility=$visible")
                            }
                        }
                        "playback" -> activity.scene?.let {
                            it.paused = request.optBoolean("paused",it.paused)
                            it.muted = request.optBoolean("muted",it.muted)
                        }
                        "subscribePose" -> send(JSONObject().put("type","poseAvailability")
                            .put("available",false).put("reason","shared-space"))
                        "layout" -> {
                            val fit = request.getString("fit")
                            require(fit == "cover" || fit == "contain")
                            activity.scene?.fit = fit
                        }
                        "clearScene" -> {
                            activity.showWallpaper(null)
                            send(JSONObject().put("type","scene").put("state","cleared").put("requestId",requestId))
                        }
                        "scene" -> {
                            val scope = uri.buildUpon().path(null).clearQuery().fragment(null).build().toString()+"/"
                            val scene = WallpaperScene.parse(request, { key ->
                                if (!key.startsWith("selection:")) null else
                                    sessionDocuments[scope+key] ?: files.getString(scope+key,null)?.let(Uri::parse)
                            }, debug)
                            activity.showWallpaper(scene)
                        }
                    }
                } catch (e: Exception) {
                    Log.w("DreaminWallpaper","task=${activity.taskId} 请求失败 ${e.javaClass.simpleName}")
                    send(JSONObject().put("type",operation).put("state","error").put("requestId",requestId)
                        .put("message",e.message?.take(160) ?: "当前内容无法显示"))
                }
            }
        })
        val marker = JSONObject.quote(id)
        // 原生 postWebMessage 始终只交给同一来源的主文档；子框架没有 Android 对象。
        val script = """
            (()=>{const accept=e=>{if(e.data!==$marker||!e.ports[0])return;
              window.removeEventListener('message',accept);const endpoint=e.ports[0];
              window.DreaminWallpaper=endpoint; endpoint.start();
              window.dispatchEvent(new Event('dreaminwallpaperready'));};
              window.addEventListener('message',accept);})()
        """.trimIndent()
        view.evaluateJavascript(script) {
            if (port === pair[0] && view.url == url) {
                view.postWebMessage(WebMessage(id, arrayOf(pair[1])), origin)
                send(capabilities())
            } else pair[1].close()
        }
    }

    internal fun capabilities() = JSONObject().put("type", "capabilities").put("multiWindow", true)
        .put("wallWorks", JSONArray(works))
        .put("stereo", true).put("headPose", false).put("sceneVisibility", true).put("formats", JSONArray(WallpaperScene.formats))

    fun send(message: JSONObject) {
        try { port?.postMessage(WebMessage(message.toString())) }
        catch (_: IllegalStateException) { /* 页面离开时系统可能先关闭端口。 */ }
    }

    fun recordSelection(uris: List<Uri>) {
        if (port == null || !trusted(Uri.parse(view.url.orEmpty()))) return
        val origin = Uri.parse(view.url).buildUpon().path(null).clearQuery().fragment(null).build().toString()+"/"
        val result = JSONArray()
        for (uri in uris) {
            val existing = files.all.entries.firstOrNull { it.key.startsWith(origin) && it.value == uri.toString() }
            val key = existing?.key?.removePrefix(origin) ?: "selection:" + UUID.randomUUID()
            runCatching { activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    sessionDocuments[origin+key] = uri
                    val persistent = runCatching {
                        activity.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        files.edit().putString(origin+key,uri.toString()).apply()
                    }.isSuccess
                    result.put(JSONObject().put("url", key).put("name", cursor.getString(0)).put("size", cursor.getLong(1))
                        .put("persistent",persistent))
                }
            } }.onFailure { Log.w("DreaminWallpaper","文件提供方未返回可用的元数据") }
        }
        send(JSONObject().put("type","files").put("files",result))
    }
}
