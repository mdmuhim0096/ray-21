package com.example.data.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.example.core.model.MediaType
import com.example.core.util.IdGenerator
import com.example.domain.model.MediaAsset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal object MediaImportValidator {
    fun isAllowedScheme(scheme: String?): Boolean = scheme == "content" || scheme == "file"

    fun validateLocalFileState(
        exists: Boolean,
        isFile: Boolean,
        canRead: Boolean,
        lengthBytes: Long
    ): Result<Unit> {
        if (!exists || !isFile || !canRead || lengthBytes <= 0L) {
            return Result.failure(IllegalStateException("Selected media file is empty or inaccessible"))
        }
        return Result.success(Unit)
    }

    fun validateVideoContainerMetadata(
        hasVideoTrack: Boolean,
        durationMs: Long,
        width: Int,
        height: Int
    ): Result<Unit> {
        if (!hasVideoTrack) {
            return Result.failure(IllegalStateException("Video file does not contain a playable video track"))
        }
        if (durationMs <= 0L && (width <= 0 || height <= 0)) {
            return Result.failure(IllegalStateException("Malformed or unsupported video container"))
        }
        return Result.success(Unit)
    }

    fun validateImageDimensions(width: Int, height: Int): Result<Unit> {
        if (width <= 0 || height <= 0) {
            return Result.failure(IllegalStateException("Image file is empty or corrupted"))
        }
        return Result.success(Unit)
    }
}

/**
 * Handles reliable local media import, URI caching, thumbnail generation, and waveform extraction.
 * Copying picked media into app-private storage avoids Android Photo Picker temporary URI expiration
 * and enables instant Coil thumbnail loading for both images and videos.
 */
class MediaStorageManager(private val context: Context) {

    private val mediaDir: File by lazy {
        File(context.filesDir, "imported_media").apply { mkdirs() }
    }

    private val thumbnailDir: File by lazy {
        File(context.filesDir, "thumbnails").apply { mkdirs() }
    }

    suspend fun importUri(uri: Uri, projectId: String, fallbackType: MediaType): MediaAsset =
        withContext(Dispatchers.IO) {
            if (!MediaImportValidator.isAllowedScheme(uri.scheme)) {
                throw IllegalArgumentException("Unsupported or empty media URI")
            }

            if (uri.scheme == "content") {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            }

            val resolver = context.contentResolver
            var displayName = "Clip_${System.currentTimeMillis() % 10000}"
            var sizeBytes = 0L

            if (uri.scheme == "file") {
                val filePath = uri.path?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Invalid file URI")
                val srcFile = File(filePath)
                MediaImportValidator.validateLocalFileState(
                    exists = srcFile.exists(),
                    isFile = srcFile.isFile,
                    canRead = srcFile.canRead(),
                    lengthBytes = srcFile.length()
                ).getOrThrow()
                if (srcFile.name.isNotBlank()) {
                    displayName = srcFile.name
                }
                sizeBytes = srcFile.length()
            } else {
                runCatching {
                    resolver.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIdx >= 0) {
                                cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                            }
                            if (sizeIdx >= 0) sizeBytes = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                        }
                    }
                }
            }

            val extFromName = displayName.substringAfterLast('.', "").lowercase()
            val guessedMimeFromExt = extFromName.takeIf { it.isNotBlank() }?.let {
                runCatching { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }.getOrNull()
            }
            val resolverMime = if (uri.scheme == "content") {
                runCatching { resolver.getType(uri) }.getOrNull()
            } else null

            val mimeType = resolverMime ?: guessedMimeFromExt ?: when (fallbackType) {
                MediaType.VIDEO -> "video/mp4"
                MediaType.IMAGE -> "image/jpeg"
                MediaType.AUDIO -> "audio/mpeg"
            }

            val resolvedType = when {
                mimeType.startsWith("video/") -> MediaType.VIDEO
                mimeType.startsWith("image/") -> MediaType.IMAGE
                mimeType.startsWith("audio/") -> MediaType.AUDIO
                else -> fallbackType
            }

            val assetId = IdGenerator.newId()
            val mimeExt = runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) }.getOrNull()
            val extension = sanitizeExtension(mimeExt, displayName, resolvedType)

            val candidateFile = File(mediaDir, "$assetId.$extension")
            val (localFile, wasNewlyCopied) = copyIntoPrivateStorage(uri, candidateFile)
            val appPrivateUriString = Uri.fromFile(localFile).toString()
            sizeBytes = localFile.length()

            var durationMs = if (resolvedType == MediaType.IMAGE) 3000L else 0L
            var width = 0
            var height = 0
            var thumbPath: String? = null

            try {
                when (resolvedType) {
                    MediaType.VIDEO -> {
                        val validation = validateAndExtractVideoMetadata(localFile, assetId)
                        durationMs = validation.durationMs
                        width = validation.width
                        height = validation.height
                        thumbPath = validation.thumbnailPath
                    }

                    MediaType.IMAGE -> {
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(localFile.absolutePath, bounds)
                        width = bounds.outWidth.coerceAtLeast(0)
                        height = bounds.outHeight.coerceAtLeast(0)
                        MediaImportValidator.validateImageDimensions(width, height).getOrThrow()

                        val sampleSize = calculateInSampleSize(width, height, 480, 480)
                        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
                        val bmp = BitmapFactory.decodeFile(localFile.absolutePath, decodeOpts)
                        if (bmp != null) {
                            thumbPath = saveThumbnailBitmap(assetId, bmp)
                            bmp.recycle()
                        }
                    }

                    MediaType.AUDIO -> {
                        val retriever = MediaMetadataRetriever()
                        var parsedDur = 0L
                        try {
                            retriever.setDataSource(localFile.absolutePath)
                            parsedDur = retriever.extractMetadata(
                                MediaMetadataRetriever.METADATA_KEY_DURATION
                            )?.toLongOrNull() ?: 0L
                        } catch (_: Throwable) {
                            parsedDur = 0L
                        } finally {
                            runCatching { retriever.release() }
                        }
                        if (parsedDur <= 0L) {
                            val extractor = MediaExtractor()
                            try {
                                extractor.setDataSource(localFile.absolutePath)
                                for (i in 0 until extractor.trackCount) {
                                    val fmt = extractor.getTrackFormat(i)
                                    if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") &&
                                        fmt.containsKey(MediaFormat.KEY_DURATION)
                                    ) {
                                        parsedDur = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                                        break
                                    }
                                }
                            } catch (_: Throwable) {
                                parsedDur = 0L
                            } finally {
                                runCatching { extractor.release() }
                            }
                        }
                        durationMs = if (parsedDur > 0L) parsedDur else 5000L
                    }
                }

                MediaAsset(
                    id = assetId,
                    projectId = projectId,
                    uriString = appPrivateUriString,
                    displayName = displayName,
                    mediaType = resolvedType,
                    mimeType = mimeType,
                    durationMillis = durationMs,
                    width = width,
                    height = height,
                    fileSizeBytes = sizeBytes,
                    thumbnailPath = thumbPath,
                    addedAtMillis = System.currentTimeMillis()
                )
            } catch (t: Throwable) {
                if (wasNewlyCopied) {
                    runCatching { localFile.delete() }
                }
                thumbPath?.let { runCatching { File(it).delete() } }
                throw t
            }
        }

    suspend fun extractFilmstrip(sourceUri: String, frameCount: Int = 6): List<String> =
        withContext(Dispatchers.IO) {
            if (sourceUri.isBlank() || frameCount <= 0) return@withContext emptyList()
            val result = mutableListOf<String>()
            val uri = Uri.parse(sourceUri)
            val keyBase = stableCacheKey(sourceUri)
            val retriever = MediaMetadataRetriever()
            try {
                val filePath = uri.path
                if (uri.scheme == "file" && !filePath.isNullOrBlank()) {
                    val srcFile = File(filePath)
                    if (!srcFile.exists() || srcFile.length() <= 0L) {
                        return@withContext emptyList()
                    }
                    retriever.setDataSource(srcFile.absolutePath)
                } else {
                    retriever.setDataSource(context, uri)
                }
                val durationMs = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: return@withContext emptyList()
                if (durationMs <= 0L) return@withContext emptyList()

                for (i in 0 until frameCount) {
                    val file = File(thumbnailDir, "strip_${keyBase}_$i.jpg")
                    if (file.exists() && file.length() > 0L) {
                        result.add(file.absolutePath)
                        continue
                    }
                    val timeUs = ((durationMs * 1000L) * (i + 0.5f) / frameCount).toLong().coerceAtLeast(0L)
                    val bmp = extractScaledFrameSafe(retriever, timeUs, 160)
                    if (bmp != null) {
                        val scaled = scaleBitmap(bmp, 160)
                        runCatching {
                            FileOutputStream(file).use { out ->
                                scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
                            }
                            if (file.exists() && file.length() > 0L) {
                                result.add(file.absolutePath)
                            }
                        }
                        if (scaled != bmp) scaled.recycle()
                        bmp.recycle()
                    }
                }
            } catch (_: Throwable) {
                // Ignore unsupported frames or low memory on huge 4K codecs
            } finally {
                runCatching { retriever.release() }
            }
            result
        }

    suspend fun extractAudioWaveform(sourceUri: String, bins: Int = 36): List<Float> =
        withContext(Dispatchers.IO) {
            val uri = Uri.parse(sourceUri)
            val peaks = FloatArray(bins) { 0.15f }
            val extractor = MediaExtractor()
            try {
                val filePath = uri.path
                if (uri.scheme == "file" && !filePath.isNullOrBlank()) {
                    val srcFile = File(filePath)
                    if (!srcFile.exists() || srcFile.length() <= 0L) {
                        return@withContext peaks.toList()
                    }
                    extractor.setDataSource(srcFile.absolutePath)
                } else {
                    extractor.setDataSource(context, uri, null)
                }
                var audioTrackIndex = -1
                var durationUs = 0L
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/")) {
                        audioTrackIndex = i
                        if (format.containsKey(MediaFormat.KEY_DURATION)) {
                            durationUs = format.getLong(MediaFormat.KEY_DURATION)
                        }
                        break
                    }
                }
                if (audioTrackIndex >= 0 && durationUs > 0L) {
                    extractor.selectTrack(audioTrackIndex)
                    val buffer = ByteBuffer.allocate(8192)
                    for (bin in 0 until bins) {
                        val seekTimeUs = (durationUs * bin) / bins
                        extractor.seekTo(seekTimeUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        buffer.clear()
                        val read = extractor.readSampleData(buffer, 0)
                        if (read > 0) {
                            var maxAmp = 0
                            val step = max(2, read / 64)
                            var idx = 0
                            while (idx + 1 < read) {
                                val sample = ((buffer.get(idx + 1).toInt() shl 8) or
                                    (buffer.get(idx).toInt() and 0xFF)).toShort().toInt()
                                val a = abs(sample)
                                if (a > maxAmp) maxAmp = a
                                idx += step
                            }
                            peaks[bin] = (maxAmp / 32768f).coerceIn(0.12f, 1.0f)
                        }
                    }
                }
            } catch (_: Throwable) {
                // Return rhythmic fallback envelope if container metadata unreadable
            } finally {
                runCatching { extractor.release() }
            }
            peaks.toList()
        }

    fun isUriReadable(uriString: String): Boolean {
        if (uriString.isBlank()) return false
        val parsed = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        if (parsed.scheme == "file") {
            val path = parsed.path ?: return false
            val file = File(path)
            return file.exists() && file.isFile && file.canRead() && file.length() > 0L
        }
        if (parsed.scheme == "content") {
            val afdReadable = runCatching {
                context.contentResolver.openAssetFileDescriptor(parsed, "r")?.use { true } ?: false
            }.getOrDefault(false)
            if (afdReadable) return true
            return runCatching {
                context.contentResolver.openInputStream(parsed)?.use { true } ?: false
            }.getOrDefault(false)
        }
        return false
    }

    private fun extractScaledFrameSafe(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        maxDim: Int
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val scaled = runCatching {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxDim,
                    maxDim
                )
            }.getOrNull()
            if (scaled != null) return scaled
        }
        val raw = runCatching {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.getOrNull() ?: return null
        val downsampled = runCatching { scaleBitmap(raw, maxDim) }.getOrElse { raw }
        if (downsampled !== raw) {
            raw.recycle()
        }
        return downsampled
    }

    private fun stableCacheKey(input: String): String {
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
            digest.take(8).joinToString("") { "%02x".format(it) }
        }.getOrElse {
            input.hashCode().toUInt().toString(16)
        }
    }

    private data class ValidatedVideoMetadata(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val thumbnailPath: String?
    )

    private fun validateAndExtractVideoMetadata(
        localFile: File,
        assetId: String
    ): ValidatedVideoMetadata {
        MediaImportValidator.validateLocalFileState(
            exists = localFile.exists(),
            isFile = localFile.isFile,
            canRead = localFile.canRead(),
            lengthBytes = localFile.length()
        ).getOrThrow()

        var extractorHasVideoTrack = false
        var extWidth = 0
        var extHeight = 0
        var extDurationMs = 0L
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(localFile.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    extractorHasVideoTrack = true
                    if (extWidth <= 0 && fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                        extWidth = fmt.getInteger(MediaFormat.KEY_WIDTH).coerceAtLeast(0)
                    }
                    if (extHeight <= 0 && fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                        extHeight = fmt.getInteger(MediaFormat.KEY_HEIGHT).coerceAtLeast(0)
                    }
                    if (extDurationMs <= 0L && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        extDurationMs = (fmt.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(0L)
                    }
                }
            }
        } catch (_: Throwable) {
            // Defer final decision to retriever + combined validator below
        } finally {
            runCatching { extractor.release() }
        }

        var retHasVideo = false
        var parsedDuration = 0L
        var retWidth = 0
        var retHeight = 0
        var thumbPath: String? = null
        val retriever = MediaMetadataRetriever()
        try {
            try {
                retriever.setDataSource(localFile.absolutePath)
                val hasVideoTag = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                retHasVideo = hasVideoTag.equals("yes", ignoreCase = true)
                parsedDuration = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                retWidth = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                )?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                retHeight = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                )?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            } catch (_: Throwable) {
                // Fall back to MediaExtractor results in the combined validator below
            }

            val width = max(retWidth, extWidth)
            val height = max(retHeight, extHeight)
            val durationMs = if (parsedDuration > 0L) parsedDuration else extDurationMs
            val hasPlayableVideoTrack = extractorHasVideoTrack || retHasVideo || (width > 0 && height > 0)

            MediaImportValidator.validateVideoContainerMetadata(
                hasVideoTrack = hasPlayableVideoTrack,
                durationMs = durationMs,
                width = width,
                height = height
            ).getOrThrow()

            if (retHasVideo || (retWidth > 0 && retHeight > 0)) {
                val fallbackCheckDur = if (durationMs > 0L) durationMs else 3000L
                val frameTimeUs = minOf(500_000L, (fallbackCheckDur * 1000L) / 3L).coerceAtLeast(0L)
                val frame = extractScaledFrameSafe(retriever, frameTimeUs, 480)
                if (frame != null) {
                    thumbPath = saveThumbnailBitmap(assetId, frame)
                    frame.recycle()
                }
            }

            return ValidatedVideoMetadata(
                durationMs = if (durationMs > 0L) durationMs else 3000L,
                width = width,
                height = height,
                thumbnailPath = thumbPath
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun copyIntoPrivateStorage(uri: Uri, destFile: File): Pair<File, Boolean> {
        if (uri.scheme == "file") {
            val path = uri.path?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("Invalid file path")
            val src = File(path)
            MediaImportValidator.validateLocalFileState(
                exists = src.exists(),
                isFile = src.isFile,
                canRead = src.canRead(),
                lengthBytes = src.length()
            ).getOrThrow()

            val srcCanonical = runCatching { src.canonicalPath }.getOrNull()
            val mediaDirCanonical = runCatching { mediaDir.canonicalPath }.getOrNull()
            if (srcCanonical != null && mediaDirCanonical != null && srcCanonical.startsWith("$mediaDirCanonical/")) {
                return src to false
            }

            return try {
                src.inputStream().use { input ->
                    copyStreamChecked(input, destFile)
                }
                destFile to true
            } catch (t: Throwable) {
                runCatching { destFile.delete() }
                throw IllegalStateException("Could not copy local video file into app storage", t)
            }
        }

        val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: throw IllegalStateException("Selected media file is empty or inaccessible")

        return try {
            input.use { stream ->
                copyStreamChecked(stream, destFile)
            }
            destFile to true
        } catch (t: Throwable) {
            runCatching { destFile.delete() }
            if (t is IllegalStateException) throw t
            throw IllegalStateException("Selected media file could not be copied", t)
        }
    }

    private fun copyStreamChecked(input: java.io.InputStream, destFile: File) {
        var totalCopied = 0L
        FileOutputStream(destFile).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val bytesRead = input.read(buffer)
                if (bytesRead <= 0) break
                output.write(buffer, 0, bytesRead)
                totalCopied += bytesRead
            }
            output.flush()
        }
        MediaImportValidator.validateLocalFileState(
            exists = destFile.exists(),
            isFile = destFile.isFile,
            canRead = destFile.canRead(),
            lengthBytes = if (totalCopied > 0L) destFile.length() else 0L
        ).getOrThrow()
    }

    private fun saveThumbnailBitmap(assetId: String, source: Bitmap): String? {
        return runCatching {
            val scaled = scaleBitmap(source, 480)
            val file = File(thumbnailDir, "$assetId.jpg")
            FileOutputStream(file).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            if (scaled != source) scaled.recycle()
            file.absolutePath
        }.getOrNull()
    }

    private fun scaleBitmap(source: Bitmap, maxDim: Int): Bitmap {
        val w = source.width
        val h = source.height
        if (w <= maxDim && h <= maxDim) return source
        val ratio = maxDim.toFloat() / max(w, h).toFloat()
        val newW = (w * ratio).roundToInt().coerceAtLeast(1)
        val newH = (h * ratio).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, newW, newH, true)
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqW: Int, reqH: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var inSampleSize = 1
        if (height > reqH || width > reqW) {
            val halfH = height / 2
            val halfW = width / 2
            while ((halfH / inSampleSize) >= reqH && (halfW / inSampleSize) >= reqW) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    companion object {
        fun sanitizeExtension(
            mimeExtension: String?,
            displayName: String,
            resolvedType: MediaType
        ): String {
            val defaultExt = when (resolvedType) {
                MediaType.VIDEO -> "mp4"
                MediaType.IMAGE -> "jpg"
                MediaType.AUDIO -> "m4a"
            }
            val candidate = mimeExtension?.takeIf { it.isNotBlank() }
                ?: displayName.substringAfterLast('.', "")
            val cleaned = candidate
                .substringBefore('?')
                .substringBefore('#')
                .filter { it.isLetterOrDigit() }
                .lowercase()
                .take(8)
            return cleaned.ifBlank { defaultExt }
        }
    }
}
