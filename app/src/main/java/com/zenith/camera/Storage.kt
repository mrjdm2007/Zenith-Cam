package com.zenith.camera

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.*

/** Saves into DCIM/Camera through MediaStore. */
object Storage {
    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    private fun insert(c: Context, base: Uri, name: String, mime: String): Uri {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera"); put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return c.contentResolver.insert(base, v)!!
    }
    fun newVideo(c: Context, tag: String = "") = insert(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "ZEN${tag}_${stamp()}.mp4", "video/mp4")
    fun done(c: Context, u: Uri) { c.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) }
    fun saveJpeg(c: Context, b: ByteArray): Uri {
        val u = insert(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "ZEN_${stamp()}.jpg", "image/jpeg")
        c.contentResolver.openOutputStream(u)!!.use { it.write(b) }
        done(c, u); return u
    }
}
