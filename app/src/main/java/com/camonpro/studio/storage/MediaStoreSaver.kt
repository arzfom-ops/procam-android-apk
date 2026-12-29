package com.camonpro.studio.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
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

    /** Newest item in the album; what the gallery thumbnail button shows and opens. */
    data class LatestCapture(
        val uri: Uri,
        val mimeType: String,
        val isVideo: Boolean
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

    fun createPendingVideo(
        context: Context,
        displayName: String = newDisplayName("ProCamVideo")
    ): PendingVideo {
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

    /**
     * Scratch file the `ACTION` recorder writes the raw clip into. The stabilised clip replaces it
     * in the album, and the fallback path copies it there when post-processing fails, so the raw
     * file never has to be a visible MediaStore entry that would need deleting.
     */
    fun createTempVideoFile(context: Context): File =
        File.createTempFile("procam-raw-", ".mp4", context.cacheDir)

    /**
     * Copies a finished clip file into the album and returns its MediaStore uri: the stabilised
     * result, or the untouched raw recording when the post-processor could not finish.
     */
    fun saveVideoFile(
        context: Context,
        source: File,
        displayName: String = newDisplayName("ProCamVideo")
    ): Uri {
        val pending = createPendingVideo(context, displayName)
        try {
            val target = pending.file
            if (target != null) {
                source.copyTo(target, overwrite = true)
            } else {
                val output = context.contentResolver.openOutputStream(pending.uri)
                    ?: throw IOException("Tidak bisa membuka output video")
                output.use { out -> source.inputStream().use { input -> input.copyTo(out) } }
            }
            return finalizeVideo(context, pending)
        } catch (t: Throwable) {
            discardVideo(context, pending)
            throw t
        }
    }

    fun discardVideo(context: Context, pending: PendingVideo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { context.contentResolver.delete(pending.uri, null, null) }
        } else {
            runCatching { pending.file?.delete() }
        }
    }

    /**
     * Newest photo or video in DCIM/CamonProStudio, or null when the album is still empty.
     *
     * Read from MediaStore instead of kept in memory so the thumbnail survives a process restart and
     * shows a capture made in a previous session. Our own inserts are always readable, so no media
     * permission is needed on API 29+; the query is wrapped because a locked-down OEM may refuse it.
     */
    fun latestCapture(context: Context): LatestCapture? {
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        val albumFilter: String
        val albumArgs: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            albumFilter = "${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ?"
            albumArgs = arrayOf("DCIM/$ALBUM%")
        } else {
            albumFilter = "${MediaStore.Files.FileColumns.DATA} LIKE ?"
            albumArgs = arrayOf("%/DCIM/$ALBUM/%")
        }
        val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (" +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, " +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO}) AND $albumFilter"
        val order = "${MediaStore.Files.FileColumns.DATE_ADDED} DESC, " +
            "${MediaStore.Files.FileColumns._ID} DESC"
        return runCatching {
            context.contentResolver
                .query(collection, projection, selection, albumArgs, order)
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val id = cursor.getLong(0)
                    val isVideo =
                        cursor.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    val mime = cursor.getString(2)
                    val base = if (isVideo) {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    }
                    LatestCapture(
                        uri = ContentUris.withAppendedId(base, id),
                        mimeType = mime ?: if (isVideo) "video/mp4" else "image/jpeg",
                        isVideo = isVideo
                    )
                }
        }.getOrNull()
    }

    /**
     * Small preview of [uri] for the gallery button. `loadThumbnail` (API 29+) is the cheap path and
     * never decodes the full frame; older releases fall back to a bounds-checked `BitmapFactory`
     * decode, and a video simply yields null there (the button keeps its placeholder).
     */
    fun loadThumbnail(context: Context, uri: Uri, size: Int = THUMBNAIL_SIZE): Bitmap? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(uri, Size(size, size), null)
            } else {
                legacyThumbnail(context.contentResolver, uri, size)
            }
        }.getOrNull()

    private fun legacyThumbnail(resolver: ContentResolver, uri: Uri, size: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }

    /** Requested edge of the gallery thumbnail; small enough to decode on any thread. */
    const val THUMBNAIL_SIZE = 128
}
