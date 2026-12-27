package dev.ihorshevchuk.piper.tts

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import dev.ihorshevchuk.piper.engine.PiperCreateOptions
import dev.ihorshevchuk.piper.engine.PiperEngine
import dev.ihorshevchuk.piper.utils.SpeechMarker
import dev.ihorshevchuk.piper.utils.SpeedCurve
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Android system TTS engine backed by our native piper1-gpl core.
 *
 * Manifest requirements (declared in this module's AndroidManifest.xml, merged
 * into the app): BIND_TEXT_TO_SPEECH_SERVICE permission, TTS_SERVICE
 * intent-filter, and the android.speech.tts meta-data pointing at tts_engine.xml.
 *
 * Threading: the framework calls onSynthesizeText on a binder thread,
 * and a new request can arrive while a previous utterance is still
 * synthesizing under [engineLock]. PiperEngine serializes native calls
 * on its own engine thread, and all engine access here is additionally
 * guarded by [engineLock] so voice switches never race synthesis.
 * Delivery is gated per request by [SynthesisGate]: beginning a request
 * supersedes earlier ones, and onStop invalidates the current one, so
 * a stopped or superseded utterance stops delivering between audio
 * chunks instead of resuming when the next request arrives. onStop
 * never takes [engineLock] - it only invalidates the gate and pokes the
 * engine's own cancel flag, so a stop request is honored between
 * sentences and between audio chunks.
 */
class PiperTtsService : TextToSpeechService() {

    private val engineLock = Any()

    @Volatile
    private var engine: PiperEngine? = null
    private var loadedVoiceName: String? = null

    /**
     * Native sample rate of the loaded voice, read from its config JSON at
     * load time. callback.start() must be told the real rate: the engine's
     * currentSampleRate is only updated once synthesis produces audio, so
     * on the first utterance it would still hold the previous voice's rate
     * (or the 22050 default).
     */
    private var loadedSampleRate: Int = VoiceSampleRate.DEFAULT

    @Volatile
    private var currentLocale: Locale = Locale.getDefault()

    private val synthesisGate = SynthesisGate()

    /**
     * Serializes gate transitions with the matching engine cancel poke.
     * PiperEngine.synthesize clears the engine's cancel flag at entry,
     * so the poke must be ordered against gate transitions: a cancel
     * issued for a superseded or stopped generation must never land
     * after a newer generation has started synthesizing, or it would
     * truncate the newer utterance. Holding this lock across
     * begin/stop + cancel gives that ordering; it is only ever held
     * briefly and never while taking [engineLock].
     */
    private val gateLock = Any()

    @Volatile
    private var espeakDataDir: File? = null

    private lateinit var voiceStore: VoiceStore
    private lateinit var voicePrefs: VoicePrefs
    private var preloadThread: Thread? = null

