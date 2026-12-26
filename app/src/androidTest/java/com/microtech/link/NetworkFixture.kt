package com.microtech.link

import android.content.Context
import com.microtech.link.network.NetworkConnector
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Test APK only. Only the reserved fixture name goes to this loopback TLS origin. */
internal class NetworkFixture(
    scope: CoroutineScope,
    private val context: Context,
    variant: String,
    private val internet: NetworkConnector,
) : NetworkConnector, Closeable {
    private val loopback = InetAddress.getLoopbackAddress()
    private val listening: SSLServerSocket
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    val requests = AtomicInteger()
    val completed = AtomicInteger()
    val publicConnections = AtomicInteger()

    init {
        require(variant in setOf("valid", "wrong", "expired", "untrusted"))
        val leaf = context.assets.open("$variant.cer").use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
        val key = context.assets.open("$variant.pk8").use {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(it.readBytes()))
        }
        val password = charArrayOf()
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setKeyEntry("fixture", key, password, arrayOf(leaf))
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        managers.init(keys, password)
        val tls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        listening = tls.serverSocketFactory.createServerSocket(0, 8, loopback) as SSLServerSocket
        scope.launch(Dispatchers.IO) {
            while (isActive && !listening.isClosed) {
                val client = try {
                    listening.accept()
                } catch (failure: IOException) {
                    if (listening.isClosed) break
                    throw failure
                }
                clients.add(client)
                launch {
                    try {
                        client.use { serve(it) }
                    } catch (_: IOException) {
                        // Expected for TLS rejection, cancellation, or a forced BLE disconnect.
                    } finally {
                        clients.remove(client)
                    }
                }
            }
        }
    }

    override fun permits(host: String) = host == HOST || internet.permits(host)

    override suspend fun connect(host: String, track: (Socket) -> Unit): Socket {
        if (host != HOST) return internet.connect(host, track).also { publicConnections.incrementAndGet() }
        return Socket(loopback, listening.localPort).also { it.tcpNoDelay = true; track(it) }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 15_000
        val reader = client.getInputStream().bufferedReader(Charsets.US_ASCII)
        val request = reader.readLine() ?: return
        val path = request.substringAfter("GET ").substringBefore(" ")
        while (!reader.readLine().isNullOrEmpty()) Unit
        if (path == "/audio/320.mp3") {
            requests.incrementAndGet()
            val redirect = "HTTP/1.1 302 Found\r\nLocation: https://$HOST/cdn/320.mp3\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(redirect.toByteArray())
            return
        }
        val payload = when (path) {
            "/audio/128.mp3", "/cdn/320.mp3" -> context.assets.open(path.substringAfterLast('/')).use { it.readBytes() }
            "/account", "/catalog" -> """{"fixture":"${path.removePrefix("/")}","ok":true}""".toByteArray()
            "/cover" -> android.util.Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
                android.util.Base64.DEFAULT,
            )
            else -> null
        }
        val length = payload?.size ?: when (path) {
            "/delayed" -> {
                Thread.sleep(2500)
                128
            }
            "/bytes" -> 10 * 1024 * 1024
            "/short" -> 64 * 1024
            "/long/128" -> 16_000 * 1800
            "/long/320" -> 40_000 * 1800
            else -> return
        }
        requests.incrementAndGet()
        val output = client.getOutputStream()
        output.write("HTTP/1.1 200 OK\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray())
        val bytes = payload ?: ByteArray(65536) { (it * 31 + (it shr 8) + 165).toByte() }
        var sent = 0
        while (sent < length) {
            val count = minOf(length - sent, bytes.size)
            output.write(bytes, 0, count)
            sent += count
        }
        output.flush()
        completed.incrementAndGet()
    }

    override fun close() {
        listening.close()
        clients.forEach { it.close() }
    }

    private companion object {
        const val HOST = "bench.microtech.test"
    }
}
