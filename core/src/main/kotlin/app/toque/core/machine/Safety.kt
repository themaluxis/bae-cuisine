package app.toque.core.machine

import app.toque.core.i18n.tr
import app.toque.core.i18n.trKey
import app.toque.core.protocol.BoardCodec
import app.toque.core.protocol.BoardProgram
import app.toque.core.protocol.Direction
import app.toque.core.protocol.Mcc
import app.toque.core.protocol.Operation

/**
 * Règle unique « ce réglage chauffe », partagée par [Setting.heated], `StepMachine.heats` et les gardes du
 * téléphone (`WebService.heats`) : un cran de température, **ou** un programme qui chauffe par lui-même
 * (Vapeur, Rissoler), quel que soit le cran qu'on lui a donné. Deux copies de cette règle ont déjà divergé
 * (un Rissoler à `tempC = 0` passait pour froid côté téléphone) : il n'y en a plus qu'une.
 */
object Heating {
    fun heats(operation: Operation, temperatureLevel: Int): Boolean =
        operation == Operation.STEAM || operation == Operation.TOAST || temperatureLevel > 0
}

/** Accessoire monté dans le bol : il limite la vitesse autorisée. */
enum class Accessory(private val fr: String, val maxSpeed: Int) {
    BLADE(trKey("Lame"), 10),
    WHISK(trKey("Fouet"), 4);

    val label: String get() = tr(fr)
}

/**
 * Réglage machine transmis à la base pendant une phase.
 *
 * [program] et [smartTemperatureLevel] sont les deux voies par lesquelles un réglage atteint ce que
 * la base sait faire et que le trio vitesse / niveau / sens ne sait pas dire. Tous deux sont nuls
 * par défaut, et une base qui ne les connaît pas les refuse au lieu de les ignorer
 * (cf. `BoardCodec`) : c'est `BoardOffer` qui les pose, jamais un écran.
 *
 * @property program programme imposé de la base par lequel cette phase doit passer, ou `null` pour
 *   le réglage libre. Seule voie admise pour une phase chauffée à l'arrêt sur le Smart.
 * @property smartTemperatureLevel cran de la table **du fil** quand celle de l'application n'a pas
 *   la température voulue (les 40 °C du Smart) ; [temperatureLevel] reste alors le cran de
 *   l'application le plus proche en dessous, et la base vérifie la cohérence des deux.
 */
data class Setting(
    val operation: Operation,
    val speed: Int,
    val temperatureLevel: Int,
    val direction: Direction,
    val program: BoardProgram? = null,
    val smartTemperatureLevel: Int? = null,
) {
    val heated: Boolean get() = Heating.heats(operation, temperatureLevel)
    /**
     * Degr\u00e9s correspondant au cran demand\u00e9, **dans la table du Connect**.
     *
     * Règle de toute l'application, écrite ici parce que c'est ici qu'elle se lit : un
     * `temperatureLevel` est **toujours** un cran de la table du Connect ([Mcc.TEMPERATURE_LEVELS]),
     * quel que soit le robot piloté. La traduction vers la table de la base réelle se fait au seul
     * endroit qui touche le fil, `SmartCodec.smartLevelForToqueLevel`, et elle se fait **par valeur en
     * degrés**, pas par numéro de cran. Le cran 40 °C que la base Smart connaît en propre, absent de
     * la table d'origine, se demande donc à côté, par [smartTemperatureLevel] : ce que renvoie
     * `temperatureC` est alors le cran de l'application en dessous (37 °C), pas la consigne réelle.
     */
    val temperatureC: Int get() = Mcc.celsiusForLevel(temperatureLevel)
    val isRest: Boolean get() = operation == Operation.STOP

    companion object {
        val STOP = Setting(Operation.STOP, 0, 0, Direction.CLOCKWISE)
        fun rest(direction: Direction = Direction.CLOCKWISE) = Setting(Operation.STOP, 0, 0, direction)
    }
}

enum class JobKind(val fr: String) {
    MANUAL(trKey("Cuisson manuelle")),
    KNEAD(trKey("Pétrir")),
    STEAM(trKey("Vapeur")),
    TOAST(trKey("Rissoler")),
    TURBO(trKey("Turbo"));

    val label: String get() = tr(fr)
}

