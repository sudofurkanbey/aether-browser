package com.aether.browser.core.network

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.aether.browser.core.security.MalwareShieldEngine
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * ByeDPI-Grade Local Loopback DPI-Bypass Proxy Server (127.0.0.1).
 *
 * Bypasses ISP DNS hijacking and stateful SNI / HTTP Host Deep Packet Inspection (DPI) locally on-device via:
 * 1. AndroidX `ProxyController` native Chromium C++ binding.
 * 2. RFC 8484 DoH resolution (`DohResolver`) to defeat UDP/53 DNS poisoning.
 * 3. Full TLS `ClientHello` inspection + `TLS Record Layer Splitting (tlsrec)` AND
 *    `Raw TCP Multi-Segment SNI Splitting` with `TCP_NODELAY = true`.
 */
class LocalDpiProxyServer(
    val dohResolver: DohResolver,
    private val malwareShield: MalwareShieldEngine
) {

    enum class FragmentationStrategy(
        val id: String,
        val title: String,
        val description: String
    ) {
        ADAPTIVE_SNI_SPLIT(
            id = "adaptive_sni",
            title = "SNI + TLS Record Split",
            description = "Splits TLS ClientHello across two TLS handshake records around the SNI host and dispatches separated TCP chunks."
        ),
        AGGRESSIVE_MICRO_CHUNKS(
            id = "aggressive_micro",
            title = "Pure TCP Micro-Chunk Split",
            description = "Slices ClientHello around the SNI offset into 4 micro TCP segments without altering TLS headers."
        ),
        PASSIVE_DOH_ONLY(
            id = "passive_doh",
            title = "Encrypted DNS Only (DoH)",
            description = "Disables packet splitting and relies strictly on RFC 8484 DNS-over-HTTPS resolution."
        );

        companion object {
            fun fromId(id: String): FragmentationStrategy =
                entries.firstOrNull { it.id == id } ?: ADAPTIVE_SNI_SPLIT
        }
    }

    private val executor = Executors.newCachedThreadPool()
    private val clientSlots = Semaphore(128)
    private val tlsRecFallbackHosts = ConcurrentHashMap<String, Long>()
    private val tlsRecFallbackTtlMs = 30 * 60 * 1000L
    private val maxTlsRecFallbackHosts = 256
    private var serverSocket: ServerSocket? = null
    val isRunning = AtomicBoolean(false)

    val fragmentedCounter = AtomicInteger(0)
    val activeConnectionsCounter = AtomicInteger(0)
    val autoHealCounter = AtomicInteger(0)
    val totalBytesCounter = AtomicLong(0L)

    @Volatile
    var currentStrategy: FragmentationStrategy = FragmentationStrategy.ADAPTIVE_SNI_SPLIT

    @Volatile
    private var boundChromiumPort: Int = 0

    val listenPort: Int
        get() = serverSocket?.localPort ?: 0

    fun startAndBind(onProxyReady: (() -> Unit)? = null) {
        val port = listenPort
        if (isRunning.get() && port > 0) {
            bindChromiumProxyController(port, onProxyReady)
            return
        }
        executor.execute {
            startServerLoop(onProxyReady)
        }
    }

    fun ensureHealthyOrHeal() {
        if (!isRunning.get() || serverSocket?.isClosed == true) {
            autoHealCounter.incrementAndGet()
            dohResolver.clearCache()
            boundChromiumPort = 0
            startAndBind()
        } else {
            val port = listenPort
            if (port > 0 && boundChromiumPort != port) {
                bindChromiumProxyController(port, null)
            }
        }
    }

    fun stopServer() {
        isRunning.set(false)
        boundChromiumPort = 0
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private fun startServerLoop(onProxyReady: (() -> Unit)?) {
        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 256)
            serverSocket = socket
            isRunning.set(true)

            val port = socket.localPort
            bindChromiumProxyController(port, onProxyReady)

            while (isRunning.get() && !socket.isClosed) {
                val clientSocket = try {
                    socket.accept()
                } catch (_: Exception) {
                    if (!isRunning.get()) break
                    continue
                }
                if (!clientSlots.tryAcquire()) {
                    clientSocket.close()
                    continue
                }
                try {
                    executor.execute {
                        try { handleClientConnection(clientSocket) }
                        finally { clientSlots.release() }
                    }
                } catch (_: Exception) {
                    clientSlots.release()
                    clientSocket.close()
                }
            }
        } catch (_: Exception) {
            isRunning.set(false)
        }
    }

    private fun bindChromiumProxyController(port: Int, onProxyReady: (() -> Unit)?) {
        if (boundChromiumPort == port && onProxyReady == null) {
            return
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                if (boundChromiumPort == port) {
                    onProxyReady?.invoke()
                    return@post
                }
                if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                    val proxyConfig = ProxyConfig.Builder()
                        .addProxyRule("127.0.0.1:$port")
                        .addBypassRule("127.0.0.1")
                        .addBypassRule("localhost")
                        .build()

                    boundChromiumPort = port
                    ProxyController.getInstance().setProxyOverride(
                        proxyConfig,
                        { runnable -> runnable.run() },
                        { onProxyReady?.invoke() }
                    )
                } else {
                    boundChromiumPort = port
                    onProxyReady?.invoke()
                }
            } catch (_: Exception) {
                onProxyReady?.invoke()
            }
        }
    }

    private fun isBlockedPrivateOrLoopback(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // CGNAT 100.64.0.0/10 & 0.0.0.0/8 & 127.0.0.0/8 & 169.254.0.0/16
            if (b0 == 0 || b0 == 127 || (b0 == 169 && b1 == 254) || (b0 == 100 && (b1 and 0xC0) == 64)) {
                return true
            }
        } else if (bytes.size == 16) {
            // IPv6 ULA fc00::/7
            if ((bytes[0].toInt() and 0xFE) == 0xFC) {
                return true
            }
        }
        return false
    }

    private fun isValidHostnameOrIp(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        for (ch in host) {
            val ok = (ch in 'a'..'z') ||
                (ch in 'A'..'Z') ||
                (ch in '0'..'9') ||
                ch == '.' || ch == '-' || ch == '_' || ch == ':' || ch == '[' || ch == ']'
            if (!ok) return false
        }
        return true
    }

    private fun handleClientConnection(client: Socket) {
        var upstream: Socket? = null
        activeConnectionsCounter.incrementAndGet()

        try {
            client.tcpNoDelay = true
            client.soTimeout = 15_000

            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val requestLine = readHttpHeaderLine(clientIn) ?: return
            var hostHeader = ""
            val extraClientHeaders = mutableListOf<String>()
            var headerBytes = requestLine.length
            while (true) {
                val line = readHttpHeaderLine(clientIn) ?: break
                if (line.isEmpty()) break
                headerBytes += line.length
                if (headerBytes > 32_768) return
                if (line.startsWith("Host:", ignoreCase = true)) {
                    hostHeader = line.substringAfter(":").trim()
                } else if (!line.startsWith("Proxy-", ignoreCase = true) &&
                    !line.startsWith("Connection:", ignoreCase = true)
                ) {
                    extraClientHeaders.add(line)
                }
            }
            client.soTimeout = 90_000

            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            if (method == "CONNECT") {
                val hostPort = target.split(":")
                val host = hostPort[0].trim()
                val port = hostPort.getOrNull(1)?.toIntOrNull() ?: 443

                if (!isValidHostnameOrIp(host) || port !in 1..65535) {
                    clientOut.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray())
                    clientOut.flush()
                    return
                }

                if (malwareShield.shouldBlockHost(host)) {
                    clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray())
                    clientOut.flush()
                    return
                }

                // 1. Resolve real IPv4 over RFC 8484 DoH and prevent SSRF against private/loopback ranges
                val resolvedAddress = dohResolver.resolveHostBlocking(host)
                if (isBlockedPrivateOrLoopback(resolvedAddress)) {
                    clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray())
                    clientOut.flush()
                    return
                }

                // 2. Open direct socket to target IP with TCP_NODELAY = true
                upstream = Socket(Proxy.NO_PROXY)
                upstream.tcpNoDelay = true
                upstream.keepAlive = true
                upstream.soTimeout = 90_000
                upstream.connect(InetSocketAddress(resolvedAddress, port), 12_000)

                // 3. Acknowledge CONNECT tunnel to Chromium
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                clientOut.flush()

                val upstreamIn = upstream.getInputStream()
                val upstreamOut = upstream.getOutputStream()

                // 4. Intercept & Split the initial TLS ClientHello packet
                val usedTlsRec = forwardInitialClientHelloWithDpiBypass(
                    clientIn = clientIn,
                    upstreamOut = upstreamOut,
                    sniHost = host
                )

                // 5. Full-duplex bidirectional pipe (detect immediate tlsrec rejection on first upstream read)
                val downStreamFuture = executor.submit {
                    try {
                        if (usedTlsRec) {
                            val firstBuf = ByteArray(16384)
                            val firstRead = try {
                                upstreamIn.read(firstBuf)
                            } catch (e: IOException) {
                                markHostForPureTcpFallback(host)
                                throw e
                            }
                            if (firstRead <= 0) {
                                markHostForPureTcpFallback(host)
                            } else {
                                if (firstRead >= 2 &&
                                    firstBuf[0] == 0x15.toByte() &&
                                    firstBuf[1] == 0x03.toByte()
                                ) {
                                    markHostForPureTcpFallback(host)
                                }
                                clientOut.write(firstBuf, 0, firstRead)
                                clientOut.flush()
                                totalBytesCounter.addAndGet(firstRead.toLong())
                                pipeStream(upstreamIn, clientOut)
                            }
                        } else {
                            pipeStream(upstreamIn, clientOut)
                        }
                    } catch (_: Exception) {
                    } finally {
                        try {
                            client.shutdownOutput()
                        } catch (_: Exception) {
                        }
                    }
                }

                try {
                    pipeStream(clientIn, upstreamOut)
                } catch (_: Exception) {
                }

                try {
                    downStreamFuture.get()
                } catch (_: Exception) {
                }
            } else {
                val parsedHost = hostHeader.substringBefore(":").trim()
                val parsedPort = hostHeader.substringAfter(":", "80").toIntOrNull() ?: 80
                if (!isValidHostnameOrIp(parsedHost) || parsedPort !in 1..65535 || target.contains('\r') || target.contains('\n')) {
                    clientOut.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray())
                    clientOut.flush()
                    return
                }
                if (malwareShield.shouldBlockHost(parsedHost)) {
                    clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray())
                    clientOut.flush()
                    return
                }
                val resolvedAddress = dohResolver.resolveHostBlocking(parsedHost)
                if (isBlockedPrivateOrLoopback(resolvedAddress)) {
                    clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray())
                    clientOut.flush()
                    return
                }
                upstream = Socket(Proxy.NO_PROXY)
                upstream.tcpNoDelay = true
                upstream.soTimeout = 90_000
                upstream.connect(InetSocketAddress(resolvedAddress, parsedPort), 12_000)
                val upstreamOut = upstream.getOutputStream()

                val relativePath = if (target.startsWith("http://") || target.startsWith("https://")) {
                    "/" + target.substringAfter("://").substringAfter("/", "")
                } else {
                    target
                }

                val safeExtraHeaders = extraClientHeaders.filter { !it.contains('\r') && !it.contains('\n') }
                val forwardedHeaders = if (safeExtraHeaders.isNotEmpty()) {
                    safeExtraHeaders.joinToString("\r\n") + "\r\n"
                } else {
                    ""
                }
                val firstPart = "$method $relativePath HTTP/1.1\r\nHost: ${parsedHost.take(2)}"
                val secondPart = "${parsedHost.drop(2)}\r\n${forwardedHeaders}Connection: close\r\n\r\n"
                upstreamOut.write(firstPart.toByteArray(Charsets.ISO_8859_1))
                upstreamOut.flush()
                upstreamOut.write(secondPart.toByteArray(Charsets.ISO_8859_1))
                upstreamOut.flush()

                pipeStream(upstream.getInputStream(), clientOut)
            }
        } catch (_: Exception) {
        } finally {
            try {
                upstream?.close()
            } catch (_: Exception) {
            }
            try {
                client.close()
            } catch (_: Exception) {
            }
            activeConnectionsCounter.decrementAndGet()
        }
    }

    private fun shouldUsePureTcpFallback(host: String): Boolean {
        val key = host.trim().lowercase()
        val recordedAt = tlsRecFallbackHosts[key] ?: return false
        if (System.currentTimeMillis() - recordedAt > tlsRecFallbackTtlMs) {
            tlsRecFallbackHosts.remove(key, recordedAt)
            return false
        }
        return true
    }

    private fun markHostForPureTcpFallback(host: String) {
        val key = host.trim().lowercase()
        if (key.isEmpty()) return
        val now = System.currentTimeMillis()
        if (tlsRecFallbackHosts.size >= maxTlsRecFallbackHosts) {
            tlsRecFallbackHosts.entries.removeIf { now - it.value > tlsRecFallbackTtlMs }
            if (tlsRecFallbackHosts.size >= maxTlsRecFallbackHosts) {
                val oldestKey = tlsRecFallbackHosts.entries.minByOrNull { it.value }?.key
                if (oldestKey != null) tlsRecFallbackHosts.remove(oldestKey)
            }
        }
        tlsRecFallbackHosts[key] = now
    }

    private fun sendPureTcpMicroSplit(
        buffer: ByteArray,
        bytesRead: Int,
        payloadStart: Int,
        sniSplitOffset: Int,
        sniEndOffset: Int,
        upstreamOut: OutputStream
    ) {
        val rawCut1 = 2
        val rawCut2 = (payloadStart + sniSplitOffset).coerceIn(rawCut1 + 1, bytesRead - 2)
        val rawCut3 = (payloadStart + sniEndOffset).coerceIn(rawCut2 + 1, bytesRead - 1)

        upstreamOut.write(buffer, 0, rawCut1)
        upstreamOut.flush()
        sleepMicros(4)

        upstreamOut.write(buffer, rawCut1, rawCut2 - rawCut1)
        upstreamOut.flush()
        sleepMicros(4)

        upstreamOut.write(buffer, rawCut2, rawCut3 - rawCut2)
        upstreamOut.flush()
        sleepMicros(4)

        upstreamOut.write(buffer, rawCut3, bytesRead - rawCut3)
        upstreamOut.flush()
    }

    /**
     * Reads the initial TLS ClientHello (including large 1800+ byte TLS 1.3 Post-Quantum ClientHellos)
     * and applies either ByeDPI TLS Record Layer Splitting (`tlsrec`) or Raw TCP Multi-Segment Splitting.
     * Returns `true` when 2-record TLS Record splitting (`tlsrec`) was applied for this connection.
     */
    private fun forwardInitialClientHelloWithDpiBypass(
        clientIn: InputStream,
        upstreamOut: OutputStream,
        sniHost: String
    ): Boolean {
        val buffer = ByteArray(16384)
        var bytesRead = clientIn.read(buffer)
        if (bytesRead <= 0) return false

        val strategy = currentStrategy
        if (strategy == FragmentationStrategy.PASSIVE_DOH_ONLY) {
            totalBytesCounter.addAndGet(bytesRead.toLong())
            upstreamOut.write(buffer, 0, bytesRead)
            upstreamOut.flush()
            return false
        }

        val isTlsHandshake = bytesRead >= 5 &&
            buffer[0] == 0x16.toByte() &&
            buffer[1] == 0x03.toByte()

        if (!isTlsHandshake) {
            totalBytesCounter.addAndGet(bytesRead.toLong())
            upstreamOut.write(buffer, 0, bytesRead)
            upstreamOut.flush()
            return false
        }

        val tlsMajor = buffer[1]
        val tlsMinor = buffer[2]
        val recordLen = ((buffer[3].toInt() and 0xFF) shl 8) or (buffer[4].toInt() and 0xFF)
        val expectedTotal = 5 + recordLen

        // If Chromium's TLS 1.3 ClientHello was larger than 1 TCP read (e.g. X25519MLKEM768),
        // read the remaining bytes of the first TLS record so we can split it cleanly.
        while (bytesRead < expectedTotal && expectedTotal <= buffer.size) {
            val extra = clientIn.read(buffer, bytesRead, expectedTotal - bytesRead)
            if (extra <= 0) break
            bytesRead += extra
        }

        totalBytesCounter.addAndGet(bytesRead.toLong())

        var usedTlsRec = false
        if (recordLen > 4 && expectedTotal <= bytesRead) {
            val payloadStart = 5
            val (sniSplitOffset, sniEndOffset) = findSniSplitOffsetsInPayload(
                buffer = buffer,
                payloadStart = payloadStart,
                payloadLen = recordLen,
                sniHost = sniHost
            )

            when (strategy) {
                FragmentationStrategy.ADAPTIVE_SNI_SPLIT -> {
                    if (shouldUsePureTcpFallback(sniHost)) {
                        sendPureTcpMicroSplit(
                            buffer = buffer,
                            bytesRead = bytesRead,
                            payloadStart = payloadStart,
                            sniSplitOffset = sniSplitOffset,
                            sniEndOffset = sniEndOffset,
                            upstreamOut = upstreamOut
                        )
                    } else {
                        // ByeDPI `--tlsrec 1+s --split 2`:
                        // Split single TLS Handshake Record into 2 valid TLS Handshake Records right after
                        // the 2nd character of the SNI hostname, and send the first 2 bytes separately!
                        val len1 = sniSplitOffset.coerceIn(2, recordLen - 2)
                        val len2 = recordLen - len1

                        val rec1 = buildTlsRecord(tlsMajor, tlsMinor, buffer, payloadStart, len1)
                        val rec2 = buildTlsRecord(tlsMajor, tlsMinor, buffer, payloadStart + len1, len2)

                        // TCP Segment 1: First 2 bytes of TLS Record 1
                        upstreamOut.write(rec1, 0, 2)
                        upstreamOut.flush()
                        sleepMicros(4)

                        // TCP Segment 2: Remainder of TLS Record 1 (cuts off inside SNI hostname!)
                        upstreamOut.write(rec1, 2, rec1.size - 2)
                        upstreamOut.flush()
                        sleepMicros(4)

                        // TCP Segment 3: TLS Record 2 (rest of SNI hostname + extensions)
                        upstreamOut.write(rec2)
                        if (bytesRead > expectedTotal) {
                            upstreamOut.write(buffer, expectedTotal, bytesRead - expectedTotal)
                        }
                        upstreamOut.flush()
                        usedTlsRec = true
                    }
                }

                FragmentationStrategy.AGGRESSIVE_MICRO_CHUNKS -> {
                    sendPureTcpMicroSplit(
                        buffer = buffer,
                        bytesRead = bytesRead,
                        payloadStart = payloadStart,
                        sniSplitOffset = sniSplitOffset,
                        sniEndOffset = sniEndOffset,
                        upstreamOut = upstreamOut
                    )
                }

                FragmentationStrategy.PASSIVE_DOH_ONLY -> {
                    upstreamOut.write(buffer, 0, bytesRead)
                    upstreamOut.flush()
                }
            }
            fragmentedCounter.incrementAndGet()
        } else {
            val splitPos = 2.coerceAtMost(bytesRead - 1)
            upstreamOut.write(buffer, 0, splitPos)
            upstreamOut.flush()
            sleepMicros(4)
            upstreamOut.write(buffer, splitPos, bytesRead - splitPos)
            upstreamOut.flush()
            fragmentedCounter.incrementAndGet()
        }
        return usedTlsRec
    }

    /**
     * Locates the exact SNI hostname bytes inside the ClientHello payload and returns
     * `(splitOffsetInsideSni, sniEndOffset)` relative to `payloadStart`.
     */
    private fun findSniSplitOffsetsInPayload(
        buffer: ByteArray,
        payloadStart: Int,
        payloadLen: Int,
        sniHost: String
    ): Pair<Int, Int> {
        val needle = sniHost.trim().lowercase().toByteArray(Charsets.US_ASCII)
        if (needle.size >= 3) {
            val endLimit = payloadStart + payloadLen - needle.size
            for (i in payloadStart..endLimit) {
                var matched = true
                for (j in needle.indices) {
                    if (buffer[i + j] != needle[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) {
                    val sniRelStart = i - payloadStart
                    // Split right after the first 2 characters of the domain name (ByeDPI 1+s / 2+s)
                    val splitAt = sniRelStart + (needle.size / 2).coerceAtLeast(2)
                    val endAt = (sniRelStart + needle.size).coerceAtMost(payloadLen - 1)
                    return Pair(splitAt, endAt)
                }
            }
        }
        val mid = (payloadLen / 2).coerceIn(2, payloadLen - 2)
        return Pair(mid, (mid + 8).coerceAtMost(payloadLen - 1))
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
        out.write((length shr 8) and 0xFF)
        out.write(length and 0xFF)
        out.write(source, offset, length)
        return out.toByteArray()
    }

    private fun sleepMicros(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: Exception) {
        }
    }

    private fun pipeStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16384)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            output.write(buf, 0, read)
            output.flush()
            totalBytesCounter.addAndGet(read.toLong())
        }
    }

    private fun readHttpHeaderLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 4096) break
        }
        return sb.toString()
    }
}
