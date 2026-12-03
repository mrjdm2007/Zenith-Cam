package com.zenith.camera

import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import kotlin.math.hypot
import kotlin.math.roundToInt

/** One real, selectable lens. Logical multi-cameras are never emitted as a lens of their own. */
data class Lens(val logicalId: String, val physicalId: String?, val ratio: Float, val front: Boolean)

object LensMapper {
    private fun f35(c: C): Float {
        val f = c.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val s = c.get(C.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        return f * 43.27f / hypot(s.width, s.height)
    }

    fun map(cm: CameraManager): List<Lens> {
        val out = mutableListOf<Lens>()
        val members = mutableSetOf<String>()
        val ids = cm.cameraIdList
        ids.forEach { members += cm.getCameraCharacteristics(it).physicalCameraIds }
        ids.forEach { id ->
            val c = cm.getCameraCharacteristics(id)
            if (c.get(C.LENS_FACING) == C.LENS_FACING_FRONT) {
                if (out.none { it.front }) out += Lens(id, null, 1f, true)
                return@forEach
            }
            if (c.get(C.LENS_FACING) != C.LENS_FACING_BACK || id in members) return@forEach
            val phys = c.physicalCameraIds.toList()
            if (phys.isEmpty()) { if (out.none { !it.front && it.logicalId == id }) out += Lens(id, null, 1f, false); return@forEach }
            val f = phys.associateWith { f35(cm.getCameraCharacteristics(it)) }.filterValues { it > 0f }
            val main = f.values.minByOrNull { kotlin.math.abs(it - 25f) } ?: return@forEach
            f.forEach { (pid, v) -> out += Lens(id, pid, (v / main * 10).roundToInt() / 10f, false) }
        }
        return out.sortedWith(compareBy({ it.front }, { it.ratio }))
    }
}