data class Phase(val setting: Setting, val durationMs: Long)

/**
 * Description complète d'un travail à exécuter. Les phases sont rejouées en boucle si
 * [cyclic] jusqu'à [totalMs], sinon enchaînées une seule fois.
 */
data class JobSpec(
    val kind: JobKind,
    val label: String,
    val phases: List<Phase>,
    val totalMs: Long,
    val cyclic: Boolean,
    val accessory: Accessory = Accessory.BLADE,
    val hotBlendConfirmed: Boolean = false,
)

/** Raison précise d'un refus, affichable telle quelle. */
data class Violation(val code: String, val message: String)

object Limits {
    const val MAX_SPEED_HEATED = 3
    const val MAX_SPEED_REVERSE = 3
    const val MAX_SPEED_KNEAD = 4
    const val HOT_C = 60
    /**
     * Seuil de la question « mixage chaud » : un palier sous [HOT_C]. Une base qui mesure par paliers (SKMC 1100 A1 :
     * 50, 55, 60 °C) annonce 55 °C jusqu'à 59 °C (correctif de Toque, issue #100).
     */
    const val HOT_BLEND_C = 55
    const val MAX_MS_HIGH_SPEED = 15 * 60_000L    // vitesse > 6
    const val MAX_MS_DEFAULT = 99 * 60_000L
    const val MAX_MS_KNEAD = 120_000L
    const val MAX_MS_TOAST = 840_000L
    const val MAX_MS_TURBO_PRESS = 3_000L
    const val MIN_MS = 1_000L
    /**
     * Charge nette minimale pour **démarrer** une chauffe, en grammes. Seuil repris tel quel de la route
     * téléphone (`WebService.warm`), qui le portait seule depuis l'origine : la résistance chauffe le fond
     * du bol, et un bol vide monte en température sans rien pour absorber l'énergie.
     */
    const val MIN_HEAT_LOAD_G = 150
    /**
     * « Le bol est-il vide ? », en grammes : un **zéro**, à la tolérance de la balance près, et rien de
     * plus. C'est le seul seuil que la règle locale ([SafetyPolicy.checkDryHeatStart]) a le droit de
     * juger, parce que c'est le seul dont la conclusion soit sûre — sous 15 g il n'y a rien dans le bol.
     *
     * **Ne pas y remonter [MIN_HEAT_LOAD_G].** Ces 150 g ont été écrits pour la route distante, où
     * personne ne voit le bol ; appliqués à toutes les origines ils refusaient, sur l'écran du robot et
     * sans aucune échappatoire, de faire fondre 80 g de beurre — et rendaient inlançable toute recette
     * qui commence par là (essai `dryHeatAllowsASmallButRealLoad`).
     */
    const val EMPTY_BOWL_G = 15
    /**
     * Net négatif au-delà duquel la **référence de bol vide** est contredite ([LoadState.referenceDoubtful]),
     * en grammes : sous −150 g, le chiffre n'est plus un bol vide mais une référence qui ne vaut plus.
     *
     * Pas −[EMPTY_BOWL_G] : un bol vide couvert se lit légitimement en négatif de quelques dizaines de
     * grammes — bouchon retiré (30 à 35 g), couvercle déverrouillé (15 g), relevés le 24/12 — et ces écarts
     * de matériel ne doivent pas faire taire la garde de chauffe à vide (`smartTheCapAndTheLockCannotFlipTheVerdict`).
     * 150 g, le seuil de charge de la route distante ([MIN_HEAT_LOAD_G]), est très au-dessus de ces écarts
     * et très au-dessous des dérives qui motivent la règle (tare de l'appli d'origine sur un bol plein,
     * bruit mesuré à 345 g d'une trame à l'autre sur le Smart). Choix de conception, pas une mesure.
     */
    const val DOUBTFUL_REFERENCE_G = 150
    /**
     * Température de départ la plus basse retenue pour borner une chauffe ([SafetyPolicy.muteProbeBudgetMs]).
     *
     * 0 °C, c'est-à-dire **la plus pessimiste possible pour de l'eau liquide** : rien n'est supposé de
     * l'eau du robinet, et ce choix ne peut qu'allonger le délai accordé à la sonde, jamais le raccourcir.
     */
    const val COLD_START_C = 0
    /**
     * Facteur de marge du même budget. Il n'a pas de contrepartie physique : c'est le prix payé pour ne
     * jamais couper une chauffe saine.
     *
     * 4 parce que le budget doit couvrir le pire départ que l'on sache nommer — un contenu sorti du
     * congélateur, dont la fonte absorbe plus d'énergie que ne lui en demande la montée jusqu'au plancher
     * de la sonde. Rien de matériel n'est déduit de ce chiffre : une marge trop large retarde le défaut,
     * elle ne le fabrique pas, et c'est le seul sens d'erreur acceptable ici.
     */
    const val PROBE_MUTE_MARGIN = 4
    /**
     * Rapport minimal entre la **consigne** d'une chauffe et le plancher de la sonde pour que la même
     * garde s'applique ([SafetyPolicy.muteProbeBudgetMs]).
     *
     * La puissance qui sert à calculer le budget se mesure consigne haute (100 °C au protocole), donc
     * résistance à plein régime d'un bout à l'autre de la montée. Près de sa consigne, la carte module :
     * sous une consigne voisine du plancher, une partie de la montée se ferait en régime réduit, la
     * puissance réelle serait inférieure à celle mesurée, le budget trop court — et la garde couperait
     * une cuisson saine. 2 veut dire : la fenêtre se referme au plus tard à mi-chemin de la consigne,
     * là où rien n'indique que la carte module déjà.
     *
     * Ce que cela coûte, et c'est assumé : **une sonde morte sous une consigne basse n'est pas
     * détectée.** Une garde qui crie à tort apprend à se méfier de toutes les alertes de l'appareil ;
     * le sens d'erreur retenu reste « ne coupe pas » plutôt que « coupe à tort ».
     */
    const val PROBE_MUTE_SETPOINT_FACTOR = 2
}

