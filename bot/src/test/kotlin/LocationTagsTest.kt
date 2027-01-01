import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LocationTagsTest {
    @Test
    fun `map link searches for the place in its city`() {
        assertEquals(
            "https://www.google.com/maps/search/?api=1&query=Caf%C3%A9+%26+Co%2C+Kotor%2C+Montenegro",
            googleMapsUrl("Café & Co", "Kotor", "Montenegro"),
        )
        assertEquals("https://www.google.com/maps/search/?api=1&query=Park%2C+Malta", googleMapsUrl("Park", "", "Malta"))
    }

    @Test
    fun `street link opens the spot itself`() {
        assertEquals(
            "https://www.google.com/maps/search/?api=1&query=3.14565%2C101.71523",
            googleMapsPointUrl(3.14565, 101.71523),
        )
    }

    @Test
    fun `place is linked in html and escaped`() {
        val tags = LocationTags("#Montenegro #Kotor", "Café & Co", "https://example.com/?a=1&b=2")
        assertEquals(
            "📍 <a href=\"https://example.com/?a=1&amp;b=2\">Café &amp; Co</a>\n#Montenegro #Kotor",
            tags.html,
        )
        assertEquals("📍 Café & Co\n#Montenegro #Kotor", tags.text)
    }

    @Test
    fun `entities show the same text as the length check counts`() {
        val placed = LocationTags("#Montenegro #Kotor", "Café & Co", "https://example.com/")
        assertEquals("\n\n" + placed.text, placed.entities("\n\n").joinToString("") { it.source })
        val plain = LocationTags("#Montenegro #Kotor")
        assertEquals("#Montenegro #Kotor", plain.entities("").joinToString("") { it.source })
    }
}
