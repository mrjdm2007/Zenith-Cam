package com.zenith.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.util.Range
import android.util.Size

/** Read-only MediaTek/high-speed capability inspection. Never inject vendor request tags. */
object MtkHighFpsProbe {
    private val vendorName = Regex("hfps|smvr|high.?fps|slow.?motion", RegexOption.IGNORE_CASE)

    fun inspect(manager: CameraManager, logicalId: String, physicalId: String? = null): String =
        listOfNotNull(logicalId, physicalId).distinct().joinToString("\n") { inspectOne(manager, it) }

    private fun inspectOne(manager: CameraManager, id: String): String {
        val c = runCatching { manager.getCameraCharacteristics(id) }.getOrElse {
            return "HFPS probe camera=$id: characteristics unavailable (${it.message})"
        }
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.joinToString(",") ?: "unknown"
        val aeRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString() ?: "none"
        val highSpeed = describeHighSpeed(c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
        val vendorValues = c.keys.filter { vendorName.containsMatchIn(it.name) }.sortedBy { it.name }.map { key ->
            @Suppress("UNCHECKED_CAST")
            val value = runCatching { c.get(key as CameraCharacteristics.Key<Any>) }.getOrNull()
            "${key.name}=${formatValue(value)}"
        }.ifEmpty { listOf("none exposed through CameraCharacteristics.keys") }.joinToString("; ")
        val vendorRequestKeys = c.availableCaptureRequestKeys.map { it.name }
            .filter { vendorName.containsMatchIn(it) }.sorted().ifEmpty { listOf("none") }.joinToString(", ")
        return "HFPS probe camera=$id caps=[$caps] AE_FPS=[$aeRanges] highSpeed=[$highSpeed] " +
            "vendorCharacteristics=[$vendorValues] vendorRequestKeys=[$vendorRequestKeys]"
    }

    private fun describeHighSpeed(map: StreamConfigurationMap?): String {
        if (map == null) return "unavailable"
        return runCatching {
            val sizes: Array<Size> = map.highSpeedVideoSizes ?: emptyArray()
            if (sizes.isEmpty()) "none" else sizes.joinToString { size ->
                val ranges: Array<Range<Int>> = map.getHighSpeedVideoFpsRangesFor(size)
                "${size.width}x${size.height}:${ranges.joinToString("/")}"
            }
        }.getOrElse { "query-error(${it.message})" }
    }

    private fun formatValue(value: Any?): String = when (value) {
        null -> "null"
        is IntArray -> value.contentToString()
        is LongArray -> value.contentToString()
        is FloatArray -> value.contentToString()
        is ByteArray -> value.contentToString()
        is Array<*> -> value.contentDeepToString()
        else -> value.toString()
    }
}