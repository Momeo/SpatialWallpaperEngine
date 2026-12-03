package com.dreamin.pico.os6browser

import android.media.MediaDataSource
import java.io.IOException
import java.net.HttpURLConnection

/** 对短循环视频保留解码器读取的块，长视频的 OSS 签名失效时按需从稳定入口续签。 */
internal class WallpaperVideoData(private val source: WallpaperAsset) : MediaDataSource() {
    private val chunkSize = 512*1024
    private val chunks = object : LinkedHashMap<Long,ByteArray>(24,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long,ByteArray>?) = size > 24
    }
    private var resolved = source.value
    private var closed = false
    private var length: Long

    init {
        val response = source.connection(range="bytes=0-0")
        try {
            resolved=response.url.toString()
            length=if (response.responseCode == 206)
                response.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1
            else response.contentLengthLong
            require(length>0) { "视频服务器未提供文件长度" }
            if (response.responseCode == 200) require(length <= chunkSize*24L) { "较大视频需要支持分段读取" }
        } finally { response.disconnect() }
    }

    override fun getSize() = length

    private fun loadChunk(start: Long): ByteArray {
        val end = minOf(length,start+chunkSize)-1
        val range = "bytes=$start-$end"
        val response: HttpURLConnection = try { source.connection(range,resolved) }
        catch (error: Exception) {
            if (resolved == source.value) throw IOException("读取视频分段失败",error)
            source.connection(range).also { resolved=it.url.toString() }
        }
        try {
            val partial=response.responseCode == 206
            if (partial) require(response.getHeaderField("Content-Range")?.startsWith("bytes $start-") == true)
            else require(length <= chunkSize*24L)
            response.inputStream.use { stream ->
                var offset=if (partial) start else 0L
                val stop=if (partial) end+1 else length
                while (offset<stop) {
                    val bytes=ByteArray(minOf(chunkSize.toLong(),stop-offset).toInt())
                    java.io.DataInputStream(stream).readFully(bytes)
                    chunks[offset]=bytes
                    offset+=bytes.size
                }
            }
            return chunks[start] ?: throw IOException("缺少视频分段")
        } finally { response.disconnect() }
    }

    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position<0 || position>=length) return -1
        if (size == 0) return 0
        val start=position/chunkSize*chunkSize
        val block=chunks[start] ?: loadChunk(start)
        val index=(position-start).toInt()
        val n=minOf(size,block.size-index)
        block.copyInto(buffer,offset,index,index+n)
        return n
    }

    @Synchronized override fun close() { closed=true; chunks.clear() }
}
