package com.zenith.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.CamcorderProfile
import android.os.Build
import android.util.Range
import android.util.Size

/** MediaTek high-FPS capability inspection and SMVR mode decoding. */
data class MtkSmvrMode(val size: Size, val maxFps: Int, val batchNum: Int)

object MtkHighFpsProbe {
    private const val SMVR_CHARACTERISTIC = "com.mediatek.smvrfeature.availableSmvrModes"
    const val SMVR_REQUEST_KEY = "com.mediatek.smvrfeature.smvrMode"

    /** MediaTek encodes SMVR entries as repeating [width, height, maxFps, customBatchNum] tuples. */
    fun smvrModes(manager: CameraManager, cameraId: String): List<MtkSmvrMode> = runCatching {
        val c = manager.getCameraCharacteristics(cameraId)
        val key = c.keys.firstOrNull { it.name == SMVR_CHARACTERISTIC } ?: return@runCatching emptyList()
        @Suppress("UNCHECKED_CAST")
        val raw = c.get(key as CameraCharacteristics.Key<IntArray>) ?: return@runCatching emptyList()
        if (raw.size < 4 || raw.size % 4 != 0) return@runCatching emptyList()
        raw.asList().chunked(4).mapNotNull { tuple ->
            val w = tuple[0]; val h = tuple[1]; val fps = tuple[2]; val batch = tuple[3]
            if (w > 0 && h > 0 && fps > 0 && batch > 0) MtkSmvrMode(Size(w, h), fps, batch) else null
        }
    }.getOrDefault(emptyList())

    fun findSmvrMode(manager: CameraManager, cameraId: String, size: Size, fps: Int): MtkSmvrMode? =
        smvrModes(manager, cameraId).firstOrNull { it.size == size && it.maxFps == fps }
    private val vendorName = Regex("hfps|smvr|high.?fps|slow.?motion", RegexOption.IGNORE_CASE)

    fun inspect(manager: CameraManager, logicalId: String, physicalId: String? = null): String {
        val ids = linkedSetOf<String>()
        ids += logicalId
        physicalId?.let { ids += it }
        // A standalone physical camera ID can omit video profiles that are exposed only
        // through its logical multi-camera parent. Probe every parent that lists this sensor.
        val sensorId = physicalId ?: logicalId
        manager.cameraIdList.forEach { parentId ->
            runCatching {
                val parent = manager.getCameraCharacteristics(parentId)
                if (sensorId in parent.physicalCameraIds) ids += parentId
            }
        }
        return ids.joinToString("\n") { inspectOne(manager, it) }
    }

    private fun inspectOne(manager: CameraManager, id: String): String {
        val c = runCatching { manager.getCameraCharacteristics(id) }.getOrElse {
            return "HFPS probe camera=$id: characteristics unavailable (${it.message})"
        }
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.joinToString(",") ?: "unknown"
        val aeRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString() ?: "none"
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val highSpeed = describeHighSpeed(map)
        val recorderSizes = runCatching {
            map?.getOutputSizes(android.media.MediaRecorder::class.java)
                ?.joinToString { "${it.width}x${it.height}" } ?: "none"
        }.getOrDefault("query-error")
        val profiles = describe1080pProfiles(id)
        val vendorValues = c.keys.filter { vendorName.containsMatchIn(it.name) }.sortedBy { it.name }.map { key ->
            @Suppress("UNCHECKED_CAST")
            val value = runCatching { c.get(key as CameraCharacteristics.Key<Any>) }.getOrNull()
            "${key.name}=${formatValue(value)}"
        }.ifEmpty { listOf("none exposed through CameraCharacteristics.keys") }.joinToString("; ")
        val vendorRequestKeys = c.availableCaptureRequestKeys.map { it.name }
            .filter { vendorName.containsMatchIn(it) }.sorted().ifEmpty { listOf("none") }.joinToString(", ")
        val physicalIds = c.physicalCameraIds.sorted().joinToString(",").ifBlank { "none" }
        return "HFPS probe camera=$id physicalIds=[$physicalIds] caps=[$caps] AE_FPS=[$aeRanges] " +
            "highSpeed=[$highSpeed] recorderSizes=[$recorderSizes] 1080pProfiles=[$profiles] " +
            "vendorCharacteristics=[$vendorValues] vendorRequestKeys=[$vendorRequestKeys]"
    }

    private fun describe1080pProfiles(cameraId: String): String = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            val all = CamcorderProfile.getAll(cameraId, CamcorderProfile.QUALITY_1080P)
            val profiles = all?.videoProfiles.orEmpty()
            if (profiles.isNotEmpty()) profiles.joinToString("/") {
                "${it.width}x${it.height}@${it.frameRate}fps(codec=${it.codec},profile=${it.profile})"
            } else "none"
        } else {
            val numericId = cameraId.toIntOrNull() ?: return@runCatching "not-numeric"
            if (!CamcorderProfile.hasProfile(numericId, CamcorderProfile.QUALITY_1080P)) "none"
            else CamcorderProfile.get(numericId, CamcorderProfile.QUALITY_1080P).let {
                "${it.videoFrameWidth}x${it.videoFrameHeight}@${it.videoFrameRate}fps(codec=${it.videoCodec})"
            }
        }
    }.getOrElse { "query-error(${it.message})" }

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