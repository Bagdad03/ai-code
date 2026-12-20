package com.openai.codex.jetbrains.bridge

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/** glab follows GET redirects. Its fixed proxy may tunnel TLS to the approved origin only. */
internal class GlabOriginProxy(
    private val host: String,
    private val connect: (Socket, String) -> Unit = { socket, name ->
        socket.connect(InetSocketAddress(name, 443), 5_000)
    },
) : AutoCloseable {
    private val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0), 4) }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(4)
    val address: URI = URI("http://127.0.0.1:${server.localPort}")

    init {
        Thread.ofVirtual().start {
            try {
                while (!server.isClosed) {
                    val client = server.accept()
                    if (!slots.tryAcquire()) {
                        client.close()
                        continue
                    }
                    Thread.ofVirtual().start {
                        try {
                            tunnel(client)
                        } catch (_: IOException) {
                            // The glab process reports any request error.
                        } finally {
                            release(client)
                            slots.release()
                        }
                    }
                }
            } catch (_: IOException) {
                close()
            }
        }
    }

    private fun tunnel(client: Socket) {
        if (!track(client)) return
        client.soTimeout = 2_000
        val input = BufferedInputStream(client.getInputStream())
        val header = readHeader(input) ?: return
        val request = header.substringBefore("\r\n")
        if (!request.equals("CONNECT $host:443 HTTP/1.1", ignoreCase = true)) {
            client.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val upstream = Socket()
        try {
            if (!track(upstream)) return
            connect(upstream, host)
            client.soTimeout = 0
            val output = client.getOutputStream()
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            Thread.ofVirtual().start {
                try {
                    input.transferTo(upstream.getOutputStream())
                } catch (_: IOException) {
                    // Either peer can close the TLS tunnel.
                } finally {
                    release(upstream)
                }
            }
            upstream.getInputStream().transferTo(output)
        } finally {
            release(upstream)
        }
    }

    private fun track(socket: Socket): Boolean {
        sockets.add(socket)
        if (!server.isClosed) return true
        release(socket)
        return false
    }

    private fun release(socket: Socket) {
        runCatching { socket.close() }
        sockets.remove(socket)
    }

    override fun close() {
        runCatching { server.close() }
        sockets.forEach(::release)
    }

    private fun readHeader(input: BufferedInputStream): String? {
        val header = ByteArrayOutputStream()
        var end = 0
        repeat(8 * 1024) {
            val value = input.read()
            if (value < 0) return null
            header.write(value)
            end = (end shl 8) or value
            if (end == 0x0d0a0d0a) return header.toString(Charsets.US_ASCII)
        }
        return null
    }
}
