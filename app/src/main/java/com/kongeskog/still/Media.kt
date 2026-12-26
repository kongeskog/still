package com.kongeskog.still

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import com.kongeskog.still.ui.ActiveVoiceNote
import com.kongeskog.still.ui.VoicePlaybackUi
import com.kongeskog.still.ui.VoiceProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

private const val MAX_IMPORT_BYTES = 100L * 1024L * 1024L

/** Ephemeral staging dir for freshly picked/recorded files before Rust vaults & deletes them. */
private fun outboxDir(context: Context) = File(context.cacheDir, "outbox").apply { mkdirs() }

/** Deletes any temporary decrypted copies handed to external viewer apps. */
fun clearOpenCache(context: Context) {
    File(context.cacheDir, "open").deleteRecursively()
}

/** Sweeps stale plaintext staging files left behind if a previous send/record crashed. */
fun clearOutboxCache(context: Context) {
    File(context.cacheDir, "outbox").deleteRecursively()
}

class Imported(val path: String, val contentType: String, val name: String?)

/** Copies a picked photo or document into ephemeral staging (capped at Signal's 100 MiB limit) so Rust can vault it. */
fun importUri(context: Context, uri: Uri): Imported? {
    val scheme = uri.scheme
    if (scheme == null || scheme == "file") {
        // Mudita's ImagePickerActivity returns a raw MediaStore _data filesystem path via Uri.parse(path),
        // which has scheme == null (and uri.toString() preserves filenames containing '#' or '?').
        val rawPath = if (scheme == null) uri.toString() else uri.path
        return rawPath?.takeIf { it.isNotBlank() }?.let { importLocalPath(context, it) }
    }
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    val extFromName = name?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
    val rawType = resolver.getType(uri)
    val type = when {
        !rawType.isNullOrBlank() && rawType != "application/octet-stream" -> rawType
        extFromName.isNotEmpty() -> mimeTypeForExtension(extFromName)
        else -> rawType ?: "application/octet-stream"
    }
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
        ?: extFromName.filter { it.isLetterOrDigit() }.ifEmpty { "bin" }
    val stream = try {
        resolver.openInputStream(uri)
    } catch (_: Exception) {
        null
    }
    if (stream == null) {
        Log.w("Still", "Could not open attachment stream (scheme=$scheme)")
        return null
    }
    return copyToOutbox(context, stream, type, name, extension)
}

private fun importLocalPath(context: Context, rawPath: String): Imported? {
    val canonical = runCatching { File(rawPath).canonicalFile }.getOrNull() ?: return null
    // Never import from Still's own private app directory via an external file path.
    val appData = runCatching { context.dataDir.canonicalFile }.getOrNull()
    if (appData != null && (canonical == appData || canonical.path.startsWith(appData.path + File.separator))) {
        return null
    }
    val name = canonical.name.ifBlank { null }
    val ext = canonical.extension.lowercase(Locale.US)
    val type = mimeTypeForExtension(ext)
    val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
        ?: ext.filter { it.isLetterOrDigit() }.ifEmpty { "bin" }
    val stream: InputStream = try {
        FileInputStream(canonical)
    } catch (_: Exception) {
        openMediaStoreByPath(context, rawPath) ?: openMediaStoreByPath(context, canonical.path)
    } ?: run {
        Log.w("Still", "Could not open local photo path")
        return null
    }
    return copyToOutbox(context, stream, type, name, extension)
}

@Suppress("DEPRECATION")
private fun openMediaStoreByPath(context: Context, path: String): InputStream? = try {
    val resolver = context.contentResolver
    val projection = arrayOf(MediaStore.Images.Media._ID)
    val selection = "${MediaStore.MediaColumns.DATA} = ?"
    resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, selection, arrayOf(path), null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val id = cursor.getLong(0)
            val contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            resolver.openInputStream(contentUri)
        } else {
            null
        }
    }
} catch (_: Exception) {
    null
}

private fun mimeTypeForExtension(ext: String): String {
    if (ext.isNotEmpty()) {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
    }
    return when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic", "heif" -> "image/heic"
        "bmp" -> "image/bmp"
        else -> "application/octet-stream"
    }
}

