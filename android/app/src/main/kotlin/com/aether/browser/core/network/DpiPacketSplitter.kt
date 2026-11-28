package com.aether.browser.core.network

import java.io.ByteArrayOutputStream

/**
 * ByeDPI-grade packet fragmentation utility shared by the system-wide NIO TUN engine.
 * Inspects initial TLS ClientHello or plain HTTP headers and splits around SNI / Host.
 */
object DpiPacketSplitter {

    data class SplitResult(
        val segments: List<ByteArray>,
        val wasSplit: Boolean
    )

    fun splitInitialPayload(
        data: ByteArray,
        length: Int,
        dstPort: Int,
        strategyId: String
    ): SplitResult {
        if (length <= 0) return SplitResult(emptyList(), false)
        if (strategyId == "passive_doh" || length <= 4) {
            return SplitResult(listOf(data.copyOfRange(0, length)), false)
        }

        // 1. TLS ClientHello detection (Record Type 0x16, TLS 1.x 0x03, Handshake Type 0x01)
        val isTlsClientHello = length >= 43 &&
            data[0] == 0x16.toByte() &&
            data[1] == 0x03.toByte() &&
            data[5] == 0x01.toByte()

        if (isTlsClientHello) {
            val tlsMajor = data[1]
            val tlsMinor = data[2]
            val recordLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
            val expectedTotal = 5 + recordLen
            val availPayloadLen = (length - 5).coerceAtMost(recordLen)

            val (sniSplitOffset, sniEndOffset) = findTlsSniOffsetInRecord(
                data = data,
                payloadStart = 5,
                payloadLen = availPayloadLen
            )

            if (strategyId == "aggressive_micro") {
                val rawCut1 = 2
                val rawCut2 = (5 + sniSplitOffset).coerceIn(rawCut1 + 1, length - 2)
                val rawCut3 = (5 + sniEndOffset).coerceIn(rawCut2 + 1, length - 1)
                if (rawCut3 < length) {
                    return SplitResult(
                        segments = listOf(
                            data.copyOfRange(0, rawCut1),
                            data.copyOfRange(rawCut1, rawCut2),
                            data.copyOfRange(rawCut2, rawCut3),
                            data.copyOfRange(rawCut3, length)
                        ),
                        wasSplit = true
                    )
                }
            }

            // Default: ByeDPI `--tlsrec 1+s --split 2`
            if (expectedTotal <= length && recordLen > 4) {
                val len1 = sniSplitOffset.coerceIn(2, recordLen - 2)
                val len2 = recordLen - len1
                val rec1 = buildTlsRecord(tlsMajor, tlsMinor, data, 5, len1)
                val rec2Size = 5 + len2 + (length - expectedTotal).coerceAtLeast(0)
                val rec2Out = ByteArrayOutputStream(rec2Size)
                rec2Out.write(0x16)
                rec2Out.write(tlsMajor.toInt())
                rec2Out.write(tlsMinor.toInt())
                rec2Out.write((len2 ushr 8) and 0xFF)
                rec2Out.write(len2 and 0xFF)
                rec2Out.write(data, 5 + len1, len2)
                if (length > expectedTotal) {
                    rec2Out.write(data, expectedTotal, length - expectedTotal)
                }

                return SplitResult(
                    segments = listOf(
                        rec1.copyOfRange(0, 2),
                        rec1.copyOfRange(2, rec1.size),
                        rec2Out.toByteArray()
                    ),
                    wasSplit = true
                )
            } else {
                // Fallback for truncated initial chunk: TCP split at byte 2 and SNI/midpoint
                val cut1 = 2
                val cut2 = (5 + sniSplitOffset).coerceIn(cut1 + 1, length - 1)
                return SplitResult(
                    segments = listOf(
                        data.copyOfRange(0, cut1),
                        data.copyOfRange(cut1, cut2),
                        data.copyOfRange(cut2, length)
                    ),
                    wasSplit = true
                )
            }
        }

        // 2. Plain HTTP Host header DPI bypass (Port 80 or HTTP method prefix)
        if (dstPort == 80 || looksLikeHttpRequest(data, length)) {
            val hostSplitPos = findHttpHostSplitOffset(data, length)
            if (hostSplitPos in 2 until length) {
                return SplitResult(
                    segments = listOf(
                        data.copyOfRange(0, hostSplitPos),
                        data.copyOfRange(hostSplitPos, length)
                    ),
                    wasSplit = true
                )
            }
        }

        return SplitResult(listOf(data.copyOfRange(0, length)), false)
    }

