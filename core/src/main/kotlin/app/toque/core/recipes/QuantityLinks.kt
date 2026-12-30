package app.toque.core.recipes

import java.text.Normalizer

/** Lecture des quantités écrites dans une liste d'ingrédients (extrait de Toque), pour [Portions]. */
internal object QuantityLinks {
    fun norm(s: String): String {
        val d = Normalizer.normalize(s.lowercase().replace('’', '\'').replace("œ", "oe").replace('ł', 'l'), Normalizer.Form.NFD)
        return d.replace(Regex("\\p{Mn}+"), "").replace(Regex("[^a-z0-9]+"), " ").trim()
    }

    private val FRACTIONS = mapOf('½' to 0.5, '¼' to 0.25, '¾' to 0.75, '⅓' to 1 / 3.0, '⅔' to 2 / 3.0)
    private val THOUSANDS = Regex("(?<=\\d)[ \\u00A0\\u202F](?=\\d{3}(?!\\d))")

    /** Quantité d'un ingrédient en nombre : « 1,5 », « 1 000 », « 1/2 », « ½ », « 1 ½ ». Autre chose : null. */
    fun parse(q: String): Double? {
        var t = q.trim().replace(THOUSANDS, "").replace(',', '.')
        var frac = 0.0
        FRACTIONS[t.lastOrNull()]?.let { f ->
            frac = f
            t = t.dropLast(1).trim()
            if (t.isEmpty()) return f
        }
        val base = Regex("(\\d+)\\s*/\\s*(\\d+)").matchEntire(t)?.let { m ->
            val b = m.groupValues[2].toDouble()
            if (b == 0.0) return null else m.groupValues[1].toDouble() / b
        } ?: t.toDoubleOrNull() ?: return null
        return (base + frac).takeIf { it >= 0 && !it.isNaN() }
    }

    private const val QTY = "(\\d{1,3}(?:[ \\u00A0\\u202F]\\d{3})+(?:[.,]\\d+)?|\\d+(?:[.,]\\d+)?(?:\\s*/\\s*\\d+)?(?:\\s+[½¼¾⅓⅔])?|[½¼¾⅓⅔])"
    private const val UNIT = "(kg|g|mg|l|cl|ml|c\\.\\s?s\\.|c\\.\\s?c\\.)"
    private val SPLIT_UNIT = Regex("$QTY\\s*$UNIT\\s+(.+)", RegexOption.IGNORE_CASE)
    private val SPLIT_COUNT = Regex("$QTY\\s+(.+)")

    /**
     * Sépare la quantité d'un ingrédient écrit d'un bloc, comme dans les recettes de l'appli
     * d'origine : « 100 g d’emmental » → 100 | g | d’emmental. Le texte affiché ne change pas.
     */
    fun split(i: Ingredient): Ingredient {
        if (i.qty.isNotBlank()) return i
        val n = i.name.trim()
        SPLIT_UNIT.matchEntire(n)?.let { m ->
            if (parse(m.groupValues[1]) != null) return i.copy(qty = m.groupValues[1], unit = m.groupValues[2], name = m.groupValues[3])
        }
        SPLIT_COUNT.matchEntire(n)?.let { m ->
            if (parse(m.groupValues[1]) != null) return i.copy(qty = m.groupValues[1], name = m.groupValues[2])
        }
        return i
    }
}