private fun copyToOutbox(context: Context, input: InputStream, type: String, name: String?, extension: String): Imported? {
    val target = File(outboxDir(context), "out-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.$extension")
    return try {
        var total = 0L
        val buf = ByteArray(64 * 1024)
        input.use { src ->
            FileOutputStream(target).use { out ->
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_IMPORT_BYTES) {
                        target.delete()
                        return null
                    }
                    out.write(buf, 0, n)
                }
            }
        }
        if (total > 0L) Imported(target.path, type, name) else {
            target.delete()
            null
        }
    } catch (_: Exception) {
        target.delete()
        null
    }
}

/** Hands an already-materialized file to whichever app can show it, deleting ephemeral files if launch fails. */
fun launchFileViewer(context: Context, file: File, contentType: String, ephemeral: Boolean): Boolean = try {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    context.startActivity(
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, contentType).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
    )
    true
} catch (_: Exception) {
    if (ephemeral) file.delete()
    false
}

/** Records one voice note at a time, in the AAC format Signal uses for them. */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    /** When the current recording began, or null. Compose state, so the composer follows it. */
    val since = mutableStateOf<Long?>(null)

    fun start(): Boolean = try {
        val target = File(outboxDir(context), "out-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.m4a")
        recorder = MediaRecorder(context).apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setAudioChannels(1)
            setAudioSamplingRate(44_100)
            setAudioEncodingBitRate(32_000)
            setOutputFile(target.path)
            prepare()
            start()
        }
        file = target
        since.value = System.currentTimeMillis()
        true
    } catch (_: Exception) {
        release()
        false
    }

    /** Ends the recording and returns its file, or null if nothing usable was recorded. */
    fun finish(): File? {
        val result = file
        val ok = try {
            recorder?.stop()
            true
        } catch (_: Exception) {
            false // stopped before any audio arrived
        }
        release()
        if (!ok || result == null || result.length() == 0L) {
            result?.delete()
            return null
        }
        return result
    }

    fun cancel() {
        try { recorder?.stop() } catch (_: Exception) { }
        file?.delete()
        release()
    }

    private fun release() {
        recorder?.release()
        recorder = null
        file = null
        since.value = null
    }
}

/** Supported playback speeds, matching Signal's voice note speed cycle (`1× → 1.5× → 2× → 0.5×`). */
val VOICE_SPEEDS = floatArrayOf(1f, 1.5f, 2f, 0.5f)

/** Reads the duration (in ms) of a voice note without keeping decrypted `.stla` bytes in memory. */
fun probeAudioDurationMs(path: String, readBytes: (String) -> ByteArray?): Int? {
    val mmr = MediaMetadataRetriever()
    var bytesToZero: ByteArray? = null
    return try {
        if (path.endsWith(".stla")) {
            val bytes = readBytes(path) ?: return null
            bytesToZero = bytes
            val lock = Any()
            var closed = false
            mmr.setDataSource(object : MediaDataSource() {
                override fun getSize(): Long = bytes.size.toLong()
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position < 0) return -1
                    if (size <= 0) return 0
                    synchronized(lock) {
                        if (closed || position >= bytes.size) return -1
                        val count = minOf(size, (bytes.size - position).toInt())
                        System.arraycopy(bytes, position.toInt(), buffer, offset, count)
                        return count
                    }
                }
                override fun close() {
                    synchronized(lock) {
                        if (!closed) {
                            closed = true
                            bytes.fill(0)
                        }
                    }
                }
            })
        } else {
            mmr.setDataSource(path)
        }
        mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull()?.takeIf { it > 0 }
    } catch (_: Exception) {
        null
    } finally {
        runCatching { mmr.release() }
        bytesToZero?.fill(0)
    }
}

/**
 * Saves an image attachment into shared storage (`Pictures/Still`) via `MediaStore`, decrypting
 * `.stla` attachments in memory and zeroing the plaintext buffer immediately afterwards.
 */
fun saveImageToGallery(
    context: Context,
    path: String,
    contentType: String,
    fileName: String?,
    readBytes: (String) -> ByteArray?,
    indexSuffix: Int? = null,
): Boolean {
    return if (path.endsWith(".stla")) {
        val bytes = readBytes(path) ?: return false
        try {
            if (bytes.isEmpty()) return false
            val mime = resolveImageMimeType(contentType, fileName, bytes)
            val displayName = buildImageDisplayName(fileName, mime, indexSuffix)
            writeImageToMediaStore(context, displayName, mime) { out -> out.write(bytes) }
        } finally {
            bytes.fill(0)
        }
    } else {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return false
        val header = ByteArray(16)
        val headerLen = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(0).coerceAtLeast(0)
        val mime = resolveImageMimeType(contentType, fileName ?: file.name, header.copyOf(headerLen))
        val displayName = buildImageDisplayName(fileName ?: file.name, mime, indexSuffix)
        writeImageToMediaStore(context, displayName, mime) { out ->
            FileInputStream(file).use { input -> input.copyTo(out) }
        }
    }
}

