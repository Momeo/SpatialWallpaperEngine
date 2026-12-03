package com.dreamin.pico.os6browser.wall

import android.util.Log
import com.pico.spatial.core.math.EulerAngles
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.base.AnchorUpdate
import com.pico.spatial.sense.mesh.MeshTrackingManager
import com.pico.spatial.sense.plane.PlaneTrackingManager
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal data class Mount(val point: Vector3, val normal: Vector3, val width: Float, val source: String) {
    val height get() = width * 9f / 16f
    val yaw get() = Math.toDegrees(atan2(normal.x, normal.z).toDouble()).toFloat()
}

private data class Face(val a: Vector3, val b: Vector3, val c: Vector3) {
    val ab = b-a
    val ac = c-a
    val normal = Vector3.cross(ab, ac)
    // 正反面都接收，只有落在有限三角形内的射线才算命中。
    fun intersect(origin: Vector3, ray: Vector3): Float? {
        val p = Vector3.cross(ray, ac)
        val det = Vector3.dot(ab, p)
        if (abs(det) < .000001f) return null
        val rel = origin-a
        val u = Vector3.dot(rel, p)/det
        if (u < -.0001f || u > 1.0001f) return null
        val q = Vector3.cross(rel, ab)
        val v = Vector3.dot(ray, q)/det
        if (v < -.0001f || u+v > 1.0001f) return null
        return (Vector3.dot(ac, q)/det).takeIf { it >= 0f }
    }
}

/** 只在系统标注为墙的三角形上选位。朝向和画幅九个采样点都通过后才接受。 */
internal class WallLocator(private val scope: CoroutineScope) {
    private val planes = mutableMapOf<UUID,List<Face>>()
    private val mesh = mutableMapOf<UUID,List<Face>>()
    private val head = HMDTrackingProvider()
    fun eyePosition() = head.latestData?.hmdPose?.position

    private val planeSub = PlaneTrackingManager.subscribeAnchorUpdate { event ->
        scope.launch {
            val a = event.anchor
            if (event.event == AnchorUpdate.Event.REMOVED) { planes.remove(a.anchorUUID); return@launch }
            if (a.semantics.name != "WALL") return@launch
            val t = a.transform
            val rot = t.rotation.toQuat()
            val vs = a.vertices.map { t.position + rot.rotateVector(it) }
            planes[a.anchorUUID] = faces(vs,a.indices) { _,_,_,_ -> true }
        }
    }
    private val meshSub = MeshTrackingManager.subscribeAnchorUpdate { event ->
        scope.launch {
            val a = event.anchor
            if (event.event == AnchorUpdate.Event.REMOVED) { mesh.remove(a.anchorUUID); return@launch }
            val labels = a.semantics
            if (labels.none { it.name == "WALL" }) { mesh.remove(a.anchorUUID); return@launch }
            val t = a.transform
            val rot = t.rotation.toQuat()
            val vs = a.vertices.map { t.position + rot.rotateVector(it) }
            val indices = a.indices
            mesh[a.anchorUUID] = faces(vs,indices) { f,i,j,k ->
                when (labels.size) {
                    vs.size -> labels[i].name == "WALL" && labels[j].name == "WALL" && labels[k].name == "WALL"
                    indices.size/3 -> labels[f].name == "WALL"
                    1 -> labels[0].name == "WALL"
                    else -> false
                }
            }
        }
    }

    private fun faces(vertices: List<Vector3>, indices: List<Int>, accept: (Int,Int,Int,Int)->Boolean): List<Face> = buildList {
        for (k in 0 until indices.size-2 step 3) {
            val i=indices[k]; val j=indices[k+1]; val l=indices[k+2]
            if (!accept(k/3,i,j,l)) continue
            val face = Face(vertices[i],vertices[j],vertices[l])
            val length = face.normal.length()
            if (length > .00001f && abs(face.normal.y)/length < .12f) add(face)
        }
    }

    fun start() { head.start(); PlaneTrackingManager.start(); MeshTrackingManager.start() }
    fun close() { planeSub.cancel(); meshSub.cancel(); PlaneTrackingManager.stop(); MeshTrackingManager.stop(); head.stop() }

    fun find(): Mount? {
        val pose = head.latestData?.hmdPose ?: return null
        val eye = pose.position
        for ((source, pieces) in listOf("WALL plane" to planes.values, "WALL mesh" to mesh.values)) {
            val faces = pieces.flatten()
            if (faces.isEmpty()) continue
            for (yaw in listOf(0f,-12f,12f,-25f,25f,-42f,42f)) {
                val forward = EulerAngles(0f,yaw,0f).toQuat().rotateVector(pose.rotation.rotateVector(Vector3(0f,0f,-1f)))
                for (lift in listOf(.08f,.18f,0f,-.08f)) {
                    val ray = (forward+Vector3(0f,lift,0f)).normalize()
                    val hit = faces.mapNotNull { f -> f.intersect(eye,ray)?.takeIf { it in .4f..12f }?.let { f to it } }
                        .minByOrNull { it.second } ?: continue
                    val center = eye+ray*hit.second
                    var normal = hit.first.normal.normalize()
                    if (Vector3.dot(normal,ray) > 0f) normal = normal * -1f
                    val right = Vector3.cross(Vector3(0f,1f,0f),normal).normalize()
                    val up = Vector3.cross(normal,right).normalize()
                    for (width in listOf(1.7f,1.4f,1.12f,.88f)) {
                        val supported = listOf(-.5f,0f,.5f).all { x -> listOf(-.5f,0f,.5f).all { y ->
                            val probe = center + right*(width*x) + up*(width*9f/16f*y) + normal*.045f
                            faces.any { f -> f.intersect(probe,normal * -1f)?.let { abs(it-.045f)<.022f } == true }
                        } }
                        if (supported) {
                            Log.i("WallShowcase","MOUNT source=$source point=$center normal=$normal width=$width distance=${hit.second} support=9/9 eye=$eye")
                            return Mount(center,normal,width,source)
                        }
                    }
                }
            }
        }
        return null
    }

    fun summary() = "planes=${planes.values.sumOf { it.size }} mesh=${mesh.values.sumOf { it.size }} eye=${eyePosition()}"
}
