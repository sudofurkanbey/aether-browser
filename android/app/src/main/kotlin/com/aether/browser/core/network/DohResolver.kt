package com.aether.browser.core.network

import android.util.Base64
import android.util.LruCache
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection

/**
 * RFC 8484 Binary Wireformat (`application/dns-message`) + JSON Dual-Engine DoH Resolver.
 *
 * Queries direct IP literals (`1.1.1.1`, `1.0.0.1`, `8.8.8.8`, `9.9.9.9`) over HTTPS (Port 443)
 * using `Proxy.NO_PROXY` so it never loops back into the local proxy and completely bypasses
 * ISP UDP/53 DNS poisoning & transparent DNS hijacking.
 */
class DohResolver {

    data class DnsCacheEntry(
        val ipAddress: String,
        val expiresAtEpochMs: Long,
        val providerName: String
    )

    private val dnsCache = object : LruCache<String, DnsCacheEntry>(512) {}

    val resolvedCounter = AtomicInteger(0)
    val cacheHitCounter = AtomicInteger(0)
    val lastLatencyMs = AtomicLong(0L)

    @Volatile
    var lastResolvedDebug: String = "Ready"

    @Volatile
    var activeProvider: DohProvider = DohProvider.CLOUDFLARE

    enum class DohProvider(
        val id: String,
        val displayName: String,
        val wireUrl: String,
        val fallbackWireUrl: String,
        val bootstrapIp: String
    ) {
        CLOUDFLARE(
            id = "cloudflare",
            displayName = "Cloudflare 1.1.1.1 (RFC 8484 DoH)",
            wireUrl = "https://1.1.1.1/dns-query",
            fallbackWireUrl = "https://1.0.0.1/dns-query",
            bootstrapIp = "1.1.1.1"
        ),
        QUAD9_SECURE(
            id = "quad9",
            displayName = "Quad9 9.9.9.9 (Malware-Filtered DoH)",
            wireUrl = "https://9.9.9.9/dns-query",
            fallbackWireUrl = "https://149.112.112.112/dns-query",
            bootstrapIp = "9.9.9.9"
        ),
        GOOGLE(
            id = "google",
            displayName = "Google 8.8.8.8 (RFC 8484 DoH)",
            wireUrl = "https://8.8.8.8/dns-query",
            fallbackWireUrl = "https://8.8.4.4/dns-query",
            bootstrapIp = "8.8.8.8"
        );

        companion object {
            fun fromId(id: String): DohProvider =
                entries.firstOrNull { it.id == id } ?: CLOUDFLARE
        }
    }

    fun resolveHostBlocking(host: String): InetAddress {
        val cleanHost = host.trim().lowercase().removeSuffix(".")

        if (isIpLiteral(cleanHost)) {
            return InetAddress.getByName(cleanHost)
        }

        val now = System.currentTimeMillis()
        synchronized(dnsCache) {
            val cached = dnsCache.get(cleanHost)
            if (cached != null && cached.expiresAtEpochMs > now) {
                cacheHitCounter.incrementAndGet()
                return InetAddress.getByAddress(cleanHost, parseIpv4Bytes(cached.ipAddress))
            }
        }

        val startTime = System.currentTimeMillis()
        val primary = activeProvider

        // 1. Try Primary RFC 8484 Wireformat (POST / GET)
        var resolvedIp = queryRfc8484Wireformat(cleanHost, primary.wireUrl)
            ?: queryRfc8484Wireformat(cleanHost, primary.fallbackWireUrl)

        // 2. Try Secondary Cloudflare / Google RFC 8484 Wireformat if primary timed out
        if (resolvedIp.isNullOrBlank()) {
            resolvedIp = queryRfc8484Wireformat(cleanHost, DohProvider.CLOUDFLARE.wireUrl)
                ?: queryRfc8484Wireformat(cleanHost, DohProvider.GOOGLE.wireUrl)
                ?: queryCloudflareJsonFallback(cleanHost)
        }

        val elapsed = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
        lastLatencyMs.set(elapsed)

        if (!resolvedIp.isNullOrBlank() && isValidPublicIpv4(resolvedIp)) {
            resolvedCounter.incrementAndGet()
            lastResolvedDebug = "$cleanHost → $resolvedIp (${elapsed}ms)"
            synchronized(dnsCache) {
                dnsCache.put(
                    cleanHost,
                    DnsCacheEntry(
                        ipAddress = resolvedIp,
                        expiresAtEpochMs = now + 300_000L,
                        providerName = primary.displayName
                    )
                )
            }
            // Construct InetAddress with both hostname and resolved IP bytes so TLS SNI still knows the hostname!
            return InetAddress.getByAddress(cleanHost, parseIpv4Bytes(resolvedIp))
        }

        // Last resort only if completely unreachable
        val sysAddr = InetAddress.getByName(cleanHost)
        lastResolvedDebug = "$cleanHost → ${sysAddr.hostAddress} (Sistem DNS)"
        return sysAddr
    }