private fun writeImageToMediaStore(
    context: Context,
    displayName: String,
    mimeType: String,
    writer: (OutputStream) -> Unit,
): Boolean {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
        put(MediaStore.Images.Media.MIME_TYPE, mimeType)
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Still")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = runCatching {
        resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }.getOrNull() ?: return false
    return try {
        val stream = resolver.openOutputStream(uri)
        if (stream == null) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        stream.use { out ->
            writer(out)
            out.flush()
        }
        val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        resolver.update(uri, ready, null, null)
        true
    } catch (e: Exception) {
        Log.w("StillMedia", "Could not save photo: ${e.javaClass.simpleName}")
        runCatching { resolver.delete(uri, null, null) }
        false
    }
}

internal fun resolveImageMimeType(declaredType: String, fileName: String?, header: ByteArray): String {
    sniffImageMimeType(header)?.let { return it }
    val normalized = declaredType.substringBefore(';').trim().lowercase(Locale.US)
    if (normalized.startsWith("image/") && normalized != "image/*") return normalized
    val ext = fileName?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
    if (ext.isNotEmpty()) {
        val fromExt = mimeTypeForExtension(ext)
        if (fromExt.startsWith("image/")) return fromExt
    }
    return "image/jpeg"
}

internal fun sniffImageMimeType(header: ByteArray): String? {
    if (header.size >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
        return "image/jpeg"
    }
    if (header.size >= 8 &&
        header[0] == 0x89.toByte() && header[1] == 0x50.toByte() &&
        header[2] == 0x4E.toByte() && header[3] == 0x47.toByte() &&
        header[4] == 0x0D.toByte() && header[5] == 0x0A.toByte() &&
        header[6] == 0x1A.toByte() && header[7] == 0x0A.toByte()
    ) {
        return "image/png"
    }
    if (header.size >= 6 &&
        header[0] == 'G'.code.toByte() && header[1] == 'I'.code.toByte() && header[2] == 'F'.code.toByte()
    ) {
        return "image/gif"
    }
    if (header.size >= 12 &&
        header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte() &&
        header[10] == 'B'.code.toByte() && header[11] == 'P'.code.toByte()
    ) {
        return "image/webp"
    }
    if (header.size >= 12 &&
        header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
        header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
    ) {
        val brand = String(header, 8, 4, Charsets.US_ASCII).lowercase(Locale.US)
        if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")) return "image/heic"
        if (brand == "avif" || brand == "avis") return "image/avif"
    }
    if (header.size >= 2 && header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) {
        return "image/bmp"
    }
    return null
}

internal fun imageExtensionForMimeType(mimeType: String): String = when (mimeType.lowercase(Locale.US)) {
    "image/jpeg", "image/jpg" -> "jpg"
    "image/png" -> "png"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    "image/heic", "image/heif" -> "heic"
    "image/avif" -> "avif"
    "image/bmp" -> "bmp"
    else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.takeIf { it.isNotBlank() } ?: "jpg"
}

internal fun buildImageDisplayName(
    fileName: String?,
    mimeType: String,
    indexSuffix: Int? = null,
    now: Date = Date(),
): String {
    val ext = imageExtensionForMimeType(mimeType)
    val raw = fileName?.trim().orEmpty()
    val stem = if (raw.isNotEmpty() && !raw.equals("Photo", ignoreCase = true) && !raw.equals("Image", ignoreCase = true)) {
        raw.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
    } else {
        ""
    }
    val base = stem.ifEmpty { "Still_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)}" }
    val suffix = if (indexSuffix != null) "_$indexSuffix" else ""
    return "$base$suffix.$ext"
}

/**
 * Saves a voice note or file attachment into shared storage (`Download/Still`) via `MediaStore`,
 * decrypting `.stla` attachments in memory and zeroing the plaintext buffer immediately afterwards.
 */