    /**
     * Parses TLS ClientHello structure to locate the exact SNI server_name extension (0x0000).
     * Returns `(splitOffsetInsideSni, endOffsetOfSni)` relative to `payloadStart`.
     */
    private fun findTlsSniOffsetInRecord(
        data: ByteArray,
        payloadStart: Int,
        payloadLen: Int
    ): Pair<Int, Int> {
        val end = payloadStart + payloadLen
        try {
            // Skip Handshake Type(1) + Length(3) + Version(2) + Random(32) = 38 bytes
            var pos = payloadStart + 38
            if (pos + 1 > end) return fallbackOffsets(payloadLen)

            // Session ID
            val sessionIdLen = data[pos].toInt() and 0xFF
            pos += 1 + sessionIdLen
            if (pos + 2 > end) return fallbackOffsets(payloadLen)

            // Cipher Suites
            val cipherLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2 + cipherLen
            if (pos + 1 > end) return fallbackOffsets(payloadLen)

            // Compression Methods
            val compLen = data[pos].toInt() and 0xFF
            pos += 1 + compLen
            if (pos + 2 > end) return fallbackOffsets(payloadLen)

            // Extensions Total Length
            val extTotalLen = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2
            val extEnd = (pos + extTotalLen).coerceAtMost(end)

            while (pos + 4 <= extEnd) {
                val extType = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                val extLen = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
                pos += 4

                if (pos + extLen > extEnd) break

                if (extType == 0x0000 && extLen >= 5) {
                    val nameType = data[pos + 2].toInt() and 0xFF
                    val nameLen = ((data[pos + 3].toInt() and 0xFF) shl 8) or (data[pos + 4].toInt() and 0xFF)
                    val nameStart = (pos + 5) - payloadStart
                    if (nameType == 0 && nameLen >= 2 && payloadStart + nameStart + nameLen <= end) {
                        val splitOffset = nameStart + (nameLen / 2).coerceIn(1, 2)
                        val endOffset = (nameStart + nameLen).coerceAtMost(payloadLen - 1)
                        return Pair(splitOffset, endOffset)
                    }
                }
                pos += extLen
            }
        } catch (_: Exception) {
        }
        return fallbackOffsets(payloadLen)
    }

    private fun fallbackOffsets(payloadLen: Int): Pair<Int, Int> {
        val mid = (payloadLen / 2).coerceIn(2, (payloadLen - 2).coerceAtLeast(2))
        return Pair(mid, (mid + 6).coerceAtMost((payloadLen - 1).coerceAtLeast(mid)))
    }

    private fun buildTlsRecord(
        major: Byte,
        minor: Byte,
        source: ByteArray,
        offset: Int,
        length: Int
    ): ByteArray {
        val out = ByteArrayOutputStream(5 + length)
        out.write(0x16)
        out.write(major.toInt())
        out.write(minor.toInt())
        out.write((length ushr 8) and 0xFF)
        out.write(length and 0xFF)
        out.write(source, offset, length)
        return out.toByteArray()
    }

    private fun looksLikeHttpRequest(data: ByteArray, length: Int): Boolean {
        if (length < 5) return false
        val head = String(data, 0, minOf(length, 8), Charsets.US_ASCII)
        return head.startsWith("GET ") ||
            head.startsWith("POST ") ||
            head.startsWith("HEAD ") ||
            head.startsWith("PUT ") ||
            head.startsWith("DELETE ") ||
            head.startsWith("OPTIONS ") ||
            head.startsWith("PATCH ")
    }

    private fun findHttpHostSplitOffset(data: ByteArray, length: Int): Int {
        // Search for "\r\nhost:" case-insensitively inside headers
        val target = "host:"
        var i = 0
        while (i + 7 < length) {
            if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte()) {
                val slice = String(data, i + 2, minOf(5, length - (i + 2)), Charsets.US_ASCII)
                if (slice.equals(target, ignoreCase = true)) {
                    var valueStart = i + 7
                    while (valueStart < length && data[valueStart] == ' '.code.toByte()) {
                        valueStart++
                    }
                    if (valueStart + 3 < length) {
                        return valueStart + 2
                    }
                    return -1
                }
            }
            i++
        }
        return -1
    }
}