/**
 * De quoi borner la durée d'une chauffe au terme de laquelle une sonde muette est **en panne** et non
 * simplement sous son plancher de mesure. Les deux valeurs se relèvent dans la **même** chauffe
 * instrumentée (cf. le protocole de la tâche 12) et ne servent qu'ensemble : elles sont donc portées
 * ensemble, et leur absence est `null` tout court.
 *
 * Aucune valeur par défaut n'existe et il ne faut pas en inventer une (contrainte globale n° 8) : tant
 * que la mesure n'est pas faite, `ControllerConfig.probeHeatModel` vaut `null` et la garde est **inerte**.
 */
data class ProbeHeatModel(
    /**
     * Température en deçà de laquelle la base n'annonce rien (elle renvoie 0 °C). Estimée vers 37 °C,
     * **non mesurée** : c'est la première valeur non nulle vue dans la chauffe instrumentée qui la donne.
     */
    val floorC: Int,
    /**
     * Puissance de chauffe **utile**, exprimée en grammes-degrés par seconde (combien de grammes la
     * résistance élève d'un degré en une seconde). Cette unité évite d'écrire une chaleur massique :
     * la chauffe instrumentée la rend directement, `masse × (floorC − départ) / durée`.
     */
    val powerGCPerS: Double,
)

/**
 * Ce que l'on sait de la charge du bol, pour la seule règle qui s'y intéresse : la chauffe à vide.
 *
 * [netWeightG] est le poids **net**, bol déduit (`Snapshot.weightG`), et vaut `null` quand il n'est pas
 * connu (`Snapshot.weightKnown` faux : base qui pèse brut, bol vide jamais pesé). Jamais la lecture brute
 * `Snapshot.rawScaleG`, qui ne vaut que pour une différence et qu'aucun seuil absolu ne doit toucher.
 *
 * **Le sens de l'inconnu est ici l'inverse de celui de [HeatState], et ce n'est pas une incohérence.**
 * Pour la température, ignorer vaut « peut-être brûlant » : le mode sûr est de *refuser*, parce qu'une
 * lame lancée dans une soupe bouillante éclabousse. Pour le poids, ignorer vaut « on ne sait pas » et le
 * mode sûr est de *ne pas refuser* : un refus fondé sur l'ignorance interdirait toute chauffe sur un
 * Smart dont le bol vide n'a jamais été pesé, sans rien prouver — un poids inconnu ne dit pas que le bol
 * est vide. Dans les deux cas la règle choisit le défaut qui ne nuit pas ; les défauts diffèrent parce
 * que les dégâts diffèrent.
 */