fun saveAttachmentToDownloads(
    context: Context,
    path: String,
    contentType: String,
    fileName: String?,
    voiceNote: Boolean,
    readBytes: (String) -> ByteArray?,
    indexSuffix: Int? = null,
): Boolean {
    return if (path.endsWith(".stla")) {
        val bytes = readBytes(path) ?: return false
        try {
            if (bytes.isEmpty()) return false
            val mime = resolveDownloadMimeType(contentType, fileName, bytes, voiceNote)
            val displayName = buildDownloadDisplayName(fileName, mime, voiceNote, indexSuffix)
            writeFileToDownloads(context, displayName, mime) { out -> out.write(bytes) }
        } finally {
            bytes.fill(0)
        }
    } else {
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) return false
        val header = ByteArray(16)
        val headerLen = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(0).coerceAtLeast(0)
        val mime = resolveDownloadMimeType(contentType, fileName ?: file.name, header.copyOf(headerLen), voiceNote)
        val displayName = buildDownloadDisplayName(fileName ?: file.name, mime, voiceNote, indexSuffix)
        writeFileToDownloads(context, displayName, mime) { out ->
            FileInputStream(file).use { input -> input.copyTo(out) }
        }
    }
}

private fun writeFileToDownloads(
    context: Context,
    displayName: String,
    mimeType: String,
    writer: (OutputStream) -> Unit,
): Boolean {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, displayName)
        put(MediaStore.Downloads.MIME_TYPE, mimeType)
        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Still")
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = runCatching {
        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
    }.getOrNull() ?: return false
    return try {
        val stream = resolver.openOutputStream(uri)
        if (stream == null) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        stream.use { out ->
            writer(out)
            out.flush()
        }
        val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        resolver.update(uri, ready, null, null)
        true
    } catch (e: Exception) {
        Log.w("StillMedia", "Could not save attachment: ${e.javaClass.simpleName}")
        runCatching { resolver.delete(uri, null, null) }
        false
    }
}

internal fun resolveDownloadMimeType(declaredType: String, fileName: String?, header: ByteArray, voiceNote: Boolean): String {
    if (voiceNote) {
        sniffAudioMimeType(header)?.let { return it }
    }
    val normalized = declaredType.substringBefore(';').trim().lowercase(Locale.US)
    if (normalized.isNotEmpty() && normalized != "application/octet-stream" && !normalized.endsWith("/*")) {
        return normalized
    }
    val ext = fileName?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
    if (ext.isNotEmpty()) {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
    }
    return if (voiceNote) "audio/mp4" else "application/octet-stream"
}

internal fun sniffAudioMimeType(header: ByteArray): String? {
    if (header.size >= 12 &&
        header[4] == 'f'.code.toByte() && header[5] == 't'.code.toByte() &&
        header[6] == 'y'.code.toByte() && header[7] == 'p'.code.toByte()
    ) {
        return "audio/mp4"
    }
    if (header.size >= 4 &&
        header[0] == 'O'.code.toByte() && header[1] == 'g'.code.toByte() &&
        header[2] == 'g'.code.toByte() && header[3] == 'S'.code.toByte()
    ) {
        return "audio/ogg"
    }
    if (header.size >= 12 &&
        header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
        header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
        header[8] == 'W'.code.toByte() && header[9] == 'A'.code.toByte() &&
        header[10] == 'V'.code.toByte() && header[11] == 'E'.code.toByte()
    ) {
        return "audio/wav"
    }
    if (header.size >= 3 &&
        header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()
    ) {
        return "audio/mpeg"
    }
    if (header.size >= 2 && header[0] == 0xFF.toByte() && (header[1].toInt() and 0xF6) == 0xF0) {
        return "audio/aac"
    }
    return null
}

internal fun extensionForDownloadMimeType(mimeType: String, fileName: String?, voiceNote: Boolean): String {
    when (mimeType.lowercase(Locale.US)) {
        "audio/mp4", "audio/m4a", "audio/x-m4a" -> return "m4a"
        "audio/aac" -> return "aac"
        "audio/ogg", "audio/opus" -> return "ogg"
        "audio/wav", "audio/x-wav" -> return "wav"
        "audio/mpeg" -> return "mp3"
    }
    val fromMime = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.takeIf { it.isNotBlank() }
    if (fromMime != null) return fromMime
    val fromName = fileName?.substringAfterLast('.', "")?.filter { it.isLetterOrDigit() }?.lowercase(Locale.US).orEmpty()
    if (fromName.isNotEmpty() && fromName != fileName?.lowercase(Locale.US)) return fromName
    return if (voiceNote) "m4a" else "bin"
}

