import dev.inmo.tgbotapi.types.message.textsources.RegularTextSource
import dev.inmo.tgbotapi.types.message.textsources.TextLinkTextSource
import dev.inmo.tgbotapi.types.message.textsources.TextSource
import dev.inmo.tgbotapi.utils.bold
import dev.inmo.tgbotapi.utils.buildEntities
import dev.inmo.tgbotapi.utils.link
import dev.inmo.tgbotapi.utils.regular
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LinkMentionsTest {
    private fun mention(text: String) = PlaceService.Mention(text, "$text, Kotor")

    private fun List<TextSource>.visible() = joinToString("") { it.source }

    private fun List<TextSource>.links() =
        filterIsInstance<TextLinkTextSource>().map { it.source to it.url }

    @Test
    fun `a named place becomes a map link and the text stays the same`() {
        val sources = buildEntities { regular("Coffee at Senso, then Senso again") }
        val linked = linkMentions(sources, listOf(mention("Senso")))
        assertEquals("Coffee at Senso, then Senso again", linked.visible())
        assertEquals(listOf("Senso" to googleMapsSearchUrl("Senso, Kotor")), linked.links())
        assertEquals("Coffee at ", linked.first().source)
    }

    @Test
    fun `names match whole words only`() {
        val sources = buildEntities { regular("Zusammen with friends at Zus.") }
        val linked = linkMentions(sources, listOf(mention("Zus")))
        assertEquals("Zusammen with friends at ", linked.first().source)
        assertEquals(1, linked.links().size)
        val inside = buildEntities { regular("Zusammen, Zus2 and aZus") }
        assertEquals(inside, linkMentions(inside, listOf(mention("Zus"))))
    }

    @Test
    fun `the longer of two overlapping names wins`() {
        val sources = buildEntities { regular("At Zus Coffee, not the other Zus") }
        val linked = linkMentions(sources, listOf(mention("Zus"), mention("Zus Coffee")))
        assertEquals(listOf("Zus Coffee", "Zus"), linked.links().map { it.first })
        assertEquals(sources.visible(), linked.visible())
    }

    @Test
    fun `links and formatting are left alone`() {
        val sources = buildEntities {
            link("Senso", "https://example.com/")
            regular(" and ")
            bold("Maritime Museum")
        }
        assertEquals(sources, linkMentions(sources, listOf(mention("Senso"), mention("Maritime Museum"))))
    }

    @Test
    fun `a name running into formatted text is not a whole word`() {
        val sources = buildEntities {
            regular("Zus")
            bold("ammen")
        }
        assertEquals(sources, linkMentions(sources, listOf(mention("Zus"))))
    }

    @Test
    fun `a mention missing from the text changes nothing`() {
        val sources = listOf<TextSource>(RegularTextSource("Just a walk"))
        assertEquals(sources, linkMentions(sources, listOf(mention("Senso"))))
        assertEquals(emptyList<TextSource>(), linkMentions(emptyList(), listOf(mention("Senso"))))
    }
}
