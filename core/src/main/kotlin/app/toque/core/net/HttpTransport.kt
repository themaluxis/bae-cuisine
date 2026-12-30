package app.toque.core.net

/** Requête HTTP fournie par l'appli (ou par un faux dans les tests) : les clients restent en Kotlin pur. */
fun interface HttpTransport {
    /** Lève IOException si le serveur ne répond pas ; un refus (4xx, 5xx) est une réponse comme une autre. */
    fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply
}

class HttpReply(val code: Int, val body: String)
