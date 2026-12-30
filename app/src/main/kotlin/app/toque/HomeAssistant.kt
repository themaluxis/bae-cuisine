package app.toque

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import app.toque.core.cook.CookEngine
import app.toque.core.i18n.tr
import app.toque.core.machine.Snapshot
import app.toque.core.mqtt.MiniMqtt
import app.toque.core.mqtt.RobotStatus
import app.toque.core.recipes.Recipe
import app.toque.web.WebControl
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Publication de l'état du robot vers Home Assistant, en MQTT (lecture seule). Repris de Toque.
 * Bae ne s'abonne à aucun sujet : rien venant du courtier MQTT ne peut commander le robot.
 */
class HomeAssistant(private val app: ToqueApp) {
    @Volatile private var latest: Snapshot? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var activeClient: MiniMqtt? = null
    @Volatile private var generation = 0L
    @Volatile var status: String = ""
        private set
    var listener: ((String) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private var unsubscribeMachine: (() -> Unit)? = null
    private var unsubscribeRecipes: (() -> Unit)? = null
    @Volatile private var cachedGuided: Recipe? = null

    /** (Re)lance selon les réglages : à l'ouverture de l'appli et après un enregistrement. */
    @Synchronized
    fun restart() {
        val gen = ++generation
        val prevWorker = worker
        val prevClient = activeClient
        worker = null
        activeClient = null
        // Débloque immédiatement toute écriture/lecture socket figée hors du fil principal.
        if (prevClient != null) {
            Thread({ prevClient.abort() }, "toque-mqtt-abort").apply { isDaemon = true; start() }
        }
        prevWorker?.interrupt()
        unsubscribeMachine?.invoke()
        unsubscribeMachine = null
        unsubscribeRecipes?.invoke()
        unsubscribeRecipes = null

        val p = app.prefs
        if (!p.mqttEnabled || p.mqttHost.isBlank()) {
            setStatus(gen, if (p.mqttEnabled) tr("Indiquez l'adresse du serveur MQTT") else "")
            return
        }
        unsubscribeMachine = app.machine.onSnapshot { latest = it }
        unsubscribeRecipes = app.recipes.onChange { cachedGuided = null }
        val base = RobotStatus.sanitizeBaseTopic(p.mqttTopic)
        val t = Thread({
            if (prevWorker != null) {
                try { prevWorker.join(2_000) } catch (_: InterruptedException) { return@Thread }
            }
            if (generation != gen) return@Thread
            run(gen, p.mqttHost.trim(), p.mqttPort, p.mqttUser, p.mqttPassword, base)
        }, "toque-mqtt")
        t.isDaemon = true
        worker = t
        t.start()
    }

    private fun versionName(): String =
        try { app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?" } catch (_: Exception) { "?" }

    private fun setStatus(gen: Long, s: String) {
        if (gen != generation) return
        status = s
        main.post { if (gen == generation) listener?.invoke(s) }
    }

    /** Recette pilotée par le moteur (robot ou téléphone), sinon pas à pas ouvert à l'écran ; rien si elle est finie. */
    private fun activeRecipe(): Open? {
        val v = WebControl.run()
        val phase = v?.get("phase") as? String
        if (v != null && phase != CookEngine.DONE && phase != CookEngine.STOPPED) {
            val id = v["recipeId"] as? String ?: return null
            if (cachedGuided?.id != id) cachedGuided = try { app.recipes.get(id) } catch (_: Exception) { null }
            val state = when (phase) { CookEngine.COOKING -> "running"; CookEngine.PAUSED -> "paused"; else -> "waiting" }
            fun n(k: String) = (v[k] as? Number)?.toInt() ?: 0
            return Open(RobotStatus.ActiveRecipe(v["title"] as? String ?: "", n("step"), n("steps"), v["text"] as? String ?: "", state), cachedGuided)
        }
        val (r, i) = app.liveRecipe ?: return null
        val step = r.steps.getOrNull(i)
        return Open(RobotStatus.ActiveRecipe(r.title, i, r.steps.size, step?.text?.ifBlank { step.machine?.summary ?: "" } ?: ""), r)
    }

    private class Open(val active: RobotStatus.ActiveRecipe, val recipe: Recipe?)

    private fun photoBase64(file: File, maxDim: Int = 400): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) sample *= 2
        val raw = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val scale = minOf(1f, maxDim.toFloat() / maxOf(raw.width, raw.height).toFloat())
        val outBmp = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(raw, maxOf(1, (raw.width * scale).toInt()), maxOf(1, (raw.height * scale).toInt()), true)
                .also { if (it !== raw) raw.recycle() }
        } else raw
        return try {
            val buf = ByteArrayOutputStream()
            outBmp.compress(Bitmap.CompressFormat.JPEG, 78, buf)
            Base64.encodeToString(buf.toByteArray(), Base64.NO_WRAP)
        } finally {
            outBmp.recycle()
        }
    }

    private fun photo(r: Recipe): String? = try {
        if (r.image.isBlank()) null else app.recipes.imageFile(r.image)?.takeIf { it.isFile }?.let { photoBase64(it, 400) }
    } catch (e: Exception) {
        app.log.write("mqtt", "photo illisible : ${e.message}")
        null
    }

    private fun publishState(m: MiniMqtt, base: String, sent: MutableMap<String, String>) {
        latest?.let { s ->
            for ((k, v) in RobotStatus.values(s)) if (sent[k] != v) {
                m.publish("$base/$k", v); sent[k] = v
            }
        }
        val open = activeRecipe()
        for ((k, v) in RobotStatus.recipeValues(open?.active, latest)) if (sent[k] != v) {
            m.publish("$base/$k", v); sent[k] = v
        }
        val photoFile = open?.recipe?.image?.takeIf { it.isNotBlank() }?.let { app.recipes.imageFile(it) }
        val photoKey = open?.recipe?.let { "${it.id}|${it.image}|${photoFile?.lastModified() ?: 0L}" } ?: ""
        if (sent["recipe_image"] != photoKey) {
            m.publish("$base/recipe_image", open?.recipe?.let { photo(it) } ?: "")
            sent["recipe_image"] = photoKey
        }
    }

    private fun run(gen: Long, host: String, port: Int, user: String, password: String, base: String) {
        var wait = 5_000L
        while (generation == gen && !Thread.currentThread().isInterrupted) {
            val m = MiniMqtt(host, port, "bae-" + base.replace('/', '-'), user, password, "$base/availability")
            activeClient = m
            try {
                setStatus(gen, tr("Connexion à %s…", host))
                m.connect()
                if (generation != gen) { m.abort(); return }
                app.log.write("mqtt", "connecté à $host:$port")
                // Découverte et état initial avant d'annoncer « online ».
                for ((topic, payload) in RobotStatus.discovery(base, versionName(), (app.boardModel?.name ?: "Monsieur Cuisine"))) {
                    if (generation != gen) { m.abort(); return }
                    m.publish(topic, payload)
                }
                val sent = HashMap<String, String>()
                publishState(m, base, sent)
                if (generation != gen) { m.abort(); return }
                m.publish("$base/availability", "online")
                setStatus(gen, tr("Connecté à %s", host))
                wait = 5_000L
                var lastPingNs = System.nanoTime()
                while (generation == gen && !Thread.currentThread().isInterrupted) {
                    publishState(m, base, sent)
                    if (System.nanoTime() - lastPingNs > m.keepAliveSec * 500_000_000L) {
                        m.ping()
                        lastPingNs = System.nanoTime()
                    }
                    Thread.sleep(1_000)
                }
                // Arrêt volontaire : publie « offline » puis DISCONNECT propre.
                try { m.publish("$base/availability", "offline") } catch (_: Exception) {}
                m.close()
                if (activeClient === m) activeClient = null
                return
            } catch (_: InterruptedException) {
                try { m.publish("$base/availability", "offline") } catch (_: Exception) {}
                m.close()
                if (activeClient === m) activeClient = null
                return
            } catch (e: Exception) {
                // Erreur inattendue : rupture brute sans DISCONNECT afin que le testament « offline » parte.
                m.abort()
                if (activeClient === m) activeClient = null
                if (generation != gen) return
                val why = e.message ?: e.javaClass.simpleName
                app.log.write("mqtt", "échec : $why")
                setStatus(gen, tr("Pas de connexion : %s. Nouvel essai dans %d s.", why, (wait / 1000).toInt()))
                try { Thread.sleep(wait) } catch (_: InterruptedException) { return }
                wait = (wait * 2).coerceAtMost(120_000L)
            }
        }
    }
}
