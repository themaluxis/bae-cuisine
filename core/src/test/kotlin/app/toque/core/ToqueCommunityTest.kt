package app.toque.core

import app.toque.core.net.HttpReply
import app.toque.core.net.HttpTransport
import app.toque.core.recipes.RecipeCleaner
import app.toque.core.site.ToqueCommunity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ToqueCommunityTest {
    private fun recipe(id: String, lang: String, program: String = "manuel", image: String = "https://toqueapp.org/uploads/recipes/r3-0123456789abcdef.webp") =
        """{"id":"$id","title":"Recette $id","language":"$lang","servings":4,"site":{"image":"$image"},
        "ingredients":[{"group":"","items":[{"qty":"500","unit":"g","name":"tomates"}]}],
        "steps":[{"text":"Ajoutez 500 g de tomates.","weigh":{"label":"tomates","grams":500}},
        {"text":"Mixer.","machine":{"program":"$program","seconds":15,"speed":7,"tempC":0,"reverse":false,"accessory":"blade","pulses":0}}]}"""

    private fun site(vararg pages: String) = ToqueCommunity(HttpTransport { _, url, _, _ ->
        val n = Regex("page=(\\d+)").find(url)!!.groupValues[1].toInt()
        HttpReply(200, """{"format":"toque-recettes-1","recipes":[${pages[n - 1]}],"next_page":${if (n < pages.size) n + 1 else "null"}}""")
    })

    @Test fun allPagesInTheChosenLanguagesWithSettingsToReview() {
        val all = site(recipe("toqueapp-1", "fr") + "," + recipe("toqueapp-2", "es"), recipe("toqueapp-3", "de")).all("de")
        assertEquals(listOf("toqueapp-1", "toqueapp-3"), all.map { it.id })
        assertTrue(all[0].steps[1].needsReview)
        assertEquals("https://toqueapp.org/uploads/recipes/r3-0123456789abcdef-s.webp", all[0].image)
        assertEquals(1, RecipeCleaner.prepareMore(all.take(1), HashSet()).size)
    }

    /** Un réglage inconnu de Bae ferait une étape muette : la recette est écartée. Photo d'ailleurs, identifiant d'ailleurs : refusés. */
    @Test fun whatIsNotUnderstoodIsDropped() {
        val all = site(listOf(recipe("toqueapp-1", "fr", program = "sous-vide"), recipe("../x", "fr"), recipe("toqueapp-2", "fr", image = "https://ailleurs.example/r3-0123456789abcdef.webp")).joinToString(",")).all("fr")
        assertEquals(listOf("toqueapp-2"), all.map { it.id })
        assertEquals("", all[0].image)
    }

    @Test fun errorsNeverLookLikeAnEmptyCommunity() {
        for (reply in listOf(HttpReply(500, "{}"), HttpReply(200, "<html>"), HttpReply(200, "{}")))
            assertTrue(runCatching { ToqueCommunity(HttpTransport { _, _, _, _ -> reply }).all("fr") }.exceptionOrNull() is IOException)
    }

    /** Passage de Toque à Bae : ses recettes de la communauté n'ont pas la mention « à vérifier ». */
    @Test fun recipesCopiedByToqueStillHaveToBeReviewed() {
        val m = app.toque.core.recipes.StepMachine(app.toque.core.recipes.StepProgram.MANUAL, seconds = 30, speed = 3, tempC = 0)
        val r = app.toque.core.recipes.Recipe(id = "toqueapp-1", title = "Soupe", steps = listOf(app.toque.core.recipes.Step("Mixer", m), app.toque.core.recipes.Step("Servir")))
        assertEquals(listOf(true, false), ToqueCommunity.toReview(r).steps.map { it.needsReview })
    }

    @Test fun aFavoriteIsNeverDroppedAsADuplicate() {
        val m = app.toque.core.recipes.StepMachine(app.toque.core.recipes.StepProgram.MANUAL, seconds = 30, speed = 3, tempC = 0)
        fun r(id: String, title: String) = app.toque.core.recipes.Recipe(id = id, title = title, steps = listOf(app.toque.core.recipes.Step("Mixer", m)))
        val all = listOf(r("web-1", "Béchamel"), r("web-2", "Béchamel"), r("web-3", "Béchamel maison"))
        val clean = app.toque.core.recipes.RecipeCleaner
        assertEquals(listOf("web-1"), clean.prepareAll(all).map { it.id })
        assertEquals(listOf("web-1", "web-3"), clean.prepareAll(all, setOf("web-3")).map { it.id })
        assertEquals(listOf("web-1", "web-2"), clean.prepareAll(all, setOf("web-2")).map { it.id })
    }
}
