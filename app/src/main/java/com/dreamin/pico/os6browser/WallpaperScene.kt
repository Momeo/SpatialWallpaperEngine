package com.dreamin.pico.os6browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.InputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal class WallpaperAsset(val value: String, val selection: Uri?, private val dev: Boolean) {
    private val approvedHosts = setOf("ai.dreamin.cn","dreamin-ai.dreamin.cn","dreamin-ai.oss-cn-hangzhou.aliyuncs.com")
    private fun allowed(address: URL): Boolean =
        address.userInfo == null && ((address.protocol == "https" && address.port in listOf(-1,443) &&
            address.host in approvedHosts && (address.host != "ai.dreamin.cn" || address.path.startsWith("/web/wallpapers/"))) ||
            (dev && address.protocol == "http" && address.host == "127.0.0.1" && address.port == 18382))

    fun connection(range: String? = null, address: String = value): HttpURLConnection {
        var url = URL(address)
        repeat(5) {
            require(allowed(url)) { "仅支持当前壁纸库的媒体地址" }
            val request = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 15000; instanceFollowRedirects = false
                // OSS 的临时签名绑定 HTTP 动词，按播放器使用的 GET 去取首字节。
                if (range != null) setRequestProperty("Range",range)
            }
            try {
                val status = request.responseCode
                if (status in 200..299) return request
                require(status in listOf(301,302,303,307,308)) { "媒体服务器返回 $status" }
                url = URL(url, request.getHeaderField("Location") ?: error("缺少媒体地址"))
                request.disconnect()
            } catch (error: Exception) { request.disconnect(); throw error }
        }
        error("媒体重定向次数过多")
    }

    private fun <T> withInput(context: Context, block: (InputStream) -> T): T {
        if (value.startsWith("data:")) {
            require(value.substringBefore(',').lowercase() in setOf("data:image/png;base64","data:image/jpeg;base64","data:image/webp;base64"))
            require(value.length < 7_000_000) { "内嵌图片过大" }
            return Base64.decode(value.substringAfter(','), Base64.DEFAULT).inputStream().use(block)
        }
        val request = if (selection == null) connection() else null
        try {
            val input: InputStream = request?.inputStream ?: context.contentResolver.openInputStream(requireNotNull(selection))
                ?: error("选取的文件不可读")
            return input.use(block)
        } finally { request?.disconnect() }
    }

    /** SDK 只能从自己的文件加载 GLB，外部纹理或缓冲区另带 URI 的模型不能独立搬运。 */
    fun cacheModel(context: Context, target: File) {
        withInput(context) { source ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64*1024)
                var total = 0L
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 64L*1024*1024) { "模型超过 64 MiB" }
                    output.write(buffer,0,count)
                }
            }
        }
        RandomAccessFile(target,"r").use { input ->
            require(input.readInt() == 0x676c5446 && Integer.reverseBytes(input.readInt()) == 2 &&
                Integer.reverseBytes(input.readInt()).toLong() == input.length()) { "需要 glTF 2.0 二进制模型" }
            val length = Integer.reverseBytes(input.readInt())
            require(length in 2..4*1024*1024 && input.readInt() == 0x4A534F4E)
            val bytes = ByteArray(length).also(input::readFully)
            val gltf = JSONObject(bytes.toString(Charsets.UTF_8))
            for (section in listOf("buffers","images")) {
                val entries = gltf.optJSONArray(section) ?: continue
                for (i in 0 until entries.length()) {
                    val address = entries.getJSONObject(i).optString("uri")
                    require(address.isEmpty() || address.startsWith("data:")) { "请选择内嵌纹理和缓冲区的 GLB" }
                }
            }
        }
    }

    fun bitmap(context: Context): Bitmap {
        val data = withInput(context) { stream ->
                val result = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(32*1024)
                while (true) {
                    val n = stream.read(chunk)
                    if (n < 0) break
                    require(result.size() + n <= 18*1024*1024) { "图片超过 18 MiB" }
                    result.write(chunk,0,n)
                }
                result.toByteArray()
        }
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data,0,data.size,info)
        require(info.outWidth > 0 && info.outHeight > 0) { "不支持的图片格式" }
        var sample = 1
        while (info.outWidth/sample > 3072 || info.outHeight/sample > 3072) sample *= 2
        return BitmapFactory.decodeByteArray(data,0,data.size,BitmapFactory.Options().apply { inSampleSize = sample })
            ?: error("图片解码失败")
    }
}

internal data class WallLayer(val asset: WallpaperAsset, val depth: Float)

internal class WallpaperScene(val kind: String, val layers: List<WallLayer>, val depthMap: WallpaperAsset?,
    val layout: String, val aspect: Float?, val requestId: String, initialFit: String, val yaw: Float, val pitch: Float) {
    val generation = UUID.randomUUID().toString()
    var paused by mutableStateOf(false)
    var visible by mutableStateOf(true)
    var muted by mutableStateOf(true)
    var fit by mutableStateOf(initialFit)

    fun event(state: String, message: String? = null): JSONObject = JSONObject()
        .put("type","scene").put("state",state).put("kind",kind).put("requestId",requestId)
        .also { if (message != null) it.put("message",message.take(160)) }

    companion object {
        val formats = listOf("layers","depth-image","stereo-image","stereo-video","model")

        fun parse(input: JSONObject, selected: (String) -> Uri?, debug: Boolean): WallpaperScene {
            fun asset(value: String): WallpaperAsset {
                val uri = selected(value)
                require(uri != null || value.startsWith("data:image/") || value.startsWith("https://") ||
                    (debug && value.startsWith("http://127.0.0.1:18382/"))) { "不支持此媒体地址" }
                return WallpaperAsset(value,uri,debug)
            }
            val kind = input.optString("kind","layers")
            require(kind in formats) { "不支持此壁纸类型" }
            val layout = input.optString("layout","sbs")
            if (kind.startsWith("stereo-")) require(layout == "sbs" || layout == "tb")
            val aspect = if (input.has("aspect")) input.getDouble("aspect").toFloat() else null
            require(aspect == null || (aspect.isFinite() && aspect in .1f..10f))
            val fit = input.optString("fit","contain")
            require(fit in listOf("cover","contain"))
            val layers = if (kind == "layers") {
                val list = input.getJSONArray("layers")
                require(list.length() in 1..8) { "壁纸支持 1 至 8 层" }
                (0 until list.length()).map { i ->
                    val item = list.getJSONObject(i)
                    val depth = item.getDouble("depth").toFloat()
                    require(depth.isFinite() && depth in 0f..10f)
                    WallLayer(asset(item.getString("url")),depth)
                }.sortedByDescending { it.depth }
            } else listOf(WallLayer(asset(input.getString("url")),0f))
            val depthMap = if (kind == "depth-image") asset(input.getString("depthUrl")) else null
            val yaw = input.optDouble("yaw",0.0).toFloat()
            val pitch = input.optDouble("pitch",18.0).toFloat()
            require(yaw.isFinite() && pitch.isFinite())
            return WallpaperScene(kind,layers,depthMap,layout,aspect,input.optString("requestId").take(120),fit,yaw%360f,pitch%360f)
        }
    }
}