data class LoadState(val netWeightG: Int? = null) {
    /**
     * Bol dont on sait — mesure à l'appui — qu'il n'a pas de quoi absorber une chauffe : un net au plus de
     * [Limits.EMPTY_BOWL_G], et pas sous [Limits.DOUBTFUL_REFERENCE_G] en négatif.
     *
     * **Un net franchement négatif n'en est pas un** (MAC-N1, audit du 28/12). Un contenu ne pèse pas moins
     * que rien : −300 g ne disent pas « bol vide », ils disent que la référence de bol vide ne vaut plus —
     * zéro de la carte déplacé par l'appli d'origine ou par un « Zéro », bruit de la balance (345 g mesurés
     * d'une trame à l'autre sur le Smart). Le prendre pour du vide refusait toute chauffe, sans confirmation
     * possible, à un bol plein ; c'est [referenceDoubtful], et la règle se tait comme devant tout poids inconnu.
     */
    val verifiedEmpty: Boolean get() = netWeightG != null && netWeightG in -Limits.DOUBTFUL_REFERENCE_G..Limits.EMPTY_BOWL_G

    /**
     * Le net contredit la mesure : franchement négatif, il prouve que la référence de bol vide est fausse.
     * À dire à la personne (repeser le bol vide), jamais à prendre pour un bol vide.
     */
    val referenceDoubtful: Boolean get() = netWeightG != null && netWeightG < -Limits.DOUBTFUL_REFERENCE_G

    companion object {
        /** Poids net non connu : la règle se tait (cf. KDoc de la classe). */
        val UNKNOWN = LoadState(null)
        /** Poids net connu, bol déduit. */
        fun net(grams: Int) = LoadState(grams)
    }
}

/**
 * Ce que l'on sait de la chaleur du contenu du bol.
 *
 * Sur une base dont la température mesurée n'est pas exploitable (le Smart renvoie 0 °C dès qu'elle
 * ne chauffe pas, contenu bouillant compris), une mesure nulle ou absente ne vaut **jamais**
 * « froid » : [mayBeHot] porte alors la présomption, armée par le contrôleur dès qu'une chauffe a
 * eu lieu. Une mesure positive, elle, reste exploitable sur les deux bases — **aucune surestimation n'a
 * été observée** (quatre cuissons, ce qui n'est pas une preuve) — et elle sert donc toujours.
 *
 * **Mais elle est un minorant, pas une température**, et une mesure *sous* 60 °C ne prouve rien :
 * [measured] ne doit jamais servir pour un Smart. Relevé sur ce robot le 28/12 (session « Sonde de
 * température du bol », journal de Bae et `/api/state` à 0,3 s) : la carte mesure bien en permanence — la
 * première valeur publiée arrive d'emblée à la vraie température, sans rampe — mais elle ne la **publie**
 * qu'à travers son régulateur, et l'**écrête à la consigne** : la même eau à 55 °C se lit 37 °C pendant
 * une cuisson dont la consigne est 37, et 55 °C pendant une cuisson à 90. Elle retombe à 0 au retrait du
 * bol (55 → 0 dans la même trame), à l'extinction, et 30 s après l'ordre d'arrêt (28 s après `FINISHED`) —
 * observé deux fois après une cuisson à 37 °C sur une eau à 55 °C, et **pas** après une cuisson à 90 : une
 * minuterie du firmware, pas une mesure. Un zéro veut donc dire « je ne sais pas » aussi bien que
 * « froid » — c'est tout l'objet de [mayBeHot], et la raison pour laquelle la présomption ne se lève que
 * sur déclaration de la personne (`MachineController.declareContentsNotHot`). L'appli d'origine, elle,
 * accorde le Turbo dès que la lecture est sous 60 : elle prend ce zéro pour du froid.
 *
 * **Conséquence sur la garde « mesuré ≥ 60 °C → Turbo refusé sec » : sous une consigne inférieure à
 * 60 °C, elle est muette par construction** — l'écrêtage interdit à la lecture d'atteindre le seuil, sur
 * un contenu à 90 °C compris. Elle reste une garde en plus, jamais une garde suffisante : sur une telle
 * base, ce cas n'est couvert que par [mayBeHot]. Ne jamais s'appuyer sur elle pour affaiblir la
 * présomption.
 */
