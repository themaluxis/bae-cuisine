package app.toque.core.time

/**
 * Dernière heure sûre, notée pendant que Bae tourne : le robot n'a pas de pile d'horloge et repart d'une date
 * ancienne à chaque allumage. Idée et règles d'aguiran (MrCuisineConnectCookomix, MIT).
 *
 * La note porte l'heure et le temps écoulé depuis l'allumage. Ce second nombre manque quand l'heure n'a été que
 * remise d'après la note précédente : elle est assez proche pour HTTPS, mais personne ne l'a confirmée.
 */
class LastClock(val wallMs: Long, val elapsedMs: Long? = null) {
    fun write(): String = if (elapsedMs == null) "$wallMs" else "$wallMs $elapsedMs"

    /** Heure à remettre à l'horloge, qui marque [nowMs] ; `null` si elle n'est pas en retard sur la note. */
    fun restoreTo(nowMs: Long): Long? = wallMs.takeIf { it >= MIN_PLAUSIBLE_MS && nowMs < it }

    /**
     * L'appli a redémarré, pas le robot : l'heure confirmée avant reste bonne. Cela se voit à ce que l'horloge et
     * le temps écoulé depuis l'allumage ont avancé d'autant.
     */
    fun stillGood(nowMs: Long, elapsedNowMs: Long): Boolean {
        val then = elapsedMs ?: return false
        val gone = elapsedNowMs - then
        return nowMs >= MIN_PLAUSIBLE_MS && gone >= 0 && Math.abs(nowMs - wallMs - gone) < TOLERANCE_MS
    }

    companion object {
        /** 1er janvier 2025 : en dessous, une heure (serveur ou horloge du robot) n'est pas crédible. */
        const val MIN_PLAUSIBLE_MS = 1_735_689_600_000L
        const val TOLERANCE_MS = 120_000L

        /** `null` : note absente ou abîmée. */
        fun parse(text: String): LastClock? {
            val n = text.trim().split(' ').map { it.toLongOrNull() ?: return null }
            return when (n.size) { 1 -> LastClock(n[0]); 2 -> LastClock(n[0], n[1]); else -> null }
        }
    }
}
