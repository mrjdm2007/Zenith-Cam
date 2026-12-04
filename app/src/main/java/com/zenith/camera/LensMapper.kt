package com.zenith.camera

import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.os.Build
import kotlin.math.hypot
import kotlin.math.roundToInt

/** One real, selectable lens. physicalId is only used for physical sensors reached through a logical camera. */
data class Lens(val logicalId: String, val physicalId: String?, val ratio: Float, val front: Boolean)

object LensMapper {
    private fun f35(c: C): Float {
        val f = c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val s = c.get(C.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        return f * 43.27f / hypot(s.width, s.height)
    }
    private fun chars(cm: CameraManager, id: String) = runCatching { cm.getCameraCharacteristics(id) }.getOrNull()

    /**
     * Phones like the Moto Edge 50 Neo expose the ultra-wide and telephoto as standalone camera ids (0 main, 2 wide, 3 tele)
     * next to a logical camera (5), and some hide ids from the list. So: list + probe ids 0..9, skip logical cameras,
     * and open each real camera id directly.
     */
    fun map(cm: CameraManager): List<Lens> {
        val ids = linkedSetOf<String>(); ids += cm.cameraIdList.toList(); for (i in 0..9) ids += i.toString()
        val all = ids.toList().mapNotNull { id -> chars(cm, id)?.let { id to it } }.toMutableList()
        all.toList().forEach { (_, c) -> c.physicalCameraIds.forEach { p -> if (all.none { it.first == p }) chars(cm, p)?.let { all += p to it } } }
        data class Cand(val id: String, val f35: Float)
        val back = mutableListOf<Cand>(); var front: Lens? = null
        for ((id, c) in all) {
            val caps = c.get(C.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
            val logical = 11 in caps   // LOGICAL_MULTI_CAMERA
            val color = 0 in caps && 8 !in caps && 12 !in caps   // backward compatible, not depth-only or monochrome
            DebugLog.w("camera id=$id facing=${c.get(C.LENS_FACING)} logical=$logical color=$color f35=${f35(c)}")
            if (logical || !color) continue
            when (c.get(C.LENS_FACING)) {
                C.LENS_FACING_FRONT -> if (front == null) front = Lens(id, null, 1f, true)
                C.LENS_FACING_BACK -> { val f = f35(c); if (f > 0f && back.none { (it.f35 * 2).roundToInt() == (f * 2).roundToInt() }) back += Cand(id, f) }
            }
        }
        val known = if (Build.MODEL.contains("edge 50 neo", true)) mapOf("0" to 1f, "2" to 0.7f, "3" to 2.7f) else emptyMap()
        val main = back.minByOrNull { Math.abs(it.f35 - 25f) }?.f35 ?: 1f
        val lenses = back.map { Lens(it.id, null, known[it.id] ?: ((it.f35 / main) * 10).roundToInt() / 10f, false) }.sortedBy { it.ratio }
        DebugLog.w("lenses: " + lenses.joinToString { "${it.logicalId}=${it.ratio}x" } + " front=${front?.logicalId}")
        return lenses + listOfNotNull(front)
    }
}
