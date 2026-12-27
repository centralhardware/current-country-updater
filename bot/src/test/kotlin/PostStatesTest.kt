import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class PostStatesTest {
    private val soon = Duration.ofSeconds(10)

    @Test
    fun `an edit that dropped the tags gets them back`() {
        assertTrue(shouldReapply("Coffee at Senso", "#Montenegro #Kotor", soon, 0))
        assertTrue(shouldReapply("Coffee at Senso", "#Montenegro #Kotor", soon, 1))
    }

    @Test
    fun `an edit that kept the tags is left alone`() {
        assertFalse(shouldReapply("Coffee\n\n📍 Senso\n#Montenegro #Kotor", "#Montenegro #Kotor", soon, 0))
        // Telegram trims the text, and tags without a city end with a space.
        assertFalse(shouldReapply("Coffee\n\n#Montenegro", "#Montenegro ", soon, 0))
    }

    @Test
    fun `re-applying stops after two times or two minutes`() {
        assertFalse(shouldReapply("Coffee", "#Montenegro", soon, 2))
        assertFalse(shouldReapply("Coffee", "#Montenegro", Duration.ofMinutes(3), 0))
    }
}