data class HeatState(
    /** Température mesurée par la base, ou `null` quand on n'a aucun échantillon. */
    val measuredC: Int? = null,
    /** Contenu à traiter comme chaud faute de mesure exploitable. */
    val mayBeHot: Boolean = false,
) {
    /** Contenu chaud au sens des règles : mesuré chaud, ou présumé chaud. */
    val hot: Boolean get() = mayBeHot || (measuredC != null && measuredC >= Limits.HOT_C)

    /** Mixer vite demande un accord : mesuré à [Limits.HOT_BLEND_C] ou plus, ou présumé chaud. */
    val hotToBlend: Boolean get() = mayBeHot || blendC != null

    /** Température à citer dans la question du mixage chaud, ou `null` quand seule la présomption parle. */
    val blendC: Int? get() = measuredC?.takeIf { it >= Limits.HOT_BLEND_C }

    /** Température à citer dans un refus, ou `null` quand seule la présomption parle. */
    val shownC: Int? get() = measuredC?.takeIf { it >= Limits.HOT_C }

    companion object {
        /** Base dont la mesure est exploitable : elle dit tout, y compris le froid. */
        fun measured(celsius: Int?) = HeatState(celsius, mayBeHot = false)
    }
}

/**
 * Règles de sécurité. Reprend toutes les limites de l'appli d'origine (vitesse en chauffe,
 * sens inverse, durées, Turbo) et en ajoute : accessoire fouet, confirmation de mixage
 * chaud, températures uniquement issues de la table d'origine.
 */
object SafetyPolicy {

