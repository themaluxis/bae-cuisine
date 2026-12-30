package app.toque.core.site

import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.json.Json
import app.toque.core.json.int
import app.toque.core.json.list
import app.toque.core.json.obj
import app.toque.core.json.str
import app.toque.core.net.HttpTransport
import app.toque.core.recipes.Recipe
import app.toque.core.recipes.RecipeCodec
import app.toque.core.recipes.RecipeSource
import java.io.IOException
import java.net.URLEncoder

/**
 * Recettes publiques de la communauté Toque (toqueapp.org), en lecture seule et sans compte. Même API que l'appli
 * Toque. Écrites par des particuliers : chaque réglage est à vérifier avant d'être lancé ([app.toque.core.recipes.Step.needsReview]),
 * et une recette dont un réglage n'est pas compris est écartée plutôt que montrée sans lui.
 */
class ToqueCommunity(private val transport: HttpTransport, private val baseUrl: String = "https://toqueapp.org") {
    class Page(val recipes: List<Recipe>, val nextPage: Int?)

    /** Toutes les recettes gardées ; [pause] entre deux pages. IOException : rien n'est rendu, on garde ce qu'on avait. */
    fun all(uiLang: String, pause: () -> Unit = {}): List<Recipe> {
        val out = LinkedHashMap<String, Recipe>()
        var page: Int? = 1
        var n = 0
        while (page != null) {
            if (++n > MAX_PAGES) throw IOException(tr("réponse trop grande"))
            val p = page(page, uiLang)
            for (r in p.recipes) out[r.id] = r
            page = p.nextPage?.takeIf { it > page!! }
            if (page != null) pause()
        }
        return out.values.toList()
    }

    fun page(number: Int, uiLang: String): Page {
        val lang = uiLang.substringBefore('-').lowercase()
        val r = transport.send("GET", "$baseUrl/api.php?a=community&page=$number&lang=" + URLEncoder.encode(lang, "UTF-8"),
            mapOf("Accept" to "application/json", "Accept-Language" to I18n.code), null)
        if (r.code !in 200..299) throw IOException(tr("réponse %d du serveur", r.code))
        val m = try { Json.parse(r.body).obj() } catch (_: Exception) { emptyMap() }
        if (m["recipes"] !is List<*>) throw IOException(tr("Réponse illisible du site"))
        return Page(m["recipes"].list().mapNotNull { recipe(it.obj(), lang) }, m.int("next_page"))
    }

    private fun recipe(m: Map<String, Any?>, lang: String): Recipe? {
        val id = m.str("id").orEmpty()
        if (!ID.matches(id)) return null
        // le site rend l'original quand il n'a pas de traduction : une langue que personne n'a choisie est écartée
        if (m.str("language").orEmpty() !in setOf("fr", lang)) return null
        val r = RecipeCodec.fromMap(m, RecipeSource.IMPORTED) ?: return null
        val settings = m["steps"].list().count { it.obj()["machine"] != null }
        if (settings == 0 || settings != r.machineSteps) return null
        return toReview(r.copy(source = RecipeSource.IMPORTED, favorite = false, image = photoUrl(m["site"].obj().str("image"))))
    }

    /** Photo servie par le site lui-même (petite version), jamais une autre adresse. */
    private fun photoUrl(url: String?): String {
        val prefix = "$baseUrl/uploads/recipes/"
        val m = url?.trim()?.takeIf { it.startsWith(prefix) }?.let { PHOTO.matchEntire(it.substring(prefix.length)) } ?: return ""
        return prefix + m.groupValues[1] + "-s." + m.groupValues[2]
    }

    companion object {
        /** Chaque réglage à vérifier, aussi pour une recette copiée par Toque avant le passage à Bae : lui ne le notait pas. */
        fun toReview(r: Recipe): Recipe = r.copy(steps = r.steps.map { it.copy(needsReview = it.machine != null) })

        const val ID_PREFIX = "toqueapp-"
        private const val MAX_PAGES = 100
        private val ID = Regex("toqueapp-\\d{1,9}")
        private val PHOTO = Regex("(r\\d{1,9}-[0-9a-f]{16})\\.(webp|jpg|png)")
    }
}
