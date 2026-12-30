package app.toque.mealie

import android.os.Handler
import android.os.Looper
import app.toque.Http
import app.toque.ToqueApp
import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.mealie.MealieClient
import app.toque.core.mealie.MealieRecipes
import app.toque.core.mealie.MealieSync
import app.toque.core.io.SafeFile
import app.toque.core.recipes.Recipe
import app.toque.recipes.OnlineSync
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Un serveur Mealie (recettes auto-hébergées) relié au robot : toutes ses recettes arrivent en
 * lecture seule, la nuit et à la demande. Le mot de passe ne sert qu'à créer un jeton propre au
 * robot (« Bae Cuisine (robot) », visible et révocable dans Mealie) ; il n'est jamais gardé.
 * Tout le réseau passe par un seul fil d'arrière-plan ; les réponses reviennent sur le fil de l'interface.
 */
class MealieAccount(private val app: ToqueApp) {
    private val prefs get() = app.prefs
    private val repo get() = app.recipes
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "toque-mealie").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val listeners = ArrayList<() -> Unit>()
    /** Empreintes des recettes reçues (uuid=empreinte) : dans un fichier à part, les réglages (relus par le processus machine) restent petits. */
    private val indexFile = File(app.filesDir, "mealie-index.txt")

    private val transport get() = Http.transport

    /** Synchro en cours (bouton désactivé dans les Réglages). */
    val busy: Boolean get() = running.get()

    private val store = object : MealieSync.Store {
        override var index: Map<String, String>
            get() = readIndex()
            set(v) = writeIndex(v)
        override fun mealieIds() = repo.ids().filterTo(HashSet()) { MealieRecipes.isMealie(it) }
        // Délié pendant la synchro : plus rien n'est enregistré.
        override fun save(recipes: List<Recipe>) { if (recipes.isNotEmpty() && prefs.mealieLinked) repo.upsertAll(recipes, rebuild = false) }
        override fun removeMealieExcept(keep: Set<String>) = repo.removeExcept(MealieRecipes.ID_PREFIX, keep)
    }

    /** Prévient (sur le fil de l'interface) quand le serveur relié ou la synchro changent. */
    fun onChange(l: () -> Unit): () -> Unit {
        listeners += l
        return { listeners -= l }
    }

    private fun changed() = main.post { for (l in ArrayList(listeners)) l() }

    // ------------------------------------------------------------------ liaison

    /** Relie avec l'identifiant et le mot de passe Mealie ; [done] reçoit null (relié) ou le message d'erreur. */
    fun linkWithPassword(url: String, user: String, password: String, done: (String?) -> Unit) =
        link(url, done) { base -> MealieClient.createToken(base, MealieClient.login(base, user, password, transport), transport) }

    /** Relie avec un jeton d'API créé dans Mealie (Profil › Jetons d'API) ; le robot ne pourra pas le retirer. */
    fun linkWithToken(url: String, token: String, done: (String?) -> Unit) = link(url, done) { token.trim() to 0L }

    private fun link(url: String, done: (String?) -> Unit, token: (String) -> Pair<String, Long>) {
        exec.execute {
            val base = MealieClient.normalize(url)
            val error = if (base == null) tr("Adresse illisible : par exemple http://192.168.1.20:9000") else try {
                MealieClient(base, "", transport).version()
                val (t, id) = token(base)
                // Le jeton doit ouvrir la liste des recettes avant d'être gardé.
                MealieClient(base, t, transport).page(1, 1)
                if (base != prefs.mealieUrl) writeIndex(emptyMap())
                prefs.mealieUrl = base
                prefs.mealieToken = t
                prefs.mealieTokenId = id
                app.log.write("mealie", "robot relié")
                null
            } catch (e: MealieClient.MealieException) {
                e.message ?: tr("Erreur")
            } catch (e: IOException) {
                tr("Serveur Mealie injoignable : vérifiez l'adresse et le Wi-Fi.")
            }
            main.post { done(error) }
            changed()
            if (error == null) syncNow()
        }
    }

    /**
     * Délie : le jeton du robot est retiré de Mealie (si joignable), les recettes Mealie et leurs photos partent du robot.
     */
    fun unlink() {
        val base = prefs.mealieUrl
        val token = prefs.mealieToken
        val id = prefs.mealieTokenId
        prefs.forgetMealie()
        app.log.write("mealie", "robot délié de Mealie")
        changed()
        exec.execute {
            if (id > 0 && base.isNotBlank()) try {
                MealieClient(base, token, transport).deleteToken(id)
            } catch (_: IOException) {
                // Hors ligne : le jeton reste dans Mealie, où on peut le supprimer (Profil › Jetons d'API).
            }
            writeIndex(emptyMap())
            repo.removeExcept(MealieRecipes.ID_PREFIX, emptySet())
            repo.refresh()
            try {
                photos(download = false)
            } catch (_: Exception) {
            }
            changed()
        }
    }

    // ------------------------------------------------------------------ synchro

    /** Synchro (fil d'arrière-plan, bloquante) : appelée la nuit et par le bouton des Réglages. */
    fun syncNow(): MealieSync.Result? {
        if (!prefs.mealieLinked) return null
        if (!running.compareAndSet(false, true)) return null
        changed()
        try {
            val base = prefs.mealieUrl
            val r = try {
                MealieSync(MealieClient(base, prefs.mealieToken, transport), store).run { !prefs.mealieLinked || prefs.mealieUrl != base }
            } catch (e: Exception) {
                app.log.error("mealie", "$e")
                MealieSync.Result(false, 0, 0, 0, tr("Mealie : erreur (%s)", e.message ?: e.toString()))
            }
            if (!prefs.mealieLinked) return r
            // Catalogue rechargé tout de suite : les photos à chercher se lisent dans l'index à jour.
            if (r.added + r.updated + r.removed > 0) repo.refresh()
            val photos = try {
                photos()
            } catch (e: Exception) {
                app.log.error("mealie", "$e")
                0
            }
            if (photos > 0) app.log.write("mealie", "$photos photo(s) reçue(s)")
            prefs.mealieLastResult = SimpleDateFormat(tr("dd/MM à HH:mm"), I18n.locale).format(Date()) + " : " + r.message
            app.log.write("mealie", r.message)
            return r
        } finally {
            running.set(false)
            changed()
        }
    }

    /** Synchro en arrière-plan ; [done] reçoit le résultat sur le fil de l'interface (null : rien à faire). */
    fun sync(done: (MealieSync.Result?) -> Unit = {}) {
        exec.execute {
            val r = syncNow()
            main.post { done(r) }
        }
    }

    /**
     * Photos : la petite version du serveur, une seule fois (une photo changée dans Mealie change de nom). Celles des
     * recettes parties sont effacées. Rend le nombre de photos reçues. [download] faux : seulement le ménage.
     */
    private fun photos(download: Boolean = true): Int {
        val wanted = HashMap<String, String>()
        if (prefs.mealieLinked) for (e in repo.index.entries) if (MealieRecipes.isMealie(e.id)) MealieRecipes.photoUuid(e.image)?.let { wanted[e.image] = it }
        var got = 0
        var failed = 0
        if (download && wanted.isNotEmpty()) {
            val client = MealieClient(prefs.mealieUrl, "", transport)
            val fetcher = OnlineSync(app, prefs, repo, app.log)
            for ((name, uuid) in wanted) {
                if (!prefs.mealieLinked) break
                if (repo.imageFile(name) != null) continue
                try {
                    fetcher.savePhoto(client.photoUrl(uuid), name)
                    got++
                } catch (e: IOException) {
                    if (++failed >= 3) break  // serveur injoignable : la prochaine synchro reprendra
                }
            }
        }
        repo.imagesDir.listFiles()?.forEach { f ->
            val name = f.name.removePrefix("small-")
            if (MealieRecipes.PHOTO_NAME.matches(name) && name !in wanted) f.delete()
        }
        return got
    }

    private fun readIndex(): Map<String, String> = try {
        val r = SafeFile.read(indexFile) { b ->
            String(b, Charsets.UTF_8).lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        }
        (r as? SafeFile.Loaded.Ok)?.value ?: emptyMap()
    } catch (_: Exception) {
        emptyMap()
    }

    private fun writeIndex(v: Map<String, String>) {
        try {
            SafeFile.writeText(indexFile, v.entries.joinToString("\n") { "${it.key}=${it.value.replace('\n', ' ')}" })
        } catch (e: Exception) {
            app.log.write("mealie", "index non écrit : $e")
        }
    }
}