internal fun buildDownloadDisplayName(
    fileName: String?,
    mimeType: String,
    voiceNote: Boolean,
    indexSuffix: Int? = null,
    now: Date = Date(),
): String {
    val ext = extensionForDownloadMimeType(mimeType, fileName, voiceNote)
    val raw = fileName?.trim().orEmpty()
    val generic = raw.isEmpty() ||
        raw.equals("Voice", ignoreCase = true) ||
        raw.equals("File", ignoreCase = true) ||
        raw.equals("Voice note", ignoreCase = true)
    val stem = if (!generic) {
        raw.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
    } else {
        ""
    }
    val prefix = if (voiceNote) "Still_Voice_" else "Still_File_"
    val base = stem.ifEmpty { "$prefix${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)}" }
    val suffix = if (indexSuffix != null) "_$indexSuffix" else ""
    return "$base$suffix.$ext"
}

/**
 * Plays one voice note at a time with pause/resume, per-message position memory, seeking, and
 * 1×/1.5×/2×/0.5× playback speed, decrypting `.stla` off the main thread into a zeroizing [MediaDataSource].
 */
class VoicePlayer(private val context: Context) {
    private var player: MediaPlayer? = null
    private var preparedId: Long? = null
    private var appliedSpeed: Float = 1f
    private var pendingJob: Job? = null
    private var tickerJob: Job? = null
    private var focusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager by lazy { context.getSystemService(AudioManager::class.java) }

    val state = mutableStateOf(VoicePlaybackUi())

