package app.toque.core.ai

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Le port qui porte une [AiKeyOffer], ouvert seulement pendant que l'écran de la clé est affiché : une connexion à la
 * fois, une requête par connexion, en-têtes et corps bornés, dix secondes au plus. Sans lien avec le serveur du téléphone.
 */
class AiKeyServer(private val offer: AiKeyOffer, address: InetAddress) {
    private val socket = ServerSocket(0, 4, address)
    val port: Int get() = socket.localPort
    private val watchdog = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "bae-cle-garde").apply { isDaemon = true } }

    fun start() {
        thread(name = "bae-cle", isDaemon = true) {
            while (!socket.isClosed) {
                val s = try { socket.accept() } catch (_: IOException) { break }
                // un client qui envoie au compte-gouttes ne retient pas le port
                val guard = try { watchdog.schedule({ close(s) }, TOTAL_MS, TimeUnit.MILLISECONDS) } catch (_: Exception) { close(s); break }
                try {
                    s.soTimeout = 5_000
                    serve(s)
                } catch (_: Exception) {
                    // client parti ou requête illisible : la suivante
                } finally {
                    guard.cancel(false)
                    close(s)
                }
            }
        }
    }

    fun stop() {
        offer.close()
        try { socket.close() } catch (_: IOException) {}
        watchdog.shutdownNow()
    }

    private fun close(s: Socket) { try { s.close() } catch (_: IOException) {} }

    private fun serve(s: Socket) {
        val input = s.getInputStream().buffered()
        var budget = MAX_HEAD
        fun line(): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (--budget < 0) throw IOException("en-têtes trop longs")
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar())
            }
        }
        val first = line()?.split(' ') ?: return
        if (first.size != 3) return
        var length = 0
        while (true) {
            val h = line() ?: return
            if (h.isEmpty()) break
            if (h.substringBefore(':').trim().equals("Content-Length", true)) length = h.substringAfter(':').trim().toIntOrNull() ?: -1
        }
        val reply = if (length !in 0..AiKeyOffer.MAX_BODY) AiKeyOffer.Reply(413, "text/plain", ByteArray(0), emptyMap())
            else offer.handle(first[0], first[1].substringBefore('?'), body(input, length))
        val head = StringBuilder("HTTP/1.1 ${reply.status} ${if (reply.status == 200) "OK" else "Error"}\r\n")
        head.append("Content-Type: ${reply.type}\r\nContent-Length: ${reply.body.size}\r\nConnection: close\r\n")
        for ((k, v) in reply.headers) head.append("$k: $v\r\n")
        val out = s.getOutputStream()
        out.write(head.append("\r\n").toString().toByteArray(Charsets.US_ASCII))
        out.write(reply.body)
        out.flush()
    }

    private fun body(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var at = 0
        while (at < length) {
            val n = input.read(out, at, length - at)
            if (n < 0) throw IOException("corps coupé")
            at += n
        }
        return out
    }

    private companion object {
        const val MAX_HEAD = 8 * 1024
        const val TOTAL_MS = 10_000L
    }
}
