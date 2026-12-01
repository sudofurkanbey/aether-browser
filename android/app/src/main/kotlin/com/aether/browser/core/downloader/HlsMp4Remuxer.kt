package com.aether.browser.core.downloader

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.nio.ByteBuffer

/**
 * Losslessly remuxes an MPEG-TS (.ts) stream file into a standard ISO BMFF (.mp4) container
 * using Android's built-in MediaExtractor + MediaMuxer APIs without external FFmpeg binaries.
 */
object HlsMp4Remuxer {

    private val COMPATIBLE_VIDEO_MIMES = hashSetOf(
        "video/avc",
        "video/hevc",
        "video/mp4v-es"
    )

    private val COMPATIBLE_AUDIO_MIMES = hashSetOf(
        "audio/mp4a-latm",
        "audio/mpeg",
        "audio/ac3",
        "audio/eac3"
    )

    fun remuxTsToMp4(
        tsFile: File,
        mp4OutFile: File,
        isCancelled: () -> Boolean = { false },
        onProgress: ((Int) -> Unit)? = null
    ): Boolean {
        if (!tsFile.exists() || tsFile.length() < 16_384L) return false

        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var success = false

        try {
            mp4OutFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
            if (mp4OutFile.exists()) mp4OutFile.delete()

            val ext = MediaExtractor().apply {
                setDataSource(tsFile.absolutePath)
            }
            extractor = ext

            val trackMap = HashMap<Int, Int>()
            var videoSrcTrack = -1
            var audioSrcTrack = -1
            var totalDurationUs = 0L

            val selectedFormats = ArrayList<Pair<Int, MediaFormat>>(2)
            for (i in 0 until ext.trackCount) {
                val format = runCatching { ext.getTrackFormat(i) }.getOrNull() ?: continue
                val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase() ?: continue
                if (videoSrcTrack < 0 && mime in COMPATIBLE_VIDEO_MIMES) {
                    videoSrcTrack = i
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        totalDurationUs = runCatching { format.getLong(MediaFormat.KEY_DURATION) }.getOrDefault(0L)
                    }
                    selectedFormats.add(i to format)
                } else if (audioSrcTrack < 0 && mime in COMPATIBLE_AUDIO_MIMES) {
                    audioSrcTrack = i
                    selectedFormats.add(i to format)
                }
            }

            if (videoSrcTrack < 0 || selectedFormats.isEmpty()) {
                return false
            }

            val m = MediaMuxer(mp4OutFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m

            for ((srcIdx, fmt) in selectedFormats) {
                val dstIdx = m.addTrack(fmt)
                trackMap[srcIdx] = dstIdx
                ext.selectTrack(srcIdx)
            }

            m.start()
            muxerStarted = true

            val bufferSize = 2 * 1024 * 1024
            val buffer = ByteBuffer.allocateDirect(bufferSize)
            val bufferInfo = MediaCodec.BufferInfo()
            var basePtsUs = -1L
            val lastPtsByTrack = HashMap<Int, Long>()
            var videoSamplesWritten = 0
            var totalSamples = 0
            var lastPct = -1

            while (true) {
                if (isCancelled()) return false

                buffer.clear()
                val sampleSize = ext.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val srcTrack = ext.sampleTrackIndex
                val dstTrack = trackMap[srcTrack]
                if (dstTrack == null) {
                    ext.advance()
                    continue
                }

                val rawPts = ext.sampleTime
                if (rawPts < 0L) {
                    ext.advance()
                    continue
                }

                if (basePtsUs < 0L) {
                    basePtsUs = rawPts
                }
                var normPts = (rawPts - basePtsUs).coerceAtLeast(0L)
                val prevPts = lastPtsByTrack[dstTrack] ?: -1L
                if (normPts <= prevPts) {
                    normPts = prevPts + 1L
                }
                lastPtsByTrack[dstTrack] = normPts

                var flags = 0
                val sFlags = ext.sampleFlags
                if ((sFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    (sFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0
                ) {
                    flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                }

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = normPts
                bufferInfo.flags = flags

                m.writeSampleData(dstTrack, buffer, bufferInfo)
                if (srcTrack == videoSrcTrack) {
                    videoSamplesWritten++
                }
                totalSamples++
                if (totalDurationUs > 0L && totalSamples % 200 == 0) {
                    val pct = ((normPts * 100L) / totalDurationUs).toInt().coerceIn(0, 99)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress?.invoke(pct)
                    }
                }
                ext.advance()
            }

            if (isCancelled()) return false

            m.stop()
            muxerStarted = false

            val minExpectedLen = maxOf(32_768L, (tsFile.length() * 0.55).toLong())
            if (videoSamplesWritten > 0 && mp4OutFile.exists() && mp4OutFile.length() >= minExpectedLen) {
                onProgress?.invoke(100)
                success = true
            }
            return success
        } catch (_: Exception) {
            return false
        } finally {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
            if (!success) {
                runCatching { mp4OutFile.delete() }
            }
        }
    }
}