    override fun onCreate() {
        // Initialize before super.onCreate(): TextToSpeechService
        // probes the default language from its own onCreate, which
        // calls back into onLoadLanguage/onIsLanguageAvailable and
        // reads voiceStore. The base context is already attached at
        // this point, so filesDir and SharedPreferences are safe.
        // Cheap on the main thread: no I/O beyond SharedPreferences.
        voiceStore = FileVoiceStore(File(filesDir, "voices").apply { mkdirs() })
        voicePrefs = VoicePrefs(this)
        super.onCreate()

        // Heavy work - espeak-ng data staging (~25 MB first run) and voice
        // model load - stays off the main thread. onSynthesizeText loads
        // synchronously under engineLock if the preload hasn't finished.
        preloadThread = thread(name = "piper-tts-preload", isDaemon = true) {
            try {
                espeakDataDir = EspeakDataInstaller.ensure(this@PiperTtsService)
                val preferred = voicePrefs.activeVoiceName
                val voice = preferred?.let { voiceStore.findVoice(it) }
                    ?: voiceStore.listVoices().firstOrNull()
                if (voice != null) {
                    synchronized(engineLock) { engineFor(voice) }
                    Log.i(TAG, "preloaded voice ${voice.name}")
                } else {
                    Log.i(TAG, "no voices installed yet; service will report per-request")
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                Log.w(TAG, "voice preload failed", e)
            }
        }
        Log.i(TAG, "PiperTtsService created")
    }

    // ------------------------------------------------------------------
    // Synthesis
    // ------------------------------------------------------------------

    /**
     * Begins a new synthesis generation, superseding any utterance still
     * synthesizing, and pokes the engine cancel flag so the superseded
     * utterance also stops synthesizing between sentences instead of
     * holding [engineLock] to completion. The new generation's own
     * synthesize call clears the flag again at entry.
     */
    private fun beginSynthesisRequest(): Long = synchronized(gateLock) {
        val token = synthesisGate.beginRequest()
        engine?.cancel()
        token
    }

    /** Stops the current generation, if any; future requests are unaffected. */
    private fun stopCurrentSynthesis() {
        synchronized(gateLock) {
            synthesisGate.requestStop()
            engine?.cancel()
        }
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val token = beginSynthesisRequest()
        val text = request.charSequenceText?.toString().orEmpty()
        if (text.isBlank()) {
            callback.done()
            return
        }
        try {
            val installed = voiceStore.listVoices()
            val voice = VoiceResolver.resolve(
                installed = installed,
                requestVoiceName = request.voiceName?.takeIf { it.isNotEmpty() },
                language = LanguageNormalizer.normalizeLanguage(request.language ?: ""),
                country = LanguageNormalizer.normalizeCountry(request.country ?: ""),
                preferredVoiceName = voicePrefs.activeVoiceName
            )
            if (voice == null) {
                Log.w(TAG, "onSynthesizeText: no voices installed")
                reportError(callback, TextToSpeech.ERROR_NOT_INSTALLED_YET)
                return
            }

            // Speed mapping: the 17-point curve + 2.2x sibilant clamp,
            // never the naive 1/rate.
            val lengthScale = SpeedCurve.lengthScaleForAndroidSpeechRate(request.speechRate)

            synchronized(engineLock) {
                if (!synthesisGate.shouldDeliver(token)) {
                    // Stopped or superseded while waiting for the lock.
                    callback.done()
                    return
                }
                val eng = engineFor(voice)
                if (eng == null) {
                    reportError(callback, TextToSpeech.ERROR_SYNTHESIS)
                    return
                }
                val sampleRate = loadedSampleRate
                if (callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
                    != TextToSpeech.SUCCESS
                ) {
                    Log.w(TAG, "synthesis callback refused start")
                    reportError(callback, TextToSpeech.ERROR_SYNTHESIS)
                    return
                }
                val options = eng.defaultSynthesizeOptions().copy(lengthScale = lengthScale)
                if (!synthesisGate.shouldDeliver(token)) {
                    // Stopped or superseded during voice load / start.
                    callback.done()
                    return
                }
                val chunkLimit = callback.maxBufferSize.takeIf { it > 0 } ?: 8192
                var streaming = true
                val onSamples: (FloatArray) -> Unit = { samples ->
                    if (streaming && synthesisGate.shouldDeliver(token) &&
                        callback.hasStarted()
                    ) {
                        val pcm = PcmConverter.floatToPcm16Bytes(samples)
                        var offset = 0
                        while (offset < pcm.size && synthesisGate.shouldDeliver(token) &&
                            callback.hasStarted()
                        ) {
                            val n = minOf(chunkLimit, pcm.size - offset)
                            if (callback.audioAvailable(pcm, offset, n) != TextToSpeech.SUCCESS) {
                                streaming = false
                                break
                            }
                            offset += n
                        }
                    }
                }
                // Range callbacks for read-aloud highlighting: sentence
                // and word markers become rangeStart calls with ranges
                // into the exact request text. The sink mirrors the
                // framework's (markerInFrames, start, end) order and
                // forwards positionally. Gated like audio, so a stopped
                // or superseded utterance reports no further ranges.
                val ranges = RangeStartDispatcher(text.length) { frame, start, end ->
                    if (synthesisGate.shouldDeliver(token) && callback.hasStarted()) {
                        callback.rangeStart(frame, start, end)
                    }
                }
                val onMarkers: (List<SpeechMarker>) -> Unit =
                    { markers ->
                        if (synthesisGate.shouldDeliver(token)) ranges.dispatch(markers)
                    }
                // PiperEngine splits into sentences internally
                // (piper-utils SentenceSplitter) and
                // skips a failed sentence instead of aborting the utterance.
                if (SsmlRequestDetector.isSsml(text)) {
                    eng.synthesizeSsml(
                        text,
                        speakerId = options.speakerId,
                        onSamples = onSamples,
                        onMarkers = onMarkers,
                        baseOptions = options
                    )
                } else {
                    eng.synthesize(text, options, onSamples = onSamples, onMarkers = onMarkers)
                }
                callback.done()
            }
        } catch (e: Exception) {
            Log.e(TAG, "onSynthesizeText failed", e)
            try {
                // The framework only dispatches the error once done() is
                // called; returning after error() alone looks like a
                // successful empty utterance to the client.
                reportError(callback, TextToSpeech.ERROR_SYNTHESIS)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Reports a synthesis failure the way the framework expects: error()
     * followed by done(). espeak-ng's Android port fixed this exact bug in
     * 2026 - without the done(), clients see onDone and never onError.
     */
    private fun reportError(callback: SynthesisCallback, errorCode: Int) {
        callback.error(errorCode)
        callback.done()
    }

    override fun onStop() {
        // Prompt: never takes engineLock. The synthesis loop checks the
        // gate between chunks; the engine's own cancel flag stops it
        // between sentences even mid-utterance. A stop with nothing
        // active does not cancel a request that begins afterwards.
        stopCurrentSynthesis()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // PiperEngine.onTrimMemory never blocks: it queues the release /
        // recreate work on the engine thread behind any in-flight synthesis.
        // The volatile read is enough; a null or closed engine is a no-op.
        engine?.onTrimMemory(level)
    }

    override fun onDestroy() {
        stopCurrentSynthesis()
        preloadThread?.interrupt()
        synchronized(engineLock) {
            try {
                engine?.close()
            } catch (_: Exception) {
            }
            engine = null
            loadedVoiceName = null
            loadedSampleRate = VoiceSampleRate.DEFAULT
        }
        super.onDestroy()
        Log.i(TAG, "PiperTtsService destroyed")
    }

    /**
     * Returns the engine with [voice] loaded, loading it on first use or
     * when the requested voice differs. Must be called holding [engineLock].
     */
    private fun engineFor(voice: VoiceInfo): PiperEngine? {
        engine?.let { if (loadedVoiceName == voice.name) return it }
        return try {
            try {
                engine?.close()
            } catch (_: Exception) {
            }
            val options = PiperCreateOptions(
                modelPath = voice.modelFile.absolutePath,
                // null configPath -> native uses modelPath + ".json".
                configPath = voice.configFile?.absolutePath,
                espeakDataPath = espeakDataDir?.takeIf { it.isDirectory }?.absolutePath
            )
            val loadStartMs = android.os.SystemClock.elapsedRealtime()
            PiperEngine(options, filesDir).also {
                val loadMs = android.os.SystemClock.elapsedRealtime() - loadStartMs
                engine = it
                loadedVoiceName = voice.name
                loadedSampleRate = VoiceSampleRate.fromConfig(voice.configFile)
                currentLocale = voice.locale
                Log.i(TAG, "loaded voice ${voice.name} in ${loadMs}ms " +
                    "(native ${PiperEngine.version()})")
            }
        } catch (e: Exception) {
            Log.e(TAG, "failed to load voice ${voice.name}", e)
            engine = null
            loadedVoiceName = null
            loadedSampleRate = VoiceSampleRate.DEFAULT
            null
        }
    }

    // ------------------------------------------------------------------
    // Languages and voices
    // ------------------------------------------------------------------

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        if (lang.isNullOrBlank()) return TextToSpeech.LANG_NOT_SUPPORTED
        val normLang = LanguageNormalizer.normalizeLanguage(lang)
        val normCountry = LanguageNormalizer.normalizeCountry(country ?: "")

        val voices = try {
            voiceStore.listVoices()
        } catch (e: Exception) {
            Log.w(TAG, "onIsLanguageAvailable: voice listing failed", e)
            emptyList()
        }
        // No voices installed yet: still claim availability so the engine
        // stays selectable in system TTS settings. Synthesis will report
        // NOT_INSTALLED_YET per request until the download manager lands.
        if (voices.isEmpty()) return TextToSpeech.LANG_AVAILABLE

        val exact = voices.any {
            it.locale.language == normLang &&
                (normCountry.isEmpty() || it.locale.country.equals(normCountry, ignoreCase = true))
        }
        if (exact) return TextToSpeech.LANG_COUNTRY_AVAILABLE
        val langOnly = voices.any { it.locale.language == normLang }
        return if (langOnly) TextToSpeech.LANG_AVAILABLE
        else TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun onGetLanguage(): Array<String> {
        val l = currentLocale
        return arrayOf(l.language, l.country, l.variant)
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        val availability = onIsLanguageAvailable(lang, country, variant)
        if (availability == TextToSpeech.LANG_NOT_SUPPORTED) {
            return TextToSpeech.LANG_NOT_SUPPORTED
        }
        // Record the request, but do NOT load the model here: the framework
        // calls this on the binder thread during service probing, and a
        // model load would block it. The voice is loaded on the synthesis
        // path (or the background preload) under engineLock.
        currentLocale = Locale(
            LanguageNormalizer.normalizeLanguage(lang ?: "en"),
            LanguageNormalizer.normalizeCountry(country ?: ""),
            variant ?: ""
        )
        return availability
    }

    override fun onIsValidVoiceName(voiceName: String): Int {
        // Required alongside onGetVoices/onLoadVoice: setLanguage is
        // implemented as setVoice(defaultVoiceNameFor(...)), and the
        // default validity check parses the voice name as a locale
        // tag - "en_US-amy-medium" yields an empty language, so every
        // setLanguage reported LANG_NOT_SUPPORTED.
        return try {
            if (voiceStore.findVoice(voiceName) != null) TextToSpeech.SUCCESS
            else TextToSpeech.ERROR
        } catch (e: Exception) {
            Log.w(TAG, "onIsValidVoiceName failed for $voiceName", e)
            TextToSpeech.ERROR
        }
    }

    override fun onLoadVoice(voiceName: String): Int {
        val voice = voiceStore.findVoice(voiceName) ?: return TextToSpeech.ERROR
        return try {
            synchronized(engineLock) { engineFor(voice) }
                ?: return TextToSpeech.ERROR
            voicePrefs.activeVoiceName = voice.name
            TextToSpeech.SUCCESS
        } catch (e: Exception) {
            Log.e(TAG, "onLoadVoice failed for $voiceName", e)
            TextToSpeech.ERROR
        }
    }

    override fun onGetVoices(): List<Voice> {
        return try {
            voiceStore.listVoices().map { v ->
                Voice(
                    v.name,
                    v.locale,
                    qualityForVoiceName(v.name),
                    Voice.LATENCY_NORMAL,
                    false,
                    setOf(FEATURE_PIPER_VOICE)
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "onGetVoices failed", e)
            emptyList()
        }
    }

    override fun onGetDefaultVoiceNameFor(lang: String, country: String, variant: String): String {
        val normLang = LanguageNormalizer.normalizeLanguage(lang)
        val normCountry = LanguageNormalizer.normalizeCountry(country)
        return try {
            val voices = voiceStore.listVoices()
            voices.find {
                it.locale.language == normLang && normCountry.isNotEmpty() &&
                    it.locale.country.equals(normCountry, ignoreCase = true)
            }?.name
                ?: voices.find { it.locale.language == normLang }?.name
                ?: ""
        } catch (e: Exception) {
            Log.w(TAG, "onGetDefaultVoiceNameFor failed", e)
            ""
        }
    }

    override fun onGetFeaturesForLanguage(lang: String, country: String, variant: String): Set<String> {
        // Advertise fully-offline synthesis so clients asking the framework
        // whether an engine can synthesize without a network get an answer.
        return setOf(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS)
    }

    companion object {
        private const val TAG = "PiperTtsService"
        private const val FEATURE_PIPER_VOICE = "piperVoice"

        internal fun qualityForVoiceName(name: String): Int {
            val lower = name.lowercase()
            return when {
                lower.contains("-x_low") -> Voice.QUALITY_VERY_LOW
                lower.contains("-low") -> Voice.QUALITY_LOW
                lower.contains("-high") -> Voice.QUALITY_VERY_HIGH
                else -> Voice.QUALITY_NORMAL
            }
        }
    }
}
