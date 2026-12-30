package app.toque.core.cook

import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.recipes.Ingredient
import app.toque.core.recipes.Portions
import app.toque.core.recipes.Recipe
import app.toque.core.recipes.RecipeTranslator
import kotlin.math.roundToLong

/** Quantités ajustées et limite du bol (2,2 kg) : même calcul que POST /api/cook du robot simulé. */
object BowlLoad {
    const val MAX_G = 2200.0
    private val NUMBER = Regex("""^\s*[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?""")

    /** parseFloat() de JavaScript : nombre en tête de texte, 0 sinon. */
    fun parseFloatJs(s: String): Double = NUMBER.find(s)?.value?.trim()?.toDoubleOrNull() ?: 0.0

    /** Poids des ingrédients pesables (g, kg, ml, cl, l), en grammes. Fraction lue (« 1/2 l » = 500 g),
     *  bas de la fourchette, sinon le nombre en tête (« 200 env. »). */
    fun grams(r: Recipe): Double = r.allIngredients.sumOf { it ->
        val q = Quantity.parse(it.qty)?.low ?: parseFloatJs(it.qty.replace(",", "."))
        when (Norm.of(it.unit)) {
            "kg", "l" -> q * 1000
            "g", "ml" -> q
            "cl" -> q * 10
            else -> 0.0
        }
    }

    /** Facteur demandé ramené entre 0,25 et 4 (1 si absent ou illisible). */
    fun factor(scale: Any?): Double {
        val k = when (scale) {
            is Number -> scale.toDouble()
            is String -> scale.trim().toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        return if (k.isNaN() || k == 0.0) 1.0 else k.coerceIn(0.25, 4.0)
    }

    /** Message de refus si la recette ajustée dépasse le bol, sinon null. Une recette déjà au-delà (vapeur, four) sert de limite. */
    fun check(r: Recipe, k: Double): String? {
        if (k == 1.0) return null
        val base = grams(r)
        val load = base * k
        if (load <= maxOf(MAX_G, base)) return null
        val kg = (load / 100).roundToLong() / 10.0
        val num = if (I18n.code == "en") jsNumber(kg) else jsNumber(kg).replace(".", ",")
        return tr("Trop pour le bol : environ %s kg d'ingrédients (2,2 kg maximum). Fais-le en deux fois.", num)
    }

    /**
     * Recette ajustée : les pesées suivent, et le texte de chaque étape aussi (sinon il dit 200 g quand la
     * balance attend 380 g, COOK-M4 ; ou « 2 œufs » quand il en faut 4) ; les temps et réglages restent ceux de la recette.
     */
    fun scaled(r: Recipe, k: Double): Recipe {
        if (k == 1.0) return r
        val label = jsNumber((k * 100).roundToLong() / 100.0).replace(".", ",")
        val lang = languageOf(r)
        val ings = r.allIngredients
        return r.copy(
            title = r.title + " (×" + label + ")",
            steps = r.steps.map { s ->
                s.copy(text = scaleText(s.text, k, lang, ings), weigh = s.weigh?.let { w ->
                    w.copy(label = scaleText(w.label, k, lang, ings), grams = (w.grams * k).roundToLong().toInt())
                })
            },
        )
    }

    /** Langue des quantités de [r] : « 0,5 » et accords français pour une recette restée en français. */
    fun languageOf(r: Recipe): String = if (RecipeTranslator.looksFrench(r)) "fr" else I18n.code

    /** Toutes les quantités d'une étape : poids et volumes exacts (comme la balance), cuillerées et pièces arrondies. */
    fun scaleText(text: String, k: Double, language: String, ingredients: List<Ingredient>): String =
        if (k == 1.0) text else Portions.scaleCounts(Quantity.scaleMetric(text, k), k, language, ingredients)

    /** String(nombre) de JavaScript : « 2 » et non « 2.0 ». */
    fun jsNumber(d: Double): String = if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()
}
