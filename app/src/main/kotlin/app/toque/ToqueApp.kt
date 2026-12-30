package app.toque

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import app.toque.core.i18n.I18n
import app.toque.machine.MachineClient
import app.toque.recipes.RecipeRepo
import app.toque.ui.MainActivity
import app.toque.web.WebControl
import java.util.Locale

class ToqueApp : Application() {
    lateinit var prefs: Prefs
        private set
    lateinit var log: Logbook
        private set
    val machine: MachineClient by lazy { MachineClient(this) }
    val recipes: RecipeRepo by lazy { RecipeRepo(this, prefs) }
    /** Recettes commencées, à reprendre. */
    val sessions: Sessions by lazy { Sessions(prefs) }
    val led: LedRing by lazy { LedRing(this) }

    /** Robot reconnu, ou `null` : l'interface le nomme au Diagnostic, elle n'en déduit rien d'autre. */
    val boardModel: app.toque.core.machine.BoardModel? get() = app.toque.machine.HardwareProbe.model

    private var codecMode: Prefs.Mode? = null
    private var codecCache: app.toque.core.protocol.BoardCodec = app.toque.core.protocol.ConnectCodec

    /**
     * Codec de la base réellement pilotée, vu de l'interface : c'est là qu'elle lit la table de
     * température, les opérations possibles et la fiabilité de la mesure, au lieu de supposer le
     * Connect. Même expression que le service de pilotage, donc même réponse : en démo et avec le
     * jumeau, c'est le Connect quel que soit le robot.
     *
     * Recalculé quand le mode de liaison change (le codec du Smart a un état, on n'en crée pas un par
     * rafraîchissement d'écran). Lu depuis le fil de l'interface uniquement.
     */
    val codec: app.toque.core.protocol.BoardCodec
        get() {
            val mode = prefs.mode
            if (codecMode != mode) {
                codecCache = app.toque.core.machine.BoardModel.codecFor(mode == Prefs.Mode.HARDWARE, boardModel)
                codecMode = mode
            }
            return codecCache
        }
    val sounds: app.toque.ui.Sounds by lazy { app.toque.ui.Sounds(this, prefs) }
    /**
     * Réglages importés vérifiés, par recette (files/reglages-verifies.json, SafeFile) : partagés par le moteur de
     * cuisson (Lancer, /api/cook, reprise) et le pas à pas ; à part des recettes, que la synchro de nuit réécrit.
     */
    val reviews: app.toque.core.recipes.ReviewBook by lazy {
        app.toque.core.recipes.ReviewBook(java.io.File(filesDir, "reglages-verifies.json")) { msg -> log.write("vérification", msg) }
    }

    /** Serveur Mealie relié (recettes auto-hébergées, en lecture seule). */
    val mealie: app.toque.mealie.MealieAccount by lazy { app.toque.mealie.MealieAccount(this) }
    /** Publication MQTT en lecture seule vers Home Assistant (Réglages › Connexion). */
    val homeAssistant: HomeAssistant by lazy { HomeAssistant(this) }
    /** Recette ouverte en pas à pas à l'écran et étape montrée (pour Home Assistant). */
    @Volatile var liveRecipe: Pair<app.toque.core.recipes.Recipe, Int>? = null

