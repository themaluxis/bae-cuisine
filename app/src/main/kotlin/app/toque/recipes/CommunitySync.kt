package app.toque.recipes

import app.toque.Http
import app.toque.ToqueApp
import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.site.ToqueCommunity
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Recettes publiques de toqueapp.org sur le robot : liste entière (quelques centaines de recettes), une fois par semaine
 * la nuit ou à la demande, une page toutes les deux secondes. Coupée, elles partent, sauf les favorites.
 */
class CommunitySync(private val app: ToqueApp) {
    private val prefs get() = app.prefs
    private val repo get() = app.recipes

    fun due(): Boolean = prefs.community && System.currentTimeMillis() - prefs.communityLastMs > WEEK_MS

    fun sync(): LidlSync.Report {
        if (!running.compareAndSet(false, true)) return LidlSync.Report(false, tr("Synchronisation déjà en cours"))
        try {
            val list = try {
                ToqueCommunity(Http.transport).all(I18n.code) { sleep(2_000) }
            } catch (e: IOException) {
                return finish(LidlSync.Report(false, tr("toqueapp.org injoignable : %s", e.message ?: e.toString())))
            }
            if (!prefs.community) return LidlSync.Report(false, tr("Synchro arrêtée"))
            if (list.isNotEmpty()) {
                repo.upsertAll(list, rebuild = false)
                repo.removeExcept(ToqueCommunity.ID_PREFIX, list.mapTo(HashSet()) { it.id } + favorites())
            }
            repo.refresh()
            photos(list.map { it.image })
            prefs.communityLastMs = System.currentTimeMillis()
            return finish(LidlSync.Report(true, tr("%d recettes de la communauté Toque", list.size), list.size))
        } catch (e: Exception) {
            app.log.error("communauté", "$e")
            return finish(LidlSync.Report(false, tr("erreur inattendue")))
        } finally {
            running.set(false)
        }
    }

    /** Coupée : les recettes de la communauté partent, sauf les favorites. */
    fun remove() {
        prefs.communityLastMs = 0
        repo.removeExcept(ToqueCommunity.ID_PREFIX, favorites())
        repo.refresh()
    }

    private fun favorites() = repo.favoriteIds().filterTo(HashSet()) { it.startsWith(ToqueCommunity.ID_PREFIX) }

    private fun photos(urls: List<String>) {
        val fetcher = OnlineSync(app, prefs, repo, app.log)
        var failed = 0
        for (url in urls) {
            if (url.isBlank() || repo.imageFile(url) != null) continue
            try {
                fetcher.savePhoto(url)
                failed = 0
            } catch (e: IOException) {
                if (++failed >= 5) return
            }
            sleep(300)
        }
    }

    private fun finish(r: LidlSync.Report): LidlSync.Report {
        prefs.communityLastResult = SimpleDateFormat(tr("dd/MM à HH:mm"), I18n.locale).format(Date()) + " : " + r.message
        app.log.write("communauté", r.message)
        return r
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    companion object {
        private const val WEEK_MS = 7 * 24 * 3600_000L
        private val running = AtomicBoolean(false)
        val isRunning: Boolean get() = running.get()
    }
}
