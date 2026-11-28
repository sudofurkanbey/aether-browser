package com.aether.browser.core.network

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Full-Tunnel Userspace IPv4 NIO Engine for System-Wide Censorship Bypass.
 *
 * Intercepts all device traffic routed through the VPN TUN interface:
 * - UDP/53 (any destination DNS): Encrypted RFC 8484 DoH + instant empty NOERROR for AAAA/HTTPS records.
 * - UDP/443 (QUIC/HTTP3): Instant ICMP Port Unreachable so Chrome/Discord fall back to TCP/443 TLS.
 * - Other UDP (Discord voice, NTP, games): Non-blocking protected DatagramChannel NAT relay.
 * - TCP (all ports): Full RFC 793 userspace TCP state machine -> protected SocketChannel with
 *   ByeDPI TLS ClientHello / HTTP Host packet splitting via [DpiPacketSplitter].
 * - IPv6 TCP SYN: Instant IPv6 RST+ACK so Happy Eyeballs drops immediately to IPv4 without stalls.
 */
class AetherTunEngine(
    private val vpnService: VpnService,
    private val pfd: ParcelFileDescriptor,
    @Volatile var strategyId: String,
    @Volatile var dohProviderId: String
) {

    private data class TcpKey(
        val srcIp: Int,
        val srcPort: Int,
        val dstIp: Int,
        val dstPort: Int
    )

    private data class UdpKey(
        val srcIp: Int,
        val srcPort: Int,
        val dstIp: Int,
        val dstPort: Int
    )

    private data class PendingWrite(
        val buffer: ByteBuffer,
        val sendAtMs: Long
    )

    private data class CachedDns(
        val responseBytes: ByteArray,
        val expiresAtMs: Long
    )

    private enum class TcpState {
        CONNECTING,
        ESTABLISHED,
        CLOSING
    }

    private class TcpSession(
        val key: TcpKey,
        val srcIpBytes: ByteArray,
        val dstIpBytes: ByteArray,
        val channel: SocketChannel,
        var state: TcpState,
        var clientNextSeq: Long,
        var serverSeq: Long,
        var lastClientAck: Long,
        var clientWindow: Int,
        var selKey: SelectionKey? = null,
        var handshakeDone: Boolean = false,
        var handshakeStartedAtMs: Long = System.currentTimeMillis(),
        val initialBuf: ByteArrayOutputStream = ByteArrayOutputStream(2048),
        val outboundQueue: ArrayDeque<PendingWrite> = ArrayDeque(),
        var queuedBytes: Int = 0,
        var upstreamFinSent: Boolean = false,
        var clientFinReceived: Boolean = false,
        var readPausedForFlowControl: Boolean = false,
        var lastActiveMs: Long = System.currentTimeMillis()
    )

    private class UdpSession(
        val key: UdpKey,
        val srcIpBytes: ByteArray,
        val dstIpBytes: ByteArray,
        val channel: DatagramChannel,
        var selKey: SelectionKey? = null,
        var lastActiveMs: Long = System.currentTimeMillis()
    )

    private val running = AtomicBoolean(true)
    private val vpnIn = FileInputStream(pfd.fileDescriptor)
    private val vpnOut = FileOutputStream(pfd.fileDescriptor)
    private val tunOutLock = Any()

    private val inboundPackets = ConcurrentLinkedQueue<ByteArray>()
    private val selector: Selector = Selector.open()
    private val tcpSessions = HashMap<TcpKey, TcpSession>()
    private val udpSessions = HashMap<UdpKey, UdpSession>()
    private val dnsExecutor = Executors.newFixedThreadPool(4)
    private val dnsCache = LruCache<String, CachedDns>(512)
    private val dnsInFlight = ConcurrentHashMap<String, Boolean>()

    private var readerThread: Thread? = null
    private var nioThread: Thread? = null
    private var lastSweepMs = System.currentTimeMillis()

    fun start() {
        readerThread = Thread({
            val buf = ByteArray(32768)
            while (running.get()) {
                try {
                    val len = vpnIn.read(buf)
                    if (len <= 0) {
                        Thread.sleep(5)
                        continue
                    }
                    inboundPackets.add(buf.copyOf(len))
                    selector.wakeup()
                } catch (_: Exception) {
                    if (!running.get()) break
                    try {
                        Thread.sleep(10)
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        }, "AetherTunReader").apply {
            isDaemon = true
            start()
        }

        nioThread = Thread({
            val readBuf = ByteBuffer.allocate(1380)
            val udpReadBuf = ByteBuffer.allocate(4096)

            while (running.get()) {
                try {
                    val now = System.currentTimeMillis()
                    drainInboundPackets(now)
                    flushScheduledTcpWrites(now)

                    if (now - lastSweepMs >= 2000L) {
                        sweepIdleAndStalledSessions(now)
                        lastSweepMs = now
                    }

                    val timeoutMs = computeNextSelectTimeoutMs(System.currentTimeMillis())
                    selector.select(timeoutMs)
                    if (!running.get()) break

                    val iter = selector.selectedKeys().iterator()
                    while (iter.hasNext()) {
                        val key = iter.next()
                        iter.remove()
                        if (!key.isValid) continue

                        val att = key.attachment()
                        if (att is TcpSession) {
                            handleTcpChannelEvent(att, key, readBuf)
                        } else if (att is UdpSession) {
                            handleUdpChannelEvent(att, key, udpReadBuf)
                        }
                    }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "AetherNioCore").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            selector.wakeup()
        } catch (_: Exception) {
        }
        try {
            readerThread?.interrupt()
        } catch (_: Exception) {
        }
        try {
            nioThread?.interrupt()
        } catch (_: Exception) {
        }
        synchronized(tcpSessions) {
            tcpSessions.values.forEach {
                try {
                    it.channel.close()
                } catch (_: Exception) {
                }
            }
            tcpSessions.clear()
        }
        synchronized(udpSessions) {
            udpSessions.values.forEach {
                try {
                    it.channel.close()
                } catch (_: Exception) {
                }
            }
            udpSessions.clear()
        }
        try {
            selector.close()
        } catch (_: Exception) {
        }
        try {
            dnsExecutor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private fun drainInboundPackets(now: Long) {
        while (true) {
            val pkt = inboundPackets.poll() ?: break
            if (pkt.isEmpty()) continue
            val version = (pkt[0].toInt() and 0xFF) ushr 4
            when (version) {
                4 -> handleIpv4Packet(pkt, now)
                6 -> handleIpv6Packet(pkt)
            }
        }
    }

    private fun handleIpv6Packet(pkt: ByteArray) {
        // Drop IPv6 cleanly; if TCP SYN, send immediate IPv6 RST+ACK so Happy Eyeballs switches to IPv4 in <1ms.
        if (pkt.size < 60) return
        val nextHeader = pkt[6].toInt() and 0xFF
        if (nextHeader != 6) return
        val tcpFlags = pkt[53].toInt() and 0xFF
        val isSyn = (tcpFlags and 0x02) != 0
        val isAck = (tcpFlags and 0x10) != 0
        if (!isSyn || isAck) return

        val clientIp6 = pkt.copyOfRange(8, 24)
        val serverIp6 = pkt.copyOfRange(24, 40)
        val clientPort = readUint16(pkt, 40)
        val serverPort = readUint16(pkt, 42)
        val clientSeq = readUint32(pkt, 44)
        val rstAck = (clientSeq + 1L) and 0xFFFFFFFFL

        val rstPkt = ByteArray(60)
        // IPv6 Header (40 bytes)
        rstPkt[0] = 0x60.toByte()
        rstPkt[4] = 0x00.toByte()
        rstPkt[5] = 20.toByte() // Payload length = 20B TCP header
        rstPkt[6] = 6.toByte()  // Next header = TCP
        rstPkt[7] = 64.toByte() // Hop limit
        System.arraycopy(serverIp6, 0, rstPkt, 8, 16)
        System.arraycopy(clientIp6, 0, rstPkt, 24, 16)

        // TCP Header (20 bytes at offset 40)
        writeUint16(rstPkt, 40, serverPort)
        writeUint16(rstPkt, 42, clientPort)
        writeUint32(rstPkt, 44, 0L)
        writeUint32(rstPkt, 48, rstAck)
        rstPkt[52] = 0x50.toByte() // Data offset 5
        rstPkt[53] = 0x14.toByte() // RST | ACK
        writeUint16(rstPkt, 54, 0)
        val tcpChecksum = computeTcpChecksumIpv6(serverIp6, clientIp6, rstPkt, 40, 20)
        writeUint16(rstPkt, 56, tcpChecksum)
        writeToTun(rstPkt)
    }

    private fun handleIpv4Packet(pkt: ByteArray, now: Long) {
        if (pkt.size < 20) return
        val versionAndIhl = pkt[0].toInt() and 0xFF
        val ihl = (versionAndIhl and 0x0F) * 4
        if (ihl < 20 || pkt.size < ihl) return

        val totalLen = readUint16(pkt, 2).coerceAtMost(pkt.size)
        val protocol = pkt[9].toInt() and 0xFF
        val srcIp = pkt.copyOfRange(12, 16)
        val dstIp = pkt.copyOfRange(16, 20)

        when (protocol) {
            17 -> handleIpv4Udp(pkt, ihl, totalLen, srcIp, dstIp, now)
            6 -> handleIpv4Tcp(pkt, ihl, totalLen, srcIp, dstIp, now)
        }
    }

    private fun handleIpv4Udp(
        pkt: ByteArray,
        ihl: Int,
        totalLen: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
        now: Long
    ) {
        if (totalLen < ihl + 8) return
        val srcPort = readUint16(pkt, ihl)
        val dstPort = readUint16(pkt, ihl + 2)
        val udpLen = readUint16(pkt, ihl + 4)
        val payloadLen = (udpLen - 8).coerceAtMost(totalLen - (ihl + 8))
        if (payloadLen <= 0) return
        val payload = pkt.copyOfRange(ihl + 8, ihl + 8 + payloadLen)

        // 1. UDP/53 -> Intercept DNS regardless of target IP (10.215.173.2, 8.8.8.8, ISP DNS, etc.)
        if (dstPort == 53) {
            if (payloadLen > 12) {
                handleDnsQuery(payload, srcIp, dstIp, srcPort, dstPort)
            }
            return
        }

        // 2. UDP/443 (QUIC / HTTP3) -> Reject with ICMP Port Unreachable for instant TCP/443 DPI-split fallback
        if (dstPort == 443) {
            sendIcmpPortUnreachable(pkt, ihl, totalLen, srcIp, dstIp)
            return
        }

        // 3. Other UDP (Discord Voice, WhatsApp calls, NTP, games) -> DatagramChannel NAT relay
        val key = UdpKey(ipToInt(srcIp), srcPort, ipToInt(dstIp), dstPort)
        var session = udpSessions[key]
        if (session == null) {
            if (udpSessions.size >= 256) {
                evictOldestUdpSession()
            }
            try {
                val ch = DatagramChannel.open()
                ch.configureBlocking(false)
                vpnService.protect(ch.socket())
                val dstAddr = InetAddress.getByAddress(dstIp)
                ch.connect(InetSocketAddress(dstAddr, dstPort))
                val sk = ch.register(selector, SelectionKey.OP_READ)
                session = UdpSession(key, srcIp, dstIp, ch, sk, now)
                sk.attach(session)
                udpSessions[key] = session
            } catch (_: Exception) {
                return
            }
        }
        session.lastActiveMs = now
        try {
            session.channel.write(ByteBuffer.wrap(payload))
        } catch (_: Exception) {
            closeUdpSession(session)
        }
    }

    private fun handleDnsQuery(
        dnsQueryBytes: ByteArray,
        clientIp: ByteArray,
        dnsServerIp: ByteArray,
        clientPort: Int,
        dnsPort: Int
    ) {
        val qType = extractDnsQType(dnsQueryBytes)

        // Block IPv6 AAAA (28) and SVCB/HTTPS (65 -> QUIC Alt-Svc hints) with instant empty NOERROR
        if (qType == 28 || qType == 65) {
            val emptyResp = buildEmptyNoErrorDnsResponse(dnsQueryBytes)
            if (emptyResp != null) {
                sendUdpDnsReply(emptyResp, clientIp, dnsServerIp, clientPort, dnsPort, dnsQueryBytes)
            }
            return
        }

        val cacheKey = if (dnsQueryBytes.size > 2) {
            dnsQueryBytes.copyOfRange(2, dnsQueryBytes.size).contentHashCode().toString()
        } else {
            return
        }

        val now = System.currentTimeMillis()
        synchronized(dnsCache) {
            val cached = dnsCache.get(cacheKey)
            if (cached != null && cached.expiresAtMs > now) {
                sendUdpDnsReply(cached.responseBytes, clientIp, dnsServerIp, clientPort, dnsPort, dnsQueryBytes)
                return
            }
        }

        val tid = ((dnsQueryBytes[0].toInt() and 0xFF) shl 8) or (dnsQueryBytes[1].toInt() and 0xFF)
        val inflightKey = "$cacheKey:$clientPort:$tid"
        if (dnsInFlight.putIfAbsent(inflightKey, true) != null) return

        val currentDoh = dohProviderId
        dnsExecutor.execute {
            try {
                val answer = resolveOverDoh(dnsQueryBytes, currentDoh)
                if (answer != null && answer.size >= 12 && running.get()) {
                    synchronized(dnsCache) {
                        dnsCache.put(cacheKey, CachedDns(answer, System.currentTimeMillis() + 300_000L))
                    }
                    sendUdpDnsReply(answer, clientIp, dnsServerIp, clientPort, dnsPort, dnsQueryBytes)
                }
            } finally {
                dnsInFlight.remove(inflightKey)
            }
        }
    }

    private fun resolveOverDoh(dnsQueryBytes: ByteArray, providerId: String): ByteArray? {
        val endpoints = when (providerId) {
            "google" -> listOf(
                "https://8.8.8.8/dns-query",
                "https://8.8.4.4/dns-query",
                "https://1.0.0.1/dns-query",
                "https://1.1.1.1/dns-query"
            )
            "quad9" -> listOf(
                "https://9.9.9.9/dns-query",
                "https://149.112.112.112/dns-query",
                "https://1.0.0.1/dns-query",
                "https://8.8.8.8/dns-query"
            )
            else -> listOf(
                "https://1.0.0.1/dns-query",
                "https://1.1.1.1/dns-query",
                "https://8.8.8.8/dns-query",
                "https://8.8.4.4/dns-query"
            )
        }

        for (endpoint in endpoints) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 1500
                    readTimeout = 2000
                    useCaches = false
                    setRequestProperty("Content-Type", "application/dns-message")
                    setRequestProperty("Accept", "application/dns-message")
                    setRequestProperty("User-Agent", "Aether-DoH/2.0")
                }
                conn.outputStream.use { it.write(dnsQueryBytes) }
                if (conn.responseCode == 200) {
                    val resp = conn.inputStream.use { it.readBytes() }
                    if (resp.size >= 12) return resp
                }
            } catch (_: Exception) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    private fun extractDnsQType(query: ByteArray): Int {
        if (query.size < 16) return -1
        var pos = 12
        while (pos < query.size) {
            val labelLen = query[pos].toInt() and 0xFF
            if (labelLen == 0) {
                pos += 1
                break
            }
            if ((labelLen and 0xC0) == 0xC0) {
                pos += 2
                break
            }
            pos += 1 + labelLen
        }
        if (pos + 2 > query.size) return -1
        return readUint16(query, pos)
    }

    private fun buildEmptyNoErrorDnsResponse(query: ByteArray): ByteArray? {
        if (query.size < 12) return null
        val qdCount = readUint16(query, 4)
        if (qdCount != 1) return null
        var pos = 12
        while (pos < query.size) {
            val labelLen = query[pos].toInt() and 0xFF
            if (labelLen == 0) {
                pos += 1
                break
            }
            if ((labelLen and 0xC0) == 0xC0) {
                pos += 2
                break
            }
            pos += 1 + labelLen
        }
        val questionEnd = pos + 4
        if (questionEnd > query.size) return null

        val resp = ByteArray(questionEnd)
        System.arraycopy(query, 0, resp, 0, questionEnd)
        resp[2] = 0x81.toByte() // QR=1, RD=1
        resp[3] = 0x80.toByte() // RA=1, RCODE=0 (NOERROR)
        resp[6] = 0x00; resp[7] = 0x00 // ANCOUNT = 0
        resp[8] = 0x00; resp[9] = 0x00 // NSCOUNT = 0
        resp[10] = 0x00; resp[11] = 0x00 // ARCOUNT = 0
        return resp
    }

    private fun sendUdpDnsReply(
        answerBytes: ByteArray,
        clientIp: ByteArray,
        dnsServerIp: ByteArray,
        clientPort: Int,
        dnsPort: Int,
        originalQuery: ByteArray
    ) {
        val patchedAnswer = answerBytes.copyOf()
        patchedAnswer[0] = originalQuery[0]
        patchedAnswer[1] = originalQuery[1]
        val pkt = buildIpv4UdpPacket(dnsServerIp, clientIp, dnsPort, clientPort, patchedAnswer, patchedAnswer.size)
        writeToTun(pkt)
    }

    private fun sendIcmpPortUnreachable(
        origPkt: ByteArray,
        origIhl: Int,
        origTotalLen: Int,
        clientIp: ByteArray,
        dstIp: ByteArray
    ) {
        val quotedLen = (origIhl + 8).coerceAtMost(origTotalLen)
        val totalLen = 20 + 8 + quotedLen
        val out = ByteArray(totalLen)

        // IPv4 Header
        out[0] = 0x45.toByte()
        writeUint16(out, 2, totalLen)
        out[6] = 0x40.toByte()
        out[8] = 64.toByte()
        out[9] = 1.toByte() // ICMP
        System.arraycopy(dstIp, 0, out, 12, 4)
        System.arraycopy(clientIp, 0, out, 16, 4)
        writeUint16(out, 10, computeIpChecksum(out, 0, 20))

        // ICMP Type 3 (Destination Unreachable), Code 3 (Port Unreachable)
        out[20] = 3.toByte()
        out[21] = 3.toByte()
        System.arraycopy(origPkt, 0, out, 28, quotedLen)
        val icmpChecksum = computeIpChecksum(out, 20, 8 + quotedLen)
        writeUint16(out, 22, icmpChecksum)
        writeToTun(out)
    }

    private fun handleIpv4Tcp(
        pkt: ByteArray,
        ihl: Int,
        totalLen: Int,
        srcIp: ByteArray,
        dstIp: ByteArray,
        now: Long
    ) {
        if (totalLen < ihl + 20) return
        val dataOffset = ((pkt[ihl + 12].toInt() and 0xF0) ushr 4) * 4
        if (dataOffset < 20 || ihl + dataOffset > totalLen) return

        val srcPort = readUint16(pkt, ihl)
        val dstPort = readUint16(pkt, ihl + 2)
        val seq = readUint32(pkt, ihl + 4)
        val ack = readUint32(pkt, ihl + 8)
        val flags = pkt[ihl + 13].toInt() and 0xFF
        val tcpWin = readUint16(pkt, ihl + 14)

        val isFin = (flags and 0x01) != 0
        val isSyn = (flags and 0x02) != 0
        val isRst = (flags and 0x04) != 0
        val isAck = (flags and 0x10) != 0

        val payloadStart = ihl + dataOffset
        val payloadLen = (totalLen - payloadStart).coerceAtLeast(0)
        val key = TcpKey(ipToInt(srcIp), srcPort, ipToInt(dstIp), dstPort)

        if (isRst) {
            tcpSessions[key]?.let { closeTcpSession(it, sendRst = false) }
            return
        }

        if (isSyn && !isAck) {
            // Re-received SYN for an existing session -> reset old and reconnect cleanly
            tcpSessions[key]?.let { closeTcpSession(it, sendRst = false) }

            if (tcpSessions.size >= 512) {
                evictOldestTcpSession()
            }

            try {
                val ch = SocketChannel.open()
                ch.configureBlocking(false)
                val sock = ch.socket()
                vpnService.protect(sock)
                sock.tcpNoDelay = true
                sock.keepAlive = true
                val dstAddr = InetAddress.getByAddress(dstIp)
                val connectedImmediately = ch.connect(InetSocketAddress(dstAddr, dstPort))

                val serverIsn = Random.nextLong(100_000L, 2_000_000_000L)
                val session = TcpSession(
                    key = key,
                    srcIpBytes = srcIp,
                    dstIpBytes = dstIp,
                    channel = ch,
                    state = TcpState.CONNECTING,
                    clientNextSeq = (seq + 1L) and 0xFFFFFFFFL,
                    serverSeq = (serverIsn + 1L) and 0xFFFFFFFFL,
                    lastClientAck = (serverIsn + 1L) and 0xFFFFFFFFL,
                    clientWindow = tcpWin.coerceAtLeast(4096),
                    lastActiveMs = now
                )
                tcpSessions[key] = session

                if (connectedImmediately) {
                    onTcpChannelConnected(session, serverIsn)
                } else {
                    val sk = ch.register(selector, SelectionKey.OP_CONNECT)
                    sk.attach(session)
                    session.selKey = sk
                }
            } catch (_: Exception) {
                sendTcpResetPacket(srcIp, dstIp, srcPort, dstPort, ackSeq = (seq + 1L) and 0xFFFFFFFFL, seqNum = 0L)
            }
            return
        }

        val session = tcpSessions[key]
        if (session == null) {
            // Unknown non-SYN packet -> respond with RST if not already RST
            val ackNum = if (payloadLen > 0) (seq + payloadLen) and 0xFFFFFFFFL else seq
            sendTcpResetPacket(srcIp, dstIp, srcPort, dstPort, ackSeq = ackNum, seqNum = ack)
            return
        }

        session.lastActiveMs = now

        if (isAck) {
            session.clientWindow = tcpWin
            if (seqDiff(ack, session.lastClientAck) > 0 && seqDiff(ack, session.serverSeq) <= 0) {
                session.lastClientAck = ack
            }
            if (session.readPausedForFlowControl && canResumeUpstreamRead(session)) {
                session.readPausedForFlowControl = false
                setTcpInterestOps(session, add = SelectionKey.OP_READ, remove = 0)
            }
        }

        if (payloadLen > 0 && session.state != TcpState.CLOSING) {
            val diff = seqDiff(seq, session.clientNextSeq)
            var acceptedStart = -1
            var acceptedLen = 0
            if (diff == 0) {
                acceptedStart = payloadStart
                acceptedLen = payloadLen
            } else if (diff < 0 && payloadLen + diff > 0) {
                // Partial retransmission overlap
                acceptedStart = payloadStart - diff
                acceptedLen = payloadLen + diff
            }

            if (acceptedLen > 0) {
                session.clientNextSeq = (session.clientNextSeq + acceptedLen.toLong()) and 0xFFFFFFFFL
                processClientTcpPayload(session, pkt, acceptedStart, acceptedLen, now)
            }

            // Always ACK current clientNextSeq (handles both new data and duplicate retransmissions cleanly)
            sendTcpControlPacket(
                session = session,
                flags = 0x10, // ACK
                seqNum = session.serverSeq,
                ackNum = session.clientNextSeq
            )
        }

        if (isFin) {
            if (seq == session.clientNextSeq) {
                session.clientNextSeq = (session.clientNextSeq + 1L) and 0xFFFFFFFFL
            }
            sendTcpControlPacket(
                session = session,
                flags = 0x10, // ACK
                seqNum = session.serverSeq,
                ackNum = session.clientNextSeq
            )
            session.clientFinReceived = true
            if (session.handshakeDone && session.outboundQueue.isEmpty()) {
                try {
                    session.channel.shutdownOutput()
                } catch (_: Exception) {
                }
            }
            if (session.upstreamFinSent) {
                closeTcpSession(session, sendRst = false)
            } else {
                session.state = TcpState.CLOSING
            }
        }
    }

    private fun processClientTcpPayload(
        session: TcpSession,
        pkt: ByteArray,
        offset: Int,
        length: Int,
        now: Long
    ) {
        if (!session.handshakeDone) {
            if (session.initialBuf.size() == 0) {
                session.handshakeStartedAtMs = now
            }
            val remainingCap = (16384 - session.initialBuf.size()).coerceAtLeast(0)
            val toWrite = minOf(length, remainingCap)
            if (toWrite > 0) {
                session.initialBuf.write(pkt, offset, toWrite)
            }

            val accumulated = session.initialBuf.toByteArray()
            val isTls = accumulated.size >= 5 &&
                accumulated[0] == 0x16.toByte() &&
                accumulated[1] == 0x03.toByte()

            if (isTls) {
                val recLen = ((accumulated[3].toInt() and 0xFF) shl 8) or (accumulated[4].toInt() and 0xFF)
                val expectedTotal = 5 + recLen
                if (accumulated.size >= expectedTotal || accumulated.size >= 16384) {
                    flushInitialHandshakeBuffer(session, now)
                }
                // Otherwise wait up to 100ms in selector loop for trailing TCP segments of Chrome's ~1800B ClientHello
            } else {
                flushInitialHandshakeBuffer(session, now)
            }

            if (toWrite < length) {
                enqueueOutbound(session, pkt.copyOfRange(offset + toWrite, offset + length), now)
            }
            return
        }

        enqueueOutbound(session, pkt.copyOfRange(offset, offset + length), now)
    }

    private fun flushInitialHandshakeBuffer(session: TcpSession, now: Long) {
        if (session.handshakeDone) return
        session.handshakeDone = true
        val raw = session.initialBuf.toByteArray()
        session.initialBuf.reset()
        if (raw.isEmpty()) return

        val split = DpiPacketSplitter.splitInitialPayload(
            data = raw,
            length = raw.size,
            dstPort = session.key.dstPort,
            strategyId = strategyId
        )

        var delayMs = 0L
        for (seg in split.segments) {
            if (seg.isEmpty()) continue
            session.outboundQueue.addLast(PendingWrite(ByteBuffer.wrap(seg), now + delayMs))
            session.queuedBytes += seg.size
            if (split.wasSplit) {
                delayMs += 3L
            }
        }
        flushSessionOutbound(session, now)
    }

    private fun enqueueOutbound(session: TcpSession, bytes: ByteArray, now: Long) {
        if (bytes.isEmpty()) return
        session.outboundQueue.addLast(PendingWrite(ByteBuffer.wrap(bytes), now))
        session.queuedBytes += bytes.size
        flushSessionOutbound(session, now)
    }

    private fun flushScheduledTcpWrites(now: Long) {
        if (tcpSessions.isEmpty()) return
        val copy = tcpSessions.values.toList()
        for (session in copy) {
            if (!session.handshakeDone &&
                session.initialBuf.size() > 0 &&
                now - session.handshakeStartedAtMs >= 100L
            ) {
                flushInitialHandshakeBuffer(session, now)
            }
            if (session.outboundQueue.isNotEmpty()) {
                flushSessionOutbound(session, now)
            }
        }
    }

    private fun flushSessionOutbound(session: TcpSession, now: Long) {
        if (session.state == TcpState.CONNECTING) return
        try {
            while (session.outboundQueue.isNotEmpty()) {
                val head = session.outboundQueue.first()
                if (head.sendAtMs > now) {
                    break
                }
                val remBefore = head.buffer.remaining()
                val written = session.channel.write(head.buffer)
                val consumed = remBefore - head.buffer.remaining()
                session.queuedBytes = (session.queuedBytes - consumed).coerceAtLeast(0)
                if (head.buffer.hasRemaining()) {
                    setTcpInterestOps(session, add = SelectionKey.OP_WRITE, remove = 0)
                    return
                }
                session.outboundQueue.removeFirst()
                if (written < 0) break
            }
            if (session.outboundQueue.isEmpty()) {
                setTcpInterestOps(session, add = 0, remove = SelectionKey.OP_WRITE)
                if (session.clientFinReceived) {
                    try {
                        session.channel.shutdownOutput()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            closeTcpSession(session, sendRst = true)
        }
    }

    private fun handleTcpChannelEvent(session: TcpSession, key: SelectionKey, readBuf: ByteBuffer) {
        session.lastActiveMs = System.currentTimeMillis()
        try {
            if (key.isConnectable) {
                if (session.channel.finishConnect()) {
                    onTcpChannelConnected(session, (session.serverSeq - 1L) and 0xFFFFFFFFL)
                } else {
                    closeTcpSession(session, sendRst = true)
                }
                return
            }

            if (key.isValid && key.isWritable) {
                flushSessionOutbound(session, System.currentTimeMillis())
            }

            if (key.isValid && key.isReadable) {
                val inFlight = seqDiff(session.serverSeq, session.lastClientAck).coerceAtLeast(0)
                val maxAllowed = minOf(session.clientWindow.coerceAtLeast(1024), 32768)
                val avail = maxAllowed - inFlight
                if (avail < 1) {
                    session.readPausedForFlowControl = true
                    setTcpInterestOps(session, add = 0, remove = SelectionKey.OP_READ)
                    return
                }

                readBuf.clear()
                val readCap = minOf(1380, avail)
                readBuf.limit(readCap)
                val n = session.channel.read(readBuf)
                if (n < 0) {
                    if (!session.upstreamFinSent) {
                        session.upstreamFinSent = true
                        sendTcpControlPacket(
                            session = session,
                            flags = 0x11, // FIN | ACK
                            seqNum = session.serverSeq,
                            ackNum = session.clientNextSeq
                        )
                        session.serverSeq = (session.serverSeq + 1L) and 0xFFFFFFFFL
                    }
                    setTcpInterestOps(session, add = 0, remove = SelectionKey.OP_READ)
                    if (session.clientFinReceived) {
                        closeTcpSession(session, sendRst = false)
                    }
                } else if (n > 0) {
                    val data = ByteArray(n)
                    readBuf.flip()
                    readBuf.get(data)
                    val advWin = (65535 - session.queuedBytes).coerceIn(0, 65535)
                    val pkt = buildIpv4TcpPacket(
                        srcIp = session.dstIpBytes,
                        dstIp = session.srcIpBytes,
                        srcPort = session.key.dstPort,
                        dstPort = session.key.srcPort,
                        seqNum = session.serverSeq,
                        ackNum = session.clientNextSeq,
                        flags = 0x18, // PSH | ACK
                        window = advWin,
                        options = null,
                        payload = data,
                        payloadLen = n
                    )
                    session.serverSeq = (session.serverSeq + n.toLong()) and 0xFFFFFFFFL
                    writeToTun(pkt)
                }
            }
        } catch (_: Exception) {
            closeTcpSession(session, sendRst = true)
        }
    }

    private fun onTcpChannelConnected(session: TcpSession, serverIsn: Long) {
        session.state = TcpState.ESTABLISHED
        val synAckOptions = byteArrayOf(0x02, 0x04, 0x05, 0x78) // MSS = 1400, NO Window Scale
        val pkt = buildIpv4TcpPacket(
            srcIp = session.dstIpBytes,
            dstIp = session.srcIpBytes,
            srcPort = session.key.dstPort,
            dstPort = session.key.srcPort,
            seqNum = serverIsn,
            ackNum = session.clientNextSeq,
            flags = 0x12, // SYN | ACK
            window = 65535,
            options = synAckOptions,
            payload = null,
            payloadLen = 0
        )
        writeToTun(pkt)

        try {
            val ops = SelectionKey.OP_READ or (if (session.outboundQueue.isNotEmpty()) SelectionKey.OP_WRITE else 0)
            val sk = session.channel.register(selector, ops)
            sk.attach(session)
            session.selKey = sk
        } catch (_: Exception) {
            closeTcpSession(session, sendRst = true)
        }
    }

    private fun handleUdpChannelEvent(session: UdpSession, key: SelectionKey, buf: ByteBuffer) {
        session.lastActiveMs = System.currentTimeMillis()
        try {
            if (!key.isReadable) return
            buf.clear()
            val n = session.channel.read(buf)
            if (n > 0) {
                val payload = ByteArray(n)
                buf.flip()
                buf.get(payload)
                val pkt = buildIpv4UdpPacket(
                    srcIp = session.dstIpBytes,
                    dstIp = session.srcIpBytes,
                    srcPort = session.key.dstPort,
                    dstPort = session.key.srcPort,
                    payload = payload,
                    payloadLen = n
                )
                writeToTun(pkt)
            }
        } catch (_: Exception) {
            closeUdpSession(session)
        }
    }

    private fun setTcpInterestOps(session: TcpSession, add: Int, remove: Int) {
        val sk = session.selKey ?: return
        if (!sk.isValid) return
        val nextOps = (sk.interestOps() or add) and remove.inv()
        if (nextOps != sk.interestOps()) {
            sk.interestOps(nextOps)
        }
    }

    private fun canResumeUpstreamRead(session: TcpSession): Boolean {
        val inFlight = seqDiff(session.serverSeq, session.lastClientAck).coerceAtLeast(0)
        val maxAllowed = minOf(session.clientWindow.coerceAtLeast(1024), 32768)
        return (maxAllowed - inFlight) >= 1380
    }

    private fun closeTcpSession(session: TcpSession, sendRst: Boolean) {
        if (sendRst) {
            sendTcpControlPacket(
                session = session,
                flags = 0x14, // RST | ACK
                seqNum = session.serverSeq,
                ackNum = session.clientNextSeq
            )
        }
        tcpSessions.remove(session.key)
        try {
            session.selKey?.cancel()
        } catch (_: Exception) {
        }
        try {
            session.channel.close()
        } catch (_: Exception) {
        }
    }

    private fun closeUdpSession(session: UdpSession) {
        udpSessions.remove(session.key)
        try {
            session.selKey?.cancel()
        } catch (_: Exception) {
        }
        try {
            session.channel.close()
        } catch (_: Exception) {
        }
    }

    private fun sweepIdleAndStalledSessions(now: Long) {
        val staleTcp = tcpSessions.values.filter {
            val timeout = when {
                it.state == TcpState.CONNECTING -> 10_000L
                it.state == TcpState.CLOSING -> 5_000L
                else -> 90_000L
            }
            now - it.lastActiveMs > timeout
        }
        for (s in staleTcp) {
            closeTcpSession(s, sendRst = (s.state == TcpState.CONNECTING))
        }

        val staleUdp = udpSessions.values.filter { now - it.lastActiveMs > 45_000L }
        for (u in staleUdp) {
            closeUdpSession(u)
        }
    }

    private fun evictOldestTcpSession() {
        val oldest = tcpSessions.values.minByOrNull { it.lastActiveMs }
        if (oldest != null) {
            closeTcpSession(oldest, sendRst = false)
        }
    }

    private fun evictOldestUdpSession() {
        val oldest = udpSessions.values.minByOrNull { it.lastActiveMs }
        if (oldest != null) {
            closeUdpSession(oldest)
        }
    }

    private fun computeNextSelectTimeoutMs(now: Long): Long {
        var minTimeout = 200L
        for (session in tcpSessions.values) {
            if (!session.handshakeDone && session.initialBuf.size() > 0) {
                val rem = (100L - (now - session.handshakeStartedAtMs)).coerceIn(1L, 100L)
                if (rem < minTimeout) minTimeout = rem
            }
            val head = session.outboundQueue.firstOrNull()
            if (head != null && head.sendAtMs > now) {
                val rem = (head.sendAtMs - now).coerceIn(1L, 50L)
                if (rem < minTimeout) minTimeout = rem
            }
        }
        return minTimeout
    }

    private fun sendTcpControlPacket(session: TcpSession, flags: Int, seqNum: Long, ackNum: Long) {
        val advWin = (65535 - session.queuedBytes).coerceIn(0, 65535)
        val pkt = buildIpv4TcpPacket(
            srcIp = session.dstIpBytes,
            dstIp = session.srcIpBytes,
            srcPort = session.key.dstPort,
            dstPort = session.key.srcPort,
            seqNum = seqNum,
            ackNum = ackNum,
            flags = flags,
            window = advWin,
            options = null,
            payload = null,
            payloadLen = 0
        )
        writeToTun(pkt)
    }

    private fun sendTcpResetPacket(
        clientIp: ByteArray,
        serverIp: ByteArray,
        clientPort: Int,
        serverPort: Int,
        ackSeq: Long,
        seqNum: Long
    ) {
        val pkt = buildIpv4TcpPacket(
            srcIp = serverIp,
            dstIp = clientIp,
            srcPort = serverPort,
            dstPort = clientPort,
            seqNum = seqNum,
            ackNum = ackSeq,
            flags = 0x14, // RST | ACK
            window = 0,
            options = null,
            payload = null,
            payloadLen = 0
        )
        writeToTun(pkt)
    }

    private fun buildIpv4TcpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        window: Int,
        options: ByteArray?,
        payload: ByteArray?,
        payloadLen: Int
    ): ByteArray {
        val optLen = options?.size ?: 0
        val tcpHeaderLen = 20 + optLen
        val totalLen = 20 + tcpHeaderLen + payloadLen
        val pkt = ByteArray(totalLen)

        // IPv4 Header
        pkt[0] = 0x45.toByte()
        writeUint16(pkt, 2, totalLen)
        pkt[6] = 0x40.toByte() // Don't Fragment
        pkt[8] = 64.toByte()   // TTL
        pkt[9] = 6.toByte()    // TCP
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        writeUint16(pkt, 10, computeIpChecksum(pkt, 0, 20))

        // TCP Header at offset 20
        writeUint16(pkt, 20, srcPort)
        writeUint16(pkt, 22, dstPort)
        writeUint32(pkt, 24, seqNum)
        writeUint32(pkt, 28, ackNum)
        pkt[32] = (((tcpHeaderLen / 4) and 0x0F) shl 4).toByte()
        pkt[33] = (flags and 0xFF).toByte()
        writeUint16(pkt, 34, window)

        if (options != null && optLen > 0) {
            System.arraycopy(options, 0, pkt, 40, optLen)
        }
        if (payload != null && payloadLen > 0) {
            System.arraycopy(payload, 0, pkt, 20 + tcpHeaderLen, payloadLen)
        }

        val tcpChecksum = computeTcpUdpChecksumIpv4(
            srcIp = srcIp,
            dstIp = dstIp,
            protocol = 6,
            pkt = pkt,
            transportOffset = 20,
            transportLen = tcpHeaderLen + payloadLen
        )
        writeUint16(pkt, 36, tcpChecksum)
        return pkt
    }

    private fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
        payloadLen: Int
    ): ByteArray {
        val udpLen = 8 + payloadLen
        val totalLen = 20 + udpLen
        val pkt = ByteArray(totalLen)

        // IPv4 Header
        pkt[0] = 0x45.toByte()
        writeUint16(pkt, 2, totalLen)
        pkt[6] = 0x40.toByte()
        pkt[8] = 64.toByte()
        pkt[9] = 17.toByte()
        System.arraycopy(srcIp, 0, pkt, 12, 4)
        System.arraycopy(dstIp, 0, pkt, 16, 4)
        writeUint16(pkt, 10, computeIpChecksum(pkt, 0, 20))

        // UDP Header
        writeUint16(pkt, 20, srcPort)
        writeUint16(pkt, 22, dstPort)
        writeUint16(pkt, 24, udpLen)
        System.arraycopy(payload, 0, pkt, 28, payloadLen)
        val udpChecksum = computeTcpUdpChecksumIpv4(
            srcIp = srcIp,
            dstIp = dstIp,
            protocol = 17,
            pkt = pkt,
            transportOffset = 20,
            transportLen = udpLen
        )
        writeUint16(pkt, 26, if (udpChecksum == 0) 0xFFFF else udpChecksum)
        return pkt
    }

    private fun writeToTun(packet: ByteArray) {
        synchronized(tunOutLock) {
            if (!running.get()) return
            try {
                vpnOut.write(packet)
                vpnOut.flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun computeIpChecksum(buf: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun computeTcpUdpChecksumIpv4(
        srcIp: ByteArray,
        dstIp: ByteArray,
        protocol: Int,
        pkt: ByteArray,
        transportOffset: Int,
        transportLen: Int
    ): Int {
        var sum = 0
        sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
        sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
        sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
        sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
        sum += protocol
        sum += transportLen

        var i = transportOffset
        val end = transportOffset + transportLen
        while (i + 1 < end) {
            sum += ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (pkt[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun computeTcpChecksumIpv6(
        srcIp6: ByteArray,
        dstIp6: ByteArray,
        pkt: ByteArray,
        transportOffset: Int,
        transportLen: Int
    ): Int {
        var sum = 0
        var i = 0
        while (i < 16) {
            sum += ((srcIp6[i].toInt() and 0xFF) shl 8) or (srcIp6[i + 1].toInt() and 0xFF)
            sum += ((dstIp6[i].toInt() and 0xFF) shl 8) or (dstIp6[i + 1].toInt() and 0xFF)
            i += 2
        }
        sum += 6 // Next header TCP
        sum += transportLen

        var j = transportOffset
        val end = transportOffset + transportLen
        while (j + 1 < end) {
            sum += ((pkt[j].toInt() and 0xFF) shl 8) or (pkt[j + 1].toInt() and 0xFF)
            j += 2
        }
        if (j < end) {
            sum += (pkt[j].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun seqDiff(a: Long, b: Long): Int = (a - b).toInt()

    private fun ipToInt(ip: ByteArray): Int =
        ((ip[0].toInt() and 0xFF) shl 24) or
            ((ip[1].toInt() and 0xFF) shl 16) or
            ((ip[2].toInt() and 0xFF) shl 8) or
            (ip[3].toInt() and 0xFF)

    private fun readUint16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun readUint32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)

    private fun writeUint16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeUint32(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }
}