    fun checkSetting(
        setting: Setting,
        kind: JobKind,
        accessory: Accessory,
        heat: HeatState,
        hotBlendConfirmed: Boolean,
        codec: BoardCodec,
    ): List<Violation> {
        val v = ArrayList<Violation>(2)
        // Bornes de la base pilotée, jamais celles du Connect en dur.
        if (setting.speed !in 0..codec.maxSpeed)
            v += Violation("speed_range", tr("Vitesse hors plage (0 à %d)", codec.maxSpeed))
        if (setting.temperatureLevel !in 0 until codec.temperatureLevelCount)
            v += Violation("temp_range", tr("Température hors table"))
        if (v.isNotEmpty()) return v
        if (setting.isRest) return v

        val expectedOp = when (kind) {
            JobKind.MANUAL -> Operation.STANDARD
            JobKind.KNEAD -> Operation.KNEAD
            JobKind.STEAM -> Operation.STEAM
            JobKind.TOAST -> Operation.TOAST
            JobKind.TURBO -> Operation.TURBO
        }
        if (setting.operation != expectedOp) v += Violation("operation", tr("Opération incohérente avec le programme"))

        when (kind) {
            JobKind.MANUAL -> {
                if (setting.speed < 1) v += Violation("speed_min", tr("Vitesse minimale : 1"))
                if (setting.heated && setting.speed > Limits.MAX_SPEED_HEATED)
                    v += Violation("heated_speed", tr("En chauffe, vitesse %d maximum", Limits.MAX_SPEED_HEATED))
                if (setting.direction == Direction.COUNTER_CLOCKWISE && setting.speed > Limits.MAX_SPEED_REVERSE)
                    v += Violation("reverse_speed", tr("En sens inverse, vitesse %d maximum", Limits.MAX_SPEED_REVERSE))
            }
            JobKind.KNEAD -> {
                if (setting.speed > Limits.MAX_SPEED_KNEAD) v += Violation("knead_speed", tr("Pétrissage : vitesse 4 maximum"))
                if (setting.heated) v += Violation("knead_heat", tr("Pas de chauffe en pétrissage"))
            }
            JobKind.TOAST -> {
                if (setting.speed > 1) v += Violation("toast_speed", tr("Rissoler : vitesse 1 maximum"))
                if (setting.direction != Direction.COUNTER_CLOCKWISE) v += Violation("toast_dir", tr("Rissoler se fait en sens inverse"))
            }
            JobKind.STEAM -> {
                if (setting.speed > 1) v += Violation("steam_speed", tr("Vapeur : vitesse 1 maximum"))
            }
            JobKind.TURBO -> {
                if (setting.speed != 10) v += Violation("turbo_speed", tr("Turbo = vitesse 10"))
                if (setting.heated) v += Violation("turbo_heat", tr("Turbo sans chauffe uniquement"))
                if (setting.direction != Direction.CLOCKWISE) v += Violation("turbo_dir", tr("Turbo en sens normal uniquement"))
                // **Mesure chaude : refus sec, rien à confirmer.** Il y a ici un chiffre, pas une
                // présomption ; aucun appui ne le contredit.
                val measuredHot = heat.shownC
                if (measuredHot != null)
                    v += Violation("turbo_hot", if (codec.temperatureReliable)
                        tr("Turbo interdit : contenu à %d °C (≥ %d °C)", measuredHot, Limits.HOT_C)
                    // Base qui écrête sa publication à la consigne : le chiffre est un **minorant**, et le
                    // refus ne doit pas affirmer une précision qu'il n'a pas (cf. [HeatState]).
                    else tr("Turbo interdit : contenu à au moins %d °C (≥ %d °C)", measuredHot, Limits.HOT_C))
                // **Chaud seulement présumé : confirmable, comme le mixage rapide l'est déjà.** Le refus
                // sec d'avant était incohérent — un mixage confirmé à la vitesse 7 passait, le Turbo non,
                // pour le même geste en plus bref — et sur une base qui ne mesure rien il était
                // *permanent* : plus aucune recette contenant une étape Turbo ne pouvait aller au bout,
                // rien dans une recette ne sachant confirmer. La présomption se lève désormais par une
                // déclaration explicite (`MachineController.declareContentsNotHot`) ; ici, à défaut, un
                // accord explicite suffit. [HOT_BLEND] et non un code à part : c'est le même accord —
                // « j'agis sur un bol peut-être chaud » — et toutes les voies de confirmation le portent
                // déjà, écran, page du téléphone et pause de recette comprises.
                else if (heat.hot && !hotBlendConfirmed)
                    v += Violation(HOT_BLEND, tr("Le bol a chauffé et cette base ne mesure pas le refroidissement : confirmez le Turbo."))
            }
        }
        if (setting.speed > accessory.maxSpeed)
            v += Violation("accessory_speed", tr("%s : vitesse %d maximum", accessory.label, accessory.maxSpeed))
        if (accessory == Accessory.WHISK && kind == JobKind.TURBO)
            v += Violation("accessory_turbo", tr("Pas de Turbo avec le fouet"))
        if (kind != JobKind.TURBO && heat.hotToBlend && setting.speed >= 4 && !hotBlendConfirmed)
            v += Violation(HOT_BLEND, heat.blendC?.let {
                if (codec.temperatureReliable) tr("Contenu chaud (%d °C) : confirmez le mixage à vitesse %d", it, setting.speed)
                else tr("Contenu chaud (au moins %d °C) : confirmez le mixage à vitesse %d", it, setting.speed)
            } ?: tr("Le bol a chauffé et cette base ne mesure pas le refroidissement : confirmez le mixage à vitesse %d", setting.speed))
        // Croisement avec la base pilotée : un réglage qu'elle refuserait ne doit jamais atteindre le
        // fil (sinon `encodeTx` lève et le pilotage part en alerte interne, programme déjà commencé).
        if (!codec.supports(setting.operation))
            v += Violation("board_operation", tr("%s : programme absent de la base moteur de ce robot", kind.label))
        else if (!codec.accepts(
                setting.operation, setting.speed, setting.temperatureLevel, setting.direction,
                setting.program, setting.smartTemperatureLevel,
            )
        )
            v += Violation("board_setting", tr("Réglage refusé par la base moteur de ce robot"))
        return v
    }

    /** Durée maximale autorisée pour un travail, d'après son réglage le plus rapide. */
    fun maxDurationMs(spec: JobSpec): Long {
        val fastest = spec.phases.maxOfOrNull { it.setting.speed } ?: 0
        val base = if (fastest > 6) Limits.MAX_MS_HIGH_SPEED else Limits.MAX_MS_DEFAULT
        return when (spec.kind) {
            JobKind.KNEAD -> minOf(base, Limits.MAX_MS_KNEAD)
            JobKind.TOAST -> minOf(base, Limits.MAX_MS_TOAST)
            JobKind.TURBO -> Limits.MAX_MS_TURBO_PRESS
            else -> base
        }
    }

