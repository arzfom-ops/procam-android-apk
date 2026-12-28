package com.camonpro.studio.storage

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Scoped-storage compliant writer. On Android 10+ everything goes through MediaStore into
 * DCIM/CamonProStudio; on Android 8/9 the same folder is written directly (the only case where
 * WRITE_EXTERNAL_STORAGE is requested) and then handed to the media scanner.
 */
object MediaStoreSaver {

    private const val ALBUM = "CamonProStudio"

    data class PendingVideo(
        val uri: Uri,
        val file: File?,
        val displayName: String
    )

    fun newDisplayName(prefix: String = "ProCam"): String =
        "${prefix}_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}"

    fun saveJpeg(context: Context, jpeg: ByteArray, width: Int, height: Int): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${newDisplayName()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.WIDTH, width)
            put(MediaStore.Images.Media.HEIGHT, height)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/$ALBUM")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore menolak menyisipkan foto")
        try {
            resolver.openOutputStream(uri)?.use { it.write(jpeg) }
                ?: throw IOException("Tidak bisa membuka output foto")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                    null,
                    null
                )
            }
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return uri
    }

    fun createPendingVideo(context: Context): PendingVideo {
        val displayName = newDisplayName("ProCamVideo")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "$displayName.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis())
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/$ALBUM")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver
                .insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore menolak menyisipkan video")
            return PendingVideo(uri, null, displayName)
        }
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
            ALBUM
        )
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Tidak bisa membuat folder $ALBUM")
        }
        val file = File(directory, "$displayName.mp4")
        return PendingVideo(Uri.fromFile(file), file, displayName)
    }

    fun finalizeVideo(context: Context, pending: PendingVideo): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.update(
                pending.uri,
                ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                null,
                null
            )
            return pending.uri
        }
        val file = pending.file ?: return pending.uri
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("video/mp4"), null)
        return Uri.fromFile(file)
    }

    fun discardVideo(context: Context, pending: PendingVideo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { context.contentResolver.delete(pending.uri, null, null) }
        } else {
            runCatching { pending.file?.delete() }
        }
    }
}
