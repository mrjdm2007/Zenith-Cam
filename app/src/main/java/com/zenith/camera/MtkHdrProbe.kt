package com.zenith.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build

/**
 * Read-only inspection of MediaTek/Motorola HDR controls.
 *
 * Finding a vendor tag is not evidence that a particular value is safe to write.
 * This probe records only keys and values already exposed by the camera HAL.
 */
object MtkHdrProbe {
    private val hdrName = Regex("hdr|vhdr|10p|dynamic.?range", RegexOption.IGNORE_CASE)
    // GXVcam's Edge 50 Neo/MT6878 vendor-tag registry and device probe names.
    private val gxvcamHdrTags = listOf(
        "com.mediatek.hdrfeature.availableHdrModesVideo",
        "com.mediatek.hdrfeature.availableVhdrModes",
        "com.mediatek.hdrfeature.availableChdrModes",
        "com.mediatek.hdrfeature.hdrMode",
        "com.mediatek.hdrfeature.SessionParamhdrMode",
        "com.mediatek.streamingfeature.hdr10pCpuControl",
        "com.mediatek.streamingfeature.hdr10pEisSupport",
        "com.mediatek.streamingfeature.hdr10pVssSupport",
        "com.mediatek.streamingfeature.hdr10pEisMaxSize",
        "com.mediatek.streamingfeature.hdr10pVssMaxSize",
        "com.lenovo.moto.control.vhdr_state",
        "com.lenovo.moto.control.rawhdr_support"
    )

    fun inspect(manager: CameraManager, logicalId: String, physicalId: String? = null): String {
        val ids = linkedSetOf(logicalId)
        physicalId?.let { ids += it }
        return ids.joinToString("\n") { inspectOne(manager, it) }
    }

    private fun inspectOne(manager: CameraManager, id: String): String {
        val c = runCatching { manager.getCameraCharacteristics(id) }.getOrElse {
            return "HDR probe camera=$id characteristics unavailable: ${it.message}"
        }
        val standardProfiles = if (Build.VERSION.SDK_INT >= 33) runCatching {
            c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                ?.supportedProfiles?.sorted()?.joinToString() ?: "none"
        }.getOrElse { "query-error(${it.message})" } else "API<33"
        val characteristics = c.keys.filter { hdrName.containsMatchIn(it.name) }
            .sortedBy { it.name }.map { key ->
                @Suppress("UNCHECKED_CAST")
                val value = runCatching { c.get(key as CameraCharacteristics.Key<Any>) }
                    .getOrElse { "read-error(${it.javaClass.simpleName})" }
                "${key.name}=${format(value)}"
            }.ifEmpty { listOf("none exposed") }.joinToString("; ")
        val requestKeys = c.availableCaptureRequestKeys.map { it.name }
            .filter { hdrName.containsMatchIn(it) }.sorted().ifEmpty { listOf("none exposed") }
        val exposedNames = c.keys.map { it.name }.toSet()
        val requestNames = c.availableCaptureRequestKeys.map { it.name }.toSet()
        val sessionNames = if (Build.VERSION.SDK_INT >= 28) runCatching {
            c.availableSessionKeys.orEmpty().map { it.name }.toSet()
        }.getOrDefault(emptySet()) else emptySet()
        val gxvcamTagStatus = gxvcamHdrTags.joinToString("; ") { name ->
            val scopes = buildList {
                if (name in exposedNames) add("characteristic")
                if (name in requestNames) add("request")
                if (name in sessionNames) add("session")
            }
            "$name=${scopes.joinToString("+").ifEmpty { "not-exposed" }}"
        }
        val sessionKeys = if (Build.VERSION.SDK_INT >= 28) runCatching {
            c.availableSessionKeys.orEmpty().map { it.name }
                .filter { hdrName.containsMatchIn(it) }.sorted().ifEmpty { listOf("none exposed") }
        }.getOrElse { listOf("query-error(${it.message})") } else listOf("API<28")
        return "HDR probe camera=$id standardDynamicRangeProfiles=[$standardProfiles] " +
            "vendorCharacteristics=[$characteristics] " +
            "vendorRequestKeys=[${requestKeys.joinToString()}] " +
            "vendorSessionKeys=[${sessionKeys.joinToString()}] gxvcamHdrTagRegistry=[$gxvcamTagStatus]"
    }

    private fun format(value: Any?): String = when (value) {
        null -> "null"
        is IntArray -> value.contentToString()
        is LongArray -> value.contentToString()
        is FloatArray -> value.contentToString()
        is ByteArray -> value.contentToString()
        is Array<*> -> value.contentDeepToString()
        else -> value.toString()
    }
}
