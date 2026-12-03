@file:OptIn(com.pico.spatial.core.annotation.ExperimentalSpatialApi::class)
package com.dreamin.pico.os6browser.wall

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pico.spatial.core.container.SpatialViewContent
import com.pico.spatial.core.ecs.*
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.world.WorldTrackingManager
import com.pico.spatial.sense.world.WorldTrackingResult
import com.pico.spatial.ui.design.Button
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.foundation.content.SpatialView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject
import java.util.UUID
import kotlin.math.asin

internal const val WALL_STAGE = "WallMountedArt"

internal class WallControls(initialWork: String? = null) {
    var index by mutableIntStateOf(works.indexOf(initialWork).coerceAtLeast(0))
    var placement by mutableIntStateOf(0)
    var toolsVisible by mutableStateOf(true)
    fun step(delta: Int) { index = Math.floorMod(index + delta, works.size) }
}

/** 换作品只替换画框内容。重选墙面或退出时，先释放媒体，再释放锚点。 */
@Composable
internal fun WallRoom(controls: WallControls, onExit: (() -> Unit)? = null) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val locator = remember { WallLocator(scope) }
    var content by remember { mutableStateOf<SpatialViewContent?>(null) }
    var tools by remember { mutableStateOf<Entity?>(null) }
    var catalog by remember { mutableStateOf(emptyMap<String, JSONObject>()) }
    var retry by remember { mutableIntStateOf(0) }
    var catalogError by remember { mutableStateOf(false) }
    var artError by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    DisposableEffect(locator) {
        locator.start()
        onDispose { locator.close() }
    }
    LaunchedEffect(retry) {
        if (catalog.isNotEmpty()) return@LaunchedEffect
        catalogError = false
        try { catalog = readCatalog() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { catalogError = true; Log.w("WallShowcase", "贴墙目录加载失败", e) }
    }
    SpatialView(modifier = Modifier.fillMaxSize(), initial = { space, panels ->
        content = space
        val camera = AnchorEntity(AnchorTarget.createCameraTarget())
        camera.components[AnchorComponent::class.java]?.positionOffset = Vector3(-.35f, -.35f, -1.25f)
        panels.entity("tools")?.let(camera::addChild)
        space.addEntity(camera)
        tools = camera
    }, attachments = { AttachmentPanel(id = "tools") {
        Column(Modifier.width(440.dp).background(Color(0xff222925)).padding(12.dp)) {
            Text(catalog[works[controls.index]]?.optString("title") ?: "自动贴墙", color = Color.White)
            Text(when {
                catalogError -> "目录读取失败，请检查网络后重试。"
                artError -> "这件作品未能显示，可以重试或换一张。"
                else -> status
            }, color = Color(0xffd4c4ac))
            Row {
                Button(onClick = { controls.step(-1) }) { Text("上一张") }
                Button(onClick = { controls.step(1) }) { Text("下一张") }
            }
            Row {
                Button(onClick = { controls.placement++ }) { Text("重选墙面") }
                if (onExit != null) Button(onClick = onExit) { Text("返回壁纸库") }
                if (catalogError || artError) Button(onClick = { retry++ }) { Text("重试") }
            }
        }
    } })
    LaunchedEffect(tools, controls.toolsVisible) { tools?.enabled = controls.toolsVisible }
    LaunchedEffect(content, controls.placement) {
        val space = content ?: return@LaunchedEffect
        status = "请面向已扫描的墙面。"
        artError = false
        var located: Mount? = null
        while (located == null) {
            delay(400)
            located = locator.find()
        }
        val m = located
        val rotation = EulerAngles(-Math.toDegrees(asin(m.normal.y.toDouble())).toFloat(), m.yaw, 0f)
        var anchorId: UUID? = null
        var wall: Entity? = null
        try {
            withContext(NonCancellable) {
                val result = WorldTrackingManager.createAnchor(m.point, rotation, "Dreamin wall art")
                if (result is WorldTrackingResult.Success) anchorId = result.data?.anchorUUID
            }
            ensureActive()
            val parent = anchorId?.let { AnchorEntity(AnchorTarget.createWorldAnchorTarget(it)) }
                ?: Entity().apply {
                    components[TransformComponent::class.java]?.apply {
                        position = m.point
                        quaternion = rotation.toQuat()
                    }
                }
            wall = parent
            space.addEntity(parent)
            status = "已贴墙 · %.2f × %.2f 米".format(m.width, m.height)
            Log.i("WallShowcase", "FIXED anchor=${anchorId != null} source=${m.source} width=${m.width}")
            snapshotFlow { Triple(works[controls.index], catalog, retry) }.collectLatest { (id, items, _) ->
                artError = false
                val entry = items[id] ?: run { artError = items.isNotEmpty(); return@collectLatest }
                val art = WallArtwork(context, parent, m) { artError = true }
                try { art.load(entry); awaitCancellation() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { artError = true; Log.w("WallShowcase", "作品加载失败 $id", e) }
                finally { art.close() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "系统未能放置画框，请面向墙面并点「重选墙面」。"
            Log.w("WallShowcase", "墙面定位失败", e)
        } finally {
            try { wall?.let { space.removeEntity(it); it.destroy() } }
            finally { anchorId?.let { id -> withContext(NonCancellable) { WorldTrackingManager.removeAnchor(id) } } }
        }
    }
}
