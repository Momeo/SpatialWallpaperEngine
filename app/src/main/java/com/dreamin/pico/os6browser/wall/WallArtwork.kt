@file:OptIn(com.pico.spatial.core.annotation.ExperimentalSpatialApi::class)
package com.dreamin.pico.os6browser.wall

import android.content.Context
import android.media.MediaPlayer
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.withFrameNanos
import com.dreamin.pico.os6browser.WallpaperAsset
import com.dreamin.pico.os6browser.WallpaperVideoData
import com.dreamin.pico.os6browser.startModelAnimation
import com.pico.spatial.core.ecs.*
import com.pico.spatial.core.ecs.animation.AnimationPlaybackController
import com.pico.spatial.core.ecs.resource.*
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.min

internal val works = listOf("venice-sunset","observatory-layers","woodland-cinema","flying-carrot")
private const val ORIGIN = "https://ai.dreamin.cn"

internal suspend fun readCatalog(): Map<String,JSONObject> = withContext(Dispatchers.IO) {
    val connection = WallpaperAsset("$ORIGIN/web/wallpapers/catalog.json",null,false).connection()
    try {
        val list = JSONArray(connection.inputStream.bufferedReader().use { it.readText() })
        (0 until list.length()).map(list::getJSONObject).associateBy { it.getString("id") }
    } finally { connection.disconnect() }
}

private fun asset(path: String): WallpaperAsset {
    require(path.startsWith("/web/wallpapers/media/"))
    return WallpaperAsset(ORIGIN+path,null,false)
}

