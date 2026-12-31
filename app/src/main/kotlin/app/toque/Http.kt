package app.toque

import app.toque.core.i18n.tr
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Requêtes HTTP minimales. [get] (heure, avis) : corps, et heure du serveur (en-tête Date, 0 si absente). */
object Http {
    class Response(val body: String, val serverMs: Long)

    /**
     * Requête complète pour un serveur choisi par la personne (Mealie, IA) ou la communauté Toque : le refus (4xx, 5xx)
     * est rendu tel quel. Les redirections ne sont pas suivies : l'en-tête Authorization partirait ailleurs.
     */
    val transport = app.toque.core.net.HttpTransport { method, url, headers, body -> send(method, url, headers, body?.toByteArray(Charsets.UTF_8)) }

    fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, readTimeoutMs: Int = 30_000,
        maxBytes: Int = 8 * 1024 * 1024): app.toque.core.net.HttpReply {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = readTimeoutMs
            c.instanceFollowRedirects = false
            c.requestMethod = method
            c.setRequestProperty("User-Agent", userAgent)
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            val stream = (if (code >= 400) c.errorStream else c.inputStream) ?: return app.toque.core.net.HttpReply(code, "")
            stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IOException(tr("réponse trop grande"))
                }
                return app.toque.core.net.HttpReply(code, String(out.toByteArray(), Charsets.UTF_8))
            }
        } finally {
            c.disconnect()
        }
    }

    var userAgent = "BaeCuisine (Android; +https://github.com/rhaiza93/bae-cuisine)"

    /** Heure d'un serveur (en-tête Date, 0 si absente), sans lire la réponse ni suivre un portail de connexion. */
    fun serverDate(url: String, timeoutMs: Int): Long {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("User-Agent", userAgent)
            if (c.responseCode != 204) throw IOException(tr("réponse %d du serveur", c.responseCode))
            return c.date
        } finally {
            c.disconnect()
        }
    }

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 15_000, maxBytes: Int = 1024 * 1024): Response {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", app.toque.core.recipes.Cookomix.userAgent(url, userAgent))
            for ((k, v) in headers) c.setRequestProperty(k, v)
            val code = c.responseCode
            val date = c.date
            if (code != 200) throw app.toque.recipes.HttpStatusException(code)
            c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IOException(tr("réponse trop grande"))
                }
                return Response(String(out.toByteArray(), Charsets.UTF_8), date)
            }
        } finally {
            c.disconnect()
        }
    }
}