    /** Plantages de l'interface à la suite (lus par le filet anti-enfermement `bae-home.sh`). */
    val crashes: CrashStreak by lazy { CrashStreak(java.io.File(filesDir, CrashStreak.FILE)) }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        log = Logbook(this)
        LanguageFiles.install(this, log)
        I18n.select(I18n.resolve(prefs.language, Locale.getDefault().language).code)
        if (!isMainProcess()) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                // d'abord le compteur (lu par le filet bae-home.sh), puis le journal ; horloge monotone : la mise à
                // l'heure (1970 → aujourd'hui) ne fausse ni la fenêtre anti-boucle ni le compte
                val loop = crashes.record(android.os.SystemClock.elapsedRealtime())
                log.crash("interface", error)
                if (loop) throw error // évite une boucle de relances
                // Relance discrète de l'interface ; le processus machine, lui, continue.
                val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val pi = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_ONE_SHOT)
                (getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                    .set(AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + 800, pi)
                Process.killProcess(Process.myPid())
                System.exit(10)
            } catch (_: Throwable) {
                previous?.uncaughtException(thread, error)
            }
        }
        // Plantages de nuit, écran éteint : sans écran, MainActivity ne remet jamais le compteur à zéro, et trois
        // plantages dispersés sur des heures rendraient l'accueil sous une Bae qui marche. Une vie de processus de
        // HEALTHY_AFTER_MS sans plantage le remet à zéro aussi ; une Bae qui plante en boucle ne vit jamais si longtemps.
        android.os.Handler(mainLooper).postDelayed({ crashes.healthy() }, CrashStreak.HEALTHY_AFTER_MS)
        log.write("interface", "démarrage")
        try { Tls.install(this) } catch (e: Throwable) { log.write("réseau", "certificats : $e") }
        TimeSync.start(this, prefs, log)
        // envoi d'APK d'avant un redémarrage : jamais repris, effacé sans condition (même si le serveur web est coupé)
        try { app.toque.update.RobotUpdateHost(this).clear() } catch (e: Throwable) { log.write("maj", "dossier d'envoi : $e") }
        // serveur de l'appli téléphone (Réglages › Appli téléphone) : une erreur ne doit jamais empêcher l'interface de démarrer
        try { WebControl.apply(this) } catch (e: Throwable) { log.error("web", "démarrage impossible : $e") }
        try { homeAssistant.restart() } catch (e: Throwable) { log.error("mqtt", "démarrage impossible : $e") }
        // Compilation native : sous le filtre `quicken` d'Android 8.1, n'importe quelle constante de texte
        // peut se lire `null` sur ce robot (cf. app.toque.core.update.DexFilter). Sans effet sur le Connect.
        app.toque.update.DexCheck.start(this)
        app.toque.recipes.VendorGuard.start(this)
        try { led.start() } catch (e: Throwable) { log.write("anneau", "$e") }
        // bae-root.sh à jour sur le robot (root dès le démarrage, ouverture après un « forcer l'arrêt ») : une mise à jour
        // depuis les réglages ne passe pas par l'assistant, c'est donc l'appli qui remplace le script s'il a changé.
        // Pareil pour adbd-veilleur.sh (ADB par le Wi-Fi bloqué par un client disparu), actif au redémarrage suivant
        Thread({
            try {
                Thread.sleep(20_000)
                if (prefs.mode == Prefs.Mode.HARDWARE) for (name in listOf("bae-root.sh", "adbd-veilleur.sh")) {
                    val tmp = java.io.File(cacheDir, name)
                    assets.open("robot/$name").use { i -> tmp.outputStream().use { i.copyTo(it) } }
                    tmp.setReadable(true, false)
                    val dst = "/data/adb/service.d/$name"
                    val r = app.toque.core.machine.RootShell.run("[ -d /data/adb ] && { cmp -s ${tmp.path} $dst || { mkdir -p /data/adb/service.d && cp ${tmp.path} $dst && chmod 755 $dst && echo maj; }; }")
                    if (r.out.contains("maj")) log.write("root", "$name mis à jour")
                }
                // Mise en veille automatique : 5 min tant que la personne n'a rien choisi (le Smart était à 10 s)
                if (prefs.mode == Prefs.Mode.HARDWARE && !prefs.screenSleepSet) {
                    val ms = app.toque.core.time.ScreenSleep.timeoutMs(app.toque.core.time.ScreenSleep.DEFAULT_S)
                    if (app.toque.core.machine.RootShell.run("settings put system screen_off_timeout $ms").ok) {
                        prefs.screenSleepSet = true
                        log.write("réglages", "mise en veille automatique : 5 min par défaut")
                    }
                }
                // certificat de Bae pour bae-root.sh, une fois le script à jour (APP-N5, cf. RootCert)
                if (prefs.mode == Prefs.Mode.HARDWARE) RootCert.record(this, log)
                // Bae accueil sans filet entier (Magisk réinstallé, coupure pendant l'écriture) : réparé
                if (prefs.mode == Prefs.Mode.HARDWARE) app.toque.ui.HomeScreenSetting.repairGuard(this, prefs)?.let { log.write("accueil", it) }
            } catch (e: Throwable) {
                log.write("root", "scripts de démarrage : $e")
            }
        }, "bae-root").apply { isDaemon = true }.start()
        // photos des recettes Bae gardées sur le robot : 1 min après le démarrage, en priorité minimale, une seule
        // fois (rien à faire ensuite tant que le catalogue ne change pas) ; sans réseau, abandon après 5 échecs
        Thread({
            try {
                Thread.sleep(60_000)
                app.toque.recipes.OnlineSync(this, prefs, recipes, log).baePhotos()
            } catch (e: Throwable) {
                log.write("synchro", "photos Bae : $e")
            }
        }, "toque-photos").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }.start()
    }

    private fun isMainProcess(): Boolean {
        val pid = Process.myPid()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val name = am.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName ?: return true
        return name == packageName
    }

    companion object {
        fun of(c: Context): ToqueApp = c.applicationContext as ToqueApp
    }
}
