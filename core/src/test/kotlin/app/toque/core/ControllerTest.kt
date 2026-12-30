package app.toque.core

import app.toque.core.machine.Accessory
import app.toque.core.machine.BoardOffer
import app.toque.core.machine.Clock
import app.toque.core.machine.ControllerConfig
import app.toque.core.machine.EventType
import app.toque.core.machine.FaultCode
import app.toque.core.machine.HeatState
import app.toque.core.machine.JobKind
import app.toque.core.machine.JobSpec
import app.toque.core.machine.JobState
import app.toque.core.machine.Limits
import app.toque.core.machine.LinkState
import app.toque.core.machine.LoadState
import app.toque.core.machine.MachineController
import app.toque.core.machine.MachineEvent
import app.toque.core.machine.NO_EMPTY_BOWL_REF
import app.toque.core.machine.Phase
import app.toque.core.machine.ProbeHeatModel
import app.toque.core.machine.Programs
import app.toque.core.machine.SafetyPolicy
import app.toque.core.machine.Setting
import app.toque.core.machine.SimBoard
import app.toque.core.machine.Snapshot
import app.toque.core.protocol.BoardCodec
import app.toque.core.protocol.ConnectCodec
import app.toque.core.protocol.Direction
import app.toque.core.protocol.Mcc
import app.toque.core.protocol.Operation
import app.toque.core.protocol.Smart
import app.toque.core.protocol.SmartCodec
import app.toque.core.protocol.Telemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun hex(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it) }

class FakeClock(var now: Long = 1_000_000L) : Clock {
    override fun nowMs() = now
}

/** Banc d'essai : contrôleur + base simulée, cadencés à 100 ms, sans fil d'exécution. */
class Bench(config: ControllerConfig = ControllerConfig()) {
    val clock = FakeClock()
    val board = SimBoard(clock)
    val c = MachineController(clock, config)
    val events = ArrayList<MachineEvent>()
    var lastTare = false
    /** Trames émises : (temps, opération, vitesse, temp, sens) */
    val tx = ArrayList<IntArray>()
    /** Les trames entières, pour les comparer octet pour octet. */
    val raw = ArrayList<ByteArray>()

    init {
        c.listener = { events += it }
        c.onTransportUp("banc")
    }

    fun step(ms: Long = 100) {
        var left = ms
        while (left > 0) {
            clock.now += 100
            left -= 100
            val frame = c.tick()
            raw += frame.copyOf()
            lastTare = (frame[4].toInt() and 0xFF) == 0xA9
            tx += intArrayOf(
                (clock.now - 1_000_000L).toInt(), frame[3].toInt() and 0xFF, frame[5].toInt(),
                frame[6].toInt(), frame[11].toInt(),
            )
            for (r in board.feed(frame)) c.onBytes(r)
        }
    }

    fun ready(): Bench {
        step(600)
        assertEquals(LinkState.READY, c.link)
        return this
    }

    /**
     * Bol chargé : de quoi absorber une chauffe. Sans cela la règle de chauffe à vide refuse tout
     * démarrage chauffant (`SafetyPolicy.checkDryHeatStart`), le Connect annonçant un poids net
     * **connu** dès la première trame. Les essais qui veulent chauffer versent donc d'abord.
     */
    fun loaded(grams: Int = 600): Bench {
        board.contentWeightG = grams
        step(1_000)
        return this
    }

    val snap get() = c.snapshot()
    fun lastOp() = tx.last()[1]
}

/**
 * Banc d'essai du Smart : contrôleur avec [SmartCodec] et base réduite à l'écho de la trame reçue.
 * Ce n'est pas un simulateur : l'état reprend les octets que `Smart.echoes` compare, rien de plus.
 */
class SmartBench(config: ControllerConfig = ControllerConfig()) {
    val clock = FakeClock()
    private val codec = SmartCodec()
    val c = MachineController(clock, config, codec)
    var last = ByteArray(0)
    var tareFrames = 0
    /** Toutes les trames émises, pour vérifier ce qui part sur le fil. */
    val tx = ArrayList<ByteArray>()
    /** Déforme l'état renvoyé, pour les essais de panne. */
    var alter: (ByteArray) -> Unit = {}
    /**
     * Poids **brut** du bol et de son contenu, tel que la base l'annonce (octets 30-33) : c'est ainsi que
     * pèse le Smart. [lidWeightG] s'y ajoute couvercle posé.
     */
    var grossWeightG = 0
    /**
     * Ce que le couvercle ajoute à la lecture quand il est posé. **0 par défaut**, pour que les essais qui
     * ne s'y intéressent pas lisent exactement ce qu'ils écrivent ; le robot réel, lui, en ajoute environ
     * 640 g (relevé du 24/12), et les essais du couvercle le posent explicitement. Valeur de banc : aucun
     * poids de matériel n'existe dans le code de l'application.
     */
    var lidWeightG = 0
    /** Couvercle ouvert (bit 0x80 de l'octet 12). */
    var lidOpen = false
    /** Base muette : les trames partent, rien ne revient — **sans** que le transport tombe (MAC-N4). */
    var silent = false

    init {
        c.onTransportUp("banc Smart")
    }

    fun step(ms: Long = 100) {
        var left = ms
        while (left > 0) {
            clock.now += 100
            left -= 100
            last = c.tick()
            tx += last
            if (last[21].toInt() == 1) tareFrames++
            if (silent) continue
            val r = ByteArray(Smart.RX_SIZE)
            intArrayOf(0xAA, 0x00, 0x34, 0x01, 0x0F, 0x00, 0x00).forEachIndexed { i, v -> r[i] = v.toByte() }
            r[7] = last[7]; r[8] = 0x08; r[9] = last[9]
            r[17] = last[10]; r[25] = last[16]; r[26] = last[17]
            r[28] = (if (last[19].toInt() != 0) 1 else 0).toByte()
            // Touche turbo réémise, comme la vraie base (octet 27 à 10 pendant un appui Turbo).
            if (last.size == Smart.TURBO_SIZE) r[27] = 10
            if (lidOpen) r[12] = (r[12].toInt() or 0x80).toByte()
            // Poids brut sur 32 bits gros-boutiste, octets 30 à 33. La balance porte aussi le couvercle
            // quand il est posé : c'est tout l'objet de la tâche 15.
            val gross = grossWeightG + (if (lidOpen) 0 else lidWeightG)
            for (k in 0 until 4) r[30 + k] = ((gross ushr ((3 - k) * 8)) and 0xFF).toByte()
            // La température mesurée reste à 0 : c'est tout l'objet de la contrainte n° 2.
            alter(r)
            r[Smart.RX_SIZE - 1] = Smart.checksum(r, Smart.RX_SIZE - 1).toByte()
            c.onBytes(r)
        }
    }

    fun running(): SmartBench {
        step(600)
        assertEquals(LinkState.READY, c.link)
        val v = c.startJob(Programs.manual(3, 0, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true))
        assertTrue(v.message, v.ok)
        step(2_000)
        assertEquals(JobState.RUNNING.name, c.snapshot().jobState)
        // Le contenu étant présumé chaud (la base ne mesure rien), la vitesse monte par paliers de 250 ms.
        step(1_500)
        assertEquals("vitesse 3 en demi-pas", 6, last[16].toInt())
        return this
    }

    /**
     * Bol vide pesé **dans les deux configurations**, comme l'entretien le fait faire : couvercle retiré
     * d'abord, puis couvercle posé. Les deux sont nécessaires, la balance pesant aussi le couvercle et le
     * robot ne chauffant que couvercle posé : sans la seconde, le poids reste inconnu dès qu'il est là.
     *
     * Le banc revient couvercle **fermé**, l'état dans lequel une chauffe se demande.
     */
    fun calibrated(grossG: Int): SmartBench {
        grossWeightG = grossG
        lidOpen = true
        step(5_000)
        val v = c.calibrateEmptyBowl()
        assertTrue(v.message, v.ok)
        lidOpen = false
        step(2_000)
        val v2 = c.calibrateEmptyBowlCovered()
        assertTrue(v2.message, v2.ok)
        return this
    }

    /**
     * Bol retiré assez longtemps pour que ce soit constaté, puis reposé **sans son contenu** (le brut
     * de ces bancs vaut 0 : il n'y a rien à rapporter) : le geste dont la règle de sécurité tire sa
     * conclusion. Pour le geste contraire — soulever et reposer le bol **plein**, le même brut au
     * retour — voir [liftAndPutBackFull].
     */
    fun liftTheBowl(): SmartBench {
        alter = { it[12] = 0x40.toByte() }
        step(1_500)
        alter = {}
        step(200)
        return this
    }

    /** Bol soulevé puis reposé tel quel, contenu compris : le brut est le même au retour. */
    fun liftAndPutBackFull(): SmartBench {
        alter = { it[12] = 0x40.toByte() }
        step(1_500)
        alter = {}
        step(200)
        return this
    }

    /**
     * La déclaration explicite de la personne : « le bol ne contient rien de chaud ». Le seul geste qui
     * lève désormais la présomption, la balance et la sonde n'en sachant rien (cf. `declareContentsNotHot`).
     */
    fun declareNotHot(): SmartBench {
        val v = c.declareContentsNotHot()
        assertTrue(v.message, v.ok)
        return this
    }

    /** La trame émise n'entraîne ni moteur ni chauffe. */
    val stopped: Boolean get() = last[10].toInt() == 0 && last[16].toInt() == 0 && last[19].toInt() == 0
}

/** Codec aux bornes réduites : seul moyen de prouver que les bornes viennent bien du codec. */
private class NarrowCodec(
    override val maxSpeed: Int,
    override val temperatureLevelCount: Int,
) : BoardCodec by ConnectCodec

class ControllerTest {

    /** Smart, code 512 : le codec réémet la trame fautive, c'est au contrôleur de tout arrêter. */
    @Test fun smartEchoMismatchStopsEverything() {
        val b = SmartBench().running()
        b.alter = { it[25] = (it[25] + 2).toByte() }
        b.step(100)
        b.alter = {}
        b.step(100)
        assertTrue(b.stopped)
        val s = b.c.snapshot()
        assertEquals(FaultCode.BOARD_ERROR.name, s.faultCode)
        assertEquals(SmartCodec.ECHO_MISMATCH, b.c.fault!!.boardCode)
        assertEquals(JobState.ABORTED.name, s.jobState)
        b.step(1_000)
        assertTrue("rien ne repart seul", b.stopped)
    }

    /** Smart, code 513 : trois états étrangers d'affilée, arrêt complet. */
    @Test fun smartForeignRepliesStopEverything() {
        val b = SmartBench().running()
        b.alter = { it[7] = 200.toByte() }
        b.step(300)
        b.alter = {}
        b.step(100)
        assertTrue(b.stopped)
        assertEquals(SmartCodec.ECHO_FOREIGN, b.c.fault!!.boardCode)
        assertEquals(JobState.ABORTED.name, b.c.snapshot().jobState)
        b.step(1_000)
        assertTrue("rien ne repart seul", b.stopped)
    }

    @Test fun smartTareRequestedWhileRunningIsDropped() {
        val b = SmartBench().running()
        b.c.tare()
        b.step(5_000)
        assertEquals("", b.c.snapshot().faultCode)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
        b.c.stop()
        b.step(5_000)
        assertEquals("pas de tare différée", 0, b.tareFrames)
    }

