package com.aether.browser.core.downloader

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import androidx.core.content.ContextCompat
import com.aether.browser.core.network.AetherTunnelState
import com.aether.browser.core.security.MalwareShieldEngine
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Zero-Permission Scoped Storage Media & HLS Downloader with SHA-256 Integrity Verification.
 */
class ScopedDownloadManager(
    private val appContext: Context,
    private val malwareShield: MalwareShieldEngine,
    private val vaultManager: AetherVaultManager
) {

    private data class HlsFetchProfile(
        val useProxy: Boolean,
        val omitRefererAndOrigin: Boolean,
        val sendOriginHeader: Boolean
    )

    data class DownloadTaskItem(
        val id: String,
        val title: String,
        val sourceUrl: String,
        val fileName: String,
        val statusLabel: String,
        val isQuarantinedOrFailed: Boolean = false,
        val isCompleted: Boolean = false,
        val progressPercent: Int = 0,
        val sha256Short: String? = null,
        val securityMessage: String? = null,
        val fileUri: String? = null,
        val mimeType: String = "video/*",
        val isVaultFile: Boolean = false,
        val isPaused: Boolean = false,
        val canResume: Boolean = false,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long = -1L
    )

    private class DownloadPausedException : Exception("Download paused by user")
    private class DownloadCancelledException : Exception("Download cancelled by user")

    private data class ResumableParams(
        val isHls: Boolean,
        val isSegmentList: Boolean,
        val mimeType: String,
        val localProxyPort: Int,
        val maxBytesLimit: Long,
        val fallbackBaseUrl: String?,
        val customLabel: String?,
        val fallbackTsSegments: List<String>,
        val refererUrl: String,
        val extraHeaders: Map<String, String>,
        val saveToVault: Boolean,
        val minExpectedBytes: Long,
        val desiredHeight: Int,
        val originTabId: String,
        val candidateUrls: List<String>
    )

    private class DownloadControl(
        val taskId: String,
        var params: ResumableParams
    ) {
        val paused = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        @Volatile var activeConnection: HttpURLConnection? = null
        @Volatile var stagingFile: File? = null
        @Volatile var completedHlsSegments: Int = 0
        @Volatile var hlsTotalSegments: Int = 0
        @Volatile var cachedHlsSpecs: List<HlsSegmentSpec>? = null
        @Volatile var cachedHlsProfile: HlsFetchProfile? = null
        @Volatile var cachedInitMapUrl: String? = null
        @Volatile var cachedHlsInitWritten: Boolean = false
        @Volatile var cachedFinalFileName: String? = null
        @Volatile var cachedFinalMimeType: String? = null
        @Volatile var downloadedBytes: Long = 0L
        @Volatile var totalBytes: Long = -1L
    }

    companion object {
        private const val DOWNLOAD_CHANNEL_ID = "aether_downloads"
    }

    private val executor = Executors.newCachedThreadPool()
    private val hlsSegmentPool = Executors.newFixedThreadPool(8)
    private val tasksMap = ConcurrentHashMap<String, DownloadTaskItem>()
    private val taskControls = ConcurrentHashMap<String, DownloadControl>()
    private val lastNotifMsMap = ConcurrentHashMap<String, Long>()
    private val notifManager: NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)

    private val dlStagingDir: File
        get() = File(appContext.cacheDir, "dl_staging").apply {
            if (!exists()) mkdirs()
        }

    private fun getOrCreateStagingFile(taskId: String, ext: String): File {
        val safeId = taskId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(48)
        return File(dlStagingDir, "stage_${safeId}.$ext")
    }

    @Volatile
    var webViewFetchFallback: ((taskId: String, url: String, fileName: String, mimeType: String, saveToVault: Boolean, desiredHeight: Int, originTabId: String) -> Unit)? = null

    private fun parseDesiredHeight(customLabel: String?): Int = when {
        customLabel?.contains("1080") == true -> 1080
        customLabel?.contains("720") == true -> 720
        customLabel?.contains("480") == true -> 480
        customLabel?.contains("360") == true -> 360
        else -> 720
    }

    private data class WebViewTransferSession(
        val taskId: String,
        val fileName: String,
        val mimeType: String,
        val saveToVault: Boolean,
        val stagingFile: File,
        val out: FileOutputStream,
        val digest: MessageDigest,
        var writtenBytes: Long = 0L,
        var totalExpected: Long = -1L,
        var lastUiMs: Long = 0L
    )

    private val webViewTransfers = ConcurrentHashMap<String, WebViewTransferSession>()
    private val authorizedWebViewTasks = ConcurrentHashMap<String, String>()

    fun authorizeWebViewFallbackTask(taskId: String, originTabId: String) {
        if (taskId.isNotBlank()) {
            authorizedWebViewTasks[taskId] = originTabId
        }
    }

    private fun isAllowedScopedPublicPath(rawPath: String): Boolean {
        return try {
            val baseDir = File(
                appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "Aether"
            ).canonicalPath + File.separator
            File(rawPath).canonicalPath.startsWith(baseDir)
        } catch (_: Exception) {
            false
        }
    }

    private fun isBlockedDownloadTarget(url: String): Boolean {
        val trimmed = url.trim()
        val lower = trimmed.lowercase()
        val schemeOk = lower.startsWith("https://") ||
            lower.startsWith("http://") ||
            lower.startsWith("blob:") ||
            lower.startsWith("data:")
        if (!schemeOk) return true
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val host = try {
                URI(trimmed).host?.lowercase()?.trim('[', ']') ?: ""
            } catch (_: Exception) {
                ""
            }
            if (host.isBlank() ||
                host == "localhost" ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host == "0.0.0.0" ||
                host == "169.254.169.254" ||
                host.endsWith(".local")
            ) {
                return true
            }
        }
        return false
    }

    private fun isTr(): Boolean = AetherTunnelState.isTurkish(appContext)

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                DOWNLOAD_CHANNEL_ID,
                if (isTr()) "İndirmeler" else "Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = if (isTr()) "Aether medya ve dosya indirme durumu" else "Aether media & file download progress"
                setSound(null, null)
                enableVibration(false)
            }
            notifManager?.createNotificationChannel(channel)
        }
    }

    private data class HlsSegmentSpec(
        val index: Int,
        val sequence: Long,
        val url: String,
        val byteRangeStart: Long = -1L,
        val byteRangeEnd: Long = -1L,
        val aesKey: ByteArray? = null,
        val aesIv: ByteArray? = null
    )

    fun getTaskById(id: String?): DownloadTaskItem? = if (id != null) tasksMap[id] else null

    fun removeTask(id: String) {
        tasksMap.remove(id)
        taskControls.remove(id)?.let { ctrl ->
            ctrl.cancelled.set(true)
            runCatching { ctrl.activeConnection?.disconnect() }
            runCatching { ctrl.stagingFile?.delete() }
        }
        lastNotifMsMap.remove(id)
        notifManager?.cancel(id.hashCode())
    }

    fun dismissTask(id: String) {
        removeTask(id)
    }

    fun pauseDownload(taskId: String): Boolean {
        val tr = isTr()
        val task = tasksMap[taskId] ?: return false
        if (task.isCompleted || task.isQuarantinedOrFailed) return false
        val ctrl = taskControls[taskId] ?: return false
        ctrl.paused.set(true)
        runCatching { ctrl.activeConnection?.disconnect() }
        val bytesNow = maxOf(ctrl.downloadedBytes, ctrl.stagingFile?.takeIf { it.exists() }?.length() ?: 0L)
        val mbStr = String.format("%.1f MB", bytesNow / (1024.0 * 1024.0))
        updateTask(taskId) {
            it.copy(
                isPaused = true,
                canResume = true,
                isQuarantinedOrFailed = false,
                downloadedBytes = bytesNow,
                statusLabel = if (tr) "Duraklatıldı ($mbStr)" else "Paused ($mbStr)"
            )
        }
        return true
    }

    fun cancelDownload(taskId: String): Boolean {
        taskControls[taskId]?.let { ctrl ->
            ctrl.cancelled.set(true)
            runCatching { ctrl.activeConnection?.disconnect() }
        }
        authorizedWebViewTasks.remove(taskId)
        webViewTransfers.remove(taskId)?.let { s ->
            runCatching { s.out.close() }
            runCatching { s.stagingFile.delete() }
        }
        removeTask(taskId)
        return true
    }

    fun resumeDownload(taskId: String): Boolean {
        val tr = isTr()
        val task = tasksMap[taskId] ?: return false
        if (task.isCompleted) return false
        val ctrl = taskControls[taskId] ?: return false
        ctrl.paused.set(false)
        ctrl.cancelled.set(false)
        val resetTask = task.copy(
            isPaused = false,
            isQuarantinedOrFailed = false,
            statusLabel = if (tr) "Devam ettiriliyor..." else "Resuming..."
        )
        tasksMap[taskId] = resetTask
        notifyDownloadProgress(resetTask)
        val p = ctrl.params
        executor.execute {
            if (p.isSegmentList) {
                executeCapturedSegmentsDownload(
                    task = resetTask,
                    segmentUrls = p.fallbackTsSegments,
                    localProxyPort = p.localProxyPort,
                    maxBytesLimit = p.maxBytesLimit,
                    refererUrl = p.refererUrl,
                    extraHeaders = p.extraHeaders,
                    saveToVault = p.saveToVault,
                    control = ctrl
                )
            } else if (p.isHls) {
                executeHlsPlaylistDownload(
                    task = resetTask,
                    localProxyPort = p.localProxyPort,
                    maxBytesLimit = p.maxBytesLimit,
                    customLabel = p.customLabel,
                    fallbackTsSegments = p.fallbackTsSegments,
                    refererUrl = p.refererUrl,
                    extraHeaders = p.extraHeaders,
                    saveToVault = p.saveToVault,
                    desiredHeight = p.desiredHeight,
                    originTabId = p.originTabId,
                    candidateUrls = p.candidateUrls,
                    control = ctrl
                )
            } else {
                executeDirectStreamDownload(
                    task = resetTask,
                    mimeType = p.mimeType,
                    localProxyPort = p.localProxyPort,
                    maxBytesLimit = p.maxBytesLimit,
                    fallbackBaseUrl = p.fallbackBaseUrl,
                    customLabel = p.customLabel,
                    fallbackTsSegments = p.fallbackTsSegments,
                    refererUrl = p.refererUrl,
                    extraHeaders = p.extraHeaders,
                    saveToVault = p.saveToVault,
                    minExpectedBytes = p.minExpectedBytes,
                    desiredHeight = p.desiredHeight,
                    originTabId = p.originTabId,
                    candidateUrls = p.candidateUrls,
                    control = ctrl
                )
            }
        }
        return true
    }

    fun clearFailedTasks() {
        val failedIds = tasksMap.values
            .filter { it.isQuarantinedOrFailed && !it.isCompleted }
            .map { it.id }
        for (id in failedIds) {
            removeTask(id)
        }
    }

    fun removeTaskByUri(fileUri: String) {
        val toRemove = tasksMap.values.filter { it.fileUri == fileUri }.map { it.id }
        for (id in toRemove) {
            removeTask(id)
        }
    }

    fun listPublicDownloadFiles(): List<Map<String, Any>> {
        val out = mutableListOf<Map<String, Any>>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.RELATIVE_PATH
            )
            val selection =
                "(${MediaStore.Downloads.RELATIVE_PATH} LIKE ? OR ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?) " +
                    "AND ${MediaStore.Downloads.IS_PENDING} = 0 AND ${MediaStore.Downloads.SIZE} > 0"
            val selectionArgs = arrayOf("%Download/Aether%", "%Downloads/Aether%")
            val sortOrder = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            try {
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                    val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                    while (cursor.moveToNext()) {
                        val mediaId = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: "dosya"
                        val mime = cursor.getString(mimeCol) ?: "video/mp4"
                        val size = cursor.getLong(sizeCol)
                        val dateSec = cursor.getLong(dateCol)
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            mediaId
                        ).toString()
                        out.add(
                            mapOf(
                                "id" to mediaId.toString(),
                                "fileName" to name,
                                "mimeType" to mime,
                                "sizeBytes" to size,
                                "createdAtMs" to (dateSec * 1000L),
                                "fileUri" to uri
                            )
                        )
                    }
                }
            } catch (_: Exception) {
            }
        } else {
            val scopedDir = File(
                appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "Aether"
            )
            scopedDir.listFiles()
                ?.filter { it.isFile && it.length() > 0L }
                ?.sortedByDescending { it.lastModified() }
                ?.forEach { f ->
                    val ext = f.extension.lowercase()
                    val mime = when (ext) {
                        "ts" -> "video/mp2t"
                        "webm" -> "video/webm"
                        "mp3" -> "audio/mpeg"
                        "m4a" -> "audio/mp4"
                        else -> "video/mp4"
                    }
                    out.add(
                        mapOf(
                            "id" to f.name.hashCode().toString(),
                            "fileName" to f.name,
                            "mimeType" to mime,
                            "sizeBytes" to f.length(),
                            "createdAtMs" to f.lastModified(),
                            "fileUri" to f.absolutePath
                        )
                    )
                }
        }
        return out
    }

    fun deletePublicDownloadFile(fileUri: String): Boolean {
        if (fileUri.isBlank()) return false
        val ok = try {
            if (fileUri.startsWith("content://")) {
                appContext.contentResolver.delete(Uri.parse(fileUri), null, null) > 0
            } else if (isAllowedScopedPublicPath(fileUri)) {
                File(fileUri).delete()
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
        if (ok) {
            removeTaskByUri(fileUri)
        }
        return ok
    }

    fun enqueueDirectFileDownload(
        url: String,
        fileName: String,
        mimeType: String,
        localProxyPort: Int,
        refererUrl: String = "",
        extraHeaders: Map<String, String> = emptyMap(),
        saveToVault: Boolean = false,
        originTabId: String = ""
    ): Pair<String, Boolean> {
        val tr = isTr()
        if (isBlockedDownloadTarget(url)) {
            return Pair(
                if (tr) "Güvenlik politikası gereği bu hedef adresten indirme yapılamaz."
                else "Security policy blocks downloads from this target address.",
                true
            )
        }
        val quarantineReason = malwareShield.inspectDownloadSafety(url, mimeType)
        if (quarantineReason != null && malwareShield.blockExecutableDownloads) {
            val blockedTask = DownloadTaskItem(
                id = "dl_${System.currentTimeMillis() % 100000}",
                title = fileName,
                sourceUrl = url,
                fileName = fileName,
                statusLabel = if (tr) "Güvenlik Kalkanı Tarafından Durduruldu" else "Blocked by Security Shield",
                isQuarantinedOrFailed = true,
                securityMessage = quarantineReason,
                mimeType = mimeType
            )
            tasksMap[blockedTask.id] = blockedTask
            notifyDownloadProgress(blockedTask)
            return Pair(quarantineReason, true)
        }

        val cleanName = fileName.trim().ifBlank { "aether_file_${System.currentTimeMillis() % 10000}" }
        val taskId = "file_${cleanName.hashCode().toUInt().toString(16)}_${System.currentTimeMillis() % 10000}"
        val destTag = if (saveToVault) {
            if (tr) "Gizli Klasör" else "Private Vault"
        } else {
            "Downloads/Aether"
        }

        val initialTask = DownloadTaskItem(
            id = taskId,
            title = cleanName,
            sourceUrl = url,
            fileName = cleanName,
            statusLabel = if (tr) "İndiriliyor • $destTag" else "Downloading • $destTag",
            mimeType = mimeType.ifBlank { "application/octet-stream" },
            isVaultFile = saveToVault
        )
        tasksMap[taskId] = initialTask
        notifyDownloadProgress(initialTask)

        if (url.startsWith("data:", ignoreCase = true)) {
            executor.execute {
                try {
                    val base64Part = url.substringAfter("base64,", "")
                    if (base64Part.isBlank()) throw IllegalStateException(if (tr) "Boş data URL." else "Empty data URL.")
                    val bytes = android.util.Base64.decode(base64Part, android.util.Base64.DEFAULT)
                    val digest = MessageDigest.getInstance("SHA-256")
                    digest.update(bytes)
                    writeToScopedDownloads(taskId, cleanName, initialTask.mimeType, saveToVault) { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    val mbDone = String.format("%.1f MB", bytes.size / (1024.0 * 1024.0))
                    val shaHex = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
                    updateTask(taskId) {
                        it.copy(
                            statusLabel = if (saveToVault) {
                                if (tr) "Gizli Kasa'ya Şifrelendi ($mbDone)" else "Encrypted to Private Vault ($mbDone)"
                            } else {
                                if (tr) "Tamamlandı ($mbDone) • Downloads/Aether" else "Completed ($mbDone) • Downloads/Aether"
                            },
                            isCompleted = true,
                            progressPercent = 100,
                            sha256Short = shaHex,
                            isVaultFile = saveToVault
                        )
                    }
                } catch (e: Exception) {
                    updateTask(taskId) {
                        it.copy(
                            statusLabel = if (tr) "İndirilemedi: ${e.localizedMessage ?: "Bilinmeyen hata"}" else "Download failed: ${e.localizedMessage ?: "Unknown error"}",
                            isQuarantinedOrFailed = true
                        )
                    }
                }
            }
            return Pair(if (tr) "$cleanName indiriliyor." else "Downloading $cleanName.", false)
        }

        if (url.startsWith("blob:", ignoreCase = true)) {
            val cb = webViewFetchFallback
            if (cb != null) {
                authorizeWebViewFallbackTask(taskId, originTabId)
                cb.invoke(taskId, url, cleanName, initialTask.mimeType, saveToVault, 720, originTabId)
                return Pair(
                    if (tr) "$cleanName tarayıcı motorundan indiriliyor." else "Downloading $cleanName via browser engine.",
                    false
                )
            }
            updateTask(taskId) {
                it.copy(
                    statusLabel = if (tr) "Blob akışı çözülemedi." else "Unable to resolve blob stream.",
                    isQuarantinedOrFailed = true
                )
            }
            return Pair(
                if (tr) "Bu bağlantı doğrudan indirilemiyor." else "This link cannot be downloaded directly.",
                true
            )
        }

        val headersSnapshot = HashMap(extraHeaders)
        val isHls = url.contains(".m3u8", ignoreCase = true) || url.contains("mpegurl", ignoreCase = true)
        val control = DownloadControl(
            taskId = taskId,
            params = ResumableParams(
                isHls = isHls,
                isSegmentList = false,
                mimeType = initialTask.mimeType,
                localProxyPort = localProxyPort,
                maxBytesLimit = 0L,
                fallbackBaseUrl = null,
                customLabel = null,
                fallbackTsSegments = emptyList(),
                refererUrl = refererUrl,
                extraHeaders = headersSnapshot,
                saveToVault = saveToVault,
                minExpectedBytes = 32_768L,
                desiredHeight = 720,
                originTabId = originTabId,
                candidateUrls = emptyList()
            )
        )
        taskControls[taskId] = control
        executor.execute {
            if (isHls) {
                executeHlsPlaylistDownload(
                    task = initialTask,
                    localProxyPort = localProxyPort,
                    refererUrl = refererUrl,
                    extraHeaders = headersSnapshot,
                    saveToVault = saveToVault,
                    originTabId = originTabId,
                    control = control
                )
            } else {
                executeDirectStreamDownload(
                    task = initialTask,
                    mimeType = initialTask.mimeType,
                    localProxyPort = localProxyPort,
                    refererUrl = refererUrl,
                    extraHeaders = headersSnapshot,
                    saveToVault = saveToVault,
                    originTabId = originTabId,
                    control = control
                )
            }
        }
        return Pair(
            if (tr) "$cleanName • $destTag klasörüne indiriliyor." else "$cleanName • Downloading to $destTag.",
            false
        )
    }

    fun handleWebViewDownloadChunk(
        taskId: String,
        base64Chunk: String?,
        isLast: Boolean,
        totalBytes: Long,
        errorMsg: String?,
        callerTabId: String = ""
    ) {
        val tr = isTr()
        val expectedTabId = authorizedWebViewTasks[taskId] ?: return
        if (expectedTabId.isNotBlank() && callerTabId.isNotBlank() && expectedTabId != callerTabId) {
            return
        }
        if ((base64Chunk?.length ?: 0) > 768_000) {
            return
        }
        if (!errorMsg.isNullOrBlank()) {
            authorizedWebViewTasks.remove(taskId)
            if (tasksMap[taskId]?.isCompleted == true) {
                return
            }
            webViewTransfers.remove(taskId)?.let { s ->
                try {
                    s.out.close()
                } catch (_: Exception) {
                }
                s.stagingFile.delete()
            }
            val friendlyErr = when {
                errorMsg.contains("Failed to fetch", ignoreCase = true) ||
                    errorMsg.contains("Load failed", ignoreCase = true) ->
                    if (tr) "Sunucu tarayıcı indirmesini engelledi (CORS)" else "Server blocked browser download (CORS)"
                else -> errorMsg
            }
            updateTask(taskId) {
                it.copy(
                    statusLabel = if (tr) "İndirilemedi: $friendlyErr" else "Failed: $friendlyErr",
                    isQuarantinedOrFailed = true
                )
            }
            return
        }

        val task = tasksMap[taskId] ?: return
        var session = webViewTransfers[taskId]
        if (session == null) {
            val stagingDir = if (task.isVaultFile) {
                vaultManager.stagingCacheDir
            } else {
                File(appContext.cacheDir, "wv_downloads").apply { if (!exists()) mkdirs() }
            }
            val safeTaskId = taskId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40)
            val stagingFile = File(stagingDir, "wv_${safeTaskId}_${System.currentTimeMillis()}")
            try {
                session = WebViewTransferSession(
                    taskId = taskId,
                    fileName = task.fileName,
                    mimeType = task.mimeType,
                    saveToVault = task.isVaultFile,
                    stagingFile = stagingFile,
                    out = FileOutputStream(stagingFile),
                    digest = MessageDigest.getInstance("SHA-256"),
                    totalExpected = totalBytes
                )
                webViewTransfers[taskId] = session
            } catch (e: Exception) {
                authorizedWebViewTasks.remove(taskId)
                stagingFile.delete()
                updateTask(taskId) {
                    it.copy(
                        statusLabel = if (tr) "Dosya açılamadı: ${e.localizedMessage}" else "Could not open file: ${e.localizedMessage}",
                        isQuarantinedOrFailed = true
                    )
                }
                return
            }
        }

        if (totalBytes > 0L) {
            session.totalExpected = totalBytes
        }

        if (!base64Chunk.isNullOrEmpty()) {
            try {
                val decoded = android.util.Base64.decode(base64Chunk, android.util.Base64.DEFAULT)
                if (session.writtenBytes + decoded.size > 2L * 1024 * 1024 * 1024L) {
                    authorizedWebViewTasks.remove(taskId)
                    webViewTransfers.remove(taskId)
                    runCatching { session.out.close() }
                    session.stagingFile.delete()
                    updateTask(taskId) {
                        it.copy(
                            statusLabel = if (tr) "Dosya boyutu güvenlik sınırını aştı." else "File size exceeded security limit.",
                            isQuarantinedOrFailed = true
                        )
                    }
                    return
                }
                if (decoded.isNotEmpty()) {
                    session.out.write(decoded)
                    session.digest.update(decoded)
                    session.writtenBytes += decoded.size
                }
            } catch (e: Exception) {
                authorizedWebViewTasks.remove(taskId)
                webViewTransfers.remove(taskId)
                try {
                    session.out.close()
                } catch (_: Exception) {
                }
                session.stagingFile.delete()
                updateTask(taskId) {
                    it.copy(
                        statusLabel = if (tr) "Akış çözümleme hatası" else "Stream decode error",
                        isQuarantinedOrFailed = true
                    )
                }
                return
            }
        }

        val now = System.currentTimeMillis()
        if (!isLast && now - session.lastUiMs > 250L) {
            session.lastUiMs = now
            val pct = if (session.totalExpected > 0L) {
                ((session.writtenBytes * 100L) / session.totalExpected).toInt().coerceIn(1, 99)
            } else {
                45
            }
            val mbStr = String.format("%.1f MB", session.writtenBytes / (1024.0 * 1024.0))
            updateTask(taskId) {
                it.copy(
                    statusLabel = if (tr) "İndiriliyor ($mbStr)" else "Downloading ($mbStr)",
                    progressPercent = pct
                )
            }
        }

        if (isLast) {
            authorizedWebViewTasks.remove(taskId)
            webViewTransfers.remove(taskId)
            executor.execute {
                try {
                    session.out.flush()
                    session.out.close()
                    if (session.writtenBytes < 1024L) {
                        session.stagingFile.delete()
                        updateTask(taskId) {
                            it.copy(
                                statusLabel = if (tr) "Sunucu boş yanıt döndürdü (0 MB)" else "Server returned empty response (0 MB)",
                                isQuarantinedOrFailed = true
                            )
                        }
                        return@execute
                    }

                    var sourceFileToCommit = session.stagingFile
                    var outFileName = session.fileName
                    var outMimeType = session.mimeType
                    var remuxOutFile: File? = null
                    val isTsPayload = outFileName.endsWith(".ts", ignoreCase = true) ||
                        outMimeType.equals("video/mp2t", ignoreCase = true)
                    if (isTsPayload) {
                        updateTask(taskId) {
                            it.copy(
                                statusLabel = if (tr) "MP4'e dönüştürülüyor..." else "Remuxing to MP4...",
                                progressPercent = 96
                            )
                        }
                        val mp4Candidate = File(
                            dlStagingDir,
                            "remux_${taskId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36)}_${System.currentTimeMillis()}.mp4"
                        )
                        val remuxOk = HlsMp4Remuxer.remuxTsToMp4(
                            tsFile = session.stagingFile,
                            mp4OutFile = mp4Candidate,
                            onProgress = { pct ->
                                updateTask(taskId) {
                                    it.copy(
                                        statusLabel = if (tr) "MP4'e dönüştürülüyor (%$pct)" else "Remuxing to MP4 ($pct%)",
                                        progressPercent = (96 + (pct * 3 / 100)).coerceIn(96, 99)
                                    )
                                }
                            }
                        )
                        if (remuxOk) {
                            remuxOutFile = mp4Candidate
                            sourceFileToCommit = mp4Candidate
                            outFileName = if (outFileName.contains('.')) {
                                outFileName.substringBeforeLast('.') + ".mp4"
                            } else {
                                "$outFileName.mp4"
                            }
                            outMimeType = "video/mp4"
                        }
                    }

                    val finalSizeBytes = sourceFileToCommit.length()
                    val shaHex = try {
                        commitStagedFileToDestination(
                            taskId = taskId,
                            sourceFile = sourceFileToCommit,
                            fileName = outFileName,
                            mimeType = outMimeType,
                            saveToVault = session.saveToVault
                        )
                    } finally {
                        remuxOutFile?.delete()
                    }
                    val mbDone = String.format("%.1f MB", finalSizeBytes / (1024.0 * 1024.0))
                    updateTask(taskId) {
                        it.copy(
                            fileName = outFileName,
                            mimeType = outMimeType,
                            statusLabel = if (session.saveToVault) {
                                if (tr) "Gizli Kasa'ya Şifrelendi ($mbDone)" else "Encrypted to Private Vault ($mbDone)"
                            } else {
                                if (tr) "Tamamlandı ($mbDone) • Downloads/Aether" else "Completed ($mbDone) • Downloads/Aether"
                            },
                            isCompleted = true,
                            progressPercent = 100,
                            sha256Short = shaHex,
                            isVaultFile = session.saveToVault,
                            downloadedBytes = finalSizeBytes,
                            totalBytes = finalSizeBytes,
                            isPaused = false,
                            canResume = false
                        )
                    }
                } catch (e: Exception) {
                    updateTask(taskId) {
                        it.copy(
                            statusLabel = if (tr) "Kaydetme hatası: ${e.localizedMessage ?: "Bilinmeyen hata"}" else "Save error: ${e.localizedMessage ?: "Unknown error"}",
                            isQuarantinedOrFailed = true
                        )
                    }
                } finally {
                    session.stagingFile.delete()
                }
            }
        }
    }

    fun enqueueDownload(
        stream: MediaSnifferEngine.DetectedMediaStream,
        localProxyPort: Int,
        overrideUrl: String? = null,
        maxBytesLimit: Long = 0L,
        customLabel: String? = null,
        fallbackHttpUrl: String? = null,
        fallbackTsSegments: List<String> = emptyList(),
        refererUrl: String = "",
        extraHeaders: Map<String, String> = emptyMap(),
        saveToVault: Boolean = false,
        candidateUrls: List<String> = emptyList(),
        originTabId: String = ""
    ): Pair<String, Boolean> {
        val tr = isTr()
        val baseStreamUrl = stream.url.takeIf { it.startsWith("http") }
            ?: fallbackHttpUrl?.takeIf { it.startsWith("http") }
        val rawCandidate = overrideUrl?.takeIf { it.isNotBlank() && it.startsWith("http") }
            ?: baseStreamUrl

        if (rawCandidate == null && fallbackTsSegments.isEmpty()) {
            return Pair(
                if (tr) "Bu sitedeki video parçalı/şifreli (blob/MSE) akış kullandığı için doğrudan indirilemiyor."
                else "This stream uses segmented/encrypted playback (blob/MSE) and cannot be downloaded directly.",
                true
            )
        }

        val targetUrl = rawCandidate ?: fallbackTsSegments.first()
        if (isBlockedDownloadTarget(targetUrl)) {
            return Pair(
                if (tr) "Güvenlik politikası gereği bu hedef adresten indirme yapılamaz."
                else "Security policy blocks downloads from this target address.",
                true
            )
        }
        val quarantineReason = malwareShield.inspectDownloadSafety(targetUrl, stream.format.mimeDefault)
        if (quarantineReason != null && malwareShield.blockExecutableDownloads) {
            val blockedTask = DownloadTaskItem(
                id = stream.id,
                title = stream.title,
                sourceUrl = targetUrl,
                fileName = sanitizeFileName(stream.title, "apk"),
                statusLabel = if (tr) "Güvenlik Kalkanı Tarafından Durduruldu" else "Blocked by Security Shield",
                isQuarantinedOrFailed = true,
                securityMessage = quarantineReason,
                mimeType = "application/vnd.android.package-archive"
            )
            tasksMap[blockedTask.id] = blockedTask
            return Pair(quarantineReason, true)
        }

        val isSegmentListDownload = rawCandidate == null && fallbackTsSegments.isNotEmpty()
        val isHlsTarget = stream.format == MediaSnifferEngine.StreamFormat.HLS_M3U8 ||
                targetUrl.contains(".m3u8", ignoreCase = true) ||
                targetUrl.contains("/hls/", ignoreCase = true) ||
                targetUrl.contains("mpegurl", ignoreCase = true)

        val extension = when {
            isSegmentListDownload -> "ts"
            isHlsTarget -> "ts"
            stream.format == MediaSnifferEngine.StreamFormat.WEBM -> "webm"
            stream.format == MediaSnifferEngine.StreamFormat.AUDIO_M4A -> "m4a"
            stream.format == MediaSnifferEngine.StreamFormat.AUDIO_MP3 -> "mp3"
            else -> "mp4"
        }

        val taskId = "${stream.id}_${System.currentTimeMillis() % 10000}"
        val safeFileName = sanitizeFileName(stream.title, extension)
        val qualityTag = if (!customLabel.isNullOrBlank()) " ($customLabel)" else ""
        val destTag = if (saveToVault) {
            if (tr) "Gizli Kasa (Şifreli)" else "Private Vault (Encrypted)"
        } else {
            "Downloads/Aether"
        }

        val initialTask = DownloadTaskItem(
            id = taskId,
            title = stream.title,
            sourceUrl = targetUrl,
            fileName = safeFileName,
            statusLabel = if (tr) "Sırada$qualityTag • $destTag" else "Queued$qualityTag • $destTag",
            mimeType = if (extension == "ts") "video/mp2t" else stream.format.mimeDefault,
            isVaultFile = saveToVault
        )
        tasksMap[initialTask.id] = initialTask
        notifyDownloadProgress(initialTask)

        val capturedSegmentsSnapshot = fallbackTsSegments.toList()
        val headersSnapshot = HashMap(extraHeaders)
        val desiredHeight = parseDesiredHeight(customLabel)
        val minExpectedBytes = if (stream.durationSec >= 45.0 && maxBytesLimit == 0L) 1_200_000L else 32_768L
        val verifiedFallbackBase = stream.fallbackDirectUrl?.takeIf {
            it.startsWith("http") && it != targetUrl && !it.contains("vast", ignoreCase = true)
        } ?: baseStreamUrl?.takeIf { it != targetUrl }
        val cleanCandidates = candidateUrls
            .map { it.trim() }
            .filter { it.startsWith("http", ignoreCase = true) && it != targetUrl && !isBlockedDownloadTarget(it) }
            .distinct()

        val control = DownloadControl(
            taskId = taskId,
            params = ResumableParams(
                isHls = isHlsTarget,
                isSegmentList = isSegmentListDownload,
                mimeType = stream.format.mimeDefault,
                localProxyPort = localProxyPort,
                maxBytesLimit = maxBytesLimit,
                fallbackBaseUrl = verifiedFallbackBase,
                customLabel = customLabel,
                fallbackTsSegments = capturedSegmentsSnapshot,
                refererUrl = refererUrl,
                extraHeaders = headersSnapshot,
                saveToVault = saveToVault,
                minExpectedBytes = minExpectedBytes,
                desiredHeight = desiredHeight,
                originTabId = originTabId,
                candidateUrls = cleanCandidates
            )
        )
        taskControls[taskId] = control

        executor.execute {
            if (isSegmentListDownload) {
                executeCapturedSegmentsDownload(
                    task = initialTask,
                    segmentUrls = capturedSegmentsSnapshot,
                    localProxyPort = localProxyPort,
                    maxBytesLimit = maxBytesLimit,
                    refererUrl = refererUrl,
                    extraHeaders = headersSnapshot,
                    saveToVault = saveToVault,
                    control = control
                )
            } else if (isHlsTarget) {
                executeHlsPlaylistDownload(
                    task = initialTask,
                    localProxyPort = localProxyPort,
                    maxBytesLimit = maxBytesLimit,
                    customLabel = customLabel,
                    fallbackTsSegments = capturedSegmentsSnapshot,
                    refererUrl = refererUrl,
                    extraHeaders = headersSnapshot,
                    saveToVault = saveToVault,
                    desiredHeight = desiredHeight,
                    originTabId = originTabId,
                    candidateUrls = cleanCandidates,
                    control = control
                )
            } else {
                executeDirectStreamDownload(
                    task = initialTask,
                    mimeType = stream.format.mimeDefault,
                    localProxyPort = localProxyPort,
                    maxBytesLimit = maxBytesLimit,
                    fallbackBaseUrl = verifiedFallbackBase,
                    customLabel = customLabel,
                    fallbackTsSegments = capturedSegmentsSnapshot,
                    refererUrl = refererUrl,
                    extraHeaders = headersSnapshot,
                    saveToVault = saveToVault,
                    minExpectedBytes = minExpectedBytes,
                    desiredHeight = desiredHeight,
                    originTabId = originTabId,
                    candidateUrls = cleanCandidates,
                    control = control
                )
            }
        }

        val queueMsg = if (saveToVault) {
            if (tr) "$safeFileName$qualityTag • Gizli Kasa'ya şifrelenerek indiriliyor."
            else "$safeFileName$qualityTag • Encrypting into Private Vault."
        } else {
            if (tr) "$safeFileName$qualityTag • Downloads/Aether klasörüne indiriliyor."
            else "$safeFileName$qualityTag • Downloading to Downloads/Aether."
        }
        return Pair(queueMsg, false)
    }

    private fun executeCapturedSegmentsDownload(
        task: DownloadTaskItem,
        segmentUrls: List<String>,
        localProxyPort: Int,
        maxBytesLimit: Long = 0L,
        refererUrl: String = "",
        extraHeaders: Map<String, String> = emptyMap(),
        saveToVault: Boolean = false,
        control: DownloadControl? = null
    ) {
        val tr = isTr()
        updateTask(task.id) {
            it.copy(statusLabel = if (tr) "Video Parçaları Birleştiriliyor" else "Merging Video Segments")
        }
        val ctrl = control ?: taskControls[task.id]
        val stagingFile = ctrl?.stagingFile ?: getOrCreateStagingFile(task.id, "ts").also {
            ctrl?.stagingFile = it
        }
        val startIndex = (ctrl?.completedHlsSegments ?: 0).coerceIn(0, segmentUrls.size)
        var totalBytes = if (startIndex > 0 && stagingFile.exists()) stagingFile.length() else 0L
        try {
            FileOutputStream(stagingFile, startIndex > 0 && stagingFile.exists()).use { outputStream ->
                val buffer = ByteArray(16 * 1024)
                for (index in startIndex until segmentUrls.size) {
                    if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                    if (ctrl?.paused?.get() == true) throw DownloadPausedException()
                    if (maxBytesLimit > 0L && totalBytes >= maxBytesLimit) break

                    val segUrl = segmentUrls[index]
                    val (conn, _) = openConnectionFollowingRedirects(segUrl, localProxyPort, refererUrl, extraHeaders)
                    ctrl?.activeConnection = conn
                    try {
                        if (conn.responseCode in 200..299) {
                            conn.inputStream.use { segIn ->
                                while (true) {
                                    if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                                    if (ctrl?.paused?.get() == true) throw DownloadPausedException()
                                    val read = segIn.read(buffer)
                                    if (read <= 0) break
                                    outputStream.write(buffer, 0, read)
                                    totalBytes += read
                                }
                            }
                        }
                    } finally {
                        ctrl?.activeConnection = null
                        conn.disconnect()
                    }
                    ctrl?.completedHlsSegments = index + 1
                    ctrl?.downloadedBytes = totalBytes
                    val pct = (((index + 1) * 94) / segmentUrls.size.coerceAtLeast(1)).coerceIn(1, 94)
                    val mbSoFar = String.format("%.1f MB", totalBytes / (1024.0 * 1024.0))
                    updateTask(task.id) {
                        it.copy(
                            statusLabel = if (tr) "İndiriliyor ($mbSoFar • ${index + 1}/${segmentUrls.size})" else "Downloading ($mbSoFar • ${index + 1}/${segmentUrls.size})",
                            progressPercent = pct,
                            downloadedBytes = totalBytes
                        )
                    }
                }
                outputStream.flush()
            }
            if (totalBytes < 16_384L) {
                throw IllegalStateException(
                    if (tr) "Yeterli video verisi alınamadı (DRM/MSE korumalı akış)."
                    else "Insufficient video data received (DRM/MSE protected stream)."
                )
            }
            if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
            if (ctrl?.paused?.get() == true) throw DownloadPausedException()

            val (outName, outMime, finalBytes, shaHex) = finalizeTsOrRemuxMp4(
                taskId = task.id,
                control = ctrl,
                tsFile = stagingFile,
                origFileName = task.fileName,
                origMimeType = "video/mp2t",
                saveToVault = saveToVault
            )
            val mbDone = String.format("%.1f MB", finalBytes / (1024.0 * 1024.0))
            val doneStatus = if (saveToVault) {
                if (tr) "Gizli Kasa'ya Şifrelendi ($mbDone)" else "Encrypted to Private Vault ($mbDone)"
            } else {
                if (tr) "Tamamlandı ($mbDone) • Downloads/Aether" else "Completed ($mbDone) • Downloads/Aether"
            }
            taskControls.remove(task.id)
            updateTask(task.id) {
                it.copy(
                    fileName = outName,
                    mimeType = outMime,
                    statusLabel = doneStatus,
                    isCompleted = true,
                    progressPercent = 100,
                    sha256Short = shaHex,
                    isVaultFile = saveToVault,
                    isPaused = false,
                    canResume = false,
                    downloadedBytes = finalBytes,
                    totalBytes = finalBytes
                )
            }
        } catch (_: DownloadCancelledException) {
            stagingFile.delete()
            removeTask(task.id)
        } catch (_: DownloadPausedException) {
            val pausedBytes = maxOf(totalBytes, stagingFile.takeIf { it.exists() }?.length() ?: 0L)
            val mbStr = String.format("%.1f MB", pausedBytes / (1024.0 * 1024.0))
            updateTask(task.id) {
                it.copy(
                    isPaused = true,
                    canResume = true,
                    isQuarantinedOrFailed = false,
                    downloadedBytes = pausedBytes,
                    statusLabel = if (tr) "Duraklatıldı ($mbStr)" else "Paused ($mbStr)"
                )
            }
        } catch (e: Exception) {
            val partialBytes = stagingFile.takeIf { it.exists() }?.length() ?: 0L
            val canRes = partialBytes > 0L && (ctrl?.completedHlsSegments ?: 0) > 0
            updateTask(task.id) {
                it.copy(
                    statusLabel = if (tr) "İndirilemedi: ${e.localizedMessage ?: "Korumalı akış"}" else "Failed: ${e.localizedMessage ?: "Protected stream"}",
                    isQuarantinedOrFailed = true,
                    canResume = canRes,
                    downloadedBytes = partialBytes
                )
            }
        }
    }

    fun getDownloadsList(): List<Map<String, Any?>> = tasksMap.values.reversed().map {
        mapOf(
            "id" to it.id,
            "fileName" to it.fileName,
            "statusLabel" to it.statusLabel,
            "isQuarantinedOrFailed" to it.isQuarantinedOrFailed,
            "isCompleted" to it.isCompleted,
            "progressPercent" to it.progressPercent,
            "sha256Short" to it.sha256Short,
            "securityMessage" to it.securityMessage,
            "fileUri" to it.fileUri,
            "mimeType" to it.mimeType,
            "isVaultFile" to it.isVaultFile,
            "isPaused" to it.isPaused,
            "canResume" to it.canResume,
            "downloadedBytes" to it.downloadedBytes,
            "totalBytes" to it.totalBytes
        )
    }

    private fun parseTotalBytesFromHeadersOrUrl(conn: HttpURLConnection, url: String): Long {
        val contentRange = conn.getHeaderField("Content-Range")
        if (!contentRange.isNullOrBlank() && contentRange.contains("/")) {
            val totalPart = contentRange.substringAfter("/").trim()
            val parsedTotal = totalPart.toLongOrNull()
            if (parsedTotal != null && parsedTotal > 0L) {
                return parsedTotal
            }
        }
        val clenMatch = Regex("[?&]clen=(\\d+)").find(url)
        val clen = clenMatch?.groupValues?.get(1)?.toLongOrNull()
        val rawLength = conn.contentLengthLong
        if (clen != null && clen > rawLength) {
            return clen
        }
        return rawLength
    }

    private fun updateUrlRangeQueryIfNeeded(url: String, startByte: Long, totalBytes: Long): String {
        if (!url.contains("range=")) return url
        val cappedEnd = if (totalBytes > startByte) {
            minOf(totalBytes - 1, startByte + 8_388_608L - 1)
        } else {
            startByte + 8_388_608L - 1
        }
        return url.replace(Regex("range=\\d+-\\d+"), "range=$startByte-$cappedEnd")
    }

    private fun canUseCapturedTsFallback(segments: List<String>): Boolean {
        return segments.size >= 15 && segments.none { it.contains(".m4s", ignoreCase = true) }
    }

    private fun extractVideoUrlFromJsonIfPresent(jsonText: String, desiredHeight: Int): String? {
        data class JsonMediaCandidate(val url: String, val quality: Int, val isMp4: Boolean)
        val found = mutableListOf<JsonMediaCandidate>()
        fun parseQualityInt(raw: String?): Int {
            if (raw.isNullOrBlank()) return 720
            return Regex("(\\d{3,4})").find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: 720
        }
        fun collectFromObj(obj: org.json.JSONObject) {
            val vUrl = listOf(
                obj.optString("videoUrl", ""),
                obj.optString("file", ""),
                obj.optString("src", ""),
                obj.optString("url", ""),
                obj.optString("hls", ""),
                obj.optString("mp4", "")
            ).firstOrNull {
                val t = it.trim()
                t.startsWith("http://") || t.startsWith("https://")
            }?.trim() ?: ""
            if (vUrl.isNotEmpty() && !isBlockedDownloadTarget(vUrl)) {
                val qNum = parseQualityInt(obj.opt("quality")?.toString() ?: obj.optString("label", ""))
                val fmt = obj.optString("format", "").lowercase()
                val isMp4 = fmt == "mp4" || vUrl.substringBefore("?").lowercase().endsWith(".mp4")
                found.add(JsonMediaCandidate(vUrl, qNum, isMp4))
            }
            for (arrKey in listOf("mediaDefinitions", "sources", "qualities")) {
                obj.optJSONArray(arrKey)?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { collectFromObj(it) }
                    }
                }
            }
        }
        try {
            val trimmed = jsonText.trimStart('\uFEFF', ' ', '\t', '\r', '\n').trim()
            if (trimmed.startsWith("[")) {
                val arr = org.json.JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { collectFromObj(it) }
                }
            } else if (trimmed.startsWith("{")) {
                val obj = org.json.JSONObject(trimmed)
                collectFromObj(obj)
            }
        } catch (_: Exception) {
        }
        if (found.isEmpty()) return null
        val preferred = found.filter { it.isMp4 }.ifEmpty { found }
        return preferred.minByOrNull { kotlin.math.abs(it.quality - desiredHeight) }?.url
            ?: preferred.first().url
    }

    private fun executeDirectStreamDownload(
        task: DownloadTaskItem,
        mimeType: String,
        localProxyPort: Int,
        maxBytesLimit: Long = 0L,
        fallbackBaseUrl: String? = null,
        customLabel: String? = null,
        fallbackTsSegments: List<String> = emptyList(),
        refererUrl: String = "",
        extraHeaders: Map<String, String> = emptyMap(),
        saveToVault: Boolean = false,
        minExpectedBytes: Long = 32_768L,
        desiredHeight: Int = 720,
        originTabId: String = "",
        jsonResolved: Boolean = false,
        candidateUrls: List<String> = emptyList(),
        control: DownloadControl? = null
    ) {
        val tr = isTr()
        val ctrl = control ?: taskControls[task.id]
        val stagingFile = ctrl?.stagingFile ?: getOrCreateStagingFile(task.id, "part").also {
            ctrl?.stagingFile = it
        }
        val existingBytes = if (stagingFile.exists()) stagingFile.length() else 0L
        updateTask(task.id) {
            it.copy(
                statusLabel = if (existingBytes > 0L) {
                    if (tr) "Kaldığı yerden bağlanıyor..." else "Reconnecting to resume..."
                } else {
                    if (tr) "İndiriliyor (Bağlantı Kuruluyor)" else "Downloading (Connecting)"
                },
                isPaused = false
            )
        }
        var connection: HttpURLConnection? = null
        try {
            if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
            if (ctrl?.paused?.get() == true) throw DownloadPausedException()

            val initialNeedsRange = existingBytes > 0L || maxBytesLimit > 0L
            val hasCapturedOrigin = !extraHeaders["Origin"].isNullOrBlank()
            data class AttemptConfig(
                val url: String,
                val useProxy: Boolean,
                val sendRange: Boolean,
                val omitReferer: Boolean,
                val sendOrigin: Boolean
            )
            val urlPool = buildList {
                add(task.sourceUrl)
                if (!fallbackBaseUrl.isNullOrBlank()) add(fallbackBaseUrl)
                addAll(candidateUrls)
            }.map { it.trim() }
                .filter { it.startsWith("http", ignoreCase = true) && !isBlockedDownloadTarget(it) }
                .distinct()

            val candidates = mutableListOf<AttemptConfig>()
            if (localProxyPort > 0) {
                for (u in urlPool) {
                    candidates.add(AttemptConfig(u, true, true, false, hasCapturedOrigin))
                    candidates.add(AttemptConfig(u, true, initialNeedsRange, false, !hasCapturedOrigin))
                    if (existingBytes == 0L) {
                        candidates.add(AttemptConfig(u, true, false, false, hasCapturedOrigin))
                    }
                    candidates.add(AttemptConfig(u, true, true, true, false))
                }
            }
            for (u in urlPool) {
                candidates.add(AttemptConfig(u, false, initialNeedsRange, false, hasCapturedOrigin))
                candidates.add(AttemptConfig(u, false, true, true, false))
            }

            var conn: HttpURLConnection? = null
            var finalRedirectedUrl = task.sourceUrl
            var omitRefererUsed = false
            var winningUseProxy = localProxyPort > 0
            var winningSendOrigin = false
            var rawStream: InputStream? = null
            var initialChunk = ByteArray(0)
            var lastResponseCode = 0
            var initialChunkEof = false

            for (attempt in candidates) {
                if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                if (ctrl?.paused?.get() == true) throw DownloadPausedException()
                val proxyPortToUse = if (attempt.useProxy) localProxyPort else 0
                val isDirectFallback = !attempt.useProxy && localProxyPort > 0
                val opened = try {
                    openConnectionFollowingRedirects(
                        initialUrl = attempt.url,
                        localProxyPort = proxyPortToUse,
                        refererUrl = refererUrl,
                        extraHeaders = extraHeaders,
                        maxBytesLimit = maxBytesLimit,
                        rangeStart = existingBytes,
                        sendRangeHeader = attempt.sendRange,
                        omitRefererAndOrigin = attempt.omitReferer,
                        sendOriginHeader = attempt.sendOrigin,
                        connectTimeoutMs = if (isDirectFallback) 4_500 else 9_000,
                        readTimeoutMs = if (isDirectFallback) 12_000 else 25_000,
                        allowDirectFallback = false
                    )
                } catch (_: Exception) {
                    continue
                }
                val candidateConn = opened.first
                val candidateUrl = opened.second
                connection = candidateConn
                ctrl?.activeConnection = candidateConn
                val code = try {
                    candidateConn.responseCode
                } catch (_: Exception) {
                    candidateConn.disconnect()
                    continue
                }
                lastResponseCode = code
                if (existingBytes > 0L && code == 416) {
                    // Range Not Satisfiable usually means staging file already holds the entire payload!
                    candidateConn.disconnect()
                    conn = candidateConn
                    finalRedirectedUrl = candidateUrl
                    initialChunkEof = true
                    break
                }
                if (code !in 200..299) {
                    candidateConn.disconnect()
                    continue
                }
                val ct = (candidateConn.contentType ?: "").lowercase()
                if (ct.contains("text/html")) {
                    candidateConn.disconnect()
                    continue
                }
                val streamIn = try {
                    candidateConn.inputStream
                } catch (_: Exception) {
                    candidateConn.disconnect()
                    continue
                }

                // When resuming from byte offset > 0 with 206 Partial Content, skip JSON/HTML probing and stream straight to disk
                if (existingBytes > 0L && code == 206) {
                    conn = candidateConn
                    finalRedirectedUrl = candidateUrl
                    omitRefererUsed = attempt.omitReferer
                    winningUseProxy = attempt.useProxy
                    winningSendOrigin = attempt.sendOrigin
                    rawStream = streamIn
                    break
                }

                // Fresh connection (or 200 restart): read up to 64 KB first so 0-byte, JSON, or HLS manifests are caught BEFORE committing
                val baos = java.io.ByteArrayOutputStream()
                val tmp = ByteArray(8192)
                var eofReached = false
                try {
                    while (baos.size() < 65_536) {
                        if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                        if (ctrl?.paused?.get() == true) throw DownloadPausedException()
                        val r = streamIn.read(tmp, 0, minOf(tmp.size, 65_536 - baos.size()))
                        if (r <= 0) {
                            eofReached = true
                            break
                        }
                        baos.write(tmp, 0, r)
                    }
                } catch (pe: DownloadPausedException) {
                    throw pe
                } catch (ce: DownloadCancelledException) {
                    throw ce
                } catch (_: Exception) {
                    eofReached = true
                }

                val preRead = baos.toByteArray()
                if (preRead.isEmpty()) {
                    try { streamIn.close() } catch (_: Exception) {}
                    candidateConn.disconnect()
                    continue
                }

                val headStr = String(preRead, 0, minOf(preRead.size, 512), Charsets.UTF_8)
                    .trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                if (headStr.startsWith("<!DOCTYPE html", ignoreCase = true) ||
                    headStr.startsWith("<html", ignoreCase = true)
                ) {
                    try { streamIn.close() } catch (_: Exception) {}
                    candidateConn.disconnect()
                    continue
                }

                if (existingBytes == 0L && !jsonResolved && (headStr.startsWith("[") || headStr.startsWith("{"))) {
                    val rest = try { streamIn.readBytes() } catch (_: Exception) { ByteArray(0) }
                    try { streamIn.close() } catch (_: Exception) {}
                    candidateConn.disconnect()
                    connection = null
                    ctrl?.activeConnection = null
                    val fullJson = String(preRead + rest, Charsets.UTF_8)
                    val resolvedVideoUrl = extractVideoUrlFromJsonIfPresent(fullJson, desiredHeight)
                    if (!resolvedVideoUrl.isNullOrBlank()) {
                        updateTask(task.id) { it.copy(sourceUrl = resolvedVideoUrl) }
                        val updatedTask = getTaskById(task.id) ?: task.copy(sourceUrl = resolvedVideoUrl)
                        if (resolvedVideoUrl.contains(".m3u8", ignoreCase = true) || resolvedVideoUrl.contains("/hls/")) {
                            val tsFileName = updatedTask.fileName.substringBeforeLast(".") + ".ts"
                            updateTask(task.id) { it.copy(fileName = tsFileName, mimeType = "video/mp2t") }
                            ctrl?.let { it.params = it.params.copy(isHls = true, mimeType = "video/mp2t") }
                            executeHlsPlaylistDownload(
                                task = updatedTask.copy(fileName = tsFileName, mimeType = "video/mp2t"),
                                localProxyPort = localProxyPort,
                                maxBytesLimit = maxBytesLimit,
                                customLabel = customLabel,
                                fallbackTsSegments = fallbackTsSegments,
                                refererUrl = refererUrl,
                                extraHeaders = extraHeaders,
                                saveToVault = saveToVault,
                                desiredHeight = desiredHeight,
                                originTabId = originTabId,
                                control = ctrl
                            )
                        } else {
                            executeDirectStreamDownload(
                                task = updatedTask,
                                mimeType = mimeType,
                                localProxyPort = localProxyPort,
                                maxBytesLimit = maxBytesLimit,
                                fallbackBaseUrl = null,
                                customLabel = customLabel,
                                fallbackTsSegments = fallbackTsSegments,
                                refererUrl = refererUrl,
                                extraHeaders = extraHeaders,
                                saveToVault = saveToVault,
                                minExpectedBytes = minExpectedBytes,
                                desiredHeight = desiredHeight,
                                originTabId = originTabId,
                                jsonResolved = true,
                                control = ctrl
                            )
                        }
                        return
                    }
                    continue
                }

                if (existingBytes == 0L && headStr.startsWith("#EXTM3U")) {
                    val rest = try { streamIn.readBytes() } catch (_: Exception) { ByteArray(0) }
                    try { streamIn.close() } catch (_: Exception) {}
                    candidateConn.disconnect()
                    connection = null
                    ctrl?.activeConnection = null
                    val fullManifestText = String(preRead + rest, Charsets.UTF_8)
                    val tsFileName = task.fileName.substringBeforeLast(".") + ".ts"
                    updateTask(task.id) { it.copy(fileName = tsFileName, sourceUrl = candidateUrl, mimeType = "video/mp2t") }
                    val updatedTask = getTaskById(task.id) ?: task.copy(fileName = tsFileName, sourceUrl = candidateUrl)
                    ctrl?.let { it.params = it.params.copy(isHls = true, mimeType = "video/mp2t") }
                    executeHlsPlaylistDownload(
                        task = updatedTask,
                        localProxyPort = localProxyPort,
                        maxBytesLimit = maxBytesLimit,
                        customLabel = customLabel,
                        fallbackTsSegments = fallbackTsSegments,
                        refererUrl = refererUrl,
                        extraHeaders = extraHeaders,
                        preFetchedManifest = fullManifestText,
                        preFetchedBaseUrl = candidateUrl,
                        saveToVault = saveToVault,
                        desiredHeight = desiredHeight,
                        originTabId = originTabId,
                        control = ctrl
                    )
                    return
                }

                val discoveredLen = parseTotalBytesFromHeadersOrUrl(candidateConn, candidateUrl)
                if (eofReached && (preRead.size < 32_768 || (discoveredLen <= 0L && preRead.size < minOf(minExpectedBytes, 262_144L)))) {
                    try { streamIn.close() } catch (_: Exception) {}
                    candidateConn.disconnect()
                    continue
                }

                conn = candidateConn
                finalRedirectedUrl = candidateUrl
                omitRefererUsed = attempt.omitReferer
                winningUseProxy = attempt.useProxy
                winningSendOrigin = attempt.sendOrigin
                rawStream = streamIn
                initialChunk = preRead
                initialChunkEof = eofReached
                break
            }

            if (conn == null || (rawStream == null && !initialChunkEof)) {
                val curPartial = stagingFile.takeIf { it.exists() }?.length() ?: 0L
                val wvFallback = webViewFetchFallback
                if (curPartial == 0L && wvFallback != null && task.sourceUrl.startsWith("http", ignoreCase = true)) {
                    updateTask(task.id) {
                        it.copy(statusLabel = if (tr) "Tarayıcı motorundan indiriliyor..." else "Downloading via browser engine...")
                    }
                    authorizeWebViewFallbackTask(task.id, originTabId)
                    wvFallback.invoke(task.id, task.sourceUrl, task.fileName, mimeType, saveToVault, desiredHeight, originTabId)
                    return
                }
                val msg = if (lastResponseCode > 0 && lastResponseCode !in 200..299) {
                    if (tr) "Bağlantı Hatası (HTTP $lastResponseCode)" else "Connection Error (HTTP $lastResponseCode)"
                } else {
                    if (tr) "Sunucu yanıt vermedi" else "Server did not respond"
                }
                updateTask(task.id) {
                    it.copy(
                        statusLabel = msg,
                        isQuarantinedOrFailed = true,
                        canResume = curPartial > 0L,
                        downloadedBytes = curPartial
                    )
                }
                return
            }

            val responseCode = runCatching { conn.responseCode }.getOrDefault(lastResponseCode)
            val resumingInAppendMode = existingBytes > 0L && (responseCode == 206 || responseCode == 416)
            val discoveredTotal = parseTotalBytesFromHeadersOrUrl(conn, finalRedirectedUrl)
            val effectiveTotal = if (maxBytesLimit > 0L && (discoveredTotal <= 0L || maxBytesLimit < discoveredTotal)) {
                maxBytesLimit
            } else {
                discoveredTotal
            }
            ctrl?.totalBytes = effectiveTotal
            val omitReferer = omitRefererUsed

            val digest = MessageDigest.getInstance("SHA-256")
            var actualWrittenBytes = if (resumingInAppendMode) existingBytes else 0L

            if (!(existingBytes > 0L && responseCode == 416)) {
                FileOutputStream(stagingFile, resumingInAppendMode).use { outputStream ->
                    if (!resumingInAppendMode && initialChunk.isNotEmpty()) {
                        val initialAllowed = if (maxBytesLimit > 0L) {
                            minOf(initialChunk.size.toLong(), maxBytesLimit).toInt()
                        } else {
                            initialChunk.size
                        }
                        if (initialAllowed > 0) {
                            outputStream.write(initialChunk, 0, initialAllowed)
                            actualWrittenBytes += initialAllowed
                            ctrl?.downloadedBytes = actualWrittenBytes
                        }
                    }

                    rawStream?.use { input ->
                        if (!initialChunkEof && (maxBytesLimit <= 0L || actualWrittenBytes < maxBytesLimit)) {
                            actualWrittenBytes += pipeWithProgress(
                                taskId = task.id,
                                input = input,
                                output = outputStream,
                                totalBytes = effectiveTotal,
                                maxBytesLimit = maxBytesLimit,
                                digest = digest,
                                initialDownloaded = actualWrittenBytes,
                                control = ctrl
                            )
                        }
                    }
                    conn.disconnect()
                    ctrl?.activeConnection = null

                    // 2. Multi-Chunk Auto-Resume Loop
                    var chunkRetries = 0
                    var consecutiveStalls = 0
                    while (effectiveTotal > 0L && actualWrittenBytes < effectiveTotal && chunkRetries < 120 && consecutiveStalls < 5) {
                        if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                        if (ctrl?.paused?.get() == true) throw DownloadPausedException()
                        if (maxBytesLimit > 0L && actualWrittenBytes >= maxBytesLimit) break
                        chunkRetries++
                        val resumeUrl = updateUrlRangeQueryIfNeeded(finalRedirectedUrl, actualWrittenBytes, effectiveTotal)
                        val (nextConn, _) = try {
                            openConnectionFollowingRedirects(
                                initialUrl = resumeUrl,
                                localProxyPort = if (winningUseProxy) localProxyPort else 0,
                                refererUrl = refererUrl,
                                extraHeaders = extraHeaders,
                                maxBytesLimit = maxBytesLimit,
                                rangeStart = actualWrittenBytes,
                                sendRangeHeader = true,
                                omitRefererAndOrigin = omitReferer,
                                sendOriginHeader = winningSendOrigin,
                                allowDirectFallback = false
                            )
                        } catch (_: Exception) {
                            val waitMs = 250L * (1 shl consecutiveStalls.coerceAtMost(2))
                            consecutiveStalls++
                            Thread.sleep(waitMs)
                            continue
                        }

                        connection = nextConn
                        ctrl?.activeConnection = nextConn
                        try {
                            val code = nextConn.responseCode
                            if (code == 206 || (code == 200 && resumeUrl.contains("range="))) {
                                val bytesInChunk = nextConn.inputStream.use { nextIn ->
                                    pipeWithProgress(
                                        taskId = task.id,
                                        input = nextIn,
                                        output = outputStream,
                                        totalBytes = effectiveTotal,
                                        maxBytesLimit = maxBytesLimit,
                                        digest = digest,
                                        initialDownloaded = actualWrittenBytes,
                                        control = ctrl
                                    )
                                }
                                if (bytesInChunk > 0L) {
                                    actualWrittenBytes += bytesInChunk
                                    consecutiveStalls = 0
                                } else {
                                    val waitMs = 250L * (1 shl consecutiveStalls.coerceAtMost(2))
                                    consecutiveStalls++
                                    Thread.sleep(waitMs)
                                }
                            } else {
                                break
                            }
                        } catch (pe: DownloadPausedException) {
                            throw pe
                        } catch (ce: DownloadCancelledException) {
                            throw ce
                        } catch (_: Exception) {
                            val waitMs = 250L * (1 shl consecutiveStalls.coerceAtMost(2))
                            consecutiveStalls++
                            Thread.sleep(waitMs)
                        } finally {
                            ctrl?.activeConnection = null
                            nextConn.disconnect()
                        }
                    }
                    outputStream.flush()
                }
            }

            if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
            if (ctrl?.paused?.get() == true) throw DownloadPausedException()

            val fileSizeNow = stagingFile.length()
            if (fileSizeNow < 32_768L) {
                throw IllegalStateException(
                    if (tr) "Sunucu boş yanıt döndürdü (0 MB • HTTP $responseCode)."
                    else "Server returned empty response (0 MB • HTTP $responseCode)."
                )
            }

            if (fileSizeNow < minExpectedBytes && effectiveTotal <= 0L) {
                throw IllegalStateException(
                    if (tr) "Gerçek video akışı alınamadı (yalnızca ${fileSizeNow / 1024} KB döndü)."
                    else "Could not obtain valid video stream (only ${fileSizeNow / 1024} KB returned)."
                )
            }

            if (effectiveTotal > 1_048_576L && fileSizeNow < (effectiveTotal * 0.92).toLong()) {
                val mbGot = String.format("%.1f MB", fileSizeNow / (1024.0 * 1024.0))
                val mbExpected = String.format("%.1f MB", effectiveTotal / (1024.0 * 1024.0))
                throw IllegalStateException(
                    if (tr) "Akış yarıda kesildi ($mbGot / $mbExpected)."
                    else "Stream interrupted ($mbGot / $mbExpected)."
                )
            }

            val shaHex = commitStagedFileToDestination(
                taskId = task.id,
                sourceFile = stagingFile,
                fileName = task.fileName,
                mimeType = mimeType,
                saveToVault = saveToVault
            )
            stagingFile.delete()
            taskControls.remove(task.id)

            val mbDone = String.format("%.1f MB", fileSizeNow / (1024.0 * 1024.0))
            val doneStatus = if (saveToVault) {
                if (tr) "Gizli Kasa'ya Şifrelendi ($mbDone)" else "Encrypted to Private Vault ($mbDone)"
            } else {
                if (tr) "Tamamlandı ($mbDone) • Downloads/Aether" else "Completed ($mbDone) • Downloads/Aether"
            }
            updateTask(task.id) {
                it.copy(
                    statusLabel = doneStatus,
                    isCompleted = true,
                    progressPercent = 100,
                    sha256Short = shaHex,
                    isVaultFile = saveToVault,
                    isPaused = false,
                    canResume = false,
                    downloadedBytes = fileSizeNow,
                    totalBytes = fileSizeNow
                )
            }
        } catch (_: DownloadCancelledException) {
            stagingFile.delete()
            removeTask(task.id)
        } catch (_: DownloadPausedException) {
            val pausedBytes = stagingFile.takeIf { it.exists() }?.length() ?: 0L
            val mbStr = String.format("%.1f MB", pausedBytes / (1024.0 * 1024.0))
            updateTask(task.id) {
                it.copy(
                    isPaused = true,
                    canResume = true,
                    isQuarantinedOrFailed = false,
                    downloadedBytes = pausedBytes,
                    statusLabel = if (tr) "Duraklatıldı ($mbStr)" else "Paused ($mbStr)"
                )
            }
        } catch (e: Exception) {
            val partialBytes = stagingFile.takeIf { it.exists() }?.length() ?: 0L
            val wvFallback = webViewFetchFallback
            if (partialBytes == 0L && wvFallback != null && task.sourceUrl.startsWith("http", ignoreCase = true)) {
                updateTask(task.id) {
                    it.copy(statusLabel = if (tr) "Tarayıcı motorundan deneniyor..." else "Trying via browser engine...")
                }
                authorizeWebViewFallbackTask(task.id, originTabId)
                wvFallback.invoke(task.id, task.sourceUrl, task.fileName, mimeType, saveToVault, desiredHeight, originTabId)
                return
            }
            updateTask(task.id) {
                it.copy(
                    statusLabel = if (tr) "İndirilemedi: ${e.localizedMessage ?: "Korumalı akış"}" else "Failed: ${e.localizedMessage ?: "Protected stream"}",
                    isQuarantinedOrFailed = true,
                    canResume = partialBytes > 0L,
                    downloadedBytes = partialBytes
                )
            }
        } finally {
            ctrl?.activeConnection = null
            runCatching { connection?.disconnect() }
        }
    }

    private fun containsUnsupportedDrm(lines: List<String>): Boolean {
        for (line in lines) {
            if (!line.startsWith("#EXT-X-KEY") && !line.startsWith("#EXT-X-SESSION-KEY")) continue
            val upper = line.uppercase()
            if (upper.contains("METHOD=SAMPLE-AES") ||
                upper.contains("SAMPLE-AES-CTR") ||
                upper.contains("SAMPLE-AES-CENC") ||
                upper.contains("EDEF8BA9-79D6-4ACE-A3C8-27DCD51D21ED") ||
                upper.contains("PLAYREADY") ||
                upper.contains("FAIRPLAY") ||
                upper.contains("COM.APPLE.STREAMINGKEYDELIVERY")
            ) {
                return true
            }
        }
        return false
    }

    private fun fetchHlsSegmentBytes(
        spec: HlsSegmentSpec,
        localProxyPort: Int,
        refererUrl: String,
        extraHeaders: Map<String, String>,
        preferredProfile: HlsFetchProfile,
        control: DownloadControl? = null
    ): ByteArray? {
        val retryProfiles = buildList {
            add(preferredProfile)
            add(preferredProfile.copy(sendOriginHeader = !preferredProfile.sendOriginHeader))
            if (!preferredProfile.omitRefererAndOrigin) {
                add(HlsFetchProfile(useProxy = localProxyPort > 0 && preferredProfile.useProxy, omitRefererAndOrigin = true, sendOriginHeader = false))
            }
            if (preferredProfile.useProxy) {
                add(HlsFetchProfile(useProxy = false, omitRefererAndOrigin = preferredProfile.omitRefererAndOrigin, sendOriginHeader = preferredProfile.sendOriginHeader))
            }
        }.distinct()

        for (attempt in retryProfiles.indices) {
            if (control?.cancelled?.get() == true || control?.paused?.get() == true) {
                return null
            }
            var conn: HttpURLConnection? = null
            try {
                val profile = retryProfiles[attempt]
                val hasByteRange = spec.byteRangeStart >= 0L && spec.byteRangeEnd >= spec.byteRangeStart
                val proxyPortAttempt = if (profile.useProxy && localProxyPort > 0) localProxyPort else 0
                val isDirectFallback = proxyPortAttempt == 0 && localProxyPort > 0
                val (opened, _) = openConnectionFollowingRedirects(
                    initialUrl = spec.url,
                    localProxyPort = proxyPortAttempt,
                    refererUrl = refererUrl,
                    extraHeaders = extraHeaders,
                    maxBytesLimit = 0L,
                    rangeStart = if (hasByteRange) spec.byteRangeStart else 0L,
                    sendRangeHeader = hasByteRange,
                    omitRefererAndOrigin = profile.omitRefererAndOrigin,
                    rangeEnd = if (hasByteRange) spec.byteRangeEnd else -1L,
                    sendOriginHeader = profile.sendOriginHeader,
                    connectTimeoutMs = if (isDirectFallback) 4_500 else 7_000,
                    readTimeoutMs = if (isDirectFallback) 8_000 else 15_000,
                    allowDirectFallback = false
                )
                conn = opened
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    conn = null
                    if (attempt < retryProfiles.lastIndex) Thread.sleep(160L * (attempt + 1))
                    continue
                }
                val rawBytes = conn.inputStream.use { it.readBytes() }
                conn.disconnect()
                conn = null
                if (control?.cancelled?.get() == true || control?.paused?.get() == true) {
                    return null
                }
                if (rawBytes.isEmpty()) {
                    if (attempt < retryProfiles.lastIndex) Thread.sleep(150L)
                    continue
                }
                val key = spec.aesKey
                return if (key != null) {
                    val iv = spec.aesIv ?: ByteArray(16).also { arr ->
                        val seq = spec.sequence
                        for (b in 0..7) {
                            arr[15 - b] = ((seq ushr (b * 8)) and 0xFF).toByte()
                        }
                    }
                    val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(
                        javax.crypto.Cipher.DECRYPT_MODE,
                        javax.crypto.spec.SecretKeySpec(key, "AES"),
                        javax.crypto.spec.IvParameterSpec(iv)
                    )
                    cipher.doFinal(rawBytes)
                } else {
                    rawBytes
                }
            } catch (_: Exception) {
                conn?.disconnect()
                if (control?.cancelled?.get() == true || control?.paused?.get() == true) {
                    return null
                }
                if (attempt < retryProfiles.lastIndex) {
                    try {
                        Thread.sleep(180L * (attempt + 1))
                    } catch (_: InterruptedException) {
                        return null
                    }
                }
            }
        }
        return null
    }

    private fun executeHlsPlaylistDownload(
        task: DownloadTaskItem,
        localProxyPort: Int,
        maxBytesLimit: Long = 0L,
        customLabel: String? = null,
        fallbackTsSegments: List<String> = emptyList(),
        refererUrl: String = "",
        extraHeaders: Map<String, String> = emptyMap(),
        preFetchedManifest: String? = null,
        preFetchedBaseUrl: String? = null,
        saveToVault: Boolean = false,
        desiredHeight: Int = 720,
        originTabId: String = "",
        candidateUrls: List<String> = emptyList(),
        control: DownloadControl? = null
    ) {
        val tr = isTr()
        val ctrl = control ?: taskControls[task.id]
        val isResumingCached = ctrl?.cachedHlsSpecs != null && ctrl.cachedHlsProfile != null
        updateTask(task.id) {
            it.copy(
                statusLabel = if (isResumingCached) {
                    if (tr) "HLS kaldığı parçadan devam ediyor..." else "Resuming HLS from saved segment..."
                } else {
                    if (tr) "HLS listesi alınıyor..." else "Fetching HLS playlist..."
                },
                progressPercent = if (isResumingCached) it.progressPercent.coerceAtLeast(5) else 2,
                isPaused = false
            )
        }
        var isDrmProtected = false
        val stagingFile = ctrl?.stagingFile ?: getOrCreateStagingFile(task.id, "ts").also {
            ctrl?.stagingFile = it
        }
        try {
            if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
            if (ctrl?.paused?.get() == true) throw DownloadPausedException()

            val activeProfile: HlsFetchProfile
            val segmentSpecs: List<HlsSegmentSpec>
            val initMapUrl: String?
            val initialFileName: String
            val initialMimeType: String

            val cachedSpecs = ctrl?.cachedHlsSpecs
            val cachedProfile = ctrl?.cachedHlsProfile
            if (isResumingCached && cachedSpecs != null && cachedProfile != null) {
                segmentSpecs = cachedSpecs
                activeProfile = cachedProfile
                initMapUrl = ctrl.cachedInitMapUrl
                initialFileName = ctrl.cachedFinalFileName ?: task.fileName
                initialMimeType = ctrl.cachedFinalMimeType ?: task.mimeType
            } else {
                val defaultProfile = HlsFetchProfile(
                    useProxy = localProxyPort > 0,
                    omitRefererAndOrigin = false,
                    sendOriginHeader = extraHeaders.containsKey("Origin")
                )
                val (rawPlaylistText, masterFinalUrl, masterProfile) = if (preFetchedManifest != null && preFetchedBaseUrl != null) {
                    Triple(preFetchedManifest, preFetchedBaseUrl, defaultProfile)
                } else {
                    val manifestPool = buildList {
                        add(task.sourceUrl)
                        for (c in candidateUrls) {
                            val low = c.lowercase()
                            if (low.contains(".m3u8") || low.contains("/hls/") ||
                                low.contains("mpegurl") || low.contains("playlist") ||
                                low.contains("master") || low.endsWith(".txt")
                            ) {
                                add(c)
                            }
                        }
                    }.filter { !isBlockedDownloadTarget(it) }.distinct()

                    var fetchedResult: Triple<String, String, HlsFetchProfile>? = null
                    var firstError: Exception? = null
                    for (mUrl in manifestPool) {
                        try {
                            val res = fetchTextViaProxy(mUrl, localProxyPort, refererUrl, extraHeaders)
                            if (res.first.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) {
                                fetchedResult = res
                                break
                            } else if (fetchedResult == null) {
                                fetchedResult = res
                            }
                        } catch (e: Exception) {
                            if (firstError == null) firstError = e
                        }
                    }
                    fetchedResult ?: throw (firstError ?: IllegalStateException(
                        if (tr) "HLS listesi alınamadı." else "Unable to fetch HLS playlist."
                    ))
                }
                val playlistText = rawPlaylistText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')

                if (!playlistText.startsWith("#EXTM3U")) {
                    if (playlistText.isNotBlank() && !playlistText.trimStart().startsWith("<")) {
                        val mp4Name = task.fileName.substringBeforeLast(".") + ".mp4"
                        updateTask(task.id) { it.copy(fileName = mp4Name, mimeType = "video/mp4") }
                        ctrl?.let { it.params = it.params.copy(isHls = false, mimeType = "video/mp4") }
                        val updatedTask = getTaskById(task.id) ?: task.copy(fileName = mp4Name, mimeType = "video/mp4")
                        executeDirectStreamDownload(
                            task = updatedTask,
                            mimeType = "video/mp4",
                            localProxyPort = localProxyPort,
                            maxBytesLimit = maxBytesLimit,
                            customLabel = customLabel,
                            fallbackTsSegments = fallbackTsSegments,
                            refererUrl = refererUrl,
                            extraHeaders = extraHeaders,
                            saveToVault = saveToVault,
                            desiredHeight = desiredHeight,
                            control = ctrl
                        )
                        return
                    }
                    throw IllegalStateException(
                        if (tr) "Geçerli bir HLS (.m3u8) listesi bulunamadı."
                        else "Valid HLS (.m3u8) playlist not found."
                    )
                }

                val baseUri = URI(masterFinalUrl)
                val lines = playlistText.lines().map { it.trim() }.filter { it.isNotEmpty() }

                if (containsUnsupportedDrm(lines)) {
                    isDrmProtected = true
                    throw IllegalStateException(
                        if (tr) "DRM korumalı yayın (Widevine/Sample-AES) indirilemiyor."
                        else "DRM-protected stream (Widevine/Sample-AES) cannot be downloaded."
                    )
                }

                val targetHeight = if (customLabel != null) parseDesiredHeight(customLabel) else desiredHeight

                var selectedSubPlaylistUrl: String? = null
                if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
                    data class RenditionCandidate(val url: String, val height: Int, val bandwidth: Long)
                    val candidates = mutableListOf<RenditionCandidate>()
                    var pendingHeight = 0
                    var pendingBw = 0L
                    var expectingStreamInfUri = false

                    for (line in lines) {
                        if (line.startsWith("#EXT-X-STREAM-INF:")) {
                            pendingBw = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                            val resStr = Regex("RESOLUTION=(\\d+x\\d+)").find(line)?.groupValues?.get(1) ?: ""
                            pendingHeight = resStr.substringAfter("x", "").toIntOrNull() ?: 0
                            expectingStreamInfUri = true
                        } else if (!line.startsWith("#") && (expectingStreamInfUri || pendingBw > 0L || pendingHeight > 0)) {
                            val resolved = try {
                                if (line.startsWith("http")) line else baseUri.resolve(line).toString()
                            } catch (_: Exception) {
                                line
                            }
                            candidates.add(RenditionCandidate(resolved, if (pendingHeight > 0) pendingHeight else 720, pendingBw))
                            pendingHeight = 0
                            pendingBw = 0L
                            expectingStreamInfUri = false
                        }
                    }

                    if (candidates.isNotEmpty()) {
                        val chosen = candidates.minByOrNull { kotlin.math.abs(it.height - targetHeight) }
                            ?: candidates.maxByOrNull { it.bandwidth }
                        selectedSubPlaylistUrl = chosen?.url
                    }
                }

                val (rawMediaPlaylistText, activePlaylistUrl, resolvedActiveProfile) = if (selectedSubPlaylistUrl != null) {
                    updateTask(task.id) {
                        it.copy(
                            statusLabel = if (tr) "Kalite listesi hazırlanıyor..." else "Preparing quality variants...",
                            progressPercent = 4
                        )
                    }
                    fetchTextViaProxy(selectedSubPlaylistUrl, localProxyPort, refererUrl, extraHeaders)
                } else {
                    Triple(playlistText, masterFinalUrl, masterProfile)
                }
                activeProfile = resolvedActiveProfile
                val mediaPlaylistText = rawMediaPlaylistText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')

                if (!mediaPlaylistText.startsWith("#EXTM3U")) {
                    throw IllegalStateException(
                        if (tr) "Alt HLS listesi okunamadı." else "Unable to read child HLS playlist."
                    )
                }

                val activeBaseUri = URI(activePlaylistUrl)
                val mediaLines = mediaPlaylistText.lines().map { it.trim() }.filter { it.isNotEmpty() }

                if (containsUnsupportedDrm(mediaLines)) {
                    isDrmProtected = true
                    throw IllegalStateException(
                        if (tr) "DRM korumalı yayın (Widevine/Sample-AES) indirilemiyor."
                        else "DRM-protected stream (Widevine/Sample-AES) cannot be downloaded."
                    )
                }

                val mediaSequenceBase = mediaLines
                    .firstOrNull { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }
                    ?.substringAfter(":")
                    ?.trim()
                    ?.toLongOrNull() ?: 0L

                initMapUrl = mediaLines
                    .firstOrNull { it.startsWith("#EXT-X-MAP:") && it.contains("URI=") }
                    ?.let { mapLine ->
                        val uriPart = Regex("URI=\"([^\"]+)\"").find(mapLine)?.groupValues?.get(1)
                            ?: Regex("URI=([^,\\s]+)").find(mapLine)?.groupValues?.get(1)
                        if (!uriPart.isNullOrBlank()) {
                            try {
                                if (uriPart.startsWith("http")) uriPart else activeBaseUri.resolve(uriPart).toString()
                            } catch (_: Exception) {
                                null
                            }
                        } else null
                    }

                val keyCache = HashMap<String, ByteArray>()
                var currentAesKey: ByteArray? = null
                var currentAesIv: ByteArray? = null
                var nextRangeStart = -1L
                var nextRangeEnd = -1L
                var runningByteOffset = 0L
                val parsedSpecs = mutableListOf<HlsSegmentSpec>()

                for (line in mediaLines) {
                    if (line.startsWith("#EXT-X-KEY:")) {
                        if (line.contains("METHOD=NONE", ignoreCase = true)) {
                            currentAesKey = null
                            currentAesIv = null
                        } else if (line.contains("METHOD=AES-128", ignoreCase = true)) {
                            val keyUriStr = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                            if (!keyUriStr.isNullOrBlank()) {
                                val resolvedKeyUrl = try {
                                    if (keyUriStr.startsWith("http")) keyUriStr else activeBaseUri.resolve(keyUriStr).toString()
                                } catch (_: Exception) {
                                    keyUriStr
                                }
                                currentAesKey = keyCache[resolvedKeyUrl] ?: try {
                                    val keyProxy = if (activeProfile.useProxy && localProxyPort > 0) localProxyPort else 0
                                    val (kConn, _) = openConnectionFollowingRedirects(
                                        initialUrl = resolvedKeyUrl,
                                        localProxyPort = keyProxy,
                                        refererUrl = refererUrl,
                                        extraHeaders = extraHeaders,
                                        omitRefererAndOrigin = activeProfile.omitRefererAndOrigin,
                                        sendOriginHeader = activeProfile.sendOriginHeader
                                    )
                                    val bytes = kConn.inputStream.use { it.readBytes() }
                                    kConn.disconnect()
                                    if (bytes.size == 16) {
                                        keyCache[resolvedKeyUrl] = bytes
                                        bytes
                                    } else null
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            val ivHex = Regex("IV=0[xX]([0-9a-fA-F]{32})").find(line)?.groupValues?.get(1)
                            currentAesIv = if (ivHex != null && ivHex.length == 32) {
                                ByteArray(16) { i -> ivHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
                            } else null
                        }
                    } else if (line.startsWith("#EXT-X-BYTERANGE:")) {
                        val spec = line.substringAfter("#EXT-X-BYTERANGE:").trim()
                        val lenPart = spec.substringBefore("@").toLongOrNull() ?: 0L
                        val offsetPart = if (spec.contains("@")) spec.substringAfter("@").toLongOrNull() else null
                        if (lenPart > 0L) {
                            val start = offsetPart ?: runningByteOffset
                            nextRangeStart = start
                            nextRangeEnd = start + lenPart - 1L
                            runningByteOffset = start + lenPart
                        }
                    } else if (!line.startsWith("#")) {
                        val resolvedSeg = try {
                            if (line.startsWith("http")) line else activeBaseUri.resolve(line).toString()
                        } catch (_: Exception) {
                            null
                        }
                        if (resolvedSeg != null) {
                            val idx = parsedSpecs.size
                            parsedSpecs.add(
                                HlsSegmentSpec(
                                    index = idx,
                                    sequence = mediaSequenceBase + idx.toLong(),
                                    url = resolvedSeg,
                                    byteRangeStart = nextRangeStart,
                                    byteRangeEnd = nextRangeEnd,
                                    aesKey = currentAesKey,
                                    aesIv = currentAesIv
                                )
                            )
                        }
                        nextRangeStart = -1L
                        nextRangeEnd = -1L
                    }
                }
                segmentSpecs = parsedSpecs

                if (segmentSpecs.isEmpty()) {
                    if (canUseCapturedTsFallback(fallbackTsSegments)) {
                        ctrl?.let { it.params = it.params.copy(isSegmentList = true, isHls = false) }
                        executeCapturedSegmentsDownload(task, fallbackTsSegments, localProxyPort, maxBytesLimit, refererUrl, extraHeaders, saveToVault, ctrl)
                        return
                    }
                    updateTask(task.id) {
                        it.copy(
                            statusLabel = if (tr) "Boş veya DRM Korumalı HLS Akışı" else "Empty or DRM-Protected HLS Stream",
                            isQuarantinedOrFailed = true
                        )
                    }
                    return
                }

                initialFileName = if (initMapUrl != null && task.fileName.endsWith(".ts", ignoreCase = true)) {
                    task.fileName.substringBeforeLast(".") + ".mp4"
                } else {
                    task.fileName
                }
                initialMimeType = if (initialFileName.endsWith(".ts", ignoreCase = true)) "video/mp2t" else "video/mp4"
                ctrl?.apply {
                    cachedHlsSpecs = segmentSpecs
                    cachedHlsProfile = activeProfile
                    cachedInitMapUrl = initMapUrl
                    cachedFinalFileName = initialFileName
                    cachedFinalMimeType = initialMimeType
                    hlsTotalSegments = segmentSpecs.size
                }
            }

            updateTask(task.id) { it.copy(fileName = initialFileName, mimeType = initialMimeType) }

            val startSegIdx = (ctrl?.completedHlsSegments ?: 0).coerceIn(0, segmentSpecs.size)
            val appendMode = startSegIdx > 0 && stagingFile.exists()
            var totalHlsBytes = if (appendMode) stagingFile.length() else 0L
            var successfulSegments = startSegIdx

            FileOutputStream(stagingFile, appendMode).use { outputStream ->
                val buffer = ByteArray(16 * 1024)

                // 1. Write fMP4 Initialization Map header once
                if (initMapUrl != null && ctrl?.cachedHlsInitWritten != true) {
                    val mapProxy = if (activeProfile.useProxy && localProxyPort > 0) localProxyPort else 0
                    val (initConn, _) = openConnectionFollowingRedirects(
                        initialUrl = initMapUrl,
                        localProxyPort = mapProxy,
                        refererUrl = refererUrl,
                        extraHeaders = extraHeaders,
                        omitRefererAndOrigin = activeProfile.omitRefererAndOrigin,
                        sendOriginHeader = activeProfile.sendOriginHeader
                    )
                    try {
                        if (initConn.responseCode in 200..299) {
                            initConn.inputStream.use { initIn ->
                                while (true) {
                                    if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                                    if (ctrl?.paused?.get() == true) throw DownloadPausedException()
                                    val r = initIn.read(buffer)
                                    if (r <= 0) break
                                    outputStream.write(buffer, 0, r)
                                    totalHlsBytes += r
                                }
                            }
                        }
                        ctrl?.cachedHlsInitWritten = true
                    } finally {
                        initConn.disconnect()
                    }
                }

                // 2. Parallel sliding batch download strictly written in segment order
                if (startSegIdx == 0) {
                    updateTask(task.id) {
                        it.copy(
                            statusLabel = if (tr) "HLS İndiriliyor (0/${segmentSpecs.size})" else "Downloading HLS (0/${segmentSpecs.size})",
                            progressPercent = 5
                        )
                    }
                }
                var processedCount = startSegIdx
                val remainingSpecs = if (startSegIdx < segmentSpecs.size) {
                    segmentSpecs.subList(startSegIdx, segmentSpecs.size)
                } else emptyList()
                val batches = remainingSpecs.chunked(6)
                for (batch in batches) {
                    if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                    if (ctrl?.paused?.get() == true) throw DownloadPausedException()
                    if (maxBytesLimit > 0L && totalHlsBytes >= maxBytesLimit) break

                    val futures: List<Pair<HlsSegmentSpec, Future<ByteArray?>>> = batch.map { spec ->
                        spec to hlsSegmentPool.submit(Callable {
                            fetchHlsSegmentBytes(spec, localProxyPort, refererUrl, extraHeaders, activeProfile, ctrl)
                        })
                    }

                    for ((spec, future) in futures) {
                        if (ctrl?.cancelled?.get() == true) {
                            future.cancel(true)
                            throw DownloadCancelledException()
                        }
                        if (ctrl?.paused?.get() == true) {
                            future.cancel(true)
                            throw DownloadPausedException()
                        }
                        val data = try {
                            future.get(25, TimeUnit.SECONDS)
                        } catch (_: Exception) {
                            future.cancel(true)
                            null
                        }
                        if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
                        if (ctrl?.paused?.get() == true) throw DownloadPausedException()

                        processedCount++
                        if (maxBytesLimit > 0L && totalHlsBytes >= maxBytesLimit) {
                            continue
                        }
                        if (data != null && data.isNotEmpty()) {
                            val allowed = if (maxBytesLimit > 0L) {
                                (maxBytesLimit - totalHlsBytes).coerceAtMost(data.size.toLong()).toInt()
                            } else {
                                data.size
                            }
                            if (allowed > 0) {
                                outputStream.write(data, 0, allowed)
                                totalHlsBytes += allowed
                                successfulSegments++
                            }
                        }
                        ctrl?.completedHlsSegments = processedCount
                        ctrl?.downloadedBytes = totalHlsBytes
                        if (processedCount == 1 || processedCount % 2 == 0 || spec.index == segmentSpecs.lastIndex) {
                            val pct = if (maxBytesLimit > 0L) {
                                ((totalHlsBytes * 94) / maxBytesLimit).toInt().coerceIn(1, 94)
                            } else {
                                ((processedCount * 94) / segmentSpecs.size).coerceIn(1, 94)
                            }
                            val mbSoFar = String.format("%.1f MB", totalHlsBytes / (1024.0 * 1024.0))
                            updateTask(task.id) {
                                it.copy(
                                    statusLabel = if (tr) {
                                        "HLS İndiriliyor ($mbSoFar • $processedCount/${segmentSpecs.size})"
                                    } else {
                                        "Downloading HLS ($mbSoFar • $processedCount/${segmentSpecs.size})"
                                    },
                                    progressPercent = pct,
                                    downloadedBytes = totalHlsBytes
                                )
                            }
                        }
                    }
                }
                outputStream.flush()
            }

            if (ctrl?.cancelled?.get() == true) throw DownloadCancelledException()
            if (ctrl?.paused?.get() == true) throw DownloadPausedException()

            val tooFewSegments = segmentSpecs.size >= 6 && (
                (totalHlsBytes < 512_000L && successfulSegments < (segmentSpecs.size * 0.90).toInt()) ||
                    successfulSegments < (segmentSpecs.size * 0.85).toInt()
                )
            if (totalHlsBytes < 65_536L || tooFewSegments) {
                throw IllegalStateException(
                    if (tr) "HLS akışı eksik kaldı ($successfulSegments/${segmentSpecs.size} parça)."
                    else "HLS stream incomplete ($successfulSegments/${segmentSpecs.size} segments)."
                )
            }

            val (outName, outMime, finalBytes, shaHex) = if (initMapUrl == null) {
                finalizeTsOrRemuxMp4(
                    taskId = task.id,
                    control = ctrl,
                    tsFile = stagingFile,
                    origFileName = initialFileName,
                    origMimeType = initialMimeType,
                    saveToVault = saveToVault
                )
            } else {
                val sha = commitStagedFileToDestination(
                    taskId = task.id,
                    sourceFile = stagingFile,
                    fileName = initialFileName,
                    mimeType = initialMimeType,
                    saveToVault = saveToVault
                )
                stagingFile.delete()
                FinalizedDownload(initialFileName, initialMimeType, totalHlsBytes, sha)
            }
            taskControls.remove(task.id)

            val mbDone = String.format("%.1f MB", finalBytes / (1024.0 * 1024.0))
            val doneStatus = if (saveToVault) {
                if (tr) "Gizli Kasa'ya Şifrelendi ($mbDone)" else "Encrypted to Private Vault ($mbDone)"
            } else {
                if (tr) "HLS Tamamlandı ($mbDone) • Downloads/Aether" else "HLS Completed ($mbDone) • Downloads/Aether"
            }
            updateTask(task.id) {
                it.copy(
                    fileName = outName,
                    mimeType = outMime,
                    statusLabel = doneStatus,
                    isCompleted = true,
                    progressPercent = 100,
                    sha256Short = shaHex,
                    isVaultFile = saveToVault,
                    isPaused = false,
                    canResume = false,
                    downloadedBytes = finalBytes,
                    totalBytes = finalBytes
                )
            }
        } catch (_: DownloadCancelledException) {
            stagingFile.delete()
            removeTask(task.id)
        } catch (_: DownloadPausedException) {
            val pausedBytes = stagingFile.takeIf { it.exists() }?.length() ?: 0L
            val mbStr = String.format("%.1f MB", pausedBytes / (1024.0 * 1024.0))
            updateTask(task.id) {
                it.copy(
                    isPaused = true,
                    canResume = true,
                    isQuarantinedOrFailed = false,
                    downloadedBytes = pausedBytes,
                    statusLabel = if (tr) "Duraklatıldı ($mbStr)" else "Paused ($mbStr)"
                )
            }
        } catch (e: Exception) {
            val partialBytes = stagingFile.takeIf { it.exists() }?.length() ?: 0L
            if (partialBytes == 0L && !isDrmProtected) {
                val wvFallback = webViewFetchFallback
                if (wvFallback != null && task.sourceUrl.startsWith("http", ignoreCase = true)) {
                    updateTask(task.id) {
                        it.copy(
                            statusLabel = if (tr) "Tarayıcı motorundan HLS indiriliyor..." else "Downloading HLS via browser engine..."
                        )
                    }
                    authorizeWebViewFallbackTask(task.id, originTabId)
                    wvFallback.invoke(task.id, task.sourceUrl, task.fileName, "video/mp2t", saveToVault, desiredHeight, originTabId)
                    return
                }
            }
            updateTask(task.id) {
                it.copy(
                    statusLabel = if (tr) {
                        "HLS Hatası: ${e.localizedMessage ?: "Bağlantı koptu"}"
                    } else {
                        "HLS Error: ${e.localizedMessage ?: "Connection lost"}"
                    },
                    isQuarantinedOrFailed = true,
                    canResume = partialBytes > 0L && (ctrl?.completedHlsSegments ?: 0) > 0,
                    downloadedBytes = partialBytes
                )
            }
        }
    }

    /**
     * Opens an HTTP/HTTPS connection with WebView Cookie, Referer, Origin, User-Agent,
     * and manually follows up to 6 redirects (including cross-protocol & cross-domain).
     */
    private fun openConnectionFollowingRedirects(
        initialUrl: String,
        localProxyPort: Int,
        refererUrl: String = "",
        extraHeaders: Map<String, String> = emptyMap(),
        maxBytesLimit: Long = 0L,
        rangeStart: Long = 0L,
        sendRangeHeader: Boolean = false,
        omitRefererAndOrigin: Boolean = false,
        rangeEnd: Long = -1L,
        sendOriginHeader: Boolean = false,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 30_000,
        allowDirectFallback: Boolean = false,
        closeConnectionHeader: Boolean = false
    ): Pair<HttpURLConnection, String> {
        // All download requests must pass through the proxy's resolved-address
        // checks. Direct retries would otherwise allow private-network targets.
        if (localProxyPort <= 0) throw java.io.IOException("Download proxy unavailable")
        var currentUrl = initialUrl
        val initialOrigin = runCatching { URI(initialUrl) }.getOrNull()
        var redirects = 0
        var useProxy = localProxyPort > 0

        while (redirects < 8) {
            if (isBlockedDownloadTarget(currentUrl) || !currentUrl.startsWith("http", ignoreCase = true)) {
                throw java.io.IOException("Blocked download redirect")
            }
            val currentOrigin = URI(currentUrl)
            val sameOrigin = initialOrigin != null &&
                initialOrigin.scheme.equals(currentOrigin.scheme, true) &&
                initialOrigin.host.equals(currentOrigin.host, true) &&
                (if (initialOrigin.port >= 0) initialOrigin.port else initialOrigin.toURL().defaultPort) ==
                (if (currentOrigin.port >= 0) currentOrigin.port else currentOrigin.toURL().defaultPort)
            val safeHeaders = if (sameOrigin) extraHeaders else extraHeaders.filterKeys {
                !it.equals("Authorization", true) && !it.equals("Cookie", true) &&
                    !it.equals("Referer", true) && !it.equals("Origin", true)
            }
            val safeReferer = if (sameOrigin) refererUrl else ""
            val conn = try {
                createConfiguredConnection(
                    currentUrl,
                    if (useProxy) localProxyPort else 0,
                    safeReferer,
                    safeHeaders,
                    maxBytesLimit,
                    rangeStart,
                    sendRangeHeader,
                    omitRefererAndOrigin,
                    rangeEnd,
                    sendOriginHeader,
                    connectTimeoutMs,
                    readTimeoutMs,
                    closeConnectionHeader
                )
            } catch (e: Exception) {
                throw e
            }

            val code = try {
                conn.responseCode
            } catch (e: Exception) {
                conn.disconnect()
                throw e
            }

            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) break
                val nextUrl = try {
                    if (loc.startsWith("http")) loc else URI(currentUrl).resolve(loc).toString()
                } catch (_: Exception) {
                    loc
                }
                if (currentUrl.startsWith("https://", ignoreCase = true) &&
                    !nextUrl.startsWith("https://", ignoreCase = true)) {
                    throw java.io.IOException("Refusing insecure download redirect")
                }
                currentUrl = nextUrl
                redirects++
                continue
            }

            return Pair(conn, conn.url?.toString() ?: currentUrl)
        }

        throw java.io.IOException("Too many redirects or missing redirect location")
    }

    private fun createConfiguredConnection(
        urlStr: String,
        localProxyPort: Int,
        refererUrl: String,
        extraHeaders: Map<String, String>,
        maxBytesLimit: Long = 0L,
        rangeStart: Long = 0L,
        sendRangeHeader: Boolean = false,
        omitRefererAndOrigin: Boolean = false,
        rangeEnd: Long = -1L,
        sendOriginHeader: Boolean = false,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 30_000,
        closeConnectionHeader: Boolean = false
    ): HttpURLConnection {
        val url = URL(urlStr)
        val conn = if (localProxyPort > 0) {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localProxyPort))
            url.openConnection(proxy) as HttpURLConnection
        } else {
            url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        }
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.instanceFollowRedirects = false

        val ua = extraHeaders["User-Agent"]
            ?: "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        conn.setRequestProperty("User-Agent", ua)
        conn.setRequestProperty("Accept", "*/*")
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (closeConnectionHeader) {
            conn.setRequestProperty("Connection", "close")
        }
        val effectiveReferer = extraHeaders["Referer"]?.takeIf { it.isNotBlank() } ?: refererUrl
        if (!omitRefererAndOrigin && effectiveReferer.isNotBlank()) {
            // Match the browser's strict-origin-when-cross-origin policy:
            // never send a page path, query, or fragment to another origin.
            val safeReferer = try {
                val ref = URI(effectiveReferer)
                val target = URI(urlStr)
                val refPort = if (ref.port >= 0) ref.port else ref.toURL().defaultPort
                val targetPort = if (target.port >= 0) target.port else target.toURL().defaultPort
                val sameOrigin = ref.scheme.equals(target.scheme, true) &&
                    ref.host != null && ref.host.equals(target.host, true) && refPort == targetPort
                when {
                    ref.host == null || ref.scheme !in listOf("http", "https") -> ""
                    ref.scheme.equals("https", true) && target.scheme.equals("http", true) -> ""
                    sameOrigin -> URI(ref.scheme, null, ref.host, ref.port, ref.path, ref.query, null).toString()
                    else -> URI(ref.scheme, null, ref.host, ref.port, "/", null, null).toString()
                }
            } catch (_: Exception) { "" }
            if (safeReferer.isNotEmpty()) conn.setRequestProperty("Referer", safeReferer)
            if (sendOriginHeader) {
                val origin = extraHeaders["Origin"]?.takeIf { it.isNotBlank() } ?: try {
                    val u = URI(effectiveReferer)
                    "${u.scheme}://${u.host}"
                } catch (_: Exception) {
                    ""
                }
                if (origin.isNotBlank() && origin != "null://null") {
                    conn.setRequestProperty("Origin", origin)
                }
            }
        }

        try {
            if (extraHeaders["X-Aether-Private-Session"] != "true") {
                val cookieMgr = android.webkit.CookieManager.getInstance()
                val directCookie = cookieMgr.getCookie(urlStr)
                if (!directCookie.isNullOrBlank()) {
                    conn.setRequestProperty("Cookie", directCookie)
                }
            }
        } catch (_: Exception) {
        }

        if (rangeEnd >= rangeStart && rangeStart >= 0L && sendRangeHeader) {
            conn.setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
        } else if (maxBytesLimit > rangeStart && maxBytesLimit > 0L) {
            conn.setRequestProperty("Range", "bytes=$rangeStart-${maxBytesLimit - 1}")
        } else if (rangeStart > 0L || sendRangeHeader) {
            conn.setRequestProperty("Range", "bytes=$rangeStart-")
        }
        return conn
    }

    private fun fetchTextViaProxy(
        urlStr: String,
        localProxyPort: Int,
        refererUrl: String = "",
        extraHeaders: Map<String, String> = emptyMap()
    ): Triple<String, String, HlsFetchProfile> {
        val hasCapturedOrigin = !extraHeaders["Origin"].isNullOrBlank()
        val defaultProfile = HlsFetchProfile(
            useProxy = localProxyPort > 0,
            omitRefererAndOrigin = false,
            sendOriginHeader = hasCapturedOrigin
        )
        val attempts = buildList {
            // Strictly Proxy-first when DPI bypass proxy is up (prevents ISP blackhole stalls)
            if (localProxyPort > 0) {
                add(HlsFetchProfile(useProxy = true, omitRefererAndOrigin = false, sendOriginHeader = hasCapturedOrigin))
                add(HlsFetchProfile(useProxy = true, omitRefererAndOrigin = false, sendOriginHeader = !hasCapturedOrigin))
                add(HlsFetchProfile(useProxy = true, omitRefererAndOrigin = true, sendOriginHeader = false))
            }
            // Fast direct fallback only if proxy attempts did not return valid manifest
            add(HlsFetchProfile(useProxy = false, omitRefererAndOrigin = false, sendOriginHeader = hasCapturedOrigin))
            add(HlsFetchProfile(useProxy = false, omitRefererAndOrigin = true, sendOriginHeader = false))
        }.distinct()

        var lastError: Exception? = null
        var lastHttpCode = 0
        for (profile in attempts) {
            var conn: HttpURLConnection? = null
            try {
                val isDirectFallback = !profile.useProxy && localProxyPort > 0
                val (opened, finalUrl) = openConnectionFollowingRedirects(
                    initialUrl = urlStr,
                    localProxyPort = if (profile.useProxy) localProxyPort else 0,
                    refererUrl = refererUrl,
                    extraHeaders = extraHeaders,
                    omitRefererAndOrigin = profile.omitRefererAndOrigin,
                    sendOriginHeader = profile.sendOriginHeader,
                    connectTimeoutMs = if (isDirectFallback) 4_500 else 6_000,
                    readTimeoutMs = if (isDirectFallback) 6_000 else 10_000,
                    allowDirectFallback = false,
                    closeConnectionHeader = true
                )
                conn = opened
                val code = conn.responseCode
                if (code in 200..299) {
                    val isGzip = conn.contentEncoding.equals("gzip", ignoreCase = true)
                    val stream = if (isGzip) GZIPInputStream(conn.inputStream) else conn.inputStream
                    val rawText = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val cleanText = rawText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                    if (cleanText.startsWith("#EXTM3U") || (!cleanText.startsWith("<") && cleanText.isNotBlank())) {
                        return Triple(cleanText, finalUrl, profile)
                    }
                } else {
                    lastHttpCode = code
                }
            } catch (e: Exception) {
                lastError = e
            } finally {
                conn?.disconnect()
            }
        }
        if (lastHttpCode > 0 && lastError == null) {
            throw IllegalStateException(
                if (isTr()) "Sunucu HTTP $lastHttpCode yanıtı verdi." else "Server returned HTTP $lastHttpCode."
            )
        }
        if (lastError != null) throw lastError
        return Triple("", urlStr, defaultProfile)
    }

    private fun pipeWithProgress(
        taskId: String,
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        maxBytesLimit: Long = 0L,
        digest: MessageDigest,
        initialDownloaded: Long = 0L,
        control: DownloadControl? = null
    ): Long {
        val tr = isTr()
        val buffer = ByteArray(32 * 1024)
        var chunkDownloaded = 0L
        var lastUiUpdateMs = 0L

        while (true) {
            if (control?.cancelled?.get() == true) throw DownloadCancelledException()
            if (control?.paused?.get() == true) throw DownloadPausedException()
            val totalSoFar = initialDownloaded + chunkDownloaded
            if (maxBytesLimit > 0L && totalSoFar >= maxBytesLimit) break
            val read = input.read(buffer)
            if (read <= 0) break
            val allowed = if (maxBytesLimit > 0L) {
                (maxBytesLimit - totalSoFar).coerceAtMost(read.toLong()).toInt()
            } else read
            if (allowed <= 0) break

            output.write(buffer, 0, allowed)
            digest.update(buffer, 0, allowed)
            chunkDownloaded += allowed

            val updatedTotal = initialDownloaded + chunkDownloaded
            control?.downloadedBytes = updatedTotal
            val now = System.currentTimeMillis()
            if (now - lastUiUpdateMs > 200) {
                lastUiUpdateMs = now
                val pct = if (totalBytes > 0) {
                    ((updatedTotal * 100) / totalBytes).toInt().coerceIn(1, 99)
                } else {
                    50
                }
                val mbStr = String.format("%.1f MB", updatedTotal / (1024.0 * 1024.0))
                val totalStr = if (totalBytes > 0) {
                    String.format(" / %.1f MB", totalBytes / (1024.0 * 1024.0))
                } else ""
                updateTask(taskId) {
                    it.copy(
                        statusLabel = if (tr) "İndiriliyor ($mbStr$totalStr)" else "Downloading ($mbStr$totalStr)",
                        progressPercent = pct,
                        downloadedBytes = updatedTotal,
                        totalBytes = totalBytes
                    )
                }
            }
        }
        output.flush()
        return chunkDownloaded
    }

    private data class FinalizedDownload(
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val sha256Short: String
    )

    private fun finalizeTsOrRemuxMp4(
        taskId: String,
        control: DownloadControl?,
        tsFile: File,
        origFileName: String,
        origMimeType: String,
        saveToVault: Boolean
    ): FinalizedDownload {
        val tr = isTr()
        var chosenFile = tsFile
        var outFileName = origFileName
        var outMimeType = origMimeType
        var mp4TempFile: File? = null

        val isTs = origFileName.endsWith(".ts", ignoreCase = true) ||
            origMimeType.equals("video/mp2t", ignoreCase = true)
        if (isTs) {
            updateTask(taskId) {
                it.copy(
                    statusLabel = if (tr) "MP4'e dönüştürülüyor..." else "Remuxing to MP4...",
                    progressPercent = 96
                )
            }
            val safeId = taskId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36)
            val candidateMp4 = File(dlStagingDir, "remux_${safeId}_${System.currentTimeMillis()}.mp4")
            val remuxed = HlsMp4Remuxer.remuxTsToMp4(
                tsFile = tsFile,
                mp4OutFile = candidateMp4,
                isCancelled = { control?.cancelled?.get() == true },
                onProgress = { pct ->
                    updateTask(taskId) {
                        it.copy(
                            statusLabel = if (tr) "MP4'e dönüştürülüyor (%$pct)" else "Remuxing to MP4 ($pct%)",
                            progressPercent = (96 + (pct * 3 / 100)).coerceIn(96, 99)
                        )
                    }
                }
            )
            if (control?.cancelled?.get() == true) {
                candidateMp4.delete()
                throw DownloadCancelledException()
            }
            if (remuxed) {
                mp4TempFile = candidateMp4
                chosenFile = candidateMp4
                outFileName = if (origFileName.contains('.')) {
                    origFileName.substringBeforeLast('.') + ".mp4"
                } else {
                    "$origFileName.mp4"
                }
                outMimeType = "video/mp4"
            }
        }

        val finalSize = chosenFile.length()
        val shaHex = try {
            commitStagedFileToDestination(
                taskId = taskId,
                sourceFile = chosenFile,
                fileName = outFileName,
                mimeType = outMimeType,
                saveToVault = saveToVault
            )
        } finally {
            mp4TempFile?.delete()
            tsFile.delete()
        }
        return FinalizedDownload(outFileName, outMimeType, finalSize, shaHex)
    }

    private fun commitStagedFileToDestination(
        taskId: String,
        sourceFile: File,
        fileName: String,
        mimeType: String,
        saveToVault: Boolean
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        if (saveToVault) {
            val buf = ByteArray(32 * 1024)
            sourceFile.inputStream().use { srcIn ->
                while (true) {
                    val r = srcIn.read(buf)
                    if (r <= 0) break
                    digest.update(buf, 0, r)
                }
            }
            val tr = isTr()
            updateTask(taskId) {
                it.copy(
                    statusLabel = if (tr) "AES-256-GCM ile Kasa'ya şifreleniyor..." else "Encrypting to Vault with AES-256-GCM..."
                )
            }
            val entry = vaultManager.encryptFileIntoVault(sourceFile, fileName, mimeType)
            val vaultId = entry["id"] as? String ?: ""
            updateTask(taskId) {
                it.copy(
                    fileUri = "vault://$vaultId",
                    fileName = fileName,
                    mimeType = mimeType,
                    isVaultFile = true
                )
            }
        } else {
            writeToScopedDownloads(taskId, fileName, mimeType, saveToVault = false) { destOut ->
                val buf = ByteArray(32 * 1024)
                sourceFile.inputStream().use { srcIn ->
                    while (true) {
                        val r = srcIn.read(buf)
                        if (r <= 0) break
                        destOut.write(buf, 0, r)
                        digest.update(buf, 0, r)
                    }
                }
                destOut.flush()
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    private fun writeToScopedDownloads(
        taskId: String,
        fileName: String,
        mimeType: String,
        saveToVault: Boolean = false,
        writer: (OutputStream) -> Unit
    ) {
        val tr = isTr()
        if (saveToVault) {
            val safeStageName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(24)
            val stagingFile = File(
                vaultManager.stagingCacheDir,
                "stage_${System.currentTimeMillis()}_$safeStageName"
            )
            try {
                FileOutputStream(stagingFile).use { out ->
                    writer(out)
                }
                updateTask(taskId) {
                    it.copy(
                        statusLabel = if (tr) "AES-256-GCM ile Kasa'ya şifreleniyor..." else "Encrypting to Vault with AES-256-GCM..."
                    )
                }
                val entry = vaultManager.encryptFileIntoVault(stagingFile, fileName, mimeType)
                val vaultId = entry["id"] as? String ?: ""
                updateTask(taskId) {
                    it.copy(
                        fileUri = "vault://$vaultId",
                        mimeType = mimeType,
                        isVaultFile = true
                    )
                }
            } finally {
                stagingFile.delete()
            }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Aether")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException(if (tr) "MediaStore kaydı oluşturulamadı." else "Unable to create MediaStore entry.")

            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    writer(out)
                }
                val completeValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(itemUri, completeValues, null, null)
                updateTask(taskId) { it.copy(fileUri = itemUri.toString(), mimeType = mimeType) }
            } catch (e: Exception) {
                resolver.delete(itemUri, null, null)
                throw e
            }
        } else {
            val scopedDir = File(
                appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "Aether"
            )
            if (!scopedDir.exists()) scopedDir.mkdirs()
            val targetFile = File(scopedDir, fileName)
            try {
                FileOutputStream(targetFile).use { out ->
                    writer(out)
                }
                updateTask(taskId) { it.copy(fileUri = targetFile.absolutePath, mimeType = mimeType) }
            } catch (e: Exception) {
                targetFile.delete()
                throw e
            }
        }
    }

    private fun sanitizeFileName(rawTitle: String, ext: String): String {
        val cleaned = rawTitle
            .replace(Regex("[^a-zA-Z0-9ğüşıöçĞÜŞİÖÇ _-]"), "")
            .trim()
            .replace(Regex("\\s+"), "_")
            .take(36)
            .ifBlank { "aether_media_${System.currentTimeMillis() % 10000}" }
        return "$cleaned.$ext"
    }

    private fun updateTask(id: String, transform: (DownloadTaskItem) -> DownloadTaskItem) {
        val updated = tasksMap.computeIfPresent(id) { _, existing -> transform(existing) }
        if (updated != null) {
            notifyDownloadProgress(updated)
        }
    }

    private fun notifyDownloadProgress(task: DownloadTaskItem) {
        val mgr = notifManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val now = System.currentTimeMillis()
        val isTerminal = task.isCompleted || task.isQuarantinedOrFailed || task.isPaused
        if (!isTerminal) {
            val prev = lastNotifMsMap[task.id] ?: 0L
            if (now - prev < 500L) return
        }
        lastNotifMsMap[task.id] = now

        val displayTitle = if (task.isVaultFile) {
            if (isTr()) "Gizli Kasa İndirmesi" else "Private Vault Download"
        } else {
            task.fileName
        }
        val smallIcon = when {
            task.isQuarantinedOrFailed -> android.R.drawable.stat_notify_error
            task.isCompleted -> android.R.drawable.stat_sys_download_done
            else -> android.R.drawable.stat_sys_download
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appContext, DOWNLOAD_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(appContext)
        }
            .setSmallIcon(smallIcon)
            .setContentTitle(displayTitle)
            .setContentText(task.statusLabel)
            .setOnlyAlertOnce(true)
            .setOngoing(!isTerminal)
            .setAutoCancel(isTerminal)

        if (!isTerminal) {
            val pct = task.progressPercent.coerceIn(0, 100)
            builder.setProgress(100, pct, pct <= 0)
        } else {
            builder.setProgress(0, 0, false)
        }

        try {
            mgr.notify(task.id.hashCode(), builder.build())
        } catch (_: Exception) {
        }
    }

    fun getPublicMediaThumbnailData(uriStr: String, mimeTypeHint: String = "video/mp4"): Pair<String?, Long> {
        if (uriStr.isBlank()) return Pair(null, 0L)
        if (!uriStr.startsWith("content://") && !isAllowedScopedPublicPath(uriStr)) {
            return Pair(null, 0L)
        }
        val thumbDir = File(appContext.cacheDir, "pub_thumbs").apply { if (!exists()) mkdirs() }
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(uriStr.toByteArray(Charsets.UTF_8))
        val cacheKey = keyBytes.joinToString("") { "%02x".format(it) }.take(20)
        val thumbFile = File(thumbDir, "$cacheKey.jpg")
        val durFile = File(thumbDir, "$cacheKey.dur")

        if (thumbFile.exists() && thumbFile.length() > 0L) {
            val durMs = runCatching { durFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 0L }.getOrDefault(0L)
            val bytes = runCatching { thumbFile.readBytes() }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                return Pair(Base64.encodeToString(bytes, Base64.NO_WRAP), durMs)
            }
        }

        var durationMs = 0L
        var rawBitmap: Bitmap? = null
        try {
            val isImage = mimeTypeHint.startsWith("image/", ignoreCase = true) ||
                uriStr.endsWith(".jpg", true) || uriStr.endsWith(".jpeg", true) ||
                uriStr.endsWith(".png", true) || uriStr.endsWith(".webp", true)
            if (isImage) {
                val decodeBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                if (uriStr.startsWith("content://")) {
                    appContext.contentResolver.openInputStream(Uri.parse(uriStr))?.use {
                        BitmapFactory.decodeStream(it, null, decodeBounds)
                    }
                    var sample = 1
                    while (decodeBounds.outWidth / sample > 720 || decodeBounds.outHeight / sample > 720) sample *= 2
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
                    rawBitmap = appContext.contentResolver.openInputStream(Uri.parse(uriStr))?.use {
                        BitmapFactory.decodeStream(it, null, opts)
                    }
                } else {
                    BitmapFactory.decodeFile(uriStr, decodeBounds)
                    var sample = 1
                    while (decodeBounds.outWidth / sample > 720 || decodeBounds.outHeight / sample > 720) sample *= 2
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.RGB_565 }
                    rawBitmap = BitmapFactory.decodeFile(uriStr, opts)
                }
            } else {
                val retriever = MediaMetadataRetriever()
                try {
                    if (uriStr.startsWith("content://")) {
                        val parsed = Uri.parse(uriStr)
                        val pfd = runCatching { appContext.contentResolver.openFileDescriptor(parsed, "r") }.getOrNull()
                        if (pfd != null) {
                            pfd.use { retriever.setDataSource(it.fileDescriptor) }
                        } else {
                            retriever.setDataSource(appContext, parsed)
                        }
                    } else {
                        retriever.setDataSource(uriStr)
                    }
                    durationMs = retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: 0L
                    rawBitmap = (if (durationMs > 2500L) {
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    } else null)
                        ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST)
                        ?: retriever.getFrameAtTime(-1L)
                        ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            runCatching { retriever.getFrameAtIndex(15) }.getOrNull()
                                ?: runCatching { retriever.getFrameAtIndex(0) }.getOrNull()
                        } else null
                } finally {
                    try {
                        retriever.release()
                    } catch (_: Exception) {
                    }
                }

                if (rawBitmap == null && uriStr.startsWith("content://") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    rawBitmap = runCatching {
                        appContext.contentResolver.loadThumbnail(Uri.parse(uriStr), Size(360, 202), null)
                    }.getOrNull()
                }

                if (rawBitmap == null && uriStr.startsWith("content://")) {
                    val isTsProbe = mimeTypeHint.contains("mp2t", true) || mimeTypeHint.contains("ts", true)
                    val probeFile = File(thumbDir, "probe_${cacheKey}.${if (isTsProbe) "ts" else "mp4"}")
                    try {
                        appContext.contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
                            FileOutputStream(probeFile).use { out ->
                                val buf = ByteArray(16 * 1024)
                                var copied = 0L
                                val cap = 4L * 1024L * 1024L
                                while (copied < cap) {
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    out.write(buf, 0, r)
                                    copied += r
                                }
                            }
                        }
                        if (probeFile.exists() && probeFile.length() > 16_384L) {
                            val probeRet = MediaMetadataRetriever()
                            try {
                                probeRet.setDataSource(probeFile.absolutePath)
                                if (durationMs <= 0L) {
                                    durationMs = probeRet
                                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                        ?.toLongOrNull() ?: 0L
                                }
                                rawBitmap = probeRet.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                    ?: probeRet.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                    ?: probeRet.getFrameAtTime(-1L)
                                    ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                        runCatching { probeRet.getFrameAtIndex(10) }.getOrNull()
                                            ?: runCatching { probeRet.getFrameAtIndex(0) }.getOrNull()
                                    } else null
                            } finally {
                                runCatching { probeRet.release() }
                            }
                            if (rawBitmap == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                rawBitmap = runCatching {
                                    ThumbnailUtils.createVideoThumbnail(probeFile, Size(360, 202), null)
                                }.getOrNull()
                            }
                        }
                    } finally {
                        probeFile.delete()
                    }
                } else if (rawBitmap == null && !uriStr.startsWith("content://") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    rawBitmap = runCatching {
                        ThumbnailUtils.createVideoThumbnail(File(uriStr), Size(360, 202), null)
                    }.getOrNull()
                }
            }

            val bmp = rawBitmap ?: return Pair(null, durationMs)
            val targetW = bmp.width.coerceAtMost(360).coerceAtLeast(1)
            val targetH = ((bmp.height.toFloat() * targetW) / bmp.width.coerceAtLeast(1)).toInt().coerceAtLeast(1)
            val scaled = if (bmp.width > 360) Bitmap.createScaledBitmap(bmp, targetW, targetH, true) else bmp
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 76, baos)
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            val jpg = baos.toByteArray()
            if (jpg.isNotEmpty()) {
                runCatching { thumbFile.writeBytes(jpg) }
                if (durationMs > 0L) runCatching { durFile.writeText(durationMs.toString()) }
                return Pair(Base64.encodeToString(jpg, Base64.NO_WRAP), durationMs)
            }
            return Pair(null, durationMs)
        } catch (_: Exception) {
            try {
                rawBitmap?.recycle()
            } catch (_: Exception) {
            }
            return Pair(null, durationMs)
        }
    }
}
