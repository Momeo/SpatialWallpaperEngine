@file:OptIn(com.pico.spatial.core.annotation.ExperimentalSpatialApi::class)
package com.dreamin.pico.os6browser

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaPlayer
import android.graphics.Canvas
import android.graphics.Rect
import java.io.File
import android.view.Surface
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.*
import com.pico.spatial.core.ecs.animation.AnimationPlaybackController
import com.pico.spatial.core.ecs.resource.*
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector2
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.ui.design.stereoImage.StereoImage
import com.pico.spatial.ui.design.stereoImage.TextureLayout
import com.pico.spatial.ui.foundation.content.SpatialView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.min

@Composable
internal fun NativeWallpaper(scene: WallpaperScene, notify: (JSONObject) -> Unit) = key(scene.generation) {
    val context = LocalContext.current
    val callback by rememberUpdatedState(notify)
    if (scene.kind == "model") ModelWallpaper(context,scene,callback)
    else PanelWallpaper(context,scene,callback)
}

@Composable
private fun ModelWallpaper(context: Context, scene: WallpaperScene, callback: (JSONObject) -> Unit) {
    val directory = remember(context) { File(context.cacheDir,"wallpaper-models").apply { mkdirs() } }
    val file = remember(scene.generation) { File(directory,scene.generation+".glb") }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(file) {
        try {
            withContext(Dispatchers.IO) { scene.layers.single().asset.cacheModel(context,file) }
            loaded = true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { callback(scene.event("error",e.message ?: "模型读取失败")) }
        finally { if (!loaded) file.delete() }
    }
    DisposableEffect(file) { onDispose { file.delete() } }
    if (loaded) {
        var size by remember { mutableStateOf(IntSize.Zero) }
        var content by remember { mutableStateOf<SpatialViewContent?>(null) }
        var viewport by remember { mutableStateOf<Entity?>(null) }
        var bounds by remember { mutableStateOf<BoundingBox?>(null) }
        var holder by remember { mutableStateOf<Entity?>(null) }
        var animations by remember { mutableStateOf(emptyList<AnimationPlaybackController>()) }
        SpatialView(modifier=Modifier.fillMaxSize().onSizeChanged { size=it },initial={ value,_ -> content=value })
        LaunchedEffect(content) {
            val space=content ?: return@LaunchedEffect
            val root=Entity()
            space.addEntity(root)
            try {
                val group=Entity()
                root.addChild(group)
                val model=Entity.loadSuspend(file)
                val facing = Entity()
                group.addChild(facing)
                facing.addChild(model)
                facing.components[TransformComponent::class.java]?.quaternion = EulerAngles(scene.pitch,scene.yaw,0f).toQuat()
                repeat(3) { withFrameNanos { } }
                bounds=facing.getVisualBounds(group)
                holder=group
                viewport=root
                animations = startModelAnimation(model)
                kotlinx.coroutines.awaitCancellation()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { callback(scene.event("error",e.message ?: "模型加载失败")) }
            finally {
                animations.forEach { it.close() }
                animations=emptyList()
                root.destroy()
            }
        }
        LaunchedEffect(scene.paused,animations) {
            for (controller in animations) {
                if (scene.paused) controller.pause() else if (controller.isPaused()) controller.resume()
            }
        }
        LaunchedEffect(scene.visible,viewport) { viewport?.enabled = scene.visible }
        LaunchedEffect(bounds,size,scene.fit) {
            val box=bounds ?: return@LaunchedEffect
            val space=content ?: return@LaunchedEffect
            val root=viewport ?: return@LaunchedEffect
            val group=holder ?: return@LaunchedEffect
            if (size == IntSize.Zero) return@LaunchedEffect
            try {
                val origin=space.convertPosition(Vector3(0f,0f,0f),ViewCoordinateSpace.Local,root)
                val right=space.convertPosition(Vector3(size.width.toFloat(),0f,0f),ViewCoordinateSpace.Local,root)-origin
                val down=space.convertPosition(Vector3(0f,size.height.toFloat(),0f),ViewCoordinateSpace.Local,root)-origin
                val extent=box.max-box.min
                val fraction=if (scene.fit == "cover") .90f else .73f
                val scale=minOf(fraction*right.length()/extent.x.coerceAtLeast(.001f),
                    fraction*down.length()/extent.y.coerceAtLeast(.001f),
                    min(.38f,right.length()*.42f)/extent.z.coerceAtLeast(.001f))
                require(scale.isFinite() && scale > 0f) { "模型缺少有效的空间边界" }
                val center=origin+right*.5f+down*.48f
                val zShift=.006f+extent.z*.5f*scale
                group.components[TransformComponent::class.java]?.apply {
                    scaleVector=Vector3(scale,scale,scale)
                    position=center-box.center*scale+Vector3(0f,0f,zShift)
                }
                withFrameNanos { }; callback(scene.event("ready"))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { callback(scene.event("error",e.message ?: "模型定位失败")) }
        }
    }
}

/** 播放模型的第一段动画。同一片段如分属多个节点，就同步启动这些节点。 */
internal fun startModelAnimation(model: Entity): List<AnimationPlaybackController> {
    val pending = ArrayDeque<Entity>()
    val clips = mutableListOf<Pair<Entity,AnimationResource>>()
    pending.addLast(model)
    while (pending.isNotEmpty()) {
        val entity = pending.removeFirst()
        val resources = entity.getAnimationResources()
        resources.firstOrNull()?.let { clips.add(entity to it) }
        entity.getChildren().forEach { pending.addLast(it) }
    }
    val first = clips.firstOrNull()?.second?.getName()
    val controllers = clips.filter { it.second.getName()==first }.map { (entity,clip) ->
        entity.playAnimation(clip.repeat(-1))
    }
    android.util.Log.i("DreaminWallpaper", "model animation targets=${controllers.size}")
    return controllers
}

@Composable
private fun PanelWallpaper(context: Context, scene: WallpaperScene, callback: (JSONObject) -> Unit) {
    var images by remember { mutableStateOf<List<Bitmap>?>(null) }
    var depth by remember { mutableStateOf<Bitmap?>(null) }
    var video by remember { mutableStateOf<WallpaperAsset?>(null) }
    var videoData by remember { mutableStateOf<WallpaperVideoData?>(null) }
    LaunchedEffect(Unit) {
        try {
            if (scene.kind == "stereo-video") {
                val asset = scene.layers.single().asset
                if (asset.selection == null) videoData = withContext(Dispatchers.IO) { WallpaperVideoData(asset) }
                video = asset
                images = emptyList()
            } else {
                val decoded = withContext(Dispatchers.IO) {
                    scene.layers.map { it.asset.bitmap(context) } to scene.depthMap?.bitmap(context)
                }
                depth = decoded.second
                images = decoded.first
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { callback(scene.event("error", e.message ?: "载入失败")) }
    }
    DisposableEffect(videoData) { val source = videoData; onDispose { source?.close() } }
    images?.let { bitmaps ->
        if (scene.kind == "stereo-image") {
            val original = bitmaps.single()
            val aspect = scene.aspect ?: eyeAspect(original.width,original.height,scene.layout)
            BoxWithConstraints(modifier=Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                val viewport = maxWidth.value / maxHeight.value.coerceAtLeast(1f)
                val source = remember(original,scene.fit,viewport) {
                    if (scene.fit == "cover") cropStereo(original,scene.layout,aspect,viewport) else original
                }
                val bitmap = remember(source) { source.asImageBitmap() }
                if (scene.visible) {
                    StereoImage(bitmap, if (scene.layout=="tb") TextureLayout.TopAndBottom else TextureLayout.SideBySide,
                        if (scene.fit == "cover") Modifier.fillMaxSize() else Modifier.aspectRatio(aspect))
                }
                LaunchedEffect(bitmap) { withFrameNanos { }; withFrameNanos { }; callback(scene.event("ready")) }
            }
        } else {
            var size by remember { mutableStateOf(IntSize.Zero) }
            var content by remember { mutableStateOf<SpatialViewContent?>(null) }
            var runtime by remember { mutableStateOf<SceneGeometry?>(null) }
            SpatialView(modifier=Modifier.fillMaxSize().onSizeChanged { size=it }, initial={ value,_ -> content=value })
            DisposableEffect(content) {
                val geometry = content?.let { value ->
                    runCatching { SceneGeometry(context,value,scene,bitmaps,depth,video,videoData) { callback(it) } }
                        .onFailure { callback(scene.event("error",it.message ?: "创建空间图层失败")) }.getOrNull()
                }
                runtime = geometry
                onDispose { geometry?.close() }
            }
            LaunchedEffect(size,runtime,scene.fit) {
                val geometry = runtime ?: return@LaunchedEffect
                if (size.width<=0 || size.height<=0) return@LaunchedEffect
                try {
                    withFrameNanos { }
                    geometry.resize(size)
                    if (scene.kind != "stereo-video") { withFrameNanos { }; callback(scene.event("ready")) }
                } catch(e: CancellationException) { throw e }
                catch(e: Exception) { callback(scene.event("error", e.message ?: "无法换算窗口面积")) }
            }
            LaunchedEffect(scene.paused, scene.muted, runtime) { runtime?.updatePlayback() }
            LaunchedEffect(scene.visible,runtime) { runtime?.setVisible(scene.visible) }
        }
    }
}

private fun eyeAspect(width: Int, height: Int, layout: String): Float =
    width.toFloat()/height.coerceAtLeast(1) * if (layout == "sbs") .5f else 2f

/** 分别裁两只眼的子图，边缘不会从另一只眼借像素。 */
private fun cropStereo(input: Bitmap, layout: String, aspect: Float, viewport: Float): Bitmap {
    val horizontal = layout == "sbs"
    val eyeW = if (horizontal) input.width/2 else input.width
    val eyeH = if (horizontal) input.height else input.height/2
    val w = (eyeW*min(1f,viewport/aspect)).toInt().coerceAtLeast(1)
    val h = (eyeH*min(1f,aspect/viewport)).toInt().coerceAtLeast(1)
    if (w == eyeW && h == eyeH) return input
    val bitmap = Bitmap.createBitmap(if (horizontal) w*2 else w,if (horizontal) h else h*2,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    for (eye in 0..1) {
        val x = (eyeW-w)/2 + if (horizontal) eye*eyeW else 0
        val y = (eyeH-h)/2 + if (horizontal) 0 else eye*eyeH
        val dx = if (horizontal) eye*w else 0
        val dy = if (horizontal) 0 else eye*h
        canvas.drawBitmap(input,Rect(x,y,x+w,y+h),Rect(dx,dy,dx+w,dy+h),null)
    }
    return bitmap
}

/** 实体、网格、纹理、视频解码器都归当前窗口所有，换片和关窗时一起释放。 */
private class SceneGeometry(private val context: Context, private val content: SpatialViewContent,
    private val scene: WallpaperScene, private val images: List<Bitmap>, private val depthMap: Bitmap?,
    private val video: WallpaperAsset?, private val videoData: WallpaperVideoData?, private val report: (JSONObject) -> Unit) {
    private val root = Entity()
    private val resources = mutableListOf<Resource>()
    private val meshes = mutableListOf<MeshResource>()
    private var player: MediaPlayer? = null
    private var prepared = false
    private var mediaAspect: Float? = null
    private var lastSize = IntSize.Zero
    private var output: Surface? = null
    private var closed = false
    private fun <T:Resource> own(resource: T): T = resource.also { resources += it }

    init { content.addEntity(root) }

    /** 空间实体临时让位给网页菜单。媒体解码器和网格继续持有各自的状态。 */
    fun setVisible(visible: Boolean) { if (!closed) root.enabled = visible }

    fun resize(size: IntSize) {
        lastSize = size
        val zero = content.convertPosition(Vector3(0f,0f,0f),ViewCoordinateSpace.Local,root)
        val right = content.convertPosition(Vector3(size.width.toFloat(),0f,0f),ViewCoordinateSpace.Local,root)-zero
        val down = content.convertPosition(Vector3(0f,size.height.toFloat(),0f),ViewCoordinateSpace.Local,root)-zero
        val width = right.length(); val height = down.length()
        require(width > .001f && height > .001f && width.isFinite() && height.isFinite()) { "空间窗口尚未提供有效尺寸" }
        val normal = Vector3.cross(down,right).let { it * (1f/it.length().coerceAtLeast(.00001f)) }
        val aspect = scene.aspect ?: mediaAspect ?: images.firstOrNull()?.let { it.width.toFloat()/it.height } ?: width/height
        val containX = min(1f,height*aspect/width)
        val containY = min(1f,width/aspect/height)
        val cover = scene.fit == "cover"
        val xSpan = if (cover) 1f else containX
        val ySpan = if (cover) 1f else containY
        val furthest = scene.layers.first().depth
        val depthSpan = furthest - scene.layers.last().depth
        val depthScale = if (depthSpan > .075f) .075f/depthSpan else 1f
        scene.layers.forEachIndexed { i, layer ->
            val grid = if (depthMap != null) 80 else 1
            val vertices = ArrayList<Vector3>((grid+1)*(grid+1))
            val uv = ArrayList<Vector2>((grid+1)*(grid+1))
            val triangles = ArrayList<Int>(grid*grid*6)
            for (y in 0..grid) for (x in 0..grid) {
                val u=x.toFloat()/grid; val v=y.toFloat()/grid
                val texU = if (cover) .5f+(u-.5f)*containY else u
                val texV = if (cover) .5f+(v-.5f)*containX else v
                val depth = depthMap?.let { map ->
                    val pixel = map.getPixel((texU*(map.width-1)).toInt(),(texV*(map.height-1)).toInt())
                    ((pixel ushr 16) and 255)/255f * .065f
                } ?: (furthest-layer.depth)*depthScale
                vertices += zero + right*(.5f+(u-.5f)*xSpan) + down*(.5f+(v-.5f)*ySpan) + normal*(depth+.001f)
                // 位图与深度图的第一行在顶部，空间材质的纹理坐标原点在底部。
                uv += Vector2(texU,1f-texV)
                if (x<grid && y<grid) {
                    val a=y*(grid+1)+x; val b=a+1; val c=a+grid+1; val d=c+1
                    triangles.addAll(listOf(a,c,b,b,c,d))
                }
            }
            val model = MeshModel(vertices,triangles,normals=List(vertices.size){ normal },uv0=uv)
            if (i < meshes.size) { meshes[i].replaceWithMeshModel(model); return@forEachIndexed }
            val mesh=own(MeshResource.createWithMeshModel(model,name="wallpaper-${scene.generation}-$i"))
            meshes += mesh
            if (video!=null) attachVideo(mesh,video) else {
                val texture=own(TextureResource.create(images[i]))
                val material=own(UnlitMaterial.create(BlendingMode.TRANSPARENT)).apply {
                    setBaseColorTexture(texture); setApplyToneMapping(false); setDepthWrite(false)
                    setCullingMode(MaterialCullingMode.NONE)
                }
                root.addChild(ModelEntity(mesh,material))
            }
        }
        android.util.Log.i("DreaminWallpaper","geometry ${scene.kind} ${meshes.size} layers window=${width}x${height}m")
    }

    private fun attachVideo(mesh: MeshResource, source: WallpaperAsset) {
        val mode=if(scene.layout=="tb") VideoDimensionMode.TOP_AND_DOWN else VideoDimensionMode.SIDE_BY_SIDE
        val material=own(VideoMaterial(BlendingMode.OPAQUE,mode,MaterialCullingMode.NONE))
        val texture=own(SurfaceRenderTexture())
        texture.toGlobal()
        material.bindSurfaceRenderTexture(texture)
        output = texture.acquireSurface() ?: error("头显未分配视频输出面")
        val actor=Entity()
        val component=VideoComponent(mesh,material)
        component.setDisplayMode(DisplayMode.STEREO)
        actor.components.set(component); root.addChild(actor)
        val media=MediaPlayer()
        player=media
        media.setSurface(output)
        if (source.selection != null) media.setDataSource(context,source.selection)
        else media.setDataSource(requireNotNull(videoData))
        media.isLooping=true
        media.setVolume(0f,0f)
        media.setOnVideoSizeChangedListener { _, w, h ->
            if (!closed && scene.aspect == null && w>0 && h>0 && lastSize != IntSize.Zero) {
                val aspect = eyeAspect(w,h,scene.layout)
                if (aspect != mediaAspect) { mediaAspect = aspect; resize(lastSize) }
            }
        }
        media.setOnPreparedListener { if (!closed) { prepared=true; updatePlayback() } }
        media.setOnInfoListener { _, what, _ ->
            if (!closed && what==MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) report(scene.event("ready"))
            false
        }
        media.setOnErrorListener { _, what, extra ->
            if (!closed) report(scene.event("error","视频解码失败 $what/$extra"))
            true
        }
        media.prepareAsync()
    }

    fun updatePlayback() {
        val media = player ?: return
        if (!prepared || closed) return
        val volume = if (scene.muted) 0f else 1f
        media.setVolume(volume,volume)
        if (scene.paused) { if (media.isPlaying) media.pause() } else if (!media.isPlaying) media.start()
    }

    fun close() {
        if (closed) return
        closed=true
        player?.release(); output?.release()
        root.destroy()
        resources.asReversed().forEach { it.close() }
    }
}