    /**
     * **Aucune tare ne part sur le fil, sur une base qui pèse brut.** C'est l'invariant qui protège les
     * deux pesées de l'entretien : la carte tarée déplaçait son zéro, et le contrôleur devait réexprimer
     * ses références pour suivre, ce qui les effaçait du disque. « Zéro » est désormais un décalage
     * logiciel, et l'octet 21 reste à 0 quoi qu'il arrive.
     */
    @Test fun smartTareNeverReachesTheBoard() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_950
        b.step(3_000)
        b.c.tare()
        b.step(5_000)
        assertEquals("rien sur le fil", 0, b.tareFrames)
        assertEquals("", b.c.snapshot().faultCode)
        assertEquals("et pourtant l'affichage est bien reparti de 0", 0, b.c.snapshot().weightG)
    }

    /** La base Smart ne mesure aucun régime : la tare attend que l'arrêt soit établi. */
    @Test fun smartTareRightAfterAStopIsNotSent() {
        val b = SmartBench().running()
        b.c.tare()
        b.step(700) // demande mûre juste après l'arrêt, avant stopSettleMs
        b.c.stop()
        b.step(5_000)
        assertEquals(0, b.tareFrames)
    }

    // ---------------------------------------------------------------- Smart : poids brut et tare

    /** Bol vide sur le Smart : la base annonce ≈ 2 kg. Sans référence, le poids net n'est pas annoncé. */
    @Test fun smartWeightStaysUnknownUntilTheEmptyBowlIsWeighed() {
        val b = SmartBench()
        b.grossWeightG = 2_150
        b.step(5_000)
        val s = b.c.snapshot()
        assertFalse("poids net inconnu tant que le bol vide n'a pas été pesé", s.weightKnown)
        assertEquals("un poids inconnu ne vaut jamais un poids mesuré", 0, s.weightG)
    }

    /** La référence ne se relève que dans l'état où la lecture a un sens. */
    @Test fun smartCalibrationRefusesEveryDoubtfulState() {
        val b = SmartBench()
        b.grossWeightG = 2_150
        b.step(5_000)
        // couvercle en place : verrouillé, il appuie sur le bol
        assertTrue(b.c.calibrateEmptyBowl().has("lid"))
        b.lidOpen = true
        b.step(2_000)
        // bol retiré : il n'y a rien à peser
        b.alter = { it[12] = (it[12].toInt() or 0x40).toByte() }
        b.step(1_000)
        assertTrue(b.c.calibrateEmptyBowl().has("bowl"))
        b.alter = {}
        b.step(1_000)
        // poids qui bouge : une main sur le robot
        b.grossWeightG = 2_400
        b.step(300)
        assertTrue(b.c.calibrateEmptyBowl().has("unsteady"))
        b.grossWeightG = 2_150
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowl().ok)
        assertEquals(2_150, b.c.emptyBowlReferenceG)
    }

    /** Programme en cours : la balance ne se règle pas sous la lame. */
    @Test fun smartCalibrationRefusedWhileRunning() {
        val b = SmartBench().running()
        b.grossWeightG = 2_150
        b.lidOpen = false
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowl().has("busy"))
    }

    /** Référence relevée : bol vide ≈ 0 g, bol + eau = l'eau seule, et la mesure redevient annoncée. */
    @Test fun smartNetWeightIsBowlDeducted() {
        val b = SmartBench().calibrated(2_150)
        assertEquals(0, b.c.snapshot().weightG)
        assertTrue(b.c.snapshot().weightKnown)
        b.grossWeightG = 2_465
        b.step(1_000)
        assertEquals("brut 2465 g, bol 2150 g : 315 g d'eau", 315, b.c.snapshot().weightG)
    }

    /**
     * Protection anti-chauffe à vide : c'est le poids net qui décide. Bol vide, il est sous le seuil de
     * 150 g ; chargé, il le dépasse. Sans référence, il n'est pas annoncé, et la règle se tait alors
     * (cf. [SafetyPolicy.checkDryHeatStart] et les essais `dryHeat*` plus bas).
     */
    @Test fun smartDryHeatGuardSeesAnEmptyBowlAgain() {
        val b = SmartBench()
        b.grossWeightG = 2_150
        b.step(5_000)
        assertFalse("sans référence : aucun poids annoncé", b.c.snapshot().weightKnown)
        b.calibrated(2_150)
        assertTrue(b.c.snapshot().weightG < 150)
        b.grossWeightG = 2_150 + 400
        b.step(1_000)
        assertTrue(b.c.snapshot().weightG >= 150)
    }

    // ------------------------------- le couvercle pèse : deux références, choisies par l'état du couvercle

    /** Réglage chauffant le plus simple, pour les essais du couvercle. */
    private fun heating() = Programs.manual(1, 13, Direction.CLOCKWISE, 60_000)

    /**
     * **Le défaut corrigé par la tâche 15.** La balance pèse le bol, le couvercle et le bouchon
     * (1475 g seul, 2070 g couvercle posé, ~2105 g bouchon compris, 15 g de plus verrouillé — relevé le
     * 24/12), et le robot **ne chauffe que couvercle posé**. Les deux références pesées, un bol vide
     * couvert est reconnu vide et la chauffe refusée ; chargé, elle part.
     */
    @Test fun smartAnEmptyBowlWithItsLidOnIsStillSeenEmpty() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.calibrated(1_475)
        assertTrue("couvercle posé, bol vide : du matériel, pas du contenu", b.c.snapshot().weightKnown)
        assertEquals(0, b.c.snapshot().weightG)
        assertTrue(b.c.startJob(heating()).has(SafetyPolicy.DRY_HEAT))
        // 400 g versés : la même chauffe part.
        b.grossWeightG = 1_475 + 400
        b.step(1_000)
        assertEquals(400, b.c.snapshot().weightG)
        val v = b.c.startJob(heating())
        assertTrue(v.message, v.ok)
    }

    /**
     * Et sans la seconde pesée, le poids couvercle posé est **inconnu**, pas faux : la règle se tait
     * (comme devant n'importe quel poids inconnu) au lieu de voir 640 g de contenu et d'autoriser la
     * chauffe à vide. C'est le silence honnête, et c'est ce que l'entretien va chercher à lever.
     */
    @Test fun smartWithoutTheCoveredWeighingTheLidIsNotContents() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.grossWeightG = 1_475
        b.lidOpen = true
        b.step(5_000)
        assertTrue(b.c.calibrateEmptyBowl().ok)
        b.lidOpen = false
        b.step(2_000)
        assertFalse("couvercle posé sans l'avoir pesé ainsi : inconnu", b.c.snapshot().weightKnown)
        assertEquals("jamais 640 g de contenu", 0, b.c.snapshot().weightG)
        assertFalse("inconnu : la règle se tait, elle ne refuse pas sur une ignorance",
            b.c.startJob(heating()).has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * Bouchon retiré (30 à 35 g) et couvercle déverrouillé (15 g) : des écarts très au-dessous du seuil
     * de 150 g, qui ne peuvent pas faire basculer un verdict — ni dans un sens ni dans l'autre. C'est
     * pourquoi le verrouillage n'est pas exigé à la pesée.
     */
    @Test fun smartTheCapAndTheLockCannotFlipTheVerdict() {
        val b = SmartBench()
        b.lidWeightG = 640          // couvercle verrouillé, bouchon compris
        b.calibrated(1_475)
        for (lid in intArrayOf(640 - 35, 640 - 15, 640 - 50, 640 + 15)) {
            b.lidWeightG = lid
            b.step(1_000)
            assertTrue("écart de matériel (%d g) : le bol reste vu vide".format(lid - 640),
                b.c.startJob(heating()).has(SafetyPolicy.DRY_HEAT))
        }
        b.lidWeightG = 640
        b.grossWeightG = 1_475 + 400
        b.step(1_000)
        assertTrue(b.c.startJob(heating()).ok)
    }

    /**
     * **Transition du couvercle, point non vérifiable sur le robot** (contrainte globale n° 8) : rien ne
     * dit si le bit du couvercle change avant ou après que la balance se décharge. Le doute penche du
     * côté « couvercle posé » : une **ouverture** n'est crue qu'après `lidSettleMs`, donc le bit qui
     * s'ouvre avant que le couvercle ne soit soulevé n'ajoute pas 640 g de « contenu » à un bol vide.
     */
    @Test fun smartAnOpeningLidIsNotBelievedBeforeItSettles() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.calibrated(1_475)
        // Le bit s'ouvre, le couvercle pèse encore : on le modélise en reportant son poids sur le bol.
        b.lidOpen = true
        b.grossWeightG = 1_475 + 640
        b.step(300)
        assertEquals("pendant la transition, la référence couvercle posé tient", 0, b.c.snapshot().weightG)
        assertTrue(b.c.startJob(heating()).has(SafetyPolicy.DRY_HEAT))
        // Une fois l'ouverture tenue, c'est la référence bol seul qui sert.
        b.step(1_500)
        assertEquals(640, b.c.snapshot().weightG)
    }

    /** La seconde pesée exige la configuration qu'elle prétend mesurer, et l'ordre des deux. */
    @Test fun smartCoveredCalibrationRefusesEveryDoubtfulState() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.grossWeightG = 1_475
        b.lidOpen = true
        b.step(5_000)
        assertTrue("couvercle retiré : ce n'est pas la configuration mesurée",
            b.c.calibrateEmptyBowlCovered().has("lid"))
        b.lidOpen = false
        b.step(2_000)
        assertTrue("le bol seul n'a pas encore été pesé", b.c.calibrateEmptyBowlCovered().has("order"))
        b.lidOpen = true
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowl().ok)
        // Couvercle qui allège le bol : impossible, donc refusé. Comparaison de deux mesures, pas de constante.
        b.lidOpen = false
        b.lidWeightG = 0
        b.grossWeightG = 1_000
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowlCovered().has("weight"))
        b.grossWeightG = 1_475
        b.lidWeightG = 640
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowlCovered().ok)
        assertEquals(2_115, b.c.emptyBowlCoveredReferenceG)
    }

    /**
     * Repeser le bol seul rend la seconde référence à mesurer : les deux se comparent au même zéro de
     * carte, et c'est précisément parce qu'il a pu changer qu'on repesait. Mélanger deux zéros donnerait
     * un net faux couvercle posé ; on préfère inconnu.
     */
    @Test fun smartWeighingTheBareBowlAgainAsksForTheCoveredOneAgain() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.calibrated(1_475)
        assertTrue(b.c.snapshot().weightKnown)
        b.lidOpen = true
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowl().ok)
        b.lidOpen = false
        b.step(2_000)
        assertFalse("la seconde pesée est à refaire", b.c.snapshot().weightKnown)
        assertEquals(NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlCoveredG)
    }



    @Test fun smartTheSnapshotSaysWhenTheTwoWeighingsExistAndWhenTheyAreGone() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.step(5_000)
        assertFalse("jamais pesé : rien à perdre", b.c.snapshot().emptyBowlRefsMeasured)
        assertTrue("jamais pesé : les deux pesées manquent", b.c.snapshot().emptyBowlRefsMissing)
        b.calibrated(1_475)
        assertTrue("les deux pesées existent", b.c.snapshot().emptyBowlRefsMeasured)
        assertFalse(b.c.snapshot().emptyBowlRefsMissing)
        // Un « Zéro » ne les déclasse plus : c'est précisément ce que le zéro logiciel a réparé.
        b.lidOpen = true
        b.step(2_000)
        b.c.tare()
        b.step(3_000)
        assertTrue("un Zéro ne détruit plus rien", b.c.snapshot().emptyBowlRefsMeasured)
        // Une repesée du bol nu, elle, laisse l'écran réclamer la seconde.
        assertTrue(b.c.calibrateEmptyBowl().ok)
        b.step(1_000)
        assertFalse("à moitié relevées", b.c.snapshot().emptyBowlRefsMeasured)
        assertTrue("et l'écran doit réclamer la seconde pesée", b.c.snapshot().emptyBowlRefsMissing)
    }

    /**
     * Et sur le Connect, **les deux restent faux quoi qu'il arrive** : sa carte pèse net, il n'y a ni
     * pesée à faire ni référence à perdre, donc ni confirmation à demander ni rappel à afficher.
     */
    @Test fun connectNeverAsksForTheTwoWeighings() {
        val b = Bench().ready().loaded()
        assertFalse(b.snap.emptyBowlRefsMeasured)
        assertFalse(b.snap.emptyBowlRefsMissing)
        b.c.tare()
        b.step(5_000)
        assertFalse("une tare n'y fait rien non plus", b.snap.emptyBowlRefsMeasured)
        assertFalse(b.snap.emptyBowlRefsMissing)
    }


    /**
     * **Aucune régression sur le Connect** (contrainte globale n° 3) : sa carte pèse déjà net, le
     * couvercle n'entre pas dans sa balance, la seconde pesée n'y a pas lieu d'être et le net ne bouge
     * pas quand le couvercle s'ouvre.
     */
    @Test fun connectKnowsNothingOfASecondReference() {
        val b = Bench().ready().loaded(600)
        assertTrue(b.c.calibrateEmptyBowlCovered().has("not_needed"))
        assertTrue(Math.abs(b.snap.weightG - 600) <= 10)
        assertTrue(b.snap.weightKnown)
        b.board.lidOpen = true
        b.step(2_000)
        // À la tolérance de la balance simulée près (elle bruite de quelques grammes), le net ne bouge pas :
        // il ne saute pas de plusieurs centaines de grammes comme il le ferait si le couvercle changeait de
        // référence — sur le Connect les deux valent 0.
        assertTrue("le couvercle du Connect ne pèse pas sur sa balance : " + b.snap.weightG,
            Math.abs(b.snap.weightG - 600) <= 10)
        assertTrue(b.snap.weightKnown)
        b.board.lidOpen = false
        b.step(2_000)
        assertTrue(Math.abs(b.snap.weightG - 600) <= 10)
    }

    // ------------------------------------------------- chauffe à vide (règle de l'appareil, tâche 14)

    /** Un réglage chauffant pour chaque origine : écran manuel, programmes, étape de recette. */
    private fun heatingSpecs() = listOf(
        // écran du robot / ManualScreen / mode manuel du téléphone
        Programs.manual(1, 13, Direction.CLOCKWISE, 60_000),
        // programmes prédéfinis
        Programs.steam(60_000),
        Programs.toast(70_000),
        // étape de recette : plusieurs phases, la chauffe n'étant pas forcément la première
        JobSpec(
            JobKind.MANUAL, "étape de recette",
            listOf(
                Phase(Setting(Operation.STANDARD, 2, 0, Direction.CLOCKWISE), 5_000),
                Phase(Setting(Operation.STANDARD, 1, 13, Direction.CLOCKWISE), 55_000),
            ),
            60_000, cyclic = false,
        ),
    )

    /**
     * Bol mesuré vide : **aucune** origine ne démarre une chauffe. Le Connect annonce un poids net dès
     * la première trame, la règle y a donc toujours de quoi juger.
     */
    @Test fun dryHeatIsRefusedFromEveryOrigin() {
        val b = Bench().ready()
        assertTrue("le Connect pèse net : le poids est connu", b.snap.weightKnown)
        assertEquals(0, b.snap.weightG)
        for (spec in heatingSpecs()) {
            val v = b.c.startJob(spec)
            assertTrue("${spec.label} : " + v.message, v.has(SafetyPolicy.DRY_HEAT))
        }
        // et le même robot, bol chargé, les accepte toutes
        b.loaded()
        for (spec in heatingSpecs()) {
            val v = b.c.startJob(spec)
            assertTrue("${spec.label} : " + v.message, v.ok)
            b.c.stop(); b.step(6_000); b.c.clearFinished()
        }
    }

    /** La règle ne vise que la chauffe : un mixage à froid sur un bol vide reste permis. */
    @Test fun dryHeatLeavesColdWorkAlone() {
        val b = Bench().ready()
        assertEquals(0, b.snap.weightG)
        assertTrue(b.c.startJob(Programs.manual(4, 0, Direction.CLOCKWISE, 10_000)).ok)
        b.c.stop(); b.step(6_000); b.c.clearFinished()
        assertTrue(b.c.startJob(Programs.knead(45_000)).ok)
    }

    /** Chauffe ajoutée en cours de route : c'est un démarrage de chauffe, donc la règle s'applique. */
    @Test fun dryHeatIsRefusedWhenHeatIsAddedMidJob() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.manual(2, 0, Direction.CLOCKWISE, 300_000)).ok)
        b.step(2_000)
        assertTrue(b.c.adjust(temperatureLevel = 13).has(SafetyPolicy.DRY_HEAT))
        b.loaded()
        assertTrue(b.c.adjust(temperatureLevel = 13).ok)
    }

    /**
     * La règle garde le **démarrage**, pas la cuisson : une sauce qui réduit sous les 150 g ne doit pas
     * voir sa chauffe coupée, ni au changement de phase, ni au réglage, ni à la reprise après couvercle.
     */
    @Test fun dryHeatGatesTheStartAndNeverInterruptsACook() {
        val b = Bench().ready().loaded()
        assertTrue(b.c.startJob(Programs.toast(120_000)).ok)   // cyclique : les phases s'enchaînent
        b.step(3_000)
        b.board.contentWeightG = 0                              // tout s'est évaporé
        b.step(40_000)
        assertEquals("la cuisson continue", JobState.RUNNING.name, b.snap.jobState)
        assertEquals(0, b.snap.weightG)
        // couvercle ouvert puis refermé : la reprise ne doit pas enfermer l'utilisateur
        b.board.lidOpen = true
        b.step(500)
        assertEquals(JobState.PAUSED.name, b.snap.jobState)
        b.board.lidOpen = false
        b.step(500)
        val v = b.c.resume()
        assertTrue(v.message, v.ok)
        b.step(2_000)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
        // en revanche, repartir de zéro sur ce bol-là est refusé
        b.c.stop(); b.step(6_000); b.c.clearFinished()
        assertTrue(b.c.startJob(Programs.toast(120_000)).has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * Smart non calibré : le poids net n'est pas annoncé, et un refus fondé sur cette ignorance
     * interdirait toute chauffe. La règle se tait. Une fois le bol vide pesé, elle retrouve la parole.
     */
    @Test fun dryHeatNeverRefusesOnAnUnknownWeight() {
        val hot = Programs.manual(1, 13, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true)
        val b = SmartBench()
        b.grossWeightG = 2_150
        b.step(5_000)
        assertFalse(b.c.snapshot().weightKnown)
        val libre = b.c.startJob(hot)
        assertFalse("un poids inconnu ne refuse rien", libre.has(SafetyPolicy.DRY_HEAT))
        assertTrue(libre.message, libre.ok)
        b.c.stop(); b.step(6_000); b.c.clearFinished()
        // bol vide pesé : le poids net devient connu, et il dit « vide »
        b.calibrated(2_150)
        assertTrue(b.c.snapshot().weightKnown)
        assertTrue(b.c.startJob(hot).has(SafetyPolicy.DRY_HEAT))
        // 400 g versés : la chauffe repart
        b.grossWeightG = 2_550
        b.step(1_000)
        val chargee = b.c.startJob(hot)
        assertTrue(chargee.message, chargee.ok)
    }

    /**
     * **Un zéro fabriqué par une tare n'est pas une mesure de bol vide.** Sur le Connect la carte pèse
     * net et garde elle-même le décalage : 800 g de soupe, un appui sur « Zéro » pour peser un ajout, et
     * le net retombe à 0 g sur un bol plein. La règle se tait alors, comme devant n'importe quel poids
     * inconnu — refuser enfermerait l'utilisateur, ce refus n'ayant aucun chemin de confirmation.
     */
    @Test fun aTareDoesNotTurnAFullBowlIntoAnEmptyOne() {
        val b = Bench().ready().loaded(800)
        assertTrue("bol plein : ${b.snap.weightG} g", b.snap.weightG > Limits.MIN_HEAT_LOAD_G)
        b.c.tare()
        b.step(5_000)
        assertEquals("la carte a taré : le net retombe à zéro, bol plein", 0, b.snap.weightG)
        val v = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000))
        assertFalse("un bol plein taré n'est pas un bol vide", v.has(SafetyPolicy.DRY_HEAT))
        assertTrue(v.message, v.ok)
        // Et le verdict est **publié**, pour que la route distante s'y range au lieu de le refaire sur
        // `weightG` : les deux questions sont distinctes, le poids reste annoncé, il ne prouve plus rien.
        assertTrue("un poids est toujours annoncé", b.snap.weightKnown)
        assertNull("mais il ne prouve plus rien pour la chauffe à vide", b.snap.netLoadG)
    }

    /**
     * La protection n'est pas perdue pour autant : tarer un bol **déjà vide** n'efface rien, et la
     * séquence qui compte — « Zéro » sur un bol vide, puis chauffe sans rien verser — reste refusée.
     */
    @Test fun aTareOnAnEmptyBowlStillLeavesTheGuardArmed() {
        val b = Bench().ready()
        assertEquals(0, b.snap.weightG)
        b.c.tare()
        b.step(5_000)
        assertTrue(b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000)).has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * **Smart jamais calibré, puis « Zéro » : personne ne sait rien, et la règle se tait.** C'est le
     * trou que la revue a nommé (N-1), et il est ici *assumé*, pas réparé.
     *
     * Bol vide en place sur un robot d'usine : rien ne le dit, le bol vide n'ayant jamais été pesé. La
     * tare part et la base l'honore. Son zéro vaudrait « autant qu'à l'instant du Zéro », pas « vide » :
     * le contrôleur n'en fait donc **aucune** référence et le poids reste inconnu (c'est le correctif de
     * ce round ; sans lui l'appareil annonçait 0 g de contenu *connu*, route distante comprise).
     * Le même geste sur un bol plein de soupe donnerait le même zéro, et y refuser la chauffe
     * enfermerait l'utilisateur sans échappatoire (c'était le défaut I-3). On ne peut donc pas distinguer
     * les deux, et la règle ne refuse pas : la protection qui existait avant la tâche 14 reposait sur ce
     * zéro fabriqué, elle est perdue **sciemment** plutôt que gardée sur un fondement faux.
     *
     * Ce que l'appareil garde dans ce cas : le refus de supervision de la route distante
     * (`WebService.WEIGHT_UNSUPERVISED`, qui regarde `weightKnown` avant la tare), la détection du bol,
     * le couvercle, la présomption de contenu chaud et l'alerte de surchauffe.
     */
    @Test fun anUncalibratedSmartTaredKnowsNothingEitherWay() {
        val b = SmartBench()
        b.grossWeightG = 2_150                  // bol vide — mais jamais pesé, donc rien ne l'établit
        b.step(5_000)
        assertFalse("bol vide jamais pesé : le net n'est pas annoncé", b.c.snapshot().weightKnown)
        b.c.tare()
        b.step(1_000)
        b.grossWeightG = 0                      // la base honore : son zéro devient le bol
        b.step(5_000)
        // Bol bien présent : sans cette assertion, les trois suivantes seraient aussi ce que produit le
        // retour anticipé « bol absent » d'`observeTare`, et l'essai resterait vert en ne couvrant plus la
        // branche qu'il annonce (« la base a honoré la tare »).
        assertTrue("le bol n'a pas quitté le plateau", b.c.snapshot().bowlDetected)
        // Une tare ne fabrique pas de référence quand il n'y en avait aucune : le poids reste inconnu,
        // au lieu d'annoncer 0 g de contenu *connu* sur un bol dont personne ne sait rien. C'est ce qui
        // laisse la route distante refuser (`WebService.WEIGHT_UNSUPERVISED`).
        assertEquals("aucune référence fabriquée par la tare", null, b.c.emptyBowlReferenceG)
        assertFalse("le poids reste honnêtement inconnu", b.c.snapshot().weightKnown)
        assertEquals("rien à conserver", NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlG)
        val hot = Programs.manual(1, 13, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true)
        val v = b.c.startJob(hot)
        assertFalse("un zéro fabriqué par une tare n'est pas un bol vide", v.has(SafetyPolicy.DRY_HEAT))
        assertTrue(v.message, v.ok)
    }

    /**
     * **Le revers, et il faut qu'il reste vrai** : quand le bol vide a *été pesé*, un « Zéro » sur ce bol
     * vide ne cache rien — la règle garde la parole, tare honorée ou non.
     *
     * Cet essai interdit la correction qui vient à l'esprit devant l'essai précédent : « que la règle
     * refuse de se fier à une référence déduite d'une tare ». Elle paraît prudente et elle ne l'est pas,
     * la référence déduite suivant fidèlement l'état taré de la carte **pendant la session** : s'en
     * défier ferait perdre le refus ci-dessous, c'est-à-dire une protection réelle, pour n'en regagner
     * aucune (cf. le rapport de la tâche 14, round 2). La distinction mesuré/déduit commande la
     * **conservation** d'un allumage à l'autre (`emptyBowlMeasured`), pas la confiance dans la session.
     */
    @Test fun aMeasuredReferenceKeepsTheGuardThroughAZeroOnAnEmptyBowl() {
        val b = SmartBench().calibrated(2_150)
        assertEquals(0, b.c.snapshot().weightG)
        b.c.tare()                              // « Zéro » sur un bol vide : rien à cacher
        b.step(1_000)
        // La tare n'est plus envoyée à une base qui pèse brut (zéro logiciel) : le brut ne bouge pas. Une
        // carte qui déplacerait d'elle-même son zéro (brut à 0 pour une référence de 2 150 g) donnerait un net
        // franchement négatif, que la règle ne prend plus pour un bol vide : cf.
        // `smartANegativeNetIsNotAnEmptyBowl` (MAC-N1).
        b.step(5_000)
        val hot = Programs.manual(1, 13, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true)
        assertTrue(b.c.startJob(hot).has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * **Le zéro logiciel ne désarme pas la garde de chauffe à vide.** 800 g de contenu, « Zéro » pour
     * peser un ajout, puis le bol est vidé : l'affichage ment (il compte depuis l'ancien contenu), le net
     * vrai dit 0, et la chauffe est refusée. C'est tout l'intérêt de garder les deux poids séparés.
     */
    @Test fun aSoftwareTareLeavesTheDryHeatGuardArmed() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_950          // 800 g de contenu
        b.step(2_000)
        assertEquals(800, b.c.snapshot().weightG)
        b.c.tare()
        b.step(5_000)
        assertEquals("l'affichage repart de 0", 0, b.c.snapshot().weightG)
        assertEquals("le net vrai, lui, n'a pas bougé", 800, b.c.snapshot().netLoadG)
        b.grossWeightG = 2_150          // bol vidé
        b.step(2_000)
        assertEquals("bol vide : le net vrai le dit", 0, b.c.snapshot().netLoadG)
        val hot = Programs.manual(1, 13, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true)
        assertTrue(b.c.startJob(hot).has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * « Peser le bol vide » rétablit la vérité : le net redevient une mesure, et la règle reparle, même
     * après une tare dont on n'a jamais su ce que la base en avait fait (bol retiré pendant la fenêtre
     * d'observation, cf. `observeTare`).
     */
    @Test fun weighingTheEmptyBowlAgainRearmsTheGuardAfterATare() {
        val b = SmartBench()
        b.grossWeightG = 2_150
        b.step(5_000)
        b.c.tare()
        b.step(1_500)
        b.liftTheBowl()                 // retrait pendant l'observation : la tare reste sans verdict
        b.grossWeightG = 2_150
        b.step(2_000)
        b.calibrated(2_150)             // bol vide pesé : le net est de nouveau une mesure
        assertTrue(b.c.snapshot().weightKnown)
        val hot = Programs.manual(1, 13, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true)
        assertTrue(b.c.startJob(hot).has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * **La traduction instantané → charge, écrite une seule fois** (`Snapshot.heatLoad`), parce qu'elle
     * l'était deux fois et mal : la route du téléphone et l'écran manuel la refaisaient chacun sur
     * `weightKnown`, qui ne sait rien d'une tare. Résultat sur un bol plein qu'on venait de tarer : la
     * route refusait et l'écran grisait « Lancer », quand `startJob` acceptait.
     *
     * Ce que cet essai **ne** couvre pas : le câblage de l'écran manuel, le dépôt n'ayant aucun essai
     * d'interface. Il pin la décision, pas le fait que `ManualScreen` l'appelle.
     */
    @Test fun theSnapshotTranslatesIntoTheLoadTheRuleJudges() {
        // Bol plein taré sur le Connect : un poids est affiché, mais le net vrai est inconnu de tous.
        val plein = app.toque.core.machine.Snapshot(
            hasSample = true, weightG = 0, weightKnown = true, netLoadG = null,
        )
        assertEquals("bol plein taré : rien à juger", null, SafetyPolicy.checkDryHeatStart(plein.heatLoad))
        val vide = plein.copy(netLoadG = 0)
        assertEquals(SafetyPolicy.DRY_HEAT, SafetyPolicy.checkDryHeatStart(vide.heatLoad)?.code)
        val charge = vide.copy(weightG = 600, netLoadG = 600)
        assertEquals(null, SafetyPolicy.checkDryHeatStart(charge.heatLoad))
        // **C'est `netLoadG` qui décide, jamais `weightG`** : bol plein remis à zéro en recette sur un
        // Smart, l'affichage dit 0 et le net vrai dit 800. La règle juge le second.
        val tare = app.toque.core.machine.Snapshot(
            hasSample = true, weightG = 0, weightKnown = true, netLoadG = 800,
        )
        assertEquals("un affichage à zéro n'est pas un bol vide", null, SafetyPolicy.checkDryHeatStart(tare.heatLoad))
    }

    /**
     * La règle elle-même, hors contrôleur : un **zéro**, et le silence sur l'inconnu.
     *
     * Le seuil jugé ici est [Limits.EMPTY_BOWL_G] et non [Limits.MIN_HEAT_LOAD_G] : la règle locale ne
     * conclut que ce dont elle est sûre, « il n'y a rien dans le bol ». Les 150 g sont l'exigence de la
     * seule route distante (`WebService.remoteHeatRefusal`, essai `remoteHeatNeedsEyesAndRealContents`).
     */
    @Test fun dryHeatRuleIsAThresholdOnKnownNetWeightOnly() {
        assertEquals(15, Limits.EMPTY_BOWL_G)
        assertEquals(150, Limits.MIN_HEAT_LOAD_G)
        assertTrue(SafetyPolicy.checkDryHeatStart(LoadState.net(0)) != null)
        assertTrue(SafetyPolicy.checkDryHeatStart(LoadState.net(15)) != null)
        assertEquals(SafetyPolicy.DRY_HEAT, SafetyPolicy.checkDryHeatStart(LoadState.net(0))!!.code)
        assertEquals(null, SafetyPolicy.checkDryHeatStart(LoadState.net(16)))
        assertEquals("80 g de beurre : une charge, pas un bol vide",
            null, SafetyPolicy.checkDryHeatStart(LoadState.net(80)))
        assertEquals(null, SafetyPolicy.checkDryHeatStart(LoadState.UNKNOWN))
    }

    /**
     * **Vide, ce n'est pas « peu ».** Faire fondre 80 g de beurre est une opération ordinaire, lancée
     * depuis l'écran du robot, et le bol n'est pas vide : il y a de quoi absorber la chauffe. Un seuil de
     * 150 g appliqué à toutes les origines la refusait, sans aucune échappatoire — et rendait inlançable
     * toute recette dont la première étape fait fondre une noix de beurre. La règle locale ne juge donc
     * plus que le **zéro** de la balance ([Limits.EMPTY_BOWL_G]) ; les 150 g restent l'exigence des seules
     * chauffes commandées à distance, où personne ne voit le bol (`WebService`).
     */
    @Test fun dryHeatAllowsASmallButRealLoad() {
        val b = Bench().ready().loaded(80)
        b.step(2_000)
        assertTrue("80 g de beurre, c'est une charge : ${b.snap.weightG} g", b.snap.weightG > 70)
        val v = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000))
        assertFalse("fondre 80 g de beurre n'est pas une chauffe à vide", v.has(SafetyPolicy.DRY_HEAT))
        assertTrue(v.message, v.ok)
    }

    /**
     * **Une balance en défaut ne prouve rien.** La base annonce « surcharge » (ou rien du tout) au lieu
     * d'un poids : le net calculé à partir de là est une fiction, et un zéro fabriqué ainsi faisait
     * conclure « bol vide » et refuser la chauffe — un robot dont la balance tombe en panne devenait
     * incapable de chauffer. Le poids redevient simplement inconnu, et la règle se tait.
     */
    @Test fun dryHeatIgnoresABrokenScale() {
        val b = Bench().ready().loaded(600)
        assertNotNull("bol plein : ${b.snap.weightG} g", b.snap.netLoadG)
        b.board.scaleOverload = true
        b.board.contentWeightG = 0
        b.step(3_000)
        assertEquals("overload", b.snap.scaleState)
        val v = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000))
        assertFalse("une balance en panne n'est pas un bol vide : " + v.message, v.has(SafetyPolicy.DRY_HEAT))
        assertNull("et le poids ne prouve plus rien", b.snap.netLoadG)
    }

    /** Le bol retiré puis reposé pèse toujours autant : la référence tient. */
    @Test fun smartReferenceSurvivesTheBowlBeingLifted() {
        val b = SmartBench().calibrated(2_150)
        b.lidOpen = false
        b.grossWeightG = 0
        b.liftTheBowl()
        b.grossWeightG = 2_150
        b.step(1_000)
        assertTrue(b.c.snapshot().weightKnown)
        assertEquals(0, b.c.snapshot().weightG)
    }

    /**
     * Et elles survivent à un redémarrage de Bae : l'application les lui rend, **toutes les deux**
     * (`ControllerConfig.emptyBowlG` et `emptyBowlCoveredG`). Le banc démarre couvercle fermé, l'état
     * dans lequel une chauffe se demande, donc c'est la seconde qui sert ici.
     */
    @Test fun smartReferenceSurvivesARestart() {
        val b = SmartBench(ControllerConfig(emptyBowlG = 2_150, emptyBowlCoveredG = 2_150))
        b.grossWeightG = 2_465
        b.step(5_000)
        assertTrue(b.c.snapshot().weightKnown)
        assertEquals(315, b.c.snapshot().weightG)
    }

    /**
     * Rendue seule, la référence couvercle retiré ne couvre pas la configuration où l'on chauffe — et
     * **elle ne sert pas davantage dans la sienne** : la paire est tenue ensemble (cf.
     * `MachineController.referenceG`). C'est la dégradation voulue : un robot qui vient d'une version de
     * Bae antérieure à la seconde pesée n'hérite pas d'un net faux, il hérite d'un net absent, et
     * l'entretien le lui dit.
     *
     * **Ce que cette atomicité évite, et c'est son vrai motif** : un poids qui passerait de connu à
     * inconnu à chaque mouvement du couvercle. `Snapshot.trendWeightG` changerait alors d'échelle sans
     * arrêt, et `CookEngine.weighed` reprendrait un ajout pesé à zéro à chaque ouverture : l'étape
     * « ajoute 200 g » ne pourrait jamais s'achever. L'essai suit le couvercle de part et d'autre.
     */
    @Test fun smartARestartWithOnlyTheBareReferenceKnowsNothingAtAll() {
        val b = SmartBench(ControllerConfig(emptyBowlG = 1_475))
        b.lidWeightG = 640
        b.grossWeightG = 1_475
        b.step(5_000)
        assertFalse("couvercle posé : la référence qu'il faudrait n'existe pas", b.c.snapshot().weightKnown)
        assertEquals(0, b.c.snapshot().weightG)
        // Le couvercle bouge : le poids reste inconnu, il n'oscille pas.
        for (i in 0 until 3) {
            b.lidOpen = true
            b.step(2_000)
            assertFalse("couvercle retiré : la paire est incomplète, donc inconnu aussi",
                b.c.snapshot().weightKnown)
            b.lidOpen = false
            b.step(2_000)
            assertFalse(b.c.snapshot().weightKnown)
        }
        // La série reste à décalage constant pour les suivis (brut), c'est ce dont dépend l'ajout pesé.
        b.lidOpen = true
        b.step(2_000)
        assertEquals(1_475, b.c.snapshot().trendWeightG)
        b.grossWeightG = 1_475 + 200
        b.step(1_000)
        assertEquals("200 g versés : la différence reste lisible", 1_675, b.c.snapshot().trendWeightG)
    }

    /**
     * **À moitié relevées, les références ne sont pas conservées.** Elles servent ensemble et sont
     * oubliées ensemble ; les conserver séparément ferait renaître demain l'état à moitié relevé, celui
     * qui empêche un ajout pesé de s'achever. Ce que cela coûte, et c'est assumé : qui éteint le robot
     * entre les deux pesées les refait toutes les deux — dix secondes, contre une recette bloquée.
     */
    @Test fun aHalfDoneWeighingIsNotKept() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.grossWeightG = 1_475
        b.lidOpen = true
        b.step(5_000)
        assertTrue(b.c.calibrateEmptyBowl().ok)
        assertEquals("rien à conserver tant que la paire est incomplète", NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlG)
        assertEquals(NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlCoveredG)
        // La seconde pesée faite, les deux sont publiées.
        b.lidOpen = false
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowlCovered().ok)
        assertEquals(1_475, b.c.snapshot().emptyBowlG)
        assertEquals(2_115, b.c.snapshot().emptyBowlCoveredG)
    }

    /**
     * Une référence couverte à 0 g conservée n'est pas une mesure — jumeau de
     * [aZeroReferenceLeftByAnOlderBuildIsNotTakenForAMeasurement] pour la seconde référence. Une pesée
     * rend forcément au moins 1 g (le bol et son couvercle pèsent), tandis qu'un 0 est la trace d'une
     * référence **déduite** d'une tare honorée par la carte, qui ne vaut que pour sa session. Repris tel
     * quel, il ferait du brut le net : un bol vide couvert passerait pour 2 115 g de contenu **connu**.
     */
    @Test fun aZeroCoveredReferenceLeftByATareIsNotTakenForAMeasurement() {
        val b = SmartBench(ControllerConfig(emptyBowlG = 1_475, emptyBowlCoveredG = 0))
        b.lidWeightG = 640
        b.grossWeightG = 1_475
        b.step(5_000)
        assertEquals("un 0 conservé n'est pas une référence", null, b.c.emptyBowlCoveredReferenceG)
        assertFalse(b.c.snapshot().weightKnown)
        assertEquals("surtout pas 2 115 g de contenu connu", 0, b.c.snapshot().weightG)
    }



    /**
     * **Un « Zéro » en recette ne touche pas à la tare d'origine.** C'est la règle que le propriétaire du
     * robot a posée : on pèse le bol vide une fois, dans l'entretien ; en recette « Zéro » ne fait que
     * ramener l'affichage à 0 ; en sortant on retrouve la tare d'origine.
     *
     * Avant, la tare partait **à la carte**. La carte tarait, son zéro se déplaçait, et le contrôleur
     * réexprimait ses deux références pour suivre : elles devenaient *déduites*, l'instantané les publiait
     * « inconnues », et l'application les effaçait du disque. Un seul « Zéro » en recette effaçait les deux
     * pesées de l'entretien.
     */
    @Test fun smartTareInARecipeKeepsTheMeasuredReferences() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_950            // 800 g de soupe dans le bol
        b.step(3_000)
        assertEquals(800, b.c.snapshot().weightG)
        b.c.tare()
        b.step(3_000)
        assertEquals("l'affichage repart de 0", 0, b.c.snapshot().weightG)
        assertEquals("rien n'est parti à la carte", 0, b.tareFrames)
        // Ce qui ne doit surtout pas avoir bougé : les deux références, et le fait qu'elles soient mesurées.
        assertEquals(2_150, b.c.emptyBowlReferenceG)
        assertEquals("la référence mesurée est toujours publiée, donc conservée",
            2_150, b.c.snapshot().emptyBowlG)
        assertEquals(2_150, b.c.snapshot().emptyBowlCoveredG)
        assertTrue(b.c.snapshot().emptyBowlRefsMeasured)
        // Et le net **vrai** reste connu du contrôleur : une tare ne cache plus rien à la règle.
        assertEquals("le contrôleur sait toujours qu'il y a 800 g", 800, b.c.snapshot().netLoadG)
        // Un ajout de 200 g se suit bien depuis le nouveau zéro.
        b.grossWeightG = 3_150
        b.step(3_000)
        assertEquals(200, b.c.snapshot().weightG)
        assertEquals(1_000, b.c.snapshot().netLoadG)
    }

    /**
     * **Un « Zéro » appuyé juste après avoir bougé le couvercle ne doit pas se tromper de référence.**
     *
     * `referenceG` ne croit un changement de configuration qu'une fois celui-ci tenu pendant
     * `lidSettleMs` (1 s). Or une tare aboutit au bout de `tareDelayMs` (900 ms) : appuyée dans la
     * seconde qui suit le retrait du couvercle, elle calculait son décalage contre la référence
     * *couverte* alors que le couvercle était déjà parti — et se trompait alors du poids du couvercle,
     * 640 g ici, pour tout le reste de la recette. C'est une course, pas un cas limite : retirer le
     * couvercle et appuyer sur « Zéro » dans la foulée est exactement ce qu'on fait en cuisine.
     */
    @Test fun aTareJustAfterTheLidMovedWaitsForTheConfiguration() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.calibrated(1_475)
        // Bol couvert, 250 g dedans : la configuration établie est « couvert ».
        b.grossWeightG = 1_475 + 250
        b.step(3_000)
        assertEquals(250, b.c.snapshot().weightG)
        // On retire le couvercle et on appuie sur « Zéro » aussitôt.
        b.lidOpen = true
        b.step(300)
        b.c.tare()
        b.step(1_500)
        assertEquals("le zéro est pris sur le bol découvert, pas sur l'ancienne configuration",
            0, b.c.snapshot().weightG)
        // 300 g versés ensuite : c'est 300 qu'il faut lire, pas 300 ± le couvercle.
        b.grossWeightG = 1_475 + 250 + 300
        b.step(2_000)
        assertEquals(300, b.c.snapshot().weightG)
    }

    /**
     * **La bascule de référence est symétrique.** Une ouverture de couvercle n'était crue qu'après
     * `lidSettleMs`, mais une fermeture l'était immédiatement : l'appli passait sur la référence couverte
     * pendant que la balance, elle, n'avait pas fini de se stabiliser. Les deux sens attendent désormais
     * la même seconde, et le poids affiché ne saute plus du poids du couvercle au moment où on le repose.
     */
    @Test fun theReferenceSwitchIsSymmetric() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.calibrated(1_475)
        b.lidOpen = true
        b.step(3_000)
        b.grossWeightG = 1_475 + 250
        b.step(2_000)
        assertEquals(250, b.c.snapshot().weightG)
        // On repose le couvercle : la lecture monte de 640 g d'un coup (le banc les ajoute lui-même).
        b.lidOpen = false
        b.step(300)
        assertEquals("la configuration n'est pas encore établie : on garde l'ancienne référence",
            250 + 640, b.c.snapshot().weightG)
        b.step(1_500)
        assertEquals("une fois établie, le couvercle est déduit", 250, b.c.snapshot().weightG)
    }

    /**
     * **Le zéro est celui du moment où on appuie, pas celui du moment où la balance veut bien se taire.**
     *
     * Le défaut, relevé sur le robot : farine versée, « Zéro », puis un bocal de ~350 g posé — l'écran a
     * affiché 350 une seconde, puis **−30 g**. La tare n'attendait pas seulement le doigt retiré, elle
     * attendait un poids *établi*, et abandonnait au bout de `tareGiveUpMs`, qui valait **dix secondes**.
     * Pendant ces dix secondes elle pouvait aboutir à n'importe quel instant : elle a abouti une fois le
     * bocal posé, a donc pris son zéro sur « farine + bocal », et l'écran est retombé à ~0 puis à −30 g en
     * finissant de se stabiliser. Dix secondes, c'est tout le temps de poser un bocal.
     *
     * La lecture de l'instant de l'appui sert désormais d'ancre quand elle était déjà établie : le zéro
     * est pris là, tout de suite, et ce qu'on pose ensuite se pèse à partir de lui.
     */
    @Test fun theZeroIsTakenWhenTheButtonIsPressedNotLater() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_150 + 250          // 250 g de farine, poids établi
        b.step(3_000)
        assertEquals(250, b.c.snapshot().weightG)
        b.c.tare()
        b.step(200)
        assertEquals("le zéro est pris à l'appui, sans attendre", 0, b.c.snapshot().weightG)
        // Le bocal arrive ensuite : c'est lui qu'on pèse, pas un nouveau zéro.
        b.grossWeightG = 2_150 + 250 + 350
        b.step(3_000)
        assertEquals(350, b.c.snapshot().weightG)
    }

    /**
     * Et si le poids n'était **pas** établi à l'appui, la tare attend — mais pas dix secondes, et elle
     * n'ira pas se poser sur un contenu qui a changé entretemps : elle abandonne, et l'affichage continue
     * de dire la vérité plutôt que de mentir à partir d'un zéro pris ailleurs.
     */
    @Test fun aTarePressedOnAMovingScaleGivesUpRatherThanLandingLater() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_150 + 250
        b.step(3_000)
        // Le poids bouge au moment de l'appui (on verse encore) : le contrôleur l'a vu bouger.
        b.grossWeightG = 2_150 + 320
        b.step(300)
        b.c.tare()
        b.grossWeightG = 2_150 + 400
        b.step(300)
        // Puis le bocal, bien après ce qu'une tare a le droit d'attendre.
        b.grossWeightG = 2_150 + 400 + 350
        b.step(6_000)
        assertEquals("aucun zéro pris sur « farine + bocal »", 750, b.c.snapshot().weightG)
    }

    /**
     * **Tant que la tare n'est pas tranchée, aucun chiffre n'est acquis.** L'interface affichait 0 g dès
     * l'appui, de son propre chef, sans rien attendre : quand la tare était ensuite abandonnée, ou prise
     * sur autre chose, l'écran avait déjà affirmé un zéro. `tareWaiting` dit que c'est en suspens, et les
     * écrans écrivent « — » à la place.
     */
    @Test fun thePendingTareIsPublishedSoScreensCanSayNothingYet() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_150 + 250
        b.step(3_000)
        assertFalse("au repos, rien n'est en suspens", b.c.snapshot().tareWaiting)
        // Poids qui bouge à l'appui : la tare ne peut pas être tranchée tout de suite.
        b.grossWeightG = 2_150 + 300
        b.step(300)
        b.c.tare()
        b.step(100)
        assertTrue("en suspens : l'écran ne doit affirmer ni 0 ni l'ancien poids", b.c.snapshot().tareWaiting)
        // Abandonnée ou appliquée, elle finit par être tranchée, et le drapeau retombe.
        b.step(5_000)
        assertFalse(b.c.snapshot().tareWaiting)
        // Et sur un poids établi, le zéro est acquis dans la foulée : rien ne reste en suspens.
        b.step(2_000)
        b.c.tare()
        b.step(200)
        assertFalse("zéro pris à l'appui : rien à attendre", b.c.snapshot().tareWaiting)
        assertEquals(0, b.c.snapshot().weightG)
    }

    /** En quittant le travail, le zéro logiciel tombe : on retrouve la tare d'origine. */
    @Test fun leavingTheRecipeRestoresTheOriginalTare() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_950
        b.step(3_000)
        assertTrue(b.c.startJob(Programs.manual(1, 0, Direction.CLOCKWISE, 60_000)).ok)
        b.c.tare()
        b.step(3_000)
        assertEquals(0, b.c.snapshot().weightG)
        b.c.stop()
        b.step(6_000)
        b.c.clearFinished()
        b.step(1_000)
        assertEquals("sortie de recette : le poids réel revient", 800, b.c.snapshot().weightG)
        assertEquals(800, b.c.snapshot().netLoadG)
    }

    /**
     * **Une tare ne peut plus cacher le contenu à la règle de chauffe à vide.** C'est l'effet de bord
     * bienvenu du zéro logiciel : le contrôleur garde le net vrai, donc « Zéro » sur un bol plein ne rend
     * plus le poids inconnu — il reste connu, et il dit qu'il y a de quoi chauffer.
     */
    @Test fun aSoftwareTareHidesNothingFromTheDryHeatRule() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_950
        b.step(3_000)
        b.c.tare()
        b.step(3_000)
        assertEquals(0, b.c.snapshot().weightG)
        val hot = Programs.manual(1, 13, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true)
        val v = b.c.startJob(hot)
        assertFalse("800 g de soupe tarés : rien à refuser", v.has(SafetyPolicy.DRY_HEAT))
        assertTrue(v.message, v.ok)
        // Et le bol réellement vide reste refusé, zéro logiciel ou pas.
        b.c.stop(); b.step(6_000); b.c.clearFinished()
        b.grossWeightG = 2_150
        b.step(3_000)
        assertTrue(b.c.startJob(hot).has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * **Le joint que le dépôt ne voit pas** : `Snapshot.emptyBowlG` → `Prefs.emptyBowlG` →
     * `ControllerConfig.emptyBowlG`, autrement dit ce qui franchit une coupure de courant.
     *
     * Une référence **mesurée** (« Peser le bol vide ») fait l'aller-retour et le bol vide repesé demain
     * vaut toujours 0 g net — et un « Zéro » appuyé entretemps ne la détruit pas, puisqu'il ne touche
     * plus à la carte (cf. `smartTareInARecipeKeepsTheMeasuredReferences`).
     */
    @Test fun onlyAMeasuredReferenceSurvivesAPowerCut() {
        val mesuree = SmartBench().calibrated(2_150)
        val gardee = mesuree.c.snapshot().emptyBowlG
        assertEquals(2_150, gardee)
        val gardeeCouverte = mesuree.c.snapshot().emptyBowlCoveredG
        assertEquals(2_150, gardeeCouverte)
        val demain = SmartBench(ControllerConfig(emptyBowlG = gardee, emptyBowlCoveredG = gardeeCouverte))
        demain.grossWeightG = 2_150
        demain.step(5_000)
        assertTrue("une référence mesurée franchit le redémarrage", demain.c.snapshot().weightKnown)
        assertEquals(0, demain.c.snapshot().weightG)

        // **Et un « Zéro » appuyé entretemps n'y change rien.** C'était le défaut : la tare partait à la
        // carte, le contrôleur réexprimait ses références pour suivre le nouveau zéro, elles devenaient
        // déduites, l'instantané les publiait inconnues et l'application les effaçait du disque. Le
        // lendemain, balance à « — » et deux pesées à refaire.
        val tare = SmartBench().calibrated(2_150)
        tare.grossWeightG = 2_465
        tare.step(2_000)
        tare.c.tare()
        tare.step(3_000)
        assertEquals("la référence mesurée ne bouge pas", 2_150, tare.c.emptyBowlReferenceG)
        val apres = SmartBench(ControllerConfig(
            emptyBowlG = tare.c.snapshot().emptyBowlG,
            emptyBowlCoveredG = tare.c.snapshot().emptyBowlCoveredG,
        ))
        apres.grossWeightG = 2_150   // bol vide, le lendemain
        apres.step(5_000)
        assertTrue("les pesées de l'entretien ont franchi la coupure", apres.c.snapshot().weightKnown)
        assertEquals("et un bol vide pèse bien 0 g de contenu", 0, apres.c.snapshot().weightG)
    }


    /**
     * **Bol retiré : aucune tare ne part.** Sans bol la balance lit ≈ 0 g ; une tare envoyée là ferait
     * conclure « la base a taré, le bol est le zéro », la référence tomberait à 0, le brut deviendrait le
     * net, et un bol vide reposé pèserait 2150 g — assez pour être chauffé à distance. On n'envoie rien.
     */
    @Test fun smartTareWithTheBowlOutIsNeverSent() {
        val b = SmartBench()
        b.alter = { it[12] = 0x40.toByte() }
        b.grossWeightG = 0
        b.step(5_000)
        b.c.tare()
        b.step(5_000)
        assertEquals("aucune tare sans bol", 0, b.tareFrames)
        assertFalse("et surtout : aucune référence établie", b.c.snapshot().weightKnown)
        assertEquals(null, b.c.emptyBowlReferenceG)
    }



    /** La référence ne se relève pas tant que l'arrêt n'est pas établi (`stopSettleMs`). */
    @Test fun smartCalibrationWaitsForTheStopToSettle() {
        val b = SmartBench().running()
        b.grossWeightG = 2_150
        b.step(2_000)
        // Arrêt demandé, couvercle retiré dans la foulée : tout est en règle sauf l'arrêt, pas encore établi.
        b.c.stop()
        b.lidOpen = true
        b.step(300)
        assertTrue(b.c.calibrateEmptyBowl().has("moving"))
        b.step(3_000)
        val v = b.c.calibrateEmptyBowl()
        assertTrue(v.message, v.ok)
    }

    /**
     * **Le blocage du propriétaire, relevé le 24/12 sur son robot.** Sa carte garde un décalage de tare
     * qui fait lire le bol vide nu en **négatif**, et ce décalage franchit une extinction complète : aucun
     * geste de Bae ne lui rend son zéro d'usine (les deux chemins de tare refusent de tarer bol absent, à
     * raison). Refuser un brut négatif lui interdisait donc la toute première pesée du portage.
     *
     * Or un brut négatif n'est pas une lecture fausse : si le bol vide lit −505 g, la référence du bol vide
     * **est** −505 g. L'arithmétique du net ne suppose jamais un zéro d'usine, seulement un zéro *stable*,
     * et c'est précisément ce que la mesure du 24/12 établit. Le danger que ce refus avait l'air de couvrir
     * — tarer un bol plein puis le déclarer vide — est couvert ailleurs, par `tareMayHideContents`.
     */
    @Test fun smartANegativeEmptyBowlIsStillAReference() {
        val b = SmartBench()
        b.grossWeightG = -505           // carte tarée bas : le bol vide nu lit négatif
        b.lidOpen = true
        b.step(5_000)
        val v = b.c.calibrateEmptyBowl()
        assertTrue(v.message, v.ok)
        assertEquals(-505, b.c.emptyBowlReferenceG)
        b.lidOpen = false
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowlCovered().ok)
        b.grossWeightG = -5             // 500 g d'eau versés
        b.step(2_000)
        assertTrue("un zéro décalé reste un zéro", b.c.snapshot().weightKnown)
        assertEquals(500, b.c.snapshot().weightG)
    }

    /**
     * Et la paire négative se conserve d'un allumage à l'autre **avec son signe** : c'est tout l'enjeu de
     * l'encodage, le signe ne servant plus de sentinelle « aucune référence ». Conservée sans son signe,
     * ou relue comme une absence, la pesée serait à refaire à chaque allumage — c'est-à-dire jamais faite.
     */
    @Test fun smartANegativeReferencePairSurvivesARestart() {
        val b = SmartBench()
        b.lidWeightG = 640
        b.calibrated(-505)
        val bare = b.c.snapshot().emptyBowlG
        val covered = b.c.snapshot().emptyBowlCoveredG
        assertEquals("publiée telle quelle, signe compris", -505, bare)
        assertEquals(135, covered)
        val demain = SmartBench(ControllerConfig(emptyBowlG = bare, emptyBowlCoveredG = covered))
        demain.lidWeightG = 640
        demain.grossWeightG = -505
        demain.step(5_000)
        assertTrue("rendue par l'application, elle sert encore", demain.c.snapshot().weightKnown)
        assertEquals(0, demain.c.snapshot().weightG)
        demain.grossWeightG = -505 + 300
        demain.step(1_000)
        assertEquals(300, demain.c.snapshot().weightG)
    }

    /**
     * **Mise à jour depuis une version qui encodait l'absence par le signe.** Le robot du propriétaire en
     * vient : ces versions écrivaient `-1` pour « aucune référence ». Relu comme une référence de −1 g, ce
     * `-1` ferait du brut le net à un gramme près — un bol vide passerait pour 2 149 g de contenu *connu*,
     * la chauffe à vide serait de nouveau autorisée et l'alerte de surcharge permanente.
     *
     * Ce que cela coûte, et c'est assumé : une référence réellement mesurée à −1 g est indiscernable de
     * cet héritage et se perd au redémarrage. Le stockage (`SharedPreferences`) impose une sentinelle dans
     * le domaine des entiers ; des deux lectures possibles de ce `-1`, seule « aucune » est sûre, et son
     * prix est une pesée à refaire sur le gramme qui l'atteindrait.
     */
    @Test fun smartAMinusOneLeftByAnOlderBuildIsStillNoReference() {
        val b = SmartBench(ControllerConfig(emptyBowlG = -1, emptyBowlCoveredG = -1))
        b.grossWeightG = 2_150          // bol VIDE
        b.step(5_000)
        assertEquals("un -1 hérité n'est pas une référence", null, b.c.emptyBowlReferenceG)
        assertEquals(null, b.c.emptyBowlCoveredReferenceG)
        assertFalse(b.c.snapshot().weightKnown)
        assertEquals("surtout pas 2 149 g de contenu connu", 0, b.c.snapshot().weightG)
    }

    /**
     * **Un brut nul se pèse aussi, mais ne se conserve pas.** Sur une carte tarée pile sur son bol vide, le
     * bol vide lit 0 g : c'est une référence juste pour la session, et la refuser n'apporterait rien — le
     * net lit alors directement le brut. Elle ne franchit pas un redémarrage pour autant, le 0 étant la
     * valeur qu'une version antérieure de cette branche écrivait pour une référence **déduite** d'une tare
     * (cf. `MachineController.storedReference`, et son jumeau
     * [aZeroReferenceLeftByAnOlderBuildIsNotTakenForAMeasurement]). Ce que cela coûte : une pesée à refaire
     * sur ce gramme-là. Ce que cela évite : la chauffe à vide d'un bol plein tare la veille.
     */
    @Test fun smartAZeroGrossIsWeighedButNotKept() {
        val b = SmartBench()
        b.grossWeightG = 0
        b.lidOpen = true
        b.step(5_000)
        assertTrue(b.c.calibrateEmptyBowl().ok)
        assertEquals(0, b.c.emptyBowlReferenceG)
        b.lidOpen = false
        b.step(2_000)
        assertTrue(b.c.calibrateEmptyBowlCovered().ok)
        b.grossWeightG = 400
        b.step(2_000)
        assertEquals("pour la session, le net est juste", 400, b.c.snapshot().weightG)
        // Mais au redémarrage, ce 0 ne se distingue pas de celui qu'une tare laissait : il ne revient pas.
        val demain = SmartBench(ControllerConfig(
            emptyBowlG = b.c.snapshot().emptyBowlG,
            emptyBowlCoveredG = b.c.snapshot().emptyBowlCoveredG,
        ))
        demain.grossWeightG = 2_150
        demain.step(5_000)
        assertFalse("un 0 conservé reste indiscernable d'une déduction", demain.c.snapshot().weightKnown)
    }

    /** Sans mesure fraîche, et alerte en cours : refus motivés, jamais d'exception (ruling R-A). */
    @Test fun smartCalibrationRefusesWithoutAFreshSampleOrWithAFault() {
        val b = SmartBench()
        assertTrue("aucune trame reçue", b.c.calibrateEmptyBowl().has("stale"))
        b.grossWeightG = 2_150
        b.lidOpen = true
        b.step(5_000)
        b.alter = { it[12] = (it[12].toInt() or 0x10).toByte(); it[16] = 7 }
        b.step(300)
        b.alter = {}
        b.step(300)
        assertTrue(b.c.calibrateEmptyBowl().has("fault"))
    }

    /**
     * L'instantané publie la référence mesurée, et la perte de celle-ci quand il y en a une.
     *
     * **Un « Zéro » n'en est plus une** : il ne touche pas aux références (cf.
     * `smartTareInARecipeKeepsTheMeasuredReferences`). Ce qui en fait perdre une, c'est une **repesée** du
     * bol nu : la configuration couverte se compare au même zéro de carte et redevient à mesurer, donc
     * inconnue, jusqu'à ce que l'entretien enchaîne la seconde pesée.
     */
    @Test fun theSnapshotPublishesTheReferenceAndItsLoss() {
        val b = SmartBench()
        b.grossWeightG = 2_150
        b.step(5_000)
        assertEquals("inconnue au départ", NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlG)
        b.calibrated(2_150)
        assertEquals(2_150, b.c.snapshot().emptyBowlG)
        // Un Zéro en recette : rien ne se perd.
        b.grossWeightG = 2_465
        b.step(2_000)
        b.c.tare()
        b.step(3_000)
        assertEquals("un Zéro ne perd aucune référence", 2_150, b.c.snapshot().emptyBowlG)
        // Une repesée du bol nu, en revanche, remet la configuration couverte à mesurer.
        b.grossWeightG = 2_150
        b.lidOpen = true
        b.step(3_000)
        assertTrue(b.c.calibrateEmptyBowl().ok)
        b.step(1_000)
        assertEquals("à moitié relevées : rien n'est publié", NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlG)
        assertEquals(NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlCoveredG)
    }

    /**
     * Passage entre processus : une carte à laquelle il manque le bit dit « on ne sait pas », jamais
     * « le poids est bon ». Aucun seuil absolu ne doit pouvoir s'armer sur une carte incomplète.
     */
    @Test fun anIncompleteSnapshotCardNeverClaimsToKnowTheWeight() {
        assertFalse(app.toque.core.machine.Snapshot.fromMap(emptyMap()).weightKnown)
        // Même exigence pour le net que juge la règle de chauffe à vide : absent, il ne prouve rien.
        assertNull(app.toque.core.machine.Snapshot.fromMap(emptyMap()).netLoadG)
        val round = app.toque.core.machine.Snapshot.fromMap(
            app.toque.core.machine.Snapshot(
                weightG = 315, weightKnown = true, netLoadG = 315, rawScaleG = 2_465, emptyBowlG = 2_150,
            ).toMap(),
        )
        assertTrue(round.weightKnown)
        assertEquals("le net franchit le passage entre processus", 315, round.netLoadG)
        // Et il franchit aussi son absence : un `null` ne doit pas se relire en zéro, qui vaudrait
        // « bol vide » et armerait le refus.
        assertNull(
            app.toque.core.machine.Snapshot.fromMap(
                app.toque.core.machine.Snapshot(weightKnown = true, netLoadG = null).toMap(),
            ).netLoadG,
        )
        // L'affichage et le net vrai voyagent séparément : un bol taré en recette garde les deux.
        val tare = app.toque.core.machine.Snapshot.fromMap(
            app.toque.core.machine.Snapshot(weightG = 0, weightKnown = true, netLoadG = 800).toMap(),
        )
        assertEquals(0, tare.weightG)
        assertEquals(800, tare.netLoadG)
        assertEquals(315, round.weightG)
        assertEquals(2_465, round.rawScaleG)
        assertEquals(2_150, round.emptyBowlG)
    }

    /** Le Connect pèse déjà net : aucune référence à relever, rien ne change. */
    @Test fun connectNeedsNoEmptyBowlReference() {
        val b = Bench().ready()
        b.board.contentWeightG = 600
        b.step(3_000)
        assertTrue(b.snap.weightKnown)
        assertTrue(b.snap.weightG in 590..610)
        assertTrue(b.c.calibrateEmptyBowl().has("not_needed"))
    }

    // ---------------------------------------------------------------- Smart : température non fiable

    /**
     * Chauffe puis arrêt sur le Smart. À la sortie la base annonce toujours 0 °C : c'est exactement la
     * situation de la contrainte globale n° 2, un bol brûlant qui se lit « froid ».
     */
    private fun smartAfterHeating(): SmartBench {
        val b = SmartBench()
        b.step(600)
        assertEquals(LinkState.READY, b.c.link)
        val v = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 30_000))
        assertTrue(v.message, v.ok)
        b.step(5_000)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
        b.c.stop()
        b.step(3_000)
        b.c.clearFinished()
        assertEquals("la base n'annonce aucune chaleur", 0, b.c.snapshot().actualTempC)
        return b
    }

    /** Turbo refusé après une chauffe, alors même que la base annonce 0 °C. */
    @Test fun smartTurboIsRefusedAfterHeatingThoughTheBaseReportsZero() {
        val b = smartAfterHeating()
        assertTrue(b.c.contentMayBeHot)
        assertTrue(b.c.snapshot().hot)
        val v = b.c.turboPress()
        assertFalse(v.ok)
        assertTrue(v.message, v.has(SafetyPolicy.HOT_BLEND))
        b.step(100)
        assertTrue("aucune trame Turbo n'est partie", b.stopped)
    }

    /**
     * Au démarrage, rien ne dit que le bol est froid : Bae a pu être lancé après une chauffe de l'appli
     * d'origine, ou redémarrer après un plantage. La présomption est donc armée d'emblée.
     */
    @Test fun smartPresumesHeatUntilABowlRemovalIsSeen() {
        val b = SmartBench()
        b.step(3_000)
        assertTrue("armée dès le départ, sans aucune chauffe observée", b.c.contentMayBeHot)
        val refused = b.c.turboPress()
        assertFalse(refused.ok)
        assertTrue(refused.message, refused.has(SafetyPolicy.HOT_BLEND))
    }

    /**
     * **Mise à jour depuis une version antérieure de cette branche.** Celle-ci conservait la référence 0
     * produite par une tare honorée par la carte. Un robot qui arrive avec ce 0 ne doit pas repartir
     * d'une référence prétendument mesurée : un bol vide y pèserait 2 150 g de contenu *connu* et la
     * chauffe à vide serait de nouveau autorisée. Ce 0 est écarté à la lecture
     * (`MachineController.storedReference`) : c'est la seule des deux lectures possibles qui soit sûre, et
     * son prix est qu'une référence mesurée à 0 g ne franchit pas un redémarrage non plus (cf.
     * [smartAZeroGrossIsWeighedButNotKept]).
     */
    @Test fun aZeroReferenceLeftByAnOlderBuildIsNotTakenForAMeasurement() {
        // La paire est **complète** : ces versions publiaient bien les deux, et sans la seconde l'essai ne
        // verrait rien (la paire incomplète suffisant déjà à rendre le poids inconnu, cf. `referenceG`).
        val b = SmartBench(ControllerConfig(emptyBowlG = 0, emptyBowlCoveredG = 2_150))
        b.grossWeightG = 2_150          // bol VIDE : la carte a oublié sa tare entretemps
        b.step(5_000)
        assertFalse("un 0 conservé n'est pas une mesure", b.c.snapshot().weightKnown)
        assertEquals(0, b.c.snapshot().weightG)
        assertEquals("et il n'est pas reconduit", NO_EMPTY_BOWL_REF, b.c.snapshot().emptyBowlG)
    }

    /**
     * **Coupure de liaison : on ne sait plus rien, la déclaration comprise.** La base a pu être rallumée et
     * personne n'a regardé dans le bol depuis : une déclaration d'avant la coupure ne survit pas.
     */
    @Test fun smartALinkBounceUndoesTheDeclaration() {
        val b = SmartBench()
        b.step(3_000)
        b.declareNotHot()
        assertFalse("levée avant la coupure", b.c.contentMayBeHot)
        b.c.onTransportDown("câble")
        b.c.onTransportUp("ttyMT1")
        assertTrue("après une reconnexion, plus rien n'est connu", b.c.contentMayBeHot)
        b.step(3_000)
        val v = b.c.turboPress()
        assertFalse(v.ok)
        assertTrue(v.message, v.has(SafetyPolicy.HOT_BLEND))
    }

    /** Mixage rapide après une chauffe : confirmation exigée, toujours avec 0 °C annoncé. */
    @Test fun smartHotBlendNeedsConfirmationAfterHeating() {
        val b = smartAfterHeating()
        val fast = { confirmed: Boolean -> Programs.manual(7, 0, Direction.CLOCKWISE, 30_000, hotBlendConfirmed = confirmed) }
        val v = b.c.startJob(fast(false))
        assertFalse(v.ok)
        assertTrue(v.message, v.has(SafetyPolicy.HOT_BLEND))
        val ok = b.c.startJob(fast(true))
        assertTrue(ok.message, ok.ok)
    }

    /** Contre-épreuve : une fois le bol déclaré non chaud, le mixage rapide repart sans confirmation. */
    @Test fun smartColdBlendNeedsNoConfirmationAfterADeclaration() {
        val b = SmartBench()
        val before = b.c.startJob(Programs.manual(7, 0, Direction.CLOCKWISE, 30_000))
        assertFalse("rien de déclaré : confirmation exigée", before.ok)
        assertTrue(before.message, before.has(SafetyPolicy.HOT_BLEND))
        b.declareNotHot()
        b.step(600)
        val v = b.c.startJob(Programs.manual(7, 0, Direction.CLOCKWISE, 30_000))
        assertTrue(v.message, v.ok)
    }

    // ------------------------------------------------ la présomption ne se lève que sur déclaration

    /**
     * **Le retrait du bol ne lève plus rien.** Mesuré sur le robot du propriétaire le 28/12 : bol posé,
     * couvercle fermé, moteur arrêté, personne n'y touchant, le brut de la base éparpille sur 345 g d'une
     * trame à l'autre (470 → 815 g), avec des sorties à 6 890 g et −2 170 g, et dérive de plusieurs
     * centaines de grammes pendant qu'un bol chaud est retiré. La médiane n'y change rien : à la fenêtre
     * de verdict mesurée elle valait 1 060 g pour un bol qui en pesait 600. Comparer un retour de bol au
     * brut d'avant le retrait à `TARE_SAME_G` (15 g) près ne pouvait donc jamais réussir : la présomption
     * tombait à **tout** retour, vidé ou non. La balance ne sait pas si le bol a été vidé ; on cesse de
     * faire semblant.
     */
    @Test fun smartARemovalAloneNoLongerClearsThePresumption() {
        val b = SmartBench()
        b.grossWeightG = 2_465
        b.step(3_000)
        assertTrue(b.c.contentMayBeHot)
        b.liftTheBowl()
        b.step(3_000)
        assertTrue("la balance ne prouve pas qu'on a vidé le bol", b.c.contentMayBeHot)
        val v = b.c.turboPress()
        assertFalse(v.ok)
        assertTrue(v.message, v.has(SafetyPolicy.HOT_BLEND))
    }

    /** Le seul geste qui lève la présomption : la personne le dit. */
    @Test fun smartAnExplicitDeclarationClearsThePresumption() {
        val b = smartAfterHeating()
        assertTrue(b.c.contentMayBeHot)
        b.declareNotHot()
        assertFalse(b.c.contentMayBeHot)
        assertFalse(b.c.snapshot().hot)
        val v = b.c.turboPress()
        assertTrue(v.message, v.ok)
    }

    /** La déclaration vaut pour l'état présent, pas pour l'avenir : la chauffe suivante réarme. */
    @Test fun smartTheNextHeatArmsThePresumptionAgainAfterADeclaration() {
        val b = SmartBench()
        b.step(600)
        b.declareNotHot()
        assertFalse(b.c.contentMayBeHot)
        val v = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000))
        assertTrue(v.message, v.ok)
        b.step(5_000)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
        assertTrue("une chauffe commandée réarme la présomption", b.c.contentMayBeHot)
    }

    /** Se déclarer froid pendant qu'on chauffe n'a aucun sens : c'est refusé, et rien ne change. */
    @Test fun smartADeclarationIsRefusedWhileHeatIsCommanded() {
        val b = SmartBench()
        b.step(600)
        val started = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000))
        assertTrue(started.message, started.ok)
        b.step(5_000)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
        val v = b.c.declareContentsNotHot()
        assertFalse(v.ok)
        assertTrue(v.message, v.has("declare_heating"))
        assertTrue("la présomption tient", b.c.contentMayBeHot)
    }

    /** Sur le Connect la sonde répond : il n'y a rien à déclarer, et la déclaration est refusée. */
    @Test fun theConnectRefusesTheDeclarationBecauseItHasAProbe() {
        val b = Bench().ready()
        val v = b.c.declareContentsNotHot()
        assertFalse(v.ok)
        assertTrue(v.message, v.has("declare_measured"))
    }

    /**
     * **Turbo confirmable quand le chaud n'est que présumé.** Le refus sec était incohérent — la vitesse 7
     * confirmée passait, le Turbo non — et il rendait *impossible* une recette contenant une étape Turbo
     * sur un Smart, aucune étape ne pouvant confirmer. Un accord explicite, et une seule fois.
     */
    @Test fun smartTurboIsConfirmableWhenTheHeatIsOnlyPresumed() {
        val b = smartAfterHeating()
        val refused = b.c.turboPress()
        assertFalse(refused.ok)
        assertTrue(refused.message, refused.has(SafetyPolicy.HOT_BLEND))
        b.step(100)
        assertTrue("sans accord, aucune trame Turbo ne part", b.stopped)
        val ok = b.c.turboPress(confirmedHot = true)
        assertTrue(ok.message, ok.ok)
        b.step(100)
        assertEquals("trame Turbo", Smart.TURBO_SIZE, b.last.size)
    }

    /**
     * **Et une température mesurée chaude interdit toujours le Turbo, sans confirmation possible.** Là il
     * y a une mesure, pas une présomption : rien à arbitrer par un appui.
     */
    @Test fun aMeasuredHotBowlRefusesTurboWithNoWayToConfirm() {
        val b = Bench().ready().loaded()
        b.board.forcedTempC = 80
        b.step(500)
        val v = b.c.turboPress(confirmedHot = true)
        assertFalse(v.ok)
        assertTrue(v.message, v.has("turbo_hot"))
        assertFalse("ce n'est pas une confirmation qui l'ouvre", v.has(SafetyPolicy.HOT_BLEND))
    }

    /**
     * **Sur une base dont la publication est écrêtée, un chiffre cité est un minorant.** Mesuré sur le Smart
     * du propriétaire le 28/12 (session « Sonde de température du bol ») : la carte ne publie la
     * température qu'à travers son régulateur et **l'écrête à la consigne** — la même eau à 55 °C se lit
     * 37 °C pendant une cuisson dont la consigne est 37. La première valeur publiée est la vraie, donc le
     * matériel mesure bien ; c'est la publication qui plafonne. Un refus qui annonce « contenu à 62 °C »
     * affirmerait donc une précision qu'il n'a pas : il dit « au moins ».
     */
    @Test fun smartARefusalQuotesAMeasurementAsALowerBound() {
        val b = SmartBench()
        b.declareNotHot()
        // 62 °C publiés par la base (octets 20-21), au-dessus du seuil : la mesure parle d'elle-même.
        b.alter = { it[20] = 0; it[21] = 62 }
        b.step(1_000)
        val v = b.c.turboPress()
        assertFalse(v.ok)
        assertTrue(v.message, v.has("turbo_hot"))
        assertTrue("un minorant se dit « au moins » : ${v.message}", v.message.contains("au moins"))
    }

    /** Sur le Connect, rien n'est écrêté : la mesure se cite telle quelle, sans « au moins ». */
    @Test fun theConnectQuotesItsMeasurementAsIs() {
        val b = Bench().ready().loaded()
        b.board.forcedTempC = 80
        b.step(500)
        val v = b.c.turboPress()
        assertFalse(v.ok)
        assertTrue(v.message, v.has("turbo_hot"))
        assertFalse("la mesure du Connect n'est pas un minorant : ${v.message}", v.message.contains("au moins"))
    }

    /** Connect : la présomption ne s'arme jamais, la mesure fait foi de bout en bout (aucune régression). */
    @Test fun theConnectNeverPresumesHeat() {
        val b = Bench().ready().loaded()
        assertTrue(b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 300_000)).ok)
        b.step(200_000)
        assertFalse(b.c.contentMayBeHot)
        assertTrue(b.snap.hot)
        b.c.stop(); b.step(3_000); b.c.clearFinished()
        b.board.forcedTempC = 20     // refroidissement mesuré : la règle se lève d'elle-même
        b.step(500)
        assertFalse(b.snap.hot)
        val v = b.c.turboPress()
        assertTrue(v.message, v.ok)
    }

    // ---------------------------------------------------------------- Smart : réglages refusés par la base

    /**
     * La base Smart n'accepte Malaxer qu'à la vitesse 4 exactement : la montée progressive ne doit pas
     * lui envoyer de palier, sous peine d'une trame refusée (et d'une alerte interne).
     */
    @Test fun smartKneadNeverRampsThroughRefusedSpeeds() {
        val b = SmartBench(ControllerConfig(rampStepMs = 250))
        b.declareNotHot()
        b.step(600)
        assertTrue(b.c.startJob(Programs.knead(45_000)).ok)
        b.step(50_000)
        val halfSteps = b.tx.filter { it.size == Smart.TX_SIZE }.map { it[16].toInt() }.distinct().sorted()
        assertEquals("demi-pas émis : $halfSteps", listOf(0, 8), halfSteps)
        assertEquals("", b.c.snapshot().faultCode)
    }

    /**
     * Vapeur garde une phase que la base Smart refuse : Bae la refuse avant de démarrer, au lieu de la
     * découvrir au milieu du programme.
     *
     * Rissoler, elle, passe désormais par `SAISIR_REPOS` — c'est l'objet de
     * [smartToastRunsThroughTheBoardsSaisirProgram]. La Vapeur de Bae tourne à vitesse 0, et la table
     * de la base n'a **aucun** programme de vapeur : il n'existe donc pas de voie mesurée pour elle.
     */
    @Test fun smartRefusesSettingsItsBaseWouldReject() {
        val b = SmartBench()
        b.step(600)
        val steam = b.c.startJob(Programs.steam(60_000))
        assertFalse(steam.ok)
        assertTrue(steam.message, steam.has("board_setting"))
        b.step(1_000)
        assertEquals("rien n'a atteint le fil", "", b.c.snapshot().faultCode)
        assertTrue(b.stopped)
    }

    /**
     * Rissoler sur le Smart : la phase active part en réglage libre, et la phase **chauffée à
     * l'arrêt** — que la base refuse en réglage libre — part par `SAISIR_REPOS`, le programme relevé
     * sur l'appli d'origine. L'essai lit la trame, pas le verdict : fonction 4, cran 20 (130 °C), sens
     * inverse, et la vitesse en demi-pas qui distingue les deux phases.
     */
    @Test fun smartToastRunsThroughTheBoardsSaisirProgram() {
        val b = SmartBench()
        // Sonde en vie (45 °C, comme la trame mesurée) et bol chargé : sans cela la chauffe est refusée
        // pour des raisons qui n'ont rien à voir avec le programme.
        b.alter = { it[20] = 0; it[21] = 45 }
        b.calibrated(2_150)
        b.grossWeightG = 2_150 + 600
        b.step(1_000)
        val v = b.c.startJob(Programs.toast(420_000))
        assertTrue(v.message, v.ok)
        b.tx.clear()
        b.step(40_000)
        assertEquals("", b.c.snapshot().faultCode)
        val actives = b.tx.filter { it.size == Smart.TX_SIZE && it[19].toInt() != 0 }
        assertTrue("des trames de Rissoler sont parties", actives.isNotEmpty())
        for (f in actives) {
            assertEquals("fonction Saisir", 4, f[19].toInt())
            assertEquals("130 °C", 20, f[10].toInt())
            assertEquals("sens inverse", 1, f[17].toInt())
        }
        val halfSteps = actives.map { it[16].toInt() }.distinct().sorted()
        assertEquals("brassage puis repos chauffé : $halfSteps", listOf(0, 2), halfSteps)
    }

    /**
     * Les 40 °C de la base Smart, cran absent de la table de l'application : le réglage les demande par
     * `smartTemperatureLevel`, et c'est bien le cran 2 de la table du fil qui part (octet 10), non le
     * cran 1 (37 °C) que porte `temperatureLevel`.
     */
    @Test fun smart40DegreesReachesTheWire() {
        val reglage = BoardOffer.withTemperature(
            Setting(Operation.STANDARD, 1, 0, Direction.CLOCKWISE), 40, SmartCodec(),
        )
        assertEquals("cran de l'appli le plus proche en dessous", 1, reglage!!.temperatureLevel)
        assertEquals("cran de la table du fil", 2, reglage.smartTemperatureLevel)
        assertEquals("40 °C n'existe pas dans la table de l'application", -1, Mcc.levelForCelsius(40))

        val b = SmartBench()
        b.alter = { it[20] = 0; it[21] = 45 }
        b.calibrated(2_150)
        b.grossWeightG = 2_150 + 600
        b.step(1_000)
        val spec = JobSpec(
            kind = JobKind.MANUAL, label = "40 °C", phases = listOf(Phase(reglage, 60_000L)),
            totalMs = 60_000L, cyclic = false, hotBlendConfirmed = true,
        )
        val verdict = b.c.startJob(spec)
        assertTrue(verdict.message, verdict.ok)
        b.step(2_000)
        assertEquals("", b.c.snapshot().faultCode)
        assertEquals("40 °C sur le fil", 2, b.last[10].toInt())
        // Changer de température emporte le cran du fil : sans cela la base continuerait de recevoir
        // 40 °C alors que l'utilisateur vient de demander 90.
        assertTrue(b.c.adjust(temperatureLevel = Mcc.levelForCelsius(90)).ok)
        b.step(2_000)
        assertEquals("90 °C sur le fil", Smart.TEMPERATURE_LEVELS.indexOf(90), b.last[10].toInt())
        // …et le couple les ramène : c'est le chemin que l'écran manuel emprunte en cours de programme
        // (`ManualScreen.sendAdjust`, par la route IPC `Ipc.ADJUST`). Sans le second cran, `adjust`
        // retombait à 37 °C et le paramètre n'avait aucun appelant.
        assertTrue(b.c.adjust(temperatureLevel = 1, smartTemperatureLevel = 2).ok)
        b.step(2_000)
        assertEquals("de nouveau 40 °C sur le fil", 2, b.last[10].toInt())
    }

    /**
     * Contrainte globale n° 3 : élargir le chemin d'un réglage ne change pas un octet sur le Connect.
     * Aucun programme imposé ne lui est attaché, et chaque trame émise est exactement celle que son
     * codec produit pour le réglage nu de la phase.
     */
    @Test fun connectWireIsUnchangedByTheWiderSettingPath() {
        for (spec in listOf(Programs.toast(420_000), Programs.steam(60_000), Programs.knead(45_000))) {
            assertEquals("aucun programme imposé", spec, BoardOffer.forBoard(spec, ConnectCodec))
        }
        val b = Bench().ready().loaded()
        assertTrue(b.c.startJob(Programs.toast(420_000)).ok)
        b.raw.clear()
        b.step(40_000)
        val attendues = Programs.toast(420_000).phases.map { p ->
            val s = p.setting
            hex(ConnectCodec.encodeTx(s.operation, s.speed, s.temperatureLevel, s.direction))
        }.toSet() + Direction.values().map { hex(ConnectCodec.encodeTx(Operation.STOP, 0, 0, it)) }
        for (f in b.raw) assertTrue("trame inattendue : ${hex(f)}", hex(f) in attendues)
        assertTrue("les deux phases de Rissoler sont passées", b.raw.map { hex(it) }.distinct().size >= 2)
    }

    /**
     * Les bornes de réglage viennent du codec. Éprouvé avec un codec factice aux bornes réduites : un
     * codec réel vaut 10 et 20, c'est-à-dire exactement les valeurs autrefois écrites en dur, et ne
     * prouverait donc rien.
     */
    @Test fun settingBoundsComeFromTheCodec() {
        val etroit = NarrowCodec(maxSpeed = 6, temperatureLevelCount = 3)
        fun check(speed: Int, level: Int, codec: BoardCodec) = SafetyPolicy.checkSetting(
            Setting(Operation.STANDARD, speed, level, Direction.CLOCKWISE), JobKind.MANUAL,
            Accessory.BLADE, HeatState.measured(20), hotBlendConfirmed = true, codec = codec,
        )
        assertTrue(check(7, 0, etroit).any { it.code == "speed_range" })
        assertTrue(check(1, 3, etroit).any { it.code == "temp_range" })
        assertTrue(check(6, 0, etroit).isEmpty())
        assertTrue(check(2, 2, etroit).isEmpty())
        // Les mêmes réglages passent sur une base aux bornes du Connect : c'est bien le codec qui parle.
        assertTrue(check(7, 0, ConnectCodec).isEmpty())
        assertTrue(check(1, 3, ConnectCodec).isEmpty())
    }

    // ---------------------------------------------------------------- Smart : arrêt sans mesure de régime

    /**
     * Une base qui ne mesure aucun régime : l'arrêt se lit sur la vitesse qu'elle annonce, sinon la
     * garde ne vérifierait plus rien (`actualRpm` y vaut toujours 0).
     */
    @Test fun motorStoppedUsesTheReportedSpeedWhenThereIsNoRpm() {
        val codec = SmartCodec()
        fun state(halfSteps: Int, active: Int): Telemetry {
            val r = ByteArray(Smart.RX_SIZE)
            intArrayOf(0xAA, 0x00, 0x34, 0x01, 0x0F, 0x00, 0x00).forEachIndexed { i, v -> r[i] = v.toByte() }
            r[8] = 0x08; r[9] = 2; r[25] = halfSteps.toByte(); r[28] = active.toByte()
            r[Smart.RX_SIZE - 1] = Smart.checksum(r, Smart.RX_SIZE - 1).toByte()
            return codec.decodeRx(r)
        }
        val spinning = state(8, 0)
        assertEquals(0, spinning.actualRpm)
        assertEquals(4, spinning.reportedSpeedLevel)
        assertFalse("vitesse 4 annoncée : le moteur n'est pas à l'arrêt", spinning.motorStopped)
        assertTrue(state(0, 0).motorStopped)
    }

    /**
     * Même garde côté alerte : une base qui annonce une vitesse alors que Bae commande l'arrêt doit lever
     * UNEXPECTED_MOTION. Elle se fondait sur `actualRpm`, toujours nul ici, et ne voyait donc rien.
     * (Le désaccord d'écho lève d'abord un BOARD_ERROR, de rang inférieur : c'est bien le mouvement
     * inattendu qui reste affiché.)
     */
    @Test fun smartReportsUnexpectedMotionFromTheAnnouncedSpeed() {
        val b = SmartBench()
        b.alter = { it[25] = 8; it[28] = 0 }   // vitesse 4 annoncée, « inactif »
        b.step(10_000)
        assertEquals(FaultCode.UNEXPECTED_MOTION.name, b.c.snapshot().faultCode)
    }

    /** Sans régime mesuré, l'arrêt doit être établi (stopSettleMs) avant tout Turbo. */
    @Test fun smartWaitsForTheStopToSettleBeforeTurbo() {
        // Bol retiré au préalable : ce qui doit refuser ici est le délai d'arrêt, pas la chaleur présumée.
        val b = SmartBench().declareNotHot().running()
        b.c.stop()
        b.step(200)
        val tooEarly = b.c.turboPress()
        assertFalse(tooEarly.ok)
        assertTrue(tooEarly.message, tooEarly.has("moving"))
        b.step(2_200)
        val v = b.c.turboPress()
        assertTrue(v.message, v.ok)
    }

    /**
     * La durée de la phase part sur le fil (octets 25-27), comme dans la trame relevée sur le robot.
     * Une durée nulle n'a jamais été observée de l'appli d'origine : on ne l'invente pas.
     */
    @Test fun smartCarriesThePhaseDurationOnTheWire() {
        val b = SmartBench()
        b.step(600)
        assertTrue(b.c.startJob(Programs.manual(2, 0, Direction.CLOCKWISE, 185_000)).ok)
        b.step(3_000)
        assertEquals("vitesse 2 en demi-pas", 4, b.last[16].toInt())
        assertEquals("heures", 0, b.last[25].toInt())
        assertEquals("minutes", 3, b.last[26].toInt())
        assertEquals("secondes", 5, b.last[27].toInt())
        b.c.stop()
        b.step(3_000)
        assertEquals("aucune durée au repos", 0, b.last[26].toInt())
    }

    @Test fun armsThenAcceptsAManualJobAndFinishes() {
        val b = Bench()
        b.step(100)
        assertEquals(LinkState.ARMING, b.c.link)
        b.ready()
        val v = b.c.startJob(Programs.manual(5, 0, Direction.CLOCKWISE, 10_000))
        assertTrue(v.message, v.ok)
        b.step(300)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
        b.step(2_000)
        assertEquals(Operation.STANDARD.wire, b.lastOp())
        assertEquals(5, b.tx.last()[2])
        b.step(9_000)
        assertTrue(b.snap.jobState == JobState.STOPPING.name || b.snap.jobState == JobState.FINISHED.name)
        b.step(5_000)
        assertEquals(JobState.FINISHED.name, b.snap.jobState)
        assertEquals(Operation.STOP.wire, b.lastOp())
        assertTrue(b.events.any { it.type == EventType.JOB_FINISHED })
        // le temps de travail ne dépasse pas la consigne
        val running = b.tx.count { it[1] == Operation.STANDARD.wire }
        assertTrue("trames actives : $running", running in 95..102)
    }

    @Test fun coldGoesStraightToTheRequestedSpeed() {
        val b = Bench().ready()
        b.c.startJob(Programs.manual(10, 0, Direction.CLOCKWISE, 20_000))
        b.step(4_000)
        val speeds = b.tx.filter { it[1] == Operation.STANDARD.wire }.map { it[2] }
        assertTrue(speeds.isNotEmpty())
        assertTrue("vitesses : $speeds", speeds.all { it == 10 })
    }

    @Test fun refusesToStartWithLidOpen() {
        val b = Bench().ready()
        b.board.lidOpen = true
        b.step(200)
        val v = b.c.startJob(Programs.manual(3, 0, Direction.CLOCKWISE, 5_000))
        assertFalse(v.ok)
        assertTrue(v.has("lid"))
    }

    @Test fun lidOpeningPausesAndNothingRestartsAlone() {
        val b = Bench().ready().loaded()
        b.c.startJob(Programs.manual(3, 13, Direction.CLOCKWISE, 60_000))
        b.step(5_000)
        val before = b.snap.elapsedMs
        b.board.lidOpen = true
        b.step(300)
        assertEquals(JobState.PAUSED.name, b.snap.jobState)
        assertEquals("LID", b.snap.pauseReason)
        assertEquals(Operation.STOP.wire, b.lastOp())
        b.board.lidOpen = false
        b.step(3_000)
        assertEquals("ne doit pas repartir seul", JobState.PAUSED.name, b.snap.jobState)
        assertTrue(b.snap.elapsedMs - before < 600)
        assertTrue(b.c.resume().ok)
        b.step(3_000)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
        assertEquals(Operation.STANDARD.wire, b.lastOp())
    }

    @Test fun boardErrorAbortsAndLatches() {
        val b = Bench().ready()
        b.c.startJob(Programs.manual(4, 0, Direction.CLOCKWISE, 60_000))
        b.step(2_000)
        b.board.errorCode = 7
        b.step(300)
        assertEquals(FaultCode.BOARD_ERROR.name, b.snap.faultCode)
        assertEquals(JobState.ABORTED.name, b.snap.jobState)
        assertEquals(Operation.STOP.wire, b.lastOp())
        assertFalse(b.c.acknowledgeFault().ok)
        b.board.errorCode = 0
        b.step(300)
        assertTrue(b.c.acknowledgeFault().ok)
        assertEquals("", b.snap.faultCode)
        b.c.clearFinished()
        assertTrue(b.c.startJob(Programs.manual(4, 0, Direction.CLOCKWISE, 5_000)).ok)
    }

    @Test fun silentBoardStopsEverything() {
        val b = Bench().ready()
        b.c.startJob(Programs.manual(4, 0, Direction.CLOCKWISE, 60_000))
        b.step(2_000)
        b.board.silent = true
        b.step(2_000)
        assertEquals(LinkState.LOST, b.c.link)
        assertEquals(FaultCode.COMM_LOST.name, b.snap.faultCode)
        assertEquals(Operation.STOP.wire, b.lastOp())
        b.board.silent = false
        b.step(1_000)
        assertEquals(LinkState.READY, b.c.link)
        assertTrue(b.c.acknowledgeFault().ok)
    }

    @Test fun stopThenStartAlwaysEmitsStopAndWaitsForStoppedMotor() {
        val b = Bench().ready()
        b.c.startJob(Programs.manual(8, 0, Direction.CLOCKWISE, 60_000))
        b.step(3_000)
        b.c.stop()
        b.c.clearFinished()
        val mark = b.tx.size
        assertTrue(b.c.startJob(Programs.manual(8, 0, Direction.CLOCKWISE, 10_000)).ok)
        b.step(5_000)
        val after = b.tx.subList(mark, b.tx.size)
        val firstStart = after.indexOfFirst { it[1] == Operation.STANDARD.wire }
        assertTrue(firstStart > 0)
        assertTrue(after.take(firstStart).all { it[1] == Operation.STOP.wire })
        // la base simulée met plusieurs centaines de ms à s'arrêter depuis la vitesse 8
        assertTrue("redémarrage trop tôt : $firstStart trames", firstStart >= 5)
    }

    @Test fun kneadChangesDirectionOnlyAfterConfirmedStop() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.knead(45_000)).ok)
        b.step(50_000)
        val knead = b.tx.filter { it[1] == Operation.KNEAD.wire }
        assertTrue(knead.any { it[4] == Direction.COUNTER_CLOCKWISE.wire })
        assertTrue(knead.any { it[4] == Direction.CLOCKWISE.wire })
        assertTrue(knead.all { it[2] <= 4 })
        for (i in 1 until b.tx.size) {
            val a = b.tx[i - 1]
            val c = b.tx[i]
            if (a[1] == Operation.KNEAD.wire && c[1] == Operation.KNEAD.wire) assertEquals("sens changé sans arrêt", a[4], c[4])
        }
        assertEquals(JobState.FINISHED.name, b.snap.jobState)
    }

    @Test fun toastAlternatesWithoutStopping() {
        val b = Bench().ready().loaded()
        assertTrue(b.c.startJob(Programs.toast(70_000)).ok)
        b.step(40_000)
        val toast = b.tx.filter { it[1] == Operation.TOAST.wire }
        assertTrue(toast.any { it[2] == 1 })
        assertTrue(toast.any { it[2] == 0 })
        assertTrue(toast.all { it[3] == 19 && it[4] == Direction.COUNTER_CLOCKWISE.wire })
    }

    @Test fun hotContentNeedsConfirmationAndRampsSlowly() {
        val b = Bench().ready().loaded()
        b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 300_000))
        b.step(200_000)
        assertTrue(b.snap.actualTempC >= 60)
        b.c.stop()
        b.step(3_000)
        b.c.clearFinished()
        val v = b.c.startJob(Programs.manual(7, 0, Direction.CLOCKWISE, 30_000))
        assertFalse(v.ok)
        assertTrue(v.has(SafetyPolicy.HOT_BLEND))
        assertTrue(b.c.startJob(Programs.manual(7, 0, Direction.CLOCKWISE, 30_000, hotBlendConfirmed = true)).ok)
        val mark = b.tx.size
        b.step(10_000)
        val speeds = b.tx.subList(mark, b.tx.size).filter { it[1] == Operation.STANDARD.wire }.map { it[2] }
        val firstTop = speeds.indexOf(7)
        assertEquals(1, speeds.first())
        for (i in 1 until speeds.size) assertTrue(speeds[i] - speeds[i - 1] <= 1)
        assertTrue("montée à chaud : $firstTop", firstTop in 12..20)
    }

    /** Étapes de recette enchaînées en un seul programme : pas d'arrêt entre deux réglages de même sens. */
    @Test fun chainedSettingsFollowEachOtherWithoutStopping() {
        val b = Bench().ready()
        val phases = listOf(
            Phase(Setting(Operation.STANDARD, 5, 0, Direction.CLOCKWISE), 3_000),
            Phase(Setting(Operation.STANDARD, 8, 0, Direction.CLOCKWISE), 3_000),
            Phase(Setting(Operation.STANDARD, 2, 0, Direction.CLOCKWISE), 2_000),
        )
        assertTrue(b.c.startJob(JobSpec(JobKind.MANUAL, "série", phases, 8_000, cyclic = false)).ok)
        b.step(9_500)
        val ops = b.tx.map { it[1] }
        val first = ops.indexOf(Operation.STANDARD.wire)
        val last = ops.lastIndexOf(Operation.STANDARD.wire)
        assertTrue(first >= 0)
        assertTrue("arrêt entre deux réglages", ops.subList(first, last + 1).all { it == Operation.STANDARD.wire })
        val speeds = b.tx.subList(first, last + 1).map { it[2] }
        assertEquals(listOf(5, 8, 2), speeds.distinct())
        assertEquals(JobState.FINISHED.name, b.snap.jobState)
    }

    /** Un réglage rapide qui suit une chauffe dans la même série redemande la confirmation « contenu chaud ». */
    @Test fun chainPausesBeforeBlendingHotContents() {
        val b = Bench().ready().loaded()
        val phases = listOf(
            Phase(Setting(Operation.STANDARD, 1, 13, Direction.CLOCKWISE), 250_000),
            Phase(Setting(Operation.STANDARD, 7, 0, Direction.CLOCKWISE), 10_000),
        )
        assertTrue(b.c.startJob(JobSpec(JobKind.MANUAL, "série", phases, 260_000, cyclic = false)).ok)
        b.step(252_000)
        assertEquals(JobState.PAUSED.name, b.snap.jobState)
        assertTrue(b.events.any { it.type == EventType.JOB_PAUSED })
        assertTrue(b.tx.takeLast(5).all { it[2] == 0 })
        assertFalse(b.c.resume().ok)
        assertTrue(b.c.resume(hotBlendConfirmed = true).ok)
        b.step(3_000)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
        assertEquals(7, b.tx.last()[2])
    }

    @Test fun hotRampCanBeTurnedOff() {
        val b = Bench(ControllerConfig(hotRamp = false)).ready()
        b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 300_000))
        b.step(200_000)
        b.c.stop(); b.step(3_000); b.c.clearFinished()
        assertTrue(b.c.startJob(Programs.manual(7, 0, Direction.CLOCKWISE, 30_000, hotBlendConfirmed = true)).ok)
        val mark = b.tx.size
        b.step(3_000)
        val speeds = b.tx.subList(mark, b.tx.size).filter { it[1] == Operation.STANDARD.wire }.map { it[2] }
        assertTrue("vitesses : $speeds", speeds.isNotEmpty() && speeds.all { it == 7 })
    }

    @Test fun turboRules() {
        val b = Bench().ready().loaded()
        assertTrue(b.c.turboPress().ok)
        b.step(5_000)
        val turbo = b.tx.count { it[1] == Operation.TURBO.wire }
        assertTrue("turbo limité à 3 s : $turbo", turbo in 28..31)
        assertTrue(b.events.any { it.type == EventType.TURBO_END })
        assertFalse(b.c.turboPress(Accessory.WHISK).ok)
        b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 300_000))
        b.step(200_000)
        b.c.stop(); b.step(3_000); b.c.clearFinished()
        val v = b.c.turboPress()
        assertFalse(v.ok)
        assertTrue(v.has("turbo_hot"))
    }

    @Test fun policyLimits() {
        fun refused(speed: Int, temp: Int, dir: Direction) =
            !SafetyPolicy.checkJob(Programs.manual(speed, temp, dir, 60_000), HeatState(), ConnectCodec).isEmpty()
        assertTrue(refused(4, 13, Direction.CLOCKWISE))
        assertFalse(refused(3, 13, Direction.CLOCKWISE))
        assertTrue(refused(4, 0, Direction.COUNTER_CLOCKWISE))
        assertFalse(refused(10, 0, Direction.CLOCKWISE))
        assertTrue(refused(0, 0, Direction.CLOCKWISE))
        assertTrue(SafetyPolicy.checkJob(Programs.manual(7, 0, Direction.CLOCKWISE, 16 * 60_000), HeatState(), ConnectCodec).isNotEmpty())
        assertTrue(SafetyPolicy.checkJob(Programs.manual(5, 0, Direction.CLOCKWISE, 60_000, Accessory.WHISK), HeatState(), ConnectCodec).isNotEmpty())
        assertTrue(SafetyPolicy.checkJob(Programs.knead(121_000), HeatState(), ConnectCodec).isNotEmpty())
        assertTrue(SafetyPolicy.checkJob(Programs.toast(841_000), HeatState(), ConnectCodec).isNotEmpty())
        assertTrue(SafetyPolicy.checkJob(Programs.steam(), HeatState(), ConnectCodec).isEmpty())
    }

    @Test fun adjustDirectionGoesThroughStop() {
        val b = Bench().ready()
        b.c.startJob(Programs.manual(3, 0, Direction.CLOCKWISE, 60_000))
        b.step(3_000)
        assertTrue(b.c.adjust(direction = Direction.COUNTER_CLOCKWISE).ok)
        b.step(5_000)
        for (i in 1 until b.tx.size) {
            val a = b.tx[i - 1]
            val c = b.tx[i]
            if (a[1] == Operation.STANDARD.wire && c[1] == Operation.STANDARD.wire) assertEquals(a[4], c[4])
        }
        assertEquals(Direction.COUNTER_CLOCKWISE.wire, b.tx.last()[4])
        assertFalse(b.c.adjust(speed = 6).ok)
    }

    @Test fun longPauseCancels() {
        val b = Bench().ready()
        b.c.startJob(Programs.manual(2, 0, Direction.CLOCKWISE, 60_000))
        b.step(2_000)
        b.c.pause()
        b.step(10 * 60_000 + 1_000)
        assertEquals(JobState.ABORTED.name, b.snap.jobState)
    }

    @Test fun steamDoesNotSpinTheBlade() {
        val b = Bench().ready().loaded()
        assertTrue(b.c.startJob(Programs.steam(60_000)).ok)
        b.step(10_000)
        val steam = b.tx.filter { it[1] == Operation.STEAM.wire }
        assertTrue(steam.isNotEmpty())
        assertTrue(steam.all { it[2] == 0 && it[3] == 17 })
        assertEquals(0, b.snap.rpm)
    }

    /** Sans bol détecté : le moteur seul reste permis (réglage), jamais la chauffe. */
    @Test fun neverHeatsWithoutTheBowl() {
        val b = Bench().ready().loaded()
        b.board.bowlPresent = false
        b.step(500)
        val hot = Programs.manual(1, 5, Direction.CLOCKWISE, 30_000)
        assertTrue(b.c.startJob(hot).has("bowl"))
        assertTrue(b.c.startJob(Programs.manual(2, 0, Direction.CLOCKWISE, 30_000)).ok)
        b.step(1_000)
        assertTrue(b.c.adjust(temperatureLevel = 5).has("bowl"))
        b.c.stop()
        b.step(6_000)
        b.board.bowlPresent = true
        b.step(500)
        assertTrue(b.c.startJob(hot).ok)
        b.step(1_000)
        b.c.pause()
        b.step(6_000)
        b.board.bowlPresent = false
        b.step(500)
        assertTrue(b.c.resume().has("bowl"))
    }

    /** Trames relevées sur le robot : bol en place = 0x04 / 0x84, bol retiré = 0xC4. */
    @Test fun bowlBitIsInvertedOnTheRealRobot() {
        fun t(hex: String) = Mcc.decodeRx(Mcc.parseHex(hex))
        val on = t("55 1B B1 04 00 00 00 00 00 00 00 00 00 00 00 00 00 00 01 DB 13 3B 02 F6 00 47 AA")
        assertTrue(on.bowlPresent)
        assertEquals(475, on.weight)
        assertEquals(4923, on.firmwareVersion)
        val off = t("55 1B B1 C4 00 00 00 00 00 00 00 00 00 00 00 00 FF FF F9 70 13 3B 02 F6 00 92 AA")
        assertFalse(off.bowlPresent)
        assertTrue(off.lidOpen)
        assertEquals(-1680, off.weight)
    }

    /** Bol froid à 0 °C : pas de chauffe tant que la sonde n'a jamais répondu. */
    @Test fun probeMustHaveBeenSeenAliveOnce() {
        val b = Bench()
        b.board.coldReadsZero = true
        b.ready().loaded()
        val hot = Programs.manual(1, 5, Direction.CLOCKWISE, 30_000)
        assertTrue(b.c.startJob(hot).has("probe"))
        b.board.coldReadsZero = false   // eau chaude versée : la sonde répond
        b.step(500)
        b.board.coldReadsZero = true
        b.step(500)
        assertTrue(b.c.startJob(hot).ok)

        // Après redémarrage : si probeSeen vient des préférences persistées, la chauffe est autorisée même bol froid (0 °C).
        val rebooted = Bench(ControllerConfig(probeSeen = true))
        rebooted.board.coldReadsZero = true
        // `.loaded()` en plus de l'amont : ici la garde « pas de chauffe à vide » (150 g minimum)
        // refuserait d'abord, et masquerait ce que ce test veut montrer. La garde n'est pas relâchée.
        rebooted.ready().loaded()
        assertTrue(rebooted.c.startJob(hot).ok)
    }

    /** MAC-H2 : après une erreur interne dans la boucle, le programme est abandonné et rien ne repart seul. */
    @Test fun failSafeAbortsTheJobAndNothingRestartsAlone() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.manual(4, 0, Direction.CLOCKWISE, 60_000)).ok)
        b.step(2_000)
        assertEquals(Operation.STANDARD.wire, b.lastOp())
        b.c.failSafe(IllegalStateException("panne simulée"))
        assertEquals(FaultCode.INTERNAL_ERROR.name, b.snap.faultCode)
        assertEquals(JobState.ABORTED.name, b.snap.jobState)
        b.step(10_000)
        assertTrue("rien ne doit repartir", b.tx.takeLast(90).all { it[1] == Operation.STOP.wire })
        assertTrue(b.c.acknowledgeFault().ok)
        b.step(3_000)
        assertEquals(Operation.STOP.wire, b.lastOp())
    }

    /** MAC-H2 : une traduction mal formée ne doit jamais empêcher l'alerte de coupure de liaison. */
    @Test fun transportLossRaisesTheFaultEvenWithABadTranslation() {
        app.toque.core.i18n.I18n.install(listOf(app.toque.core.i18n.Language("xx", "Test",
            mapOf("Liaison interrompue : %s" to "Link lost: %d"))))
        app.toque.core.i18n.I18n.select("xx")
        try {
            val b = Bench().ready()
            assertTrue(b.c.startJob(Programs.manual(4, 0, Direction.CLOCKWISE, 60_000)).ok)
            b.step(2_000)
            b.c.onTransportDown("câble")
            assertEquals(FaultCode.TRANSPORT_FAILED.name, b.snap.faultCode)
            assertEquals(JobState.ABORTED.name, b.snap.jobState)
            b.c.onTransportUp("banc")
            b.step(5_000)
            assertEquals(LinkState.READY, b.c.link)
            assertTrue("le moteur ne doit pas repartir seul", b.tx.takeLast(40).all { it[1] == Operation.STOP.wire })
        } finally {
            app.toque.core.i18n.I18n.install(emptyList())
            app.toque.core.i18n.I18n.select("fr")
        }
    }

    /** MAC-M1 : moteur qui ne s'arrête pas puis erreur de la base : l'alerte la plus grave reste, sans clignoter. */
    @Test fun unexpectedMotionIsRaisedAndABoardErrorDoesNotFlapIt() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.manual(5, 0, Direction.CLOCKWISE, 60_000)).ok)
        b.step(3_000)
        b.board.stuckMotor = true
        b.c.stop()
        b.step(10_000)
        assertEquals(FaultCode.UNEXPECTED_MOTION.name, b.snap.faultCode)
        val before = b.events.count { it.type == EventType.FAULT }
        b.board.errorCode = 5
        b.step(3_000)
        val raised = b.events.count { it.type == EventType.FAULT } - before
        assertTrue("alertes levées en 3 s : $raised", raised <= 1)
        assertEquals(FaultCode.UNEXPECTED_MOTION.name, b.snap.faultCode)
        assertEquals(Operation.STOP.wire, b.lastOp())
    }

    /** MAC-M6 : une température mesurée au-delà de la table coupe tout, et l'alerte tient tant qu'il fait trop chaud. */
    @Test fun overheatStopsEverything() {
        val b = Bench().ready().loaded()
        assertTrue(b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 300_000)).ok)
        b.step(5_000)
        b.board.forcedTempC = 175
        b.step(5_000)
        assertEquals(FaultCode.OVERHEAT.name, b.snap.faultCode)
        assertEquals(JobState.ABORTED.name, b.snap.jobState)
        assertEquals(Operation.STOP.wire, b.lastOp())
        assertFalse(b.c.acknowledgeFault().ok)
        b.board.forcedTempC = 142   // juste sous le seuil : pas encore (sinon l'alerte revient 3 s plus tard)
        b.step(500)
        assertFalse(b.c.acknowledgeFault().ok)
        b.board.forcedTempC = 90
        b.step(500)
        assertTrue(b.c.acknowledgeFault().ok)
    }

    /** La durée de surchauffe repart de zéro après une coupure de liaison (pas d'alerte sur une seule trame). */
    @Test fun overheatTimerRestartsAfterALinkLoss() {
        val b = Bench().ready()
        b.board.forcedTempC = 175
        b.step(2_800)
        b.c.onTransportDown("câble")
        b.c.onTransportUp("banc")
        b.step(500)
        assertFalse(b.snap.faultCode == FaultCode.OVERHEAT.name)
        b.step(3_500)
        assertEquals(FaultCode.OVERHEAT.name, b.snap.faultCode)
    }

    /** MAC-M6 : un pic isolé (trame bruitée) ne déclenche rien. */
    @Test fun briefTemperatureSpikeIsIgnored() {
        val b = Bench().ready().loaded()
        assertTrue(b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 300_000)).ok)
        b.step(5_000)
        b.board.forcedTempC = 175
        b.step(500)
        b.board.forcedTempC = null
        b.step(5_000)
        assertEquals("", b.snap.faultCode)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
    }

    @Test fun tareIsAOneFramePulse() {
        val b = Bench().ready()
        b.board.contentWeightG = 600
        b.step(3_000)
        assertTrue(b.snap.weightG in 590..610)
        // demandée du doigt : rien tant que le poids bouge (main sur le robot), une seule trame ensuite
        b.c.tare()
        assertEquals(0, b.c.tick()[4].toInt())
        b.board.contentWeightG = 2_600
        b.step(600)
        b.board.contentWeightG = 600
        var pulses = 0
        for (i in 0 until 60) {
            b.step(100)
            b.clock.now += 1
            if (b.lastTare) pulses++
        }
        assertEquals(1, pulses)
        val frame = b.c.tick()
        assertEquals(0, frame[4].toInt())
        assertEquals(Mcc.TX_SIZE, frame.size)
    }

    // ------------------------------- sonde muette : la garde qui remplace le « 0 °C = sonde morte »

    /**
     * Modèle de chauffe **de banc**, et rien d'autre : ce n'est pas une mesure. `floorC` reprend le
     * plancher estimé, `powerGCPerS` est choisi pour que le budget vaille 60 s à 600 g de contenu
     * (4 × 600 × 37 / 1480 = 60), de quoi écrire des essais courts. La vraie valeur se relève par la
     * chauffe instrumentée de la tâche 12 et se renseigne dans `ControllerConfig.probeHeatModel`, qui
     * vaut `null` tant qu'elle n'est pas faite.
     */
    private fun benchProbeModel() = ProbeHeatModel(floorC = 37, powerGCPerS = 1_480.0)

    private fun longHeating() = Programs.manual(1, 13, Direction.CLOCKWISE, 20 * 60_000L)

    /** Smart : chauffe commandée, sonde restée à 0 °C au-delà du budget de cette masse : tout est coupé. */
    @Test fun smartAMuteProbeCutsTheHeatingPastItsMassBudget() {
        val b = SmartBench(ControllerConfig(probeHeatModel = benchProbeModel())).calibrated(2_150)
        b.grossWeightG = 2_150 + 600
        b.step(1_000)
        assertEquals(600, b.c.snapshot().weightG)
        assertTrue(b.c.startJob(longHeating()).ok)
        b.step(20_000)
        // Lecture basse passagère (un doigt sur l'écran, le couvercle qu'on pousse) : la masse retenue
        // est la plus grande vue, sinon le budget se raccourcirait et le défaut arriverait trop tôt.
        b.grossWeightG = 2_150
        b.step(200)
        b.grossWeightG = 2_150 + 600
        b.step(29_800)
        assertEquals("budget de 60 s : rien à 50 s", "", b.c.snapshot().faultCode)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
        b.step(12_000)
        assertEquals(FaultCode.PROBE_MUTE.name, b.c.snapshot().faultCode)
        assertEquals(JobState.ABORTED.name, b.c.snapshot().jobState)
        assertTrue("la chauffe est coupée", b.stopped)
        b.step(5_000)
        assertTrue("rien ne repart seul", b.stopped)
        // L'alerte s'acquitte une fois tout arrêté : exiger une mesure de la sonde enfermerait
        // l'utilisateur, seule une chauffe pouvant la faire parler. Rien n'est rendu pour autant — la
        // garde se réarme et coupera de nouveau au bout du même budget.
        assertTrue(b.c.acknowledgeFault().ok)
    }

    /**
     * Smart : robot **au repos**, bol chargé, aucune chauffe demandée. La fenêtre ne court pas : sans
     * cela le robot lèverait une alerte tout seul au bout du budget, sans que rien ait chauffé.
     */
    @Test fun smartTheMuteProbeGuardDoesNotRunWithoutHeatingCommanded() {
        val b = SmartBench(ControllerConfig(probeHeatModel = benchProbeModel())).calibrated(2_150)
        b.grossWeightG = 2_150 + 600
        b.step(300_000)
        assertEquals("", b.c.snapshot().faultCode)
    }

    /** Smart : la même chauffe, mais la sonde répond avant le budget — aucune alerte, jamais. */
    @Test fun smartAProbeAnsweringBeforeTheBudgetNeverCuts() {
        val b = SmartBench(ControllerConfig(probeHeatModel = benchProbeModel())).calibrated(2_150)
        b.grossWeightG = 2_150 + 600
        b.step(1_000)
        assertTrue(b.c.startJob(longHeating()).ok)
        b.step(30_000)
        // Première valeur non nulle : la sonde est en vie (45 °C, comme la trame mesurée du 24/12).
        b.alter = { it[20] = 0; it[21] = 45 }
        b.step(300_000)
        assertEquals("", b.c.snapshot().faultCode)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
    }

    /** Smart : sans masse connue il n'y a pas de borne — la garde se tait au lieu de refuser sur une ignorance. */
    @Test fun smartTheMuteProbeGuardStaysInertWithoutAKnownMass() {
        val b = SmartBench(ControllerConfig(probeHeatModel = benchProbeModel()))
        b.grossWeightG = 2_150 + 600
        b.step(5_000)
        assertFalse("aucune pesée de bol vide : poids inconnu", b.c.snapshot().weightKnown)
        assertTrue(b.c.startJob(longHeating()).ok)
        b.step(300_000)
        assertEquals("", b.c.snapshot().faultCode)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
    }

    /** Smart : tant que la puissance de chauffe n'est pas mesurée, la garde est inerte plutôt que fausse. */
    @Test fun smartTheMuteProbeGuardStaysInertUntilTheHeatingPowerIsMeasured() {
        val b = SmartBench().calibrated(2_150)
        assertEquals("aucun modèle par défaut : rien n'est inventé", null, ControllerConfig().probeHeatModel)
        b.grossWeightG = 2_150 + 600
        b.step(1_000)
        assertTrue(b.c.startJob(longHeating()).ok)
        b.step(300_000)
        assertEquals("", b.c.snapshot().faultCode)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
    }

    /** Les ignorances qui font taire la borne, chacune pour sa raison. */
    @Test fun muteProbeBudgetSaysNothingWithoutAMassOrAModel() {
        val m = benchProbeModel()
        assertEquals(60_000L, SafetyPolicy.muteProbeBudgetMs(LoadState.net(600), m, 100))
        assertEquals("masse inconnue", null, SafetyPolicy.muteProbeBudgetMs(LoadState.UNKNOWN, m, 100))
        assertEquals("sous le seuil de chauffe", null, SafetyPolicy.muteProbeBudgetMs(LoadState.net(149), m, 100))
        assertEquals("modèle non mesuré", null, SafetyPolicy.muteProbeBudgetMs(LoadState.net(600), null, 100))
        // Un modèle dégénéré ne doit pas donner un budget nul, qui couperait aussitôt.
        assertEquals(null, SafetyPolicy.muteProbeBudgetMs(LoadState.net(600), ProbeHeatModel(37, 0.0), 100))
        assertEquals(null, SafetyPolicy.muteProbeBudgetMs(LoadState.net(600), ProbeHeatModel(0, 1_480.0), 100))
        // Consigne voisine du plancher : la puissance du modèle ne vaut plus, la borne se tait.
        assertEquals("consigne 50 °C, plancher 37 °C", null, SafetyPolicy.muteProbeBudgetMs(LoadState.net(600), m, 50))
        assertEquals("consigne 75 °C : au-dessus du double du plancher", 60_000L,
            SafetyPolicy.muteProbeBudgetMs(LoadState.net(600), m, 75))
        // Deux fois plus de contenu, deux fois plus de temps accordé.
        assertEquals(120_000L, SafetyPolicy.muteProbeBudgetMs(LoadState.net(1_200), m, 100))
    }

    /**
     * Smart : consigne basse (50 °C, plancher estimé 37 °C). La carte module près de sa consigne, la
     * puissance du modèle est celle d'une résistance à plein régime : appliquée ici, elle couperait une
     * cuisson saine. La garde se tait, et une sonde morte sous une consigne basse n'est pas détectée.
     */
    @Test fun smartTheMuteProbeGuardStaysInertUnderALowSetpoint() {
        val b = SmartBench(ControllerConfig(probeHeatModel = benchProbeModel())).calibrated(2_150)
        b.grossWeightG = 2_150 + 600
        b.step(1_000)
        // Cran 3 de la table d'origine = 50 °C ; la même chauffe à 100 °C coupe (essai ci-dessus).
        assertTrue(b.c.startJob(Programs.manual(1, 3, Direction.CLOCKWISE, 20 * 60_000L)).ok)
        b.step(300_000)
        assertEquals("", b.c.snapshot().faultCode)
        assertEquals(JobState.RUNNING.name, b.c.snapshot().jobState)
    }

    /**
     * Smart : la trame **du tick qui lève l'alerte** ne porte déjà plus de chauffe. Sans cela la
     * résistance recevrait une commande de plus après le verdict.
     */
    @Test fun smartTheMuteProbeFaultCutsTheVeryFrameThatRaisesIt() {
        val b = SmartBench(ControllerConfig(probeHeatModel = benchProbeModel())).calibrated(2_150)
        b.grossWeightG = 2_150 + 600
        b.step(1_000)
        assertTrue(b.c.startJob(longHeating()).ok)
        var ticks = 0
        while (b.c.snapshot().faultCode == "" && ticks < 1_000) {
            b.step(100)
            ticks++
        }
        assertEquals(FaultCode.PROBE_MUTE.name, b.c.snapshot().faultCode)
        assertTrue("la trame de ce tick-là ne chauffe plus", b.stopped)
    }


    /** Connect : la sonde y répond et `probeCheck` couvre déjà le cas — la garde ne doit rien y faire. */
    @Test fun theMuteProbeGuardIsInertOnTheConnect() {
        val b = Bench(ControllerConfig(probeHeatModel = benchProbeModel())).ready().loaded(600)
        assertTrue(b.c.startJob(longHeating()).ok)
        b.step(1_000)
        // Sonde imposée à 0 °C : sur le Connect c'est anormal, mais c'est l'alerte de la base qui en
        // répond, pas cette garde-ci (et un refus ici serait une régression, contrainte globale n° 3).
        b.board.forcedTempC = 0
        b.step(120_000)
        assertFalse(FaultCode.PROBE_MUTE.name == b.snap.faultCode)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
    }

    /**
     * **Relevé sur le robot, 22:02:57.966.** Cinq millisecondes après `ARMING`, deux cents avant `READY`,
     * la base a répondu une trame dont le champ poids valait zéro. L'application l'a prise pour une mesure
     * et a affiché `0 − (−915) = 915 g` sur un bol vide — le chiffre que le propriétaire a vu dans sa
     * recette. Une trame seule n'est pas un poids : tant qu'il n'en est pas arrivé assez pour écarter
     * l'intruse, le poids est **inconnu**, et l'écran écrit « — ».
     */
    @Test fun theFirstFrameAfterTheLinkOpensIsNotAWeight() {
        val b = SmartBench(ControllerConfig(emptyBowlG = -915, emptyBowlCoveredG = -370))
        b.lidOpen = true
        b.grossWeightG = 0
        // Première trame : le lien s'ouvre, et les lectures d'avant la coupure sont jetées.
        b.step(100)
        assertFalse("une trame sans mesure annonçait 915 g de contenu", b.c.snapshot().weightKnown)
        // Deuxième : toujours pas de médiane, donc toujours pas de mesure.
        b.step(100)
        assertFalse("deux trames ne font pas davantage un poids", b.c.snapshot().weightKnown)
        // La troisième en fait une — et comme la base annonce bien 0 g depuis le début, c'est 915 g
        // qu'elle vaut : le filtre n'invente pas de mesure juste, il attend d'en avoir une.
        b.step(200)
        assertTrue("trois trames concordantes font un poids", b.c.snapshot().weightKnown)
    }

    /**
     * **Relevé sur le robot, 22:11:00 et 22:15:19.** Bol posé, personne ne touche à rien, et la base
     * intercale une trame sans mesure entre deux lectures justes : `45 → 0 → 80`, `-315 → 0 → -45`. Sur
     * 105 relevés de la journée, le zéro sort huit fois, toujours isolé. Il ne doit traverser ni
     * l'affichage ni le net que juge la règle de chauffe à vide : une trame aberrante à 4 955 g — la base
     * en a émis une pendant la pesée — lui ferait croire qu'il y a de quoi chauffer.
     */
    @Test fun aLoneFrameWithoutAMeasurementNeverReachesTheWeight() {
        val b = SmartBench(ControllerConfig(emptyBowlG = -890, emptyBowlCoveredG = -340))
        b.lidWeightG = 550
        b.grossWeightG = -890
        b.step(5_000)
        assertEquals("bol vide couvert : le net est nul", 0, b.c.snapshot().weightG)
        var reste = 1
        b.alter = { r -> if (reste-- > 0) for (k in 0 until 4) r[30 + k] = 0 }
        b.step(100)
        val s = b.c.snapshot()
        assertEquals("l'intruse ne déplace pas l'affichage", 0, s.weightG)
        assertEquals("ni le net que juge la chauffe à vide", 0, s.netLoadG)
    }

    /**
     * **Appuyer sur « Zéro » doit donner zéro.** Relevé sur le robot le 27/12 : l'écran restait à 5 g, et
     * le propriétaire a appuyé trois fois de suite pour l'amener à 0 — en vain, le même écart revenant à
     * chaque fois.
     *
     * La cause : le décalage se prenait sur [steadyWeight], le représentant de la bande de stabilité, qui
     * ne se met à jour que si la lecture bouge de **plus de** `STEADY_G` (5 g). Une dérive plus petite
     * laissait donc l'affichage — qui, lui, suit la lecture — à la différence des deux. Exiger un poids
     * établi sert à savoir que la lecture ne bouge pas ; une fois que c'est su, le chiffre à annuler est
     * celui qui est à l'écran, pas celui qui représente la bande.
     */
    @Test fun theZeroIsExactlyZeroEvenInsideTheSteadyBand() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_150 + 250
        b.step(3_000)
        assertEquals(250, b.c.snapshot().weightG)
        // La lecture dérive de 5 g : pas assez pour rouvrir la bande, assez pour se voir à l'écran.
        b.grossWeightG = 2_150 + 255
        b.step(3_000)
        assertEquals("le poids suit bien la lecture", 255, b.c.snapshot().weightG)
        b.c.tare()
        b.step(2_000)
        assertEquals("zéro veut dire zéro, pas le reliquat de la bande de stabilité",
            0, b.c.snapshot().weightG)
    }

    /**
     * Le même zéro exact **sur l'autre chemin** : celui de la tare appuyée alors que la lecture bougeait
     * encore, qui attend qu'elle se taise avant de se poser. Les deux chemins prenaient leur zéro sur
     * [steadyWeight] et laissaient le même écart ; seul celui de l'ancre était couvert par un essai
     * (constaté par mutation : remettre `steadyWeight` ici ne faisait tomber aucun test).
     */
    @Test fun theZeroIsExactlyZeroOnTheWaitingPathToo() {
        val b = SmartBench().calibrated(2_150)
        b.grossWeightG = 2_150 + 250
        b.step(3_000)
        // La lecture vient de bouger : à l'appui, le poids n'est pas encore établi — c'est l'attente.
        b.grossWeightG = 2_150 + 300
        b.step(300)
        b.c.tare()
        assertTrue("tare en suspens, donc chemin d'attente", b.c.snapshot().tareWaiting)
        // Puis elle se tait, avec 5 g de dérive : pas assez pour rouvrir la bande de stabilité.
        b.grossWeightG = 2_150 + 305
        b.step(1_500)
        assertFalse("la tare a été tranchée", b.c.snapshot().tareWaiting)
        assertEquals("zéro veut dire zéro, là aussi", 0, b.c.snapshot().weightG)
    }

    // ------------------------------------------------ audit du 28/12 : moteur et sécurité de cuisson

    /**
     * **MAC-N1 : un net franchement négatif n'est pas un bol vide.** Il contredit la mesure : la référence
     * de bol vide ne vaut plus (tare déplacée par l'appli d'origine, bruit de la balance). Le prendre pour
     * « vide » refusait toute chauffe sans échappatoire ; on le traite en inconnu, et on le dit.
     */
    @Test fun smartANegativeNetIsNotAnEmptyBowl() {
        val b = SmartBench().calibrated(2_000)
        b.grossWeightG = 1_500           // 500 g sous la référence : impossible pour un vrai bol vide
        b.step(2_000)
        val s = b.c.snapshot()
        assertTrue("la référence est déclarée douteuse", s.scaleReferenceDoubtful)
        assertNull("le net ne sert plus à la règle de chauffe à vide", s.netLoadG)
        val v = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000))
        assertFalse("aucun refus de chauffe à vide sur une référence fausse : ${v.message}", v.has(SafetyPolicy.DRY_HEAT))
        assertTrue(v.message, v.ok)
    }

    /** Contre-épreuve : un net nul reste un bol vide, et la référence n'est pas douteuse. */
    @Test fun smartAZeroNetIsStillAnEmptyBowl() {
        val b = SmartBench().calibrated(2_000)
        b.step(2_000)
        assertFalse(b.c.snapshot().scaleReferenceDoubtful)
        val v = b.c.startJob(Programs.manual(1, 13, Direction.CLOCKWISE, 60_000))
        assertTrue(v.message, v.has(SafetyPolicy.DRY_HEAT))
    }

    /**
     * La tolérance de la balance et les écarts de matériel ne sont pas un doute : −10 g ou −50 g restent un
     * bol vide. Le doute commence sous `Limits.DOUBTFUL_REFERENCE_G`.
     */
    @Test fun aSlightlyNegativeNetIsStillEmpty() {
        assertTrue(LoadState.net(-10).verifiedEmpty)
        assertFalse(LoadState.net(-10).referenceDoubtful)
        assertTrue("écart de matériel (bouchon retiré) : toujours vide", LoadState.net(-50).verifiedEmpty)
        assertFalse(LoadState.net(-50).referenceDoubtful)
        assertFalse(LoadState.net(-300).verifiedEmpty)
        assertTrue(LoadState.net(-300).referenceDoubtful)
        assertFalse(LoadState.UNKNOWN.referenceDoubtful)
    }

    /**
     * **MAC-N2 : « Le bol n'est pas chaud » est refusé tant que la base mesure encore ≥ 60 °C.** La carte du
     * Smart garde la valeur publiée après une cuisson ; la présomption se réarmait à la trame suivante, et
     * l'appui « marchait » sans rien faire. Un chiffre mesuré parle : la déclaration ne peut pas le contredire.
     */
    @Test fun smartADeclarationIsRefusedWhileTheBoardStillMeasuresHot() {
        val b = SmartBench()
        b.alter = { it[20] = 0; it[21] = 62 }
        b.step(1_000)
        val v = b.c.declareContentsNotHot()
        assertFalse(v.ok)
        assertTrue(v.message, v.has("declare_hot"))
        assertTrue("un minorant se dit « au moins » : ${v.message}", v.message.contains("au moins 62"))
        assertTrue(b.c.contentMayBeHot)
        // Bol vidé : la carte retombe à 0, la déclaration passe, et **elle tient** aux trames suivantes.
        b.alter = {}
        b.step(1_000)
        b.declareNotHot()
        b.step(2_000)
        assertFalse("la déclaration n'est pas défaite à la trame suivante", b.c.contentMayBeHot)
    }

    /** Une valeur gardée sous 60 °C ne réarme rien : la déclaration acceptée tient. */
    @Test fun smartADeclarationHoldsUnderALatchedLukewarmReading() {
        val b = SmartBench()
        b.alter = { it[20] = 0; it[21] = 55 }
        b.step(1_000)
        b.declareNotHot()
        b.step(3_000)
        assertFalse(b.c.contentMayBeHot)
    }

    /**
     * **MAC-N4 : une base muette au-delà du seuil de perte réarme la présomption**, même sans que le
     * transport tombe : ce que dit AGENTS.md (« a link bounce re-arms it »).
     */
    @Test fun smartAShortSilenceRearmsThePresumption() {
        val b = SmartBench()
        b.step(3_000)
        b.declareNotHot()
        assertFalse(b.c.contentMayBeHot)
        b.silent = true
        b.step(3_000)
        assertEquals(LinkState.LOST, b.c.link)
        b.silent = false
        b.step(1_000)
        assertEquals(LinkState.READY, b.c.link)
        assertTrue("la liaison est revenue, rien n'est plus connu", b.c.contentMayBeHot)
        val v = b.c.turboPress()
        assertTrue(v.message, v.has(SafetyPolicy.HOT_BLEND))
    }

    /** MAC-N5 : une reprise refusée (couvercle ouvert) ne laisse aucun accord acquis. */
    @Test fun aRefusedResumeLeavesNoConsentBehind() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.manual(5, 0, Direction.CLOCKWISE, 60_000)).ok)
        b.step(2_000)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
        b.board.lidOpen = true
        b.step(500)
        assertEquals(JobState.PAUSED.name, b.snap.jobState)
        val v = b.c.resume(hotBlendConfirmed = true)
        assertFalse(v.ok)
        assertTrue(v.message, v.has("lid"))
        assertFalse("l'accord d'une reprise refusée n'est pas gardé", b.snap.hotBlendConfirmed)
    }

    /** Pétrir (vitesse 4) sur un bol présumé chaud demande l'accord, comme tout mixage rapide. */
    @Test fun smartKneadingAPresumedHotBowlNeedsConsent() {
        val b = SmartBench()
        b.step(600)
        val v = b.c.startJob(Programs.knead(45_000))
        assertFalse(v.ok)
        assertTrue(v.message, v.has(SafetyPolicy.HOT_BLEND))
        val ok = b.c.startJob(Programs.knead(45_000).copy(hotBlendConfirmed = true))
        assertTrue(ok.message, ok.ok)
    }

    /**
     * **COOK-N1, côté contrôleur : un accord ne survit pas à une nouvelle chauffe.** Donné avant, il portait
     * sur un autre contenu. Série « cuire puis mixer » confirmée au lancement : la phase de mixage qui suit
     * la chauffe redemande l'accord.
     */
    @Test fun aConsentDoesNotSurviveANewHeating() {
        val b = Bench().ready().loaded()
        val spec = JobSpec(
            JobKind.MANUAL, "cuire puis mixer",
            listOf(
                Phase(Setting(Operation.STANDARD, 1, 13, Direction.CLOCKWISE), 90_000),
                Phase(Setting(Operation.STANDARD, 5, 0, Direction.CLOCKWISE), 10_000),
            ),
            totalMs = 100_000, cyclic = false, hotBlendConfirmed = true,
        )
        assertTrue(b.c.startJob(spec).ok)
        b.step(5_000)
        assertFalse("la chauffe a effacé l'accord", b.snap.hotBlendConfirmed)
        b.step(92_000)
        assertTrue("${b.snap.actualTempC} °C", b.snap.actualTempC >= 60)
        assertEquals("le mixage chaud redemande l'accord", JobState.PAUSED.name, b.snap.jobState)
        val refused = b.c.resume()
        assertTrue(refused.message, refused.has(SafetyPolicy.HOT_BLEND))
        assertTrue(b.c.resume(hotBlendConfirmed = true).ok)
        b.step(2_000)
        assertEquals(JobState.RUNNING.name, b.snap.jobState)
    }

    /** Même règle pour un réglage modifié en cours : chauffer, puis passer en mixage rapide, redemande. */
    @Test fun smartAnAdjustAfterHeatingNeedsAFreshConsent() {
        val b = SmartBench()
        b.step(600)
        assertTrue(b.c.startJob(Programs.manual(2, 13, Direction.CLOCKWISE, 60_000, hotBlendConfirmed = true)).ok)
        b.step(5_000)
        val v = b.c.adjust(speed = 5, temperatureLevel = 0, hotBlendConfirmed = b.c.snapshot().hotBlendConfirmed)
        assertFalse(v.ok)
        assertTrue(v.message, v.has(SafetyPolicy.HOT_BLEND))
        assertTrue(b.c.adjust(speed = 5, temperatureLevel = 0, hotBlendConfirmed = true).ok)
    }

    /**
     * **MAC-N7 : chaque programme prédéfini, sur le Smart, est accepté ou refusé par un code de la base —
     * jamais une exception au tick.** Une seule traduction (`BoardOffer.forBoard`) protège une phase de
     * repos chauffée ; cet essai la tient.
     */
    @Test fun smartEveryPredefinedProgramIsAcceptedOrRefusedCleanly() {
        val specs = ArrayList<JobSpec>()
        specs += Programs.knead(45_000)
        specs += Programs.toast(120_000)
        specs += Programs.steam(60_000)
        for (speed in 1..10) specs += Programs.manual(speed, 0, Direction.CLOCKWISE, 20_000)
        for (speed in 1..3) specs += Programs.manual(speed, 0, Direction.COUNTER_CLOCKWISE, 20_000)
        for (level in 1 until Mcc.TEMPERATURE_LEVELS.size) specs += Programs.manual(1, level, Direction.CLOCKWISE, 20_000)
        for (raw in specs) {
            val spec = raw.copy(hotBlendConfirmed = true)
            val b = SmartBench().calibrated(2_000)
            b.grossWeightG = 2_600
            b.step(2_000)
            val v = b.c.startJob(spec)
            if (!v.ok) {
                assertTrue("${spec.label} ${spec.phases.map { it.setting }} : ${v.violations.map { it.code }}",
                    v.violations.all { it.code.startsWith("board_") })
                continue
            }
            b.step(minOf(spec.totalMs, 80_000) + 5_000)
            assertEquals("${spec.label} ${spec.phases.map { it.setting }}", "", b.c.snapshot().faultCode)
        }
    }

    /** MAC-B2 : un Stop pendant l'arrêt final dit que le programme est fini. */
    @Test fun aStopDuringTheFinalStopIsAnnounced() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.manual(2, 0, Direction.CLOCKWISE, 2_000)).ok)
        assertTrue((0 until 100).any { b.step(100); b.snap.jobState == JobState.STOPPING.name })
        b.events.clear()
        b.c.stop()
        assertEquals(JobState.FINISHED.name, b.snap.jobState)
        assertTrue("${b.events}", b.events.any { it.type == EventType.JOB_FINISHED })
    }

    /**
     * Relecture du 29/12 : la fin annoncée par un Stop pendant l'arrêt final se distingue d'une fin naturelle,
     * dans l'évènement comme dans l'état publié — un écran qui enchaîne l'étape suivante ne doit pas relancer
     * le moteur après un Stop.
     */
    @Test fun aStopDuringTheFinalStopIsMarkedAsAStop() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.manual(2, 0, Direction.CLOCKWISE, 2_000)).ok)
        assertTrue((0 until 100).any { b.step(100); b.snap.jobState == JobState.STOPPING.name })
        b.events.clear()
        b.c.stop()
        val fin = b.events.single { it.type == EventType.JOB_FINISHED }
        assertTrue(fin.byStop)
        assertTrue(b.snap.endedByStop)
        b.step(3_000)
        assertTrue("toujours une fin sur Stop", b.snap.endedByStop)
        assertTrue(Snapshot.fromMap(b.snap.toMap()).endedByStop)
    }

    @Test fun aNaturalEndIsNotMarkedAsAStop() {
        val b = Bench().ready()
        assertTrue(b.c.startJob(Programs.manual(2, 0, Direction.CLOCKWISE, 2_000)).ok)
        assertTrue((0 until 200).any { b.step(100); b.snap.jobState == JobState.FINISHED.name })
        val fin = b.events.single { it.type == EventType.JOB_FINISHED }
        assertFalse(fin.byStop)
        assertFalse(b.snap.endedByStop)
        // un nouveau programme repart d'un état propre
        b.c.clearFinished()
        assertFalse(b.snap.endedByStop)
    }

    /**
     * MAC-B7 : le port ne se cède pas pendant que la lame ralentit encore. `busy` tombe dès le Stop ; sur le
     * Smart, qui ne mesure aucun régime, l'arrêt n'est établi que 2 s après la trame d'arrêt.
     */
    @Test fun smartThePortIsNotHandedOverWhileTheBladeSlowsDown() {
        val b = SmartBench().running()
        b.c.stop()
        b.step(200)
        assertFalse(b.c.busy)
        assertFalse("la lame tourne encore", b.c.readyForHandover)
        b.step(3_000)
        assertTrue(b.c.readyForHandover)
    }

    /** Relecture du 29/12 : le refus de céder le port dit pourquoi — un programme, ou la lame qui ralentit. */
    @Test fun theHandoverRefusalNamesItsTrueCause() {
        val b = SmartBench().running()
        val running = b.c.handoverVerdict()
        assertFalse(running.ok)
        assertEquals("busy", running.violations.single().code)
        b.c.stop()
        b.step(200)
        val settling = b.c.handoverVerdict()
        assertFalse(settling.ok)
        assertEquals("settling", settling.violations.single().code)
        assertTrue(settling.violations.single().message, settling.violations.single().message.contains("ralentit"))
        b.step(3_000)
        assertTrue(b.c.handoverVerdict().ok)
    }

    /** La base dit « couvercle ouvert » aussi quand le bol est retiré : mêmes refus et même pause, seul le mot change. */
    @Test fun aRemovedBowlIsNamedButStopsExactlyLikeAnOpenLid() {
        fun run(removed: Boolean): Bench {
            val b = Bench(); b.ready()
            assertTrue(b.c.startJob(Programs.manual(3, 0, Direction.CLOCKWISE, 60_000)).ok)
            b.step(3_000)
            if (removed) b.board.bowlPresent = false
            b.board.lidOpen = true
            b.step(1_500)
            return b
        }
        val lid = run(false); val bowl = run(true)
        for (b in listOf(lid, bowl)) {
            assertEquals(JobState.PAUSED, b.c.snapshot().state)
            assertEquals("LID", b.c.snapshot().pauseReason)
            assertEquals(Operation.STOP.wire, b.tx.last()[1])
            b.c.stop(); b.step(3_000); b.c.clearFinished()
            assertTrue(b.c.startJob(Programs.manual(3, 0, Direction.CLOCKWISE, 60_000)).has("lid"))
        }
        assertFalse(lid.c.snapshot().bowlRemoved)
        assertTrue(bowl.c.snapshot().bowlRemoved)
        assertTrue(lid.events.any { it.type == EventType.JOB_PAUSED && it.message == "Couvercle ouvert" })
        assertTrue(bowl.events.any { it.type == EventType.JOB_PAUSED && it.message == "Bol retiré" })
    }
}