    fun checkJob(spec: JobSpec, heat: HeatState, codec: BoardCodec): List<Violation> {
        val v = ArrayList<Violation>()
        if (spec.phases.isEmpty()) v += Violation("no_phase", tr("Programme vide"))
        if (spec.phases.all { it.setting.isRest }) v += Violation("only_rest", tr("Aucune phase active"))
        if (spec.totalMs < Limits.MIN_MS) v += Violation("too_short", tr("Durée trop courte"))
        val max = maxDurationMs(spec)
        if (spec.totalMs > max) v += Violation("too_long", tr("Durée maximale : %s", formatDuration(max)))
        for (p in spec.phases) {
            if (p.durationMs <= 0) v += Violation("phase_duration", tr("Phase de durée nulle"))
            for (x in checkSetting(p.setting, spec.kind, spec.accessory, heat, spec.hotBlendConfirmed, codec))
                if (v.none { it.code == x.code }) v += x
        }
        return v
    }

    const val HOT_BLEND = "hot_blend"
    const val DRY_HEAT = "dry_heat"

    /**
     * Chauffe à vide : refus de **démarrer** une chauffe sur un bol dont la mesure dit qu'il est vide.
     *
     * Règle de l'appareil, pas d'un modèle : elle vaut pour le Connect comme pour le Smart. Elle ne
     * refuse que sur un poids net **connu** (cf. [LoadState]).
     *
     * **Au démarrage seulement, et c'est délibéré.** Elle n'est pas dans [checkSetting], qui est rejoué
     * à chaque changement de phase et à chaque reprise : une sauce qui réduit pendant 40 minutes passe
     * sous les 150 g sans rien faire d'anormal, et couper la chauffe en pleine phase serait une panne
     * fabriquée — pire à gérer que la réduction elle-même, puisque l'utilisateur a les yeux sur une
     * cuisson qu'il a lancée. En revanche une chauffe qui *commence* à vide ne doit jamais commencer.
     * Les appels sont donc placés aux seuls instants où une chauffe démarre : `startJob`, et un réglage
     * qui **introduit** la chauffe en cours de route (`adjust`). **Pas à la reprise après pause** : ce
     * site est écarté exprès, la reprise la plus fréquente suivant une ouverture de couvercle, et un
     * refus y enfermerait précisément la réduction que la règle ne doit pas tuer. Ne pas « réparer »
     * cette absence : `MachineController.resume` le redit sur place, et un essai l'interdit
     * (`dryHeatGatesTheStartAndNeverInterruptsACook`).
     */
    fun checkDryHeatStart(load: LoadState): Violation? =
        if (!load.verifiedEmpty) null
        else Violation(DRY_HEAT, tr("Le bol est vide : il n'y a rien à chauffer."))

