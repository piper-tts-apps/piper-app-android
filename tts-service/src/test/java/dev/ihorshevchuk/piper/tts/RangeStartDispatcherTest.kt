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
 * backwards. Captured triples are positional sink arguments in
 * SynthesisCallback.rangeStart order: (markerInFrames, start, end).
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
        val dispatcher = RangeStartDispatcher(textLength = 20) { frame, start, end ->
            emitted += Triple(frame, start, end)
        }

        dispatcher.dispatch(
            listOf(
                marker(0, 12, 0, SpeechMarkerType.SENTENCE),
                marker(0, 5, 0),
                marker(6, 6, 4000)
            )
        )

        assertEquals(
            listOf(Triple(0, 0, 12), Triple(0, 0, 5), Triple(1000, 6, 12)),
            emitted
        )
    }

    @Test
    fun `ranges clamp to text and invalid ranges drop`() {
        val emitted = mutableListOf<Triple<Int, Int, Int>>()
        val dispatcher = RangeStartDispatcher(textLength = 10) { frame, start, end ->
            emitted += Triple(frame, start, end)
        }

        dispatcher.dispatch(
            listOf(
                marker(8, 10, 0),
                marker(-1, 5, 0),
                marker(10, 3, 0),
                marker(4, 0, 0)
            )
        )

        assertEquals(listOf(Triple(0, 8, 10)), emitted)
    }

    @Test
    fun `duplicates drop and frames never go backwards`() {
        val emitted = mutableListOf<Triple<Int, Int, Int>>()
        val dispatcher = RangeStartDispatcher(textLength = 30) { frame, start, end ->
            emitted += Triple(frame, start, end)
        }

        dispatcher.dispatch(listOf(marker(0, 5, 4000)))
        dispatcher.dispatch(listOf(marker(0, 5, 4000)))
        dispatcher.dispatch(listOf(marker(6, 5, 2000)))

        assertEquals(listOf(Triple(1000, 0, 5), Triple(1000, 6, 11)), emitted)
    }

    @Test
    fun `sink arguments are frame start end in framework order`() {
        // Distinct values per position, so any permutation fails:
        // byteOffset 4000 -> frame 1000, range [6, 11).
        val emitted = mutableListOf<Triple<Int, Int, Int>>()
        val dispatcher = RangeStartDispatcher(textLength = 20) { frame, start, end ->
            emitted += Triple(frame, start, end)
        }

        dispatcher.dispatch(listOf(marker(6, 5, 4000)))

        assertEquals(listOf(Triple(1000, 6, 11)), emitted)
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
