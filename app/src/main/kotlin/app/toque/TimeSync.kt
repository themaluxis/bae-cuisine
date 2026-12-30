package app.toque

import android.content.Context
import android.os.SystemClock
import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.machine.RootShell
import app.toque.core.time.LastClock
import app.toque.core.time.ZoneLookup
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Date et heure du robot, réglées toutes seules :
 *  - l'heure vient d'un serveur (en-tête Date) et corrige l'horloge (root) si elle s'en écarte de plus de deux
 *    minutes ; le NTP d'Android est activé aussi ;
 *  - le fuseau horaire est trouvé d'après la connexion Internet (géolocalisation de l'adresse IP),
 *    ou choisi à la main dans les réglages, puis appliqué au système (root).
 * Le robot n'a pas de pile d'horloge : au démarrage il se croit des années en arrière. Tant qu'aucun serveur n'a
 * répondu, l'horloge est remise à la dernière heure notée ([LastClock]), assez proche pour que HTTPS marche, et
 * l'interface affiche « --:-- » plutôt qu'une heure fausse (repris d'aguiran/MrCuisineConnectCookomix, MIT).
 */
class TimeSync(private val context: Context, private val prefs: Prefs, private val log: Logbook) {
    class Result(val ok: Boolean, val zone: String, val message: String)

    /** Heure d'un serveur, et l'instant (temps écoulé depuis l'allumage) où elle a été reçue. */
    private class ServerTime(private val ms: Long, private val receivedAt: Long = SystemClock.elapsedRealtime()) {
        fun now(): Long = ms + SystemClock.elapsedRealtime() - receivedAt
    }

    fun run(): Result = synchronized(LOCK) { runLocked() }

    private fun runLocked(): Result {
        val wanted = prefs.timeZone
        if (wanted != ZoneLookup.AUTO && wanted !in available) return Result(false, current(), tr("Fuseau horaire inconnu : %s", wanted))
        val root = RootShell.available()
        // La dernière heure connue tout de suite, sans attendre le réseau ; puis l'heure d'un serveur, avant le
        // fuseau : avec une horloge fausse, les services de fuseau en HTTPS ne répondent pas.
        if (root) {
            if (!trusted) restoreLastKnown()
            RootShell.run("settings put global auto_time 1")
        }
        var time = serverTime()
        var fixed = root && time != null && fixClock(time)

        var zone: String? = null
        var source = tr("choix manuel")
        if (wanted != ZoneLookup.AUTO) zone = wanted
        else for (p in ZoneLookup.PROVIDERS) {
            try {
                val r = Http.get(p.url, mapOf("Accept" to "application/json"), timeoutMs = 10_000, maxBytes = 64 * 1024)
                if (time == null && r.serverMs >= MIN_PLAUSIBLE_MS) {
                    val t = ServerTime(r.serverMs)
                    time = t
                    if (root) fixed = fixClock(t)
                }
                val z = ZoneLookup.zoneOf(r.body)
                if (z != null && z in available) {
                    zone = z
                    source = p.name
                    break
                }
                log.write("heure", "${p.name} : pas de fuseau dans la réponse")
            } catch (e: Exception) {
                log.write("heure", "${p.name} : ${e.message ?: e.toString()}")
            }
        }

        if (time != null && agrees(time)) {
            confirmed = true
            remember(context)
        }
        if (!root) return Result(false, current(), tr("Accès root nécessaire pour régler l'heure du robot."))
        val z = zone ?: return Result(false, current(), tr("Fuseau horaire introuvable : vérifiez le Wi-Fi."))
        if (z != current()) {
            val r = RootShell.run("service call alarm 3 s16 $z")
            if (!r.ok || prop() != z) {
                // Repli : propriété système puis annonce du changement aux applis.
                RootShell.run("setprop persist.sys.timezone $z && am broadcast -a android.intent.action.TIMEZONE_CHANGED --es time-zone $z")
            }
            TimeZone.setDefault(null)
            log.write("heure", "fuseau $z ($source)")
        }
        if (prop() != z && current() != z) return Result(false, current(), tr("Le système a refusé le fuseau %s", z))
        prefs.lastZone = z
        if (!trusted) return Result(false, z, tr("Heure non confirmée par le réseau : vérifiez le Wi-Fi."))
        return Result(true, z, if (fixed) tr("Heure corrigée : %s (%s)", clock(), z) else tr("Il est %s (%s)", clock(), z))
    }

    /** Heure d'un serveur joignable sans connexion sécurisée, donc même avec une horloge fausse. */
    private fun serverTime(): ServerTime? = try {
        Http.serverDate(TIME_URL, 5_000).takeIf { it >= MIN_PLAUSIBLE_MS }?.let { ServerTime(it) }
    } catch (e: Exception) {
        log.write("heure", "heure du réseau : ${e.message ?: e.toString()}")
        null
    }

    private fun agrees(time: ServerTime) = Math.abs(System.currentTimeMillis() - time.now()) < LastClock.TOLERANCE_MS

    /** Corrige l'horloge si elle s'écarte de l'heure du serveur ; vrai si elle a été corrigée. */
    private fun fixClock(time: ServerTime): Boolean {
        if (agrees(time)) return false
        val ok = setClock(time.now())
        log.write("heure", if (ok) "horloge corrigée d'après le réseau" else "correction de l'horloge refusée")
        return ok
    }

    /** Horloge en retard sur la dernière heure notée : elle y est remise, sans être tenue pour confirmée. */
    private fun restoreLastKnown() {
        val at = saved(context)?.restoreTo(System.currentTimeMillis()) ?: return
        if (!setClock(at)) return
        save(context, LastClock(at))
        log.write("heure", "horloge remise à la dernière heure connue, en attendant le réseau")
    }

    private fun prop(): String = RootShell.run("getprop persist.sys.timezone").out.trim()

    companion object {
        const val MIN_PLAUSIBLE_MS = LastClock.MIN_PLAUSIBLE_MS
        private const val REMEMBER_EVERY_MS = 5 * 60_000L
        /** Page vide en HTTP simple, celle qu'Android interroge déjà pour tester la connexion. */
        private const val TIME_URL = "http://connectivitycheck.gstatic.com/generate_204"
        private val LOCK = Any()

        /** Horloge confirmée par un serveur depuis l'allumage du robot. */
        @Volatile private var confirmed = false

        /** L'heure du robot est-elle sûre ? Sinon ni affichage, ni alarme de synchro calculée dessus. */
        val trusted: Boolean get() = confirmed && System.currentTimeMillis() >= MIN_PLAUSIBLE_MS

        /** Règle l'horloge du système (root) ; vrai si elle est ensuite à moins d'une minute de [ms]. */
        private fun setClock(ms: Long): Boolean {
            RootShell.run("service call alarm 2 i64 $ms")
            if (Math.abs(System.currentTimeMillis() - ms) > 60_000L) {
                val utc = SimpleDateFormat("MMddHHmmyyyy.ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                RootShell.run("date -u ${utc.format(Date(ms))}")
            }
            return Math.abs(System.currentTimeMillis() - ms) < 60_000L
        }

        private fun file(c: Context) = File(c.filesDir, "derniere-heure.txt")

        private fun saved(c: Context): LastClock? = try { LastClock.parse(file(c).readText()) } catch (_: Exception) { null }

        private fun save(c: Context, note: LastClock) {
            try {
                val tmp = File(c.filesDir, "derniere-heure.tmp")
                tmp.writeText(note.write())
                if (!tmp.renameTo(file(c))) tmp.delete()
            } catch (_: Exception) {}
        }

        /** Note l'heure courante si elle est sûre, pour le prochain allumage. */
        private fun remember(c: Context) {
            if (trusted) save(c, LastClock(System.currentTimeMillis(), SystemClock.elapsedRealtime()))
        }

        private val available: Set<String> by lazy { TimeZone.getAvailableIDs().toHashSet() }

        fun current(): String = TimeZone.getDefault().id

        /** Heure affichée ; « --:-- » tant qu'elle n'est pas confirmée. Le fuseau peut changer en cours de route. */
        fun clock(): String = if (!trusted) "--:--" else SimpleDateFormat("HH:mm", I18n.locale).apply { timeZone = TimeZone.getDefault() }.format(Date())

        @Volatile private var started = false

        /**
         * Au lancement de l'interface : réglage dès que le réseau répond (le Wi-Fi met un moment à
         * se connecter au démarrage du robot), puis toutes les 12 heures. Entre-temps, l'heure est
         * notée toutes les cinq minutes pour le prochain allumage.
         */
        fun start(context: Context, prefs: Prefs, log: Logbook) {
            if (started) return
            started = true
            confirmed = saved(context)?.stillGood(System.currentTimeMillis(), SystemClock.elapsedRealtime()) == true
            val t = Thread {
                val retries = longArrayOf(3_000, 5_000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000, 1_800_000)
                var i = 0
                while (true) {
                    val r = try {
                        TimeSync(context, prefs, log).run()
                    } catch (e: Throwable) {
                        log.write("heure", "erreur : ${e.message}")
                        Result(false, current(), "")
                    }
                    // heure sûre : l'alarme de synchro de 3 h 30 peut être (re)posée (APP-M1)
                    if (trusted) try { app.toque.recipes.SyncService.schedule(context) } catch (e: Throwable) { log.write("synchro", "programmation : $e") }
                    var wait = if (r.ok) 12 * 3600_000L else retries[minOf(i++, retries.size - 1)]
                    if (r.ok) i = 0
                    while (wait > 0) {
                        val slice = minOf(wait, REMEMBER_EVERY_MS)
                        try { Thread.sleep(slice) } catch (_: InterruptedException) { return@Thread }
                        wait -= slice
                        remember(context)
                    }
                }
            }
            t.isDaemon = true
            t.name = "toque-heure"
            t.start()
        }
    }
}