    /**
     * Executes a standard RFC 8484 DNS-over-HTTPS wireformat query (`application/dns-message`).
     */
    private fun queryRfc8484Wireformat(domain: String, endpointUrl: String): String? {
        val dnsQueryBytes = buildDnsWireQuery(domain)
        val base64UrlDns = Base64.encodeToString(
            dnsQueryBytes,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )

        var connection: HttpsURLConnection? = null
        return try {
            val url = URL("$endpointUrl?dns=$base64UrlDns")
            connection = (url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/dns-message")
                setRequestProperty("User-Agent", "Aether-DoH/2.0")
                connectTimeout = 3500
                readTimeout = 3500
                useCaches = false
            }

            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                val responseBytes = connection.inputStream.use { it.readBytes() }
                parseDnsWireResponseForARecord(responseBytes)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun queryCloudflareJsonFallback(domain: String): String? {
        var connection: HttpsURLConnection? = null
        return try {
            val encoded = java.net.URLEncoder.encode(domain, "UTF-8")
            val url = URL("https://1.0.0.1/dns-query?name=$encoded&type=A")
            connection = (url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Accept", "application/dns-json")
                connectTimeout = 3000
                readTimeout = 3000
            }
            if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(text)
                val answers = json.optJSONArray("Answer") ?: return null
                for (i in 0 until answers.length()) {
                    val rec = answers.getJSONObject(i)
                    if (rec.optInt("type") == 1) {
                        val ip = rec.optString("data")
                        if (isValidPublicIpv4(ip)) return ip
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Builds a standard 12-byte header + QNAME + QTYPE(A=1) + QCLASS(IN=1) DNS query message.
     */
    private fun buildDnsWireQuery(domain: String): ByteArray {
        val cleanDomain = domain.trim().removeSuffix(".")
        if (cleanDomain.isEmpty() || cleanDomain.length > 253) {
            throw IllegalArgumentException("Invalid domain length")
        }
        val out = ByteArrayOutputStream(64)
        // ID = 0x0000 (RFC 8484 recommends 0 for HTTP caching), Flags = 0x0100 (RD=1)
        out.write(byteArrayOf(0x00, 0x00, 0x01, 0x00))
        // QDCOUNT = 1, ANCOUNT = 0, NSCOUNT = 0, ARCOUNT = 0
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))

        val labels = cleanDomain.split(".")
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) {
                throw IllegalArgumentException("Invalid DNS label")
            }
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        out.write(0x00) // Root terminator

        // QTYPE = 1 (A), QCLASS = 1 (IN)
        out.write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        return out.toByteArray()
    }

    /**
     * Parses a binary DNS response and extracts the first valid IPv4 `A` record (`TYPE == 1`).
     */
    private fun parseDnsWireResponseForARecord(packet: ByteArray): String? {
        if (packet.size < 12) return null

        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        val anCount = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
        if (anCount <= 0) return null

        var offset = 12

        // Skip Question Section
        for (q in 0 until qdCount) {
            offset = skipDnsName(packet, offset)
            if (offset < 0 || offset + 4 > packet.size) return null
            offset += 4 // QTYPE (2) + QCLASS (2)
        }

        // Parse Answer Section
        for (a in 0 until anCount) {
            offset = skipDnsName(packet, offset)
            if (offset < 0 || offset + 10 > packet.size) return null

            val rType = ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
            val rdLength = ((packet[offset + 8].toInt() and 0xFF) shl 8) or (packet[offset + 9].toInt() and 0xFF)
            offset += 10

            if (offset + rdLength > packet.size) return null

            // TYPE 1 == IPv4 A Record (4 bytes)
            if (rType == 1 && rdLength == 4) {
                val b0 = packet[offset].toInt() and 0xFF
                val b1 = packet[offset + 1].toInt() and 0xFF
                val b2 = packet[offset + 2].toInt() and 0xFF
                val b3 = packet[offset + 3].toInt() and 0xFF
                val candidate = "$b0.$b1.$b2.$b3"
                if (isValidPublicIpv4(candidate)) {
                    return candidate
                }
            }
            offset += rdLength
        }
        return null
    }

    private fun skipDnsName(packet: ByteArray, startOffset: Int): Int {
        var pos = startOffset
        var hops = 0
        while (pos < packet.size && hops < 64) {
            val len = packet[pos].toInt() and 0xFF
            if (len == 0) {
                return pos + 1
            }
            // Compression pointer (top 2 bits == 11 -> 0xC0)
            if ((len and 0xC0) == 0xC0) {
                if (pos + 2 > packet.size) return -1
                return pos + 2
            }
            pos += 1 + len
            hops++
        }
        return -1
    }

    private fun isValidPublicIpv4(ip: String): Boolean {
        if (ip.isBlank()) return false
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255) return false
            octets[i] = v
        }
        val b0 = octets[0]
        val b1 = octets[1]
        // Block 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16,
        // 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved)
        if (b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 224) return false
        if (b0 == 100 && (b1 and 0xC0) == 64) return false
        if (b0 == 169 && b1 == 254) return false
        if (b0 == 172 && b1 in 16..31) return false
        if (b0 == 192 && b1 == 168) return false
        return true
    }

    private fun parseIpv4Bytes(ip: String): ByteArray {
        val parts = ip.split(".")
        return byteArrayOf(
            parts[0].toInt().toByte(),
            parts[1].toInt().toByte(),
            parts[2].toInt().toByte(),
            parts[3].toInt().toByte()
        )
    }

    fun clearCache() {
        synchronized(dnsCache) {
            dnsCache.evictAll()
        }
    }

    private fun isIpLiteral(input: String): Boolean {
        val ipv4Regex = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")
        return ipv4Regex.matches(input) || input == "localhost"
    }
}
