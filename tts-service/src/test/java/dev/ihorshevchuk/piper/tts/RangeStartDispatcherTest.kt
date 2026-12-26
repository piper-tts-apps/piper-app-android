package dev.ihorshevchuk.piper.tts

import dev.ihorshevchuk.piper.utils.MarkerRange
import dev.ihorshevchuk.piper.utils.SpeechMarker
import dev.ihorshevchuk.piper.utils.SpeechMarkerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Marker-to-rangeStart conversion: byte offsets become sample frames,
 * ranges clamp to the request text, duplicates drop, frames never go
 * backwards.
 */
class RangeStartDispatcherTest {

    private fun marker(
        location: Int,
        length: Int,
        byteOffset: Int,
        type: SpeechMarkerType = SpeechMarkerType.WORD
    ) = SpeechMarker(MarkerRange(location, length), byteOffset, type)

    @Test
    fun `byte offset becomes frame offset`() {
        val emitted = mutableListOf<Triple<Int, Int, Int>>()
        val dispatcher = RangeStartDispatcher(textLength = 20) { s, e, f ->
            emitted += Triple(s, e, f)
        }

        dispatcher.dispatch(
            listOf(
                marker(0, 12, 0, SpeechMarkerType.SENTENCE),
                marker(0, 5, 0),
                marker(6, 6, 4000)
            )
        )

        assertEquals(
            listOf(Triple(0, 12, 0), Triple(0, 5, 0), Triple(6, 12, 1000)),
            emitted
        )
    }

    @Test
    fun `ranges clamp to text and invalid ranges drop`() {
        val emitted = mutableListOf<Triple<Int, Int, Int>>()
        val dispatcher = RangeStartDispatcher(textLength = 10) { s, e, f ->
            emitted += Triple(s, e, f)
        }

        dispatcher.dispatch(
            listOf(
                marker(8, 10, 0),
                marker(-1, 5, 0),
                marker(10, 3, 0),
                marker(4, 0, 0)
            )
        )

        assertEquals(listOf(Triple(8, 10, 0)), emitted)
    }

    @Test
    fun `duplicates drop and frames never go backwards`() {
        val emitted = mutableListOf<Triple<Int, Int, Int>>()
        val dispatcher = RangeStartDispatcher(textLength = 30) { s, e, f ->
            emitted += Triple(s, e, f)
        }

        dispatcher.dispatch(listOf(marker(0, 5, 4000)))
        dispatcher.dispatch(listOf(marker(0, 5, 4000)))
        dispatcher.dispatch(listOf(marker(6, 5, 2000)))

        assertEquals(listOf(Triple(0, 5, 1000), Triple(6, 11, 1000)), emitted)
    }

    @Test
    fun `ssml document shape is detected`() {
        assertTrue(SsmlRequestDetector.isSsml("<speak>Hello.</speak>"))
        assertTrue(SsmlRequestDetector.isSsml("  <speak xml:lang=\"en\">Hi.</speak>  "))
        assertTrue(SsmlRequestDetector.isSsml("<SPEAK>Hi.</SPEAK>"))
    }

    @Test
    fun `plain text mentioning tags is not ssml`() {
        assertFalse(SsmlRequestDetector.isSsml("Hello world."))
        assertFalse(SsmlRequestDetector.isSsml("The <speak> tag is SSML."))
        assertFalse(SsmlRequestDetector.isSsml("<speaker>Hi</speaker>"))
        assertFalse(SsmlRequestDetector.isSsml("<speak>unclosed"))
    }
}
