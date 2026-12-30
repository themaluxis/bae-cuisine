package app.toque.core.machine

/**
 * État complet et immuable de la machine, envoyé à l'interface ~10 fois par seconde.
 * [toMap]/[fromMap] servent au passage entre processus (Bundle Android).
 */
data class Snapshot(
    val link: LinkState = LinkState.OFFLINE,
    val transportName: String = "",
    val transportUp: Boolean = false,
    val faultCode: String = "",
    val faultMessage: String = "",
    val hasSample: Boolean = false,
    val sampleAgeMs: Long = -1,
    val actualTempC: Int = 0,
    val targetTempC: Int = 0,
    val rpm: Int = 0,
    val speedLevel: Int = 0,
    /**
     * Poids **net** du contenu, bol déduit, comparable d'un robot à l'autre. Vaut 0 quand
     * [weightKnown] est faux : aucun seuil absolu ne doit alors s'appuyer dessus.
     *
     * **C'est le poids affiché, et il porte le zéro logiciel** posé par « Zéro » pendant une recette :
     * sur un bol plein tout juste remis à zéro, il vaut 0. Une règle de sécurité ne doit donc pas le
     * juger — pour cela, [netLoadG], qui porte le net vrai.
     */
    val weightG: Int = 0,
    /**
     * Le poids net est-il connu. Faux seulement sur une base qui pèse brut (`BoardCodec.scaleIsGross`)
     * et dont la référence de bol vide n'a pas encore été relevée : « poids inconnu », jamais « bol vide ».
     */
    val weightKnown: Boolean = true,
    /**
     * Le poids net **tel que la règle de chauffe à vide doit le juger**, en grammes, ou `null` quand il
     * n'est pas exploitable par elle. C'est le verdict du contrôleur lui-même
     * (`MachineController.loadForDryHeat`), publié parce que la route distante en a besoin et qu'elle ne
     * doit pas s'en fabriquer un à partir de [weightG].
     *
     * **Ce n'est pas [weightG], et la différence est tout l'intérêt du champ.** [weightG] est ce que
     * l'utilisateur voit : il porte le zéro logiciel posé par « Zéro » pendant une recette, et retombe
     * donc à 0 sur un bol plein. Celui-ci porte le net **vrai**, compté depuis la référence de bol vide,
     * qu'aucune tare ne déplace. Sans les deux, un « Zéro » appuyé en recette faisait refuser au
     * téléphone « le bol est vide » sur un bol de soupe.
     *
     * `null` vaut « on ne sait pas », jamais « le bol est vide » : la règle se tait alors (cf.
     * [LoadState]). C'est le cas sans échantillon, sans référence de bol vide, sur une balance que la
     * base annonce en défaut, et sur le Connect après une tare — là, c'est la carte qui garde le
     * décalage, et le net qu'elle annonce ne prouve plus rien.
     *
     * **Aucun autre lecteur n'a à s'en servir** : affichage, suivi des ajouts et alerte de surcharge ne
     * concluent pas « bol vide » d'un zéro.
     */
    // Défaut `null` : l'absence vaut « on ne sait pas », ici comme dans [fromMap]. Une carte
    // inter-processus incomplète ne doit jamais armer un seuil.
    val netLoadG: Int? = null,
    /**
     * Lecture **brute** de la balance, telle que la base l'annonce : le bol y est compris sur une base
     * qui pèse brut (`BoardCodec.scaleIsGross`), et il en est absent sur une base déjà tarée.
     *
     * **Valable seulement pour une différence entre deux lectures** — suivi d'un ajout, apprentissage du
     * poids du couvercle, progression de l'anneau lumineux — qu'un décalage constant ne fausse pas, et
     * qui continue donc de fonctionner avant même qu'une référence de bol vide soit connue. **Ne jamais
     * l'afficher ni le comparer à un seuil absolu** : pour cela, [weightG] et [weightKnown].
     */
    val rawScaleG: Int = 0,
    /**
     * Une remise à zéro a été demandée et **n'est pas encore tranchée** : le contrôleur attend que la
     * balance se taise, et il l'abandonnera si le contenu a changé entretemps (`MachineController`).
     *
     * Publié pour que les écrans écrivent « — » plutôt qu'un zéro qui n'est pas encore acquis. Le zéro
     * s'affichait jusqu'ici dès l'appui, côté interface, sans rien attendre : quand la tare était ensuite
     * abandonnée ou prise sur autre chose, l'écran avait déjà affirmé 0 g.
     */
    val tareWaiting: Boolean = false,
    /**
     * Référence de bol vide **mesurée** retenue par le contrôleur, en grammes, ou [NO_EMPTY_BOWL_REF]
     * quand il n'y en a pas. Publiée pour que l'application la conserve **à chaque fois qu'elle change** :
     * une référence abandonnée par doute ne doit pas renaître au redémarrage suivant.
     *
     * Vaut [NO_EMPTY_BOWL_REF] aussi quand le contrôleur travaille sur une référence seulement **déduite**
     * d'une tare honorée par la carte : celle-là ne vaut que pour la session (cf. `MachineController`), et
     * la conserver rendrait un bol vide « lourd et connu » au prochain allumage.
     *
     * **Peut être négative** : un bol vide pesé sur une carte tarée bas lit négatif, et c'est une référence
     * comme une autre. Aucun lecteur ne doit retrouver l'absence par le signe (cf. [NO_EMPTY_BOWL_REF]).
     */
    val emptyBowlG: Int = NO_EMPTY_BOWL_REF,
    /**
     * La même référence, **couvercle posé** : ce que pèse le bol vide dans la configuration où le robot
     * chauffe (la seule, l'appli d'origine interdisant la chauffe couvercle retiré). [NO_EMPTY_BOWL_REF]
     * quand elle n'a pas été mesurée — le poids net est alors annoncé inconnu couvercle fermé, jamais faux.
     *
     * Publiée pour être conservée, aux mêmes conditions que [emptyBowlG] : seule une référence mesurée
     * franchit un redémarrage.
     */
    val emptyBowlCoveredG: Int = NO_EMPTY_BOWL_REF,
    /**
     * Les **deux** pesées de bol vide existent-elles, mesurées, sur une base qui pèse brut ? Autrement
     * dit : une remise à zéro de la balance détruirait-elle, maintenant, un relevé que le propriétaire a
     * fait lui-même.
     *
     * Publié parce que la destruction est volontaire (`MachineController.observeTare` déclasse ou oublie
     * la paire) mais qu'elle était muette : les surfaces s'en servent pour **prévenir avant** ou pour
     * **dire après**, jamais pour conserver quoi que ce soit. **Toujours faux sur une base qui pèse net**
     * (le Connect) : `MachineController.snapshot` le conditionne à `BoardCodec.scaleIsGross`, parce qu'il
     * n'y a là ni pesée à faire ni référence à perdre.
     *
     * Ce n'est pas la négation de [emptyBowlRefsMissing] : les deux sont faux sur une base qui pèse net.
     */
    val emptyBowlRefsMeasured: Boolean = false,
    /**
     * Les deux pesées **manquent**, sur une base qui en a besoin pour annoncer un poids net.
     *
     * C'est l'état que le propriétaire a pris pour une panne de balance : la balance affiche « — »,
     * `/api/warm` refuse de chauffer et l'alerte de surcharge se tait, sans que rien le dise. Les surfaces
     * le consultent pour afficher un rappel **tant qu'il dure**, au lieu de le laisser au seul journal.
     * Faux sur une base qui pèse net, où le net est le brut et où il n'y a rien à peser.
     */
    val emptyBowlRefsMissing: Boolean = false,
    /**
     * **Référence de balance douteuse** : le net du moment est franchement négatif, ce qu'aucun contenu ne
     * peut faire (MAC-N1, `LoadState.referenceDoubtful`). La référence de bol vide ne vaut plus — zéro de la
     * carte déplacé par l'appli d'origine ou par un « Zéro », balance qui divague — et le poids est alors
     * **inconnu** pour la règle de chauffe à vide ([netLoadG] `null`), jamais « bol vide ».
     *
     * De quoi proposer de repeser le bol vide (Robot › Entretien) ; aucune règle ne s'y appuie pour autoriser.
     */
    val scaleReferenceDoubtful: Boolean = false,
    val scaleStable: Boolean = false,
    val scaleState: String = "",
    val lidOpen: Boolean = false,
    val bowlDetected: Boolean = false,
    val motorOn: Boolean = false,
    val heaterOn: Boolean = false,
    val boardErrorCode: Int = 0,
    val firmware: Int = 0,
    val rxHex: String = "",
    val jobActive: Boolean = false,
    val jobKind: String = "",
    val jobLabel: String = "",
    val jobState: String = "",
    val pauseReason: String = "",
    val endReason: String = "",
    /** Programme fini par un Stop pendant l'arrêt final : rien ne doit enchaîner après (cf. MachineEvent.byStop). */
    val endedByStop: Boolean = false,
    val phaseIndex: Int = 0,
    val phaseCount: Int = 0,
    val elapsedMs: Long = 0,
    val totalMs: Long = 0,
    val remainingMs: Long = 0,
    val waitingStop: Boolean = false,
    val jobSpeed: Int = 0,
    val jobTempLevel: Int = 0,
    val jobReverse: Boolean = false,
    val accessory: String = Accessory.BLADE.name,
    val hotBlendConfirmed: Boolean = false,
    /** Contenu présumé chaud, sur une base qui ne mesure pas le refroidissement (cf. `MachineController`). */
    val contentMayBeHot: Boolean = false,
    /**
     * La température annoncée par la base est-elle exploitable (`BoardCodec.temperatureReliable`) ?
     *
     * Fausse sur le Smart, dont la base renvoie 0 °C hors chauffe, bol bouillant compris. [actualTempC]
     * ne doit alors **jamais** être affiché comme une mesure : une lecture positive reste vraie (la base
     * sous-estime, elle ne surestime pas), mais un 0 ne dit rien. Les afficheurs montrent « — » plutôt
     * qu'un chiffre faux ; les règles passent par [hot] et [contentMayBeHot].
     */
    val tempReliable: Boolean = true,
    val turboActive: Boolean = false,
    val wireOperation: String = "STOP",
    val wireSpeed: Int = 0,
    val wireTempLevel: Int = 0,
    val txHex: String = "",
    val txFrames: Long = 0,
    val rxFrames: Long = 0,
    val invalidFrames: Long = 0,
) {
    /**
     * Lecture de la balance **à n'utiliser que pour une différence** entre deux instants : suivi d'un
     * ajout ([app.toque.core.cook.CookEngine]), apprentissage du poids du couvercle ([LidTracker]),
     * progression de l'anneau lumineux. Un décalage constant ne fausse pas une différence.
     *
     * Vaut le poids net quand il est connu, et sinon la lecture brute : les suivis continuent donc de
     * fonctionner sur une base qui pèse brut avant même qu'une référence de bol vide soit relevée — un
     * [weightG] figé à 0 les tuerait. **Ne jamais l'afficher ni la comparer à un seuil absolu** : elle
     * ne dit pas la même chose selon [weightKnown].
     */
    val trendWeightG: Int get() = if (weightKnown) weightG else rawScaleG

    /**
     * La charge du bol **telle que la règle de chauffe à vide doit la voir**, et le seul endroit où cette
     * traduction s'écrit.
     *
     * Elle existait en deux exemplaires — la route du téléphone et l'écran manuel —, tous deux construits
     * sur [weightKnown], qui ne sait rien d'une tare : un bol plein qu'on venait de tarer s'y voyait
     * refuser la chauffe alors que le contrôleur, lui, l'acceptait. Un seul exemplaire, dans le module
     * qui porte la règle, et les deux consommateurs s'y rangent.
     */
    val heatLoad: LoadState get() =
        netLoadG?.let { LoadState.net(it) } ?: LoadState.UNKNOWN

    val ready: Boolean get() = link == LinkState.READY && faultCode.isEmpty()
    val hasFault: Boolean get() = faultCode.isNotEmpty()
    val state: JobState? get() = if (jobState.isEmpty()) null else JobState.valueOf(jobState)
    val kind: JobKind? get() = if (jobKind.isEmpty()) null else JobKind.valueOf(jobKind)
    val running: Boolean get() = state == JobState.RUNNING || state == JobState.STARTING || state == JobState.STOPPING
    val busy: Boolean get() = running || state == JobState.PAUSED || turboActive
    /** Bol retiré, et pas seulement couvercle ouvert : la base signale « couvercle ouvert » dans les deux cas. */
    val bowlRemoved: Boolean get() = hasSample && lidOpen && !bowlDetected
    /** Contenu à traiter comme chaud : mesuré chaud, ou présumé chaud faute de mesure exploitable. */
    val hot: Boolean get() = contentMayBeHot || (hasSample && actualTempC >= Limits.HOT_C)
    /** Mixer vite demandera un accord : un palier plus tôt que [hot] (cf. [Limits.HOT_BLEND_C]). */
    val hotToBlend: Boolean get() = contentMayBeHot || (hasSample && actualTempC >= Limits.HOT_BLEND_C)

    /**
     * Ce que les règles doivent savoir de la chaleur du contenu, d'après ce cliché.
     *
     * Les écrans passent par ici plutôt que par [actualTempC] : une base qui ment au repos annonce
     * 0 °C sur un bol bouillant, et un écran qui lirait la mesure seule proposerait le Turbo.
     */
    val heat: HeatState get() = HeatState(actualTempC.takeIf { hasSample }, contentMayBeHot)

    /**
     * [actualTempC] peut-il être **écrit comme une mesure** — en degrés, dans une jauge, dans le journal.
     *
     * C'est [BoardOffer.coldIsReadable] vu depuis l'instantané, échantillon exigé en plus : la même règle,
     * pour les surfaces qui n'ont pas de `BoardCodec` sous la main. Faux quand la base n'a pas de mesure
     * exploitable **et** annonce 0 — alors ce 0 ne dit rien, et surtout pas « froid ». Une lecture positive
     * reste vraie sur ces bases-là (elles sous-estiment, elles ne surestiment pas) et s'affiche.
     *
     * Ne décide **aucune** règle de sûreté : pour cela, [hot]. Celui-ci ne décide que de l'écriture.
     */
    val tempReadable: Boolean get() = hasSample && (tempReliable || actualTempC > 0)

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "link" to link.name, "transportName" to transportName, "transportUp" to transportUp,
        "faultCode" to faultCode, "faultMessage" to faultMessage, "hasSample" to hasSample,
        "sampleAgeMs" to sampleAgeMs, "actualTempC" to actualTempC, "targetTempC" to targetTempC,
        "rpm" to rpm, "speedLevel" to speedLevel, "weightG" to weightG, "weightKnown" to weightKnown,
        "netLoadG" to netLoadG,
        "rawScaleG" to rawScaleG, "tareWaiting" to tareWaiting, "emptyBowlG" to emptyBowlG,
        "emptyBowlCoveredG" to emptyBowlCoveredG,
        "emptyBowlRefsMeasured" to emptyBowlRefsMeasured, "emptyBowlRefsMissing" to emptyBowlRefsMissing,
        "scaleReferenceDoubtful" to scaleReferenceDoubtful, "scaleStable" to scaleStable,
        "scaleState" to scaleState, "lidOpen" to lidOpen, "bowlDetected" to bowlDetected,
        "motorOn" to motorOn, "heaterOn" to heaterOn, "boardErrorCode" to boardErrorCode,
        "firmware" to firmware, "rxHex" to rxHex, "jobActive" to jobActive, "jobKind" to jobKind,
        "jobLabel" to jobLabel, "jobState" to jobState, "pauseReason" to pauseReason,
        "endReason" to endReason, "endedByStop" to endedByStop, "phaseIndex" to phaseIndex, "phaseCount" to phaseCount,
        "elapsedMs" to elapsedMs, "totalMs" to totalMs, "remainingMs" to remainingMs,
        "waitingStop" to waitingStop, "jobSpeed" to jobSpeed, "jobTempLevel" to jobTempLevel,
        "jobReverse" to jobReverse, "accessory" to accessory,
        "hotBlendConfirmed" to hotBlendConfirmed, "contentMayBeHot" to contentMayBeHot,
        "tempReliable" to tempReliable,
        "turboActive" to turboActive, "wireOperation" to wireOperation, "wireSpeed" to wireSpeed,
        "wireTempLevel" to wireTempLevel, "txHex" to txHex, "txFrames" to txFrames,
        "rxFrames" to rxFrames, "invalidFrames" to invalidFrames,
    )

    companion object {
        fun fromMap(m: Map<String, Any?>): Snapshot {
            fun s(k: String) = m[k] as? String ?: ""
            fun i(k: String) = (m[k] as? Number)?.toInt() ?: 0
            fun l(k: String) = (m[k] as? Number)?.toLong() ?: 0L
            fun b(k: String) = m[k] as? Boolean ?: false
            return Snapshot(
                link = runCatching { LinkState.valueOf(s("link")) }.getOrDefault(LinkState.OFFLINE),
                transportName = s("transportName"), transportUp = b("transportUp"),
                faultCode = s("faultCode"), faultMessage = s("faultMessage"), hasSample = b("hasSample"),
                sampleAgeMs = l("sampleAgeMs"), actualTempC = i("actualTempC"), targetTempC = i("targetTempC"),
                rpm = i("rpm"), speedLevel = i("speedLevel"), weightG = i("weightG"),
                // Clé absente d'une carte incomplète : « on ne sait pas », jamais « le poids est bon ».
                // Aucun seuil absolu ne doit pouvoir s'armer sur une carte à laquelle il manque ce bit.
                weightKnown = b("weightKnown"),
                // Même prudence : clé absente ⇒ le poids ne prouve rien, donc aucun refus de chauffe à
                // vide ne peut s'armer sur une carte incomplète (il vaut mieux ne pas refuser que refuser
                // à tort sur un bol plein, ce refus n'ayant pas de confirmation).
                netLoadG = (m["netLoadG"] as? Number)?.toInt(),
                // Clé absente d'une carte incomplète : « aucune référence », jamais une mesure inventée.
                rawScaleG = i("rawScaleG"), tareWaiting = b("tareWaiting"),
                emptyBowlG = (m["emptyBowlG"] as? Number)?.toInt() ?: NO_EMPTY_BOWL_REF,
                emptyBowlCoveredG = (m["emptyBowlCoveredG"] as? Number)?.toInt() ?: NO_EMPTY_BOWL_REF,
                // Clés absentes d'une carte incomplète : aucun avertissement n'est émis, et c'est tout ce
                // qui se perd — ces deux champs ne portent ni référence ni règle, seulement de quoi
                // prévenir le propriétaire.
                emptyBowlRefsMeasured = b("emptyBowlRefsMeasured"),
                emptyBowlRefsMissing = b("emptyBowlRefsMissing"),
                scaleReferenceDoubtful = b("scaleReferenceDoubtful"),
                scaleStable = b("scaleStable"),
                scaleState = s("scaleState"), lidOpen = b("lidOpen"), bowlDetected = b("bowlDetected"),
                motorOn = b("motorOn"), heaterOn = b("heaterOn"), boardErrorCode = i("boardErrorCode"),
                firmware = i("firmware"), rxHex = s("rxHex"), jobActive = b("jobActive"), jobKind = s("jobKind"),
                jobLabel = s("jobLabel"), jobState = s("jobState"), pauseReason = s("pauseReason"),
                endReason = s("endReason"), endedByStop = b("endedByStop"), phaseIndex = i("phaseIndex"), phaseCount = i("phaseCount"),
                elapsedMs = l("elapsedMs"), totalMs = l("totalMs"), remainingMs = l("remainingMs"),
                waitingStop = b("waitingStop"), jobSpeed = i("jobSpeed"), jobTempLevel = i("jobTempLevel"),
                jobReverse = b("jobReverse"), accessory = s("accessory").ifEmpty { Accessory.BLADE.name },
                hotBlendConfirmed = b("hotBlendConfirmed"), contentMayBeHot = b("contentMayBeHot"),
                // Clé absente d'une carte incomplète : « la mesure ne vaut rien », jamais l'inverse.
                // Un afficheur vaut mieux muet que faussement rassurant.
                tempReliable = b("tempReliable"), turboActive = b("turboActive"),
                wireOperation = s("wireOperation"), wireSpeed = i("wireSpeed"), wireTempLevel = i("wireTempLevel"),
                txHex = s("txHex"), txFrames = l("txFrames"), rxFrames = l("rxFrames"), invalidFrames = l("invalidFrames"),
            )
        }
    }
}
