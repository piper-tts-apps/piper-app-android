package dev.ihorshevchuk.piper.tts

import dev.ihorshevchuk.piper.utils.SpeechMarker
import dev.ihorshevchuk.piper.utils.SpeechMarkerType

/**
 * Receives range starts in the exact argument order of
 * `SynthesisCallback.rangeStart(markerInFrames, start, end)` - frame
 * first, then the character range. The service adapter forwards the
 * three values positionally, so this order must never drift from the
 * framework's.
 */
fun interface RangeStartSink {
    fun rangeStart(markerInFrames: Int, start: Int, end: Int)
}

/**
 * Turns engine speech markers into `SynthesisCallback.rangeStart`
 * calls for one utterance.
 *
 * Marker ranges are UTF-16 offsets into the exact text the client sent
 * (plain text, or the SSML source when the request was SSML), and
 * marker byte offsets count float32 PCM bytes, so the frame offset a
 * range starts at is `byteOffset / 4` samples into the utterance.
 *
 * Sentence markers arrive before their sentence's audio; word markers
 * follow once the sentence's alignment is known. Synthesis runs ahead
 * of playback, so word ranges still reach the client before their
 * frames play. Ranges are clamped to the request text, duplicates are
 * dropped, and frame offsets never go backwards. Pure JVM so the
 * conversion is unit-testable without the framework callback.
 */
class RangeStartDispatcher(
    private val textLength: Int,
    private val sink: RangeStartSink
) {
    private val emitted = mutableSetOf<Triple<Int, Int, Int>>()
    private var lastFrame = 0

    fun dispatch(markers: List<SpeechMarker>) {
        val ordered = markers.sortedWith(
            compareBy<SpeechMarker> { it.byteOffset }
                .thenBy { if (it.type == SpeechMarkerType.SENTENCE) 0 else 1 }
                .thenBy { it.range.location }
        )
        for (marker in ordered) {
            val start = marker.range.location
            val end = minOf(start + marker.range.length, textLength)
            if (start < 0 || start >= end || start >= textLength) continue
            val frame = maxOf(marker.byteOffset / BYTES_PER_SAMPLE, lastFrame)
            if (!emitted.add(Triple(start, end, frame))) continue
            lastFrame = frame
            sink.rangeStart(frame, start, end)
        }
    }

    companion object {
        /** Marker byte offsets count float32 PCM bytes. */
        private const val BYTES_PER_SAMPLE = 4
    }
}

/**
 * Whether a synthesis request carries SSML. The framework gives engines
 * no SSML flag on the request, so SSML-supporting engines recognize the
 * document shape: a `<speak>` root element wrapping the whole text.
 * Anything else - including plain text that merely mentions tags - is
 * spoken literally.
 */
object SsmlRequestDetector {
    fun isSsml(text: String): Boolean {
        val trimmed = text.trim()
        if (!trimmed.startsWith("<speak", ignoreCase = true)) return false
        val afterName = trimmed.getOrNull("<speak".length) ?: return false
        if (!afterName.isWhitespace() && afterName != '>' && afterName != '/') return false
        return trimmed.contains("</speak>", ignoreCase = true) ||
            trimmed.endsWith("/>", ignoreCase = true)
    }
}