internal class WallArtwork(private val context: Context, parent: Entity, private val mount: Mount,
                          private val onVideoError: () -> Unit) {
    private val root = Entity().also(parent::addChild)
    private val resources = mutableListOf<Resource>()
    private val controllers = mutableListOf<AnimationPlaybackController>()
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var source: WallpaperVideoData? = null
    private var modelFile: File? = null
    private var closed = false
    private fun <T:Resource> keep(r:T):T = r.also(resources::add)

    private fun quad(z:Float): MeshResource {
        val x = mount.width*.5f; val y = mount.height*.5f
        return keep(MeshResource.createWithMeshModel(MeshModel(
            listOf(Vector3(-x,y,z),Vector3(x,y,z),Vector3(-x,-y,z),Vector3(x,-y,z)),
            listOf(0,2,1,1,2,3), normals=List(4){Vector3(0f,0f,1f)},
            uv0=listOf(Vector2(0f,1f),Vector2(1f,1f),Vector2(0f,0f),Vector2(1f,0f))
        ),name="wall-art"))
    }

    private fun base() {
        val matte = keep(UnlitMaterial.create()).apply { setBaseColor(Color4(.035f,.041f,.039f,1f)) }
        val rim = keep(MeshResource.createBox(Vector3(mount.width+.032f,mount.height+.032f,.008f)))
        root.addChild(ModelEntity(rim,matte).apply { components[TransformComponent::class.java]?.position=Vector3(0f,0f,.004f) })
    }

    suspend fun load(entry:JSONObject) {
        base()
        when(entry.getString("kind")) {
            "scene" -> model(asset(entry.getString("src")))
            "video" -> film(asset(entry.getString("src")),entry.getString("layout"))
            else -> {
                val layers = entry.optJSONArray("layers")
                if (layers==null) photo(entry.getString("src"),.012f)
                else {
                    val far = layers.getJSONObject(0).getDouble("depth").toFloat()
                    val near = layers.getJSONObject(layers.length()-1).getDouble("depth").toFloat()
                    for(i in 0 until layers.length()) {
                        val l=layers.getJSONObject(i)
                        photo(l.getString("url"),.012f+.075f*(far-l.getDouble("depth").toFloat())/(far-near).coerceAtLeast(.001f))
                    }
                }
            }
        }
        Log.i("WallShowcase","ART ${entry.getString("id")} width=${mount.width} wallPoint=${mount.point}")
    }

    private suspend fun photo(path:String,z:Float) {
        val bitmap=withContext(Dispatchers.IO){ asset(path).bitmap(context) }
        val tex=keep(TextureResource.create(bitmap))
        val material=keep(UnlitMaterial.create(BlendingMode.TRANSPARENT)).apply {
            setBaseColorTexture(tex);setApplyToneMapping(false);setDepthWrite(false);setCullingMode(MaterialCullingMode.NONE)
        }
        root.addChild(ModelEntity(quad(z),material))
    }

    private suspend fun model(src:WallpaperAsset) {
        // 用暖白衬板承托浮雕，侧光让驾驶舱和机翼离开墙面的厚度清晰可见。
        val paper=keep(UnlitMaterial.create()).apply {
            setBaseColor(Color4(.86f,.80f,.68f,1f));setApplyToneMapping(false)
        }
        root.addChild(ModelEntity(quad(.012f),paper))
        root.addChild(Entity().apply {
            components.set(DirectionalLightComponent(Color4(1f,.93f,.82f,1f),1100f))
            components[TransformComponent::class.java]?.quaternion=EulerAngles(-32f,-38f,0f).toQuat()
        })
        root.addChild(Entity().apply {
            components.set(DirectionalLightComponent(Color4(.77f,.86f,1f,1f),230f))
            components[TransformComponent::class.java]?.quaternion=EulerAngles(9f,50f,0f).toQuat()
        })
        val file=File.createTempFile("wall-showcase-", ".glb",context.cacheDir)
        modelFile=file
        withContext(Dispatchers.IO){src.cacheModel(context,file)}
        val holder=Entity().also(root::addChild)
        val facing=Entity().also(holder::addChild)
        val art=Entity.loadSuspend(file)
        facing.addChild(art)
        facing.components[TransformComponent::class.java]?.quaternion=EulerAngles(8f,-14f,0f).toQuat()
        repeat(3){withFrameNanos{}}
        val bounds=facing.getVisualBounds(holder)
        val extent=bounds.max-bounds.min
        val scale=min(mount.width*.84f/extent.x.coerceAtLeast(.001f),mount.height*.78f/extent.y.coerceAtLeast(.001f))
        holder.components[TransformComponent::class.java]?.apply {
            scaleVector=Vector3(scale,scale,scale)
            position=Vector3(-bounds.center.x*scale,-bounds.center.y*scale,.025f-bounds.min.z*scale)
        }
        controllers+=startModelAnimation(art)
    }

    private suspend fun film(src:WallpaperAsset,layout:String) {
        val data=withContext(Dispatchers.IO){WallpaperVideoData(src)}
        source=data
        val mode=if(layout=="tb")VideoDimensionMode.TOP_AND_DOWN else VideoDimensionMode.SIDE_BY_SIDE
        val material=keep(VideoMaterial(BlendingMode.OPAQUE,mode,MaterialCullingMode.NONE))
        val tex=keep(SurfaceRenderTexture());tex.toGlobal();material.bindSurfaceRenderTexture(tex)
        val output=requireNotNull(tex.acquireSurface());surface=output
        val actor=Entity().also(root::addChild)
        val component=VideoComponent(quad(.012f),material)
        component.setDisplayMode(DisplayMode.STEREO);actor.components.set(component)
        val media=MediaPlayer();player=media
        media.setSurface(output);media.setDataSource(data);media.isLooping=true;media.setVolume(0f,0f)
        media.setOnPreparedListener { if(!closed) it.start() }
        media.setOnInfoListener { _,what,_ -> if(what==MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) Log.i("WallShowcase","VIDEO first decoded frame");false }
        media.setOnErrorListener { _,what,extra ->
            if (!closed) onVideoError()
            Log.e("WallShowcase","VIDEO error $what/$extra");true
        }
        media.prepareAsync()
    }

    fun close() {
        closed=true
        player?.release();surface?.release();source?.close()
        controllers.forEach { it.close() };root.destroy()
        resources.asReversed().forEach { it.close() };modelFile?.delete()
    }
}