    /**
     * Durée de chauffe commandée au-delà de laquelle une sonde restée à 0 °C est **en panne**, en
     * millisecondes ; `null` quand la règle ne peut rien conclure et doit se taire.
     *
     * Remplace le contrôle « 0 °C = sonde morte » que la tâche 7 a dû désactiver sur une base dont la
     * mesure n'est pas exploitable : là-bas un zéro au repos est normal, et refuser dessus interdisait
     * toute chauffe à vie, seule une chauffe faisant répondre la sonde.
     *
     * **Pourquoi pas un délai constant.** La base n'annonce rien sous un plancher
     * ([ProbeHeatModel.floorC]) et le temps pour l'atteindre dépend de la masse chauffée : quelques
     * dizaines de secondes pour 200 mL, plusieurs minutes pour 2 L. Un délai fixe serait soit assez large
     * pour ne rien protéger, soit une panne fabriquée en pleine cuisson. D'où une borne en fonction de la
     * masse : `marge × m × (plancher − départ) / puissance`.
     *
     * Elle se tait dans trois cas, et chacun est un `null` ici plutôt qu'un chiffre approché :
     *  - **masse inconnue** ([LoadState]) : sans masse il n'y a pas de borne. Sens de l'inconnu inverse de
     *    celui de [HeatState], pour la raison écrite dans le KDoc de [LoadState] ;
     *  - **masse sous [Limits.MIN_HEAT_LOAD_G]** : une chauffe n'y démarre pas ([checkDryHeatStart]), et
     *    quelques grammes de bruit sur un bol presque vide donneraient un budget de quelques secondes ;
     *  - **modèle non mesuré** : inerte plutôt que faux ;
     *  - **consigne trop basse** devant le plancher : la puissance du modèle est celle d'une résistance à
     *    plein régime, et elle ne vaut pas pour une montée qui s'achève près de la consigne
     *    (cf. [Limits.PROBE_MUTE_SETPOINT_FACTOR]).
     *
     * [setpointC] est la consigne **commandée**, en degrés de la table d'origine (`Setting.temperatureC`),
     * et non une température mesurée : c'est bien le régime demandé à la résistance qui est en cause.
     */
    fun muteProbeBudgetMs(load: LoadState, model: ProbeHeatModel?, setpointC: Int): Long? {
        val grams = load.netWeightG ?: return null
        if (grams < Limits.MIN_HEAT_LOAD_G) return null
        val m = model ?: return null
        if (m.powerGCPerS <= 0.0 || m.floorC <= Limits.COLD_START_C) return null
        if (setpointC < Limits.PROBE_MUTE_SETPOINT_FACTOR * m.floorC) return null
        val seconds = Limits.PROBE_MUTE_MARGIN * grams.toDouble() * (m.floorC - Limits.COLD_START_C) / m.powerGCPerS
        return (seconds * 1_000.0).toLong()
    }

    fun formatDuration(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "${s} s"
            s % 60 == 0L -> "${s / 60} min"
            else -> "${s / 60} min ${s % 60} s"
        }
    }
}

/** Programmes prédéfinis, repris de l'appli d'origine (valeurs du build 292). */
object Programs {
    private val CCW = Direction.COUNTER_CLOCKWISE
    private val CW = Direction.CLOCKWISE

    fun manual(
        speed: Int, temperatureLevel: Int, direction: Direction, durationMs: Long,
        accessory: Accessory = Accessory.BLADE, hotBlendConfirmed: Boolean = false, label: String = JobKind.MANUAL.label,
    ) = JobSpec(
        kind = JobKind.MANUAL,
        label = label,
        phases = listOf(Phase(Setting(Operation.STANDARD, speed, temperatureLevel, direction), durationMs)),
        totalMs = durationMs,
        cyclic = false,
        accessory = accessory,
        hotBlendConfirmed = hotBlendConfirmed,
    )

    /** Pétrir : 15 s inverse, repos, puis sens normal, vitesse 4. 45 s par défaut, 2 min max. */
    fun knead(durationMs: Long = 45_000L) = JobSpec(
        kind = JobKind.KNEAD,
        label = JobKind.KNEAD.label,
        phases = listOf(
            Phase(Setting(Operation.KNEAD, 4, 0, CCW), 15_000L),
            Phase(Setting.rest(CCW), 1_000L),
            Phase(Setting(Operation.KNEAD, 4, 0, CW), 104_000L),
        ),
        totalMs = durationMs,
        cyclic = true,
    )

    /**
     * Vapeur à 120 °C. Vitesse 0 : la lame ne tourne pas (l'appli d'origine la faisait parfois
     * tourner en vapeur, ce que beaucoup d'utilisateurs signalent).
     */
    fun steam(durationMs: Long = 20 * 60_000L) = JobSpec(
        kind = JobKind.STEAM,
        label = JobKind.STEAM.label,
        phases = listOf(Phase(Setting(Operation.STEAM, 0, 17, CW), durationMs)),
        totalMs = durationMs,
        cyclic = false,
    )

    /** Rissoler : 5 s vitesse 1 / 30 s pause, sens inverse, 130 °C. 7 min par défaut, 14 min max. */
    fun toast(durationMs: Long = 420_000L) = JobSpec(
        kind = JobKind.TOAST,
        label = JobKind.TOAST.label,
        phases = listOf(
            Phase(Setting(Operation.TOAST, 1, 19, CCW), 5_000L),
            Phase(Setting(Operation.TOAST, 0, 19, CCW), 30_000L),
        ),
        totalMs = durationMs,
        cyclic = true,
    )

    fun turboSetting() = Setting(Operation.TURBO, 10, 0, CW)
}