    fun toggle(
        scope: CoroutineScope,
        id: Long,
        threadId: Long,
        title: String,
        path: String,
        readBytes: (String) -> ByteArray?,
    ) {
        val current = state.value
        val activeNote = ActiveVoiceNote(id, threadId, title, path)
        if (current.playingId == id) {
            pause()
            return
        }

        // Fast path: resume an already-prepared paused player for this attachment.
        val existing = player
        if (existing != null && preparedId == id) {
            pendingJob?.cancel()
            pendingJob = null
            requestAudioFocus()
            val savedPos = current.progress[id]?.positionMs ?: 0
            state.value = current.copy(playingId = id, active = activeNote)
            try {
                applySpeedAndStart(existing, state.value.speed)
                startTicker(scope, id, existing, initialPosMs = savedPos)
                return
            } catch (e: Exception) {
                Log.w("StillMedia", "Could not resume voice note: ${e.javaClass.simpleName}")
                releasePlayerOnly()
            }
        }

        // Snapshot and release any other active voice note before switching.
        snapshotActivePosition()
        pendingJob?.cancel()
        pendingJob = null
        tickerJob?.cancel()
        tickerJob = null
        releasePlayerOnly()
        abandonAudioFocus()

        val resumePos = state.value.progress[id]?.positionMs ?: 0
        state.value = state.value.copy(playingId = id, active = activeNote)

        pendingJob = scope.launch {
            val bytes = if (path.endsWith(".stla")) {
                withContext(Dispatchers.IO) { readBytes(path) }
            } else {
                null
            }
            if (path.endsWith(".stla") && bytes == null) {
                revertFailedStart(id)
                return@launch
            }
            if (state.value.playingId != id) {
                bytes?.fill(0)
                return@launch
            }
            val mp = MediaPlayer()
            var dataSourceAttached = false
            try {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                if (bytes != null) {
                    val lock = Any()
                    var closed = false
                    mp.setDataSource(object : MediaDataSource() {
                        override fun getSize(): Long = bytes.size.toLong()
                        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                            if (position < 0) return -1
                            if (size <= 0) return 0
                            synchronized(lock) {
                                if (closed || position >= bytes.size) return -1
                                val count = minOf(size, (bytes.size - position).toInt())
                                System.arraycopy(bytes, position.toInt(), buffer, offset, count)
                                return count
                            }
                        }
                        override fun close() {
                            synchronized(lock) {
                                if (!closed) {
                                    closed = true
                                    bytes.fill(0)
                                }
                            }
                        }
                    })
                    dataSourceAttached = true
                } else {
                    mp.setDataSource(path)
                }
                mp.setOnCompletionListener {
                    if (player === mp) onCompleted(id)
                }
                mp.setOnErrorListener { _, _, _ ->
                    if (player === mp) revertFailedStart(id)
                    true
                }
                withContext(Dispatchers.IO) { mp.prepare() }
                if (state.value.playingId != id) {
                    runCatching { mp.release() }
                    return@launch
                }
                player = mp
                appliedSpeed = 1f
                val duration = mp.duration.coerceAtLeast(0)
                val startPos = if (resumePos > 0 && (duration == 0 || resumePos < duration - 500)) resumePos else 0
                if (startPos > 0) {
                    runCatching { mp.seekTo(startPos.toLong(), MediaPlayer.SEEK_CLOSEST) }
                }
                preparedId = id
                updateProgress(id, startPos, duration)
                requestAudioFocus()
                applySpeedAndStart(mp, state.value.speed)
                startTicker(scope, id, mp, initialPosMs = startPos)
            } catch (e: Exception) {
                Log.w("StillMedia", "Could not play voice note: ${e.javaClass.simpleName}")
                if (!dataSourceAttached) bytes?.fill(0)
                if (player === mp) {
                    revertFailedStart(id)
                } else {
                    runCatching { mp.release() }
                    if (state.value.playingId == id) revertFailedStart(id)
                }
            }
        }
    }

    /** Toggles play/pause for whichever voice note is currently shown in the pinned bar. */
    fun toggleActive(scope: CoroutineScope, readBytes: (String) -> ByteArray?) {
        val active = state.value.active ?: return
        toggle(scope, active.attachmentId, active.threadId, active.title, active.path, readBytes)
    }

    /** Cycles voice note playback speed through 1× → 1.5× → 2× → 0.5× → 1×. */
    fun cycleSpeed() {
        val cur = state.value.speed
        val idx = VOICE_SPEEDS.indexOfFirst { abs(it - cur) < 0.05f }
        val next = VOICE_SPEEDS[(idx + 1) % VOICE_SPEEDS.size]
        state.value = state.value.copy(speed = next)
        val mp = player
        // Only touch MediaPlayer.playbackParams while actively playing; calling setPlaybackParams
        // on a paused MediaPlayer silently resumes playback on Android.
        if (mp != null && preparedId != null && state.value.playingId == preparedId) {
            try {
                mp.playbackParams = mp.playbackParams.setSpeed(next)
                appliedSpeed = next
            } catch (e: Exception) {
                Log.w("StillMedia", "Could not set playback speed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Jumps to [positionMs] within the voice note [id] (works while playing, paused, or idle). */
    fun seek(id: Long, positionMs: Int, fallbackDurationMs: Int = 0) {
        val mp = player
        val existing = state.value.progress[id]
        val duration = existing?.durationMs?.takeIf { it > 0 }
            ?: (if (mp != null && preparedId == id) runCatching { mp.duration }.getOrDefault(0).takeIf { it > 0 } else null)
            ?: fallbackDurationMs
        if (duration <= 0) return
        val clamped = positionMs.coerceIn(0, (duration - 200).coerceAtLeast(0))
        updateProgress(id, clamped, duration)
        if (mp != null && preparedId == id) {
            runCatching { mp.seekTo(clamped.toLong(), MediaPlayer.SEEK_CLOSEST) }
        }
    }

    /** Pauses playback while keeping the prepared player and pinned bar ready for instant resume. */
    fun pause() {
        val loadingId = state.value.playingId.takeIf { preparedId != it }
        pendingJob?.cancel()
        pendingJob = null
        tickerJob?.cancel()
        tickerJob = null
        val mp = player
        val id = preparedId
        if (mp != null && id != null) {
            snapshotPlayer(id, mp)
            runCatching { if (mp.isPlaying) mp.pause() }
        }
        abandonAudioFocus()
        val cur = state.value
        val nextActive = if (loadingId != null && cur.progress[loadingId] == null) null else cur.active
        state.value = cur.copy(playingId = null, active = nextActive)
    }

    /**
     * Pauses playback and releases the underlying [MediaPlayer] (zeroizing decrypted `.stla` bytes
     * in memory) while remembering the exact position and keeping the pinned bar ready to resume.
     */
    fun pauseAndRelease() {
        val loadingId = state.value.playingId.takeIf { preparedId != it }
        pendingJob?.cancel()
        pendingJob = null
        tickerJob?.cancel()
        tickerJob = null
        snapshotActivePosition()
        releasePlayerOnly()
        abandonAudioFocus()
        val cur = state.value
        val nextActive = if (loadingId != null && cur.progress[loadingId] == null) null else cur.active
        state.value = cur.copy(playingId = null, active = nextActive)
    }

    /** Closes the pinned top player bar and stops playback while preserving saved message positions. */
    fun dismissBar() {
        pendingJob?.cancel()
        pendingJob = null
        tickerJob?.cancel()
        tickerJob = null
        snapshotActivePosition()
        releasePlayerOnly()
        abandonAudioFocus()
        state.value = state.value.copy(playingId = null, active = null)
    }

    /** Stops playback, releases resources, and clears all saved positions. */
    fun stop() {
        pendingJob?.cancel()
        pendingJob = null
        tickerJob?.cancel()
        tickerJob = null
        releasePlayerOnly()
        abandonAudioFocus()
        state.value = state.value.copy(playingId = null, active = null, progress = emptyMap())
    }

    private fun applySpeedAndStart(mp: MediaPlayer, speed: Float) {
        if (abs(speed - appliedSpeed) > 0.05f || speed != 1f) {
            try {
                mp.playbackParams = mp.playbackParams.setSpeed(speed)
                appliedSpeed = speed
            } catch (e: Exception) {
                Log.w("StillMedia", "Could not apply playback speed: ${e.javaClass.simpleName}")
            }
        }
        if (!mp.isPlaying) mp.start()
    }

    private fun startTicker(scope: CoroutineScope, id: Long, mp: MediaPlayer, initialPosMs: Int) {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var lastSec = initialPosMs / 1000
            delay(250)
            while (player === mp && state.value.playingId == id) {
                val pos = runCatching { mp.currentPosition }.getOrNull() ?: break
                val dur = runCatching { mp.duration }.getOrNull()?.coerceAtLeast(0) ?: 0
                val sec = pos / 1000
                if (sec != lastSec) {
                    lastSec = sec
                    updateProgress(id, pos.coerceAtLeast(0), dur)
                }
                delay(250)
            }
        }
    }

    private fun onCompleted(id: Long) {
        tickerJob?.cancel()
        tickerJob = null
        releasePlayerOnly()
        abandonAudioFocus()
        val cur = state.value
        state.value = cur.copy(
            playingId = if (cur.playingId == id) null else cur.playingId,
            active = if (cur.active?.attachmentId == id) null else cur.active,
            progress = cur.progress - id,
        )
    }

    private fun revertFailedStart(id: Long) {
        pendingJob = null
        tickerJob?.cancel()
        tickerJob = null
        releasePlayerOnly()
        abandonAudioFocus()
        val cur = state.value
        state.value = cur.copy(
            playingId = if (cur.playingId == id) null else cur.playingId,
            active = if (cur.active?.attachmentId == id && cur.progress[id] == null) null else cur.active,
        )
    }

    private fun snapshotActivePosition() {
        val mp = player ?: return
        val id = preparedId ?: return
        snapshotPlayer(id, mp)
    }

    private fun snapshotPlayer(id: Long, mp: MediaPlayer) {
        val pos = runCatching { mp.currentPosition }.getOrNull()?.coerceAtLeast(0) ?: return
        val dur = runCatching { mp.duration }.getOrNull()?.coerceAtLeast(0)
            ?: state.value.progress[id]?.durationMs ?: 0
        if (dur > 0 || pos > 0) updateProgress(id, pos.coerceAtMost(dur.takeIf { it > 0 } ?: pos), dur)
    }

    private fun updateProgress(id: Long, positionMs: Int, durationMs: Int) {
        val cur = state.value
        val prev = cur.progress[id]
        val next = VoiceProgress(positionMs, durationMs)
        if (prev != next) {
            state.value = cur.copy(progress = cur.progress + (id to next))
        }
    }

    private fun releasePlayerOnly() {
        val mp = player
        player = null
        preparedId = null
        appliedSpeed = 1f
        runCatching { mp?.release() }
    }

    private fun requestAudioFocus() {
        abandonAudioFocus()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    mainHandler.post { pause() }
                }
            }
            .build()
        focusRequest = request
        runCatching { audioManager?.requestAudioFocus(request) }
    }

    private fun abandonAudioFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager?.abandonAudioFocusRequest(req) }
    }
}
