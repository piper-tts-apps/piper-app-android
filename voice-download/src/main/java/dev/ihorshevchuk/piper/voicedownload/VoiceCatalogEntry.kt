package dev.ihorshevchuk.piper.voicedownload

/**
 * Training-data provenance of a catalog voice, from its MODEL_CARD.
 * Every field is nullable,
 * so a partially-filled `training_data` object can never break parsing.
 */
data class TrainingData(
    val url: String?,
    val license: String?,
    val licenseRaw: String?
)

/**
 * An alternative model build from the catalog's top-level `variants`
 * field (today only "int8"). [modelUrl] is absolute; [sizeBytes] is the
 * variant model size. Variants carry no MD5 digest in the catalog.
 */
data class VoiceVariant(
    val modelPath: String,
    val modelUrl: String,
    val sizeBytes: Long
)

/**
 * One part of a split model build from the catalog's top-level `split`
 * field. [modelUrl] is absolute; [sizeBytes] and [md5Digest] come from
 * the catalog (null digest when it omits one).
 */
data class VoiceSplitPart(
    val modelPath: String,
    val modelUrl: String,
    val sizeBytes: Long,
    val md5Digest: String?
)

/**
 * A split form of the standard model: an encoder and a decoder file
 * that the synthesis engine loads as a pair instead of the full model,
 * delivering audio in smaller chunks. Splitting changes only how the
 * model is stored and streamed, not the audio it produces.
 */
data class VoiceSplit(
    val encoder: VoiceSplitPart,
    val decoder: VoiceSplitPart
) {
    /** Combined size of both parts. */
    val totalSizeBytes: Long get() = encoder.sizeBytes + decoder.sizeBytes
}

/**
 * One downloadable voice from the catalog.
 *
 * [key] is the catalog key and the installed file stem: `<key>.onnx` /
 * `<key>.onnx.json` in the voices directory, matching [FileVoiceStore]'s
 * naming. URLs are absolute; sizes and MD5 digests come from the catalog
 * (null when the catalog omits them).
 *
 * The license / training-data / variant fields are catalog enrichment:
 * optional, and absent on entries written before
 * they were added - parsing and behaviour are unchanged for those.
 */
data class VoiceCatalogEntry(
    val key: String,
    val displayName: String,
    val languageCode: String,
    val languageEnglish: String,
    val languageNative: String,
    val countryEnglish: String,
    val quality: String,
    val numSpeakers: Int,
    val onnxUrl: String,
    val configUrl: String?,
    val onnxSizeBytes: Long,
    val onnxMd5: String?,
    val configSizeBytes: Long,
    val configMd5: String?,
    /** Headline license (most restrictive of model vs training data). */
    val license: String? = null,
    /** License of the model itself, when the catalog separates it. */
    val modelLicense: String? = null,
    val trainingData: TrainingData? = null,
    /** The INT8 ("Compact") build, when the catalog offers one. */
    val int8Variant: VoiceVariant? = null,
    /** The split (encoder/decoder) form of the standard model, when offered. */
    val split: VoiceSplit? = null,
    /**
     * True for a synthesized entry standing in for an installed voice
     * the catalog does not list (imported from files, or removed from
     * the catalog after installing): [onnxUrl] is empty and there is
     * no config or sample URL, only the files already on disk. Such
     * rows offer the installed actions (preview, set active, delete)
     * and never download or streamed-sample actions. See
     * [InstalledVoices.withInstalledOnly].
     */
    val isInstalledOnly: Boolean = false
) {
    /** File name under the voices dir, e.g. "en_US-lessac-medium.onnx". */
    val modelFileName: String get() = "$key.onnx"

    /** Config file name under the voices dir, e.g. "en_US-lessac-medium.onnx.json". */
    val configFileName: String get() = "$key.onnx.json"

    /** Encoder part file name under the voices dir, e.g. "en_US-lessac-medium.encoder.onnx". */
    val encoderFileName: String get() = "$key.encoder.onnx"

    /** Decoder part file name under the voices dir, e.g. "en_US-lessac-medium.decoder.onnx". */
    val decoderFileName: String get() = "$key.decoder.onnx"

    /** Combined FP16 download size (0 when the catalog reports no sizes). */
    val totalSizeBytes: Long get() = onnxSizeBytes + configSizeBytes

    /** Canonical catalog language code, e.g. "en_GB" for "en-gb-x-rp". */
    val canonicalLanguageCode: String get() = LanguageCodes.canonical(languageCode)

    /** True when [format] selects the INT8 build for this voice. */
    fun isCompactSelected(format: VoiceFormat): Boolean =
        format == VoiceFormat.COMPACT && int8Variant != null

    /** Model URL a download under [format] fetches. */
    fun effectiveOnnxUrl(format: VoiceFormat): String =
        if (isCompactSelected(format)) int8Variant!!.modelUrl else onnxUrl

    /** Model size a download under [format] fetches. */
    fun effectiveOnnxSizeBytes(format: VoiceFormat): Long =
        if (isCompactSelected(format)) int8Variant!!.sizeBytes else onnxSizeBytes

    /**
     * MD5 to verify the model download against, or null to skip the MD5
     * check: the catalog serves no digest for variants (size check only
     * for INT8).
     */
    fun effectiveOnnxMd5(format: VoiceFormat): String? =
        if (isCompactSelected(format)) null else onnxMd5

    /** Combined download size under [format] (config is shared by both). */
    fun effectiveTotalSizeBytes(format: VoiceFormat): Long =
        effectiveOnnxSizeBytes(format) + configSizeBytes

    /**
     * The split this voice downloads under [format], or null: the
     * catalog's split describes the standard model, so it applies to
     * Standard downloads only. Compact (INT8) voices have no split
     * build and always download and play as a single model file.
     */
    fun streamingSplit(format: VoiceFormat): VoiceSplit? =
        if (format == VoiceFormat.STANDARD) split else null

    /**
     * Combined download size under [format] when [streaming] is on:
     * a voice with a split downloads the encoder + decoder parts
     * instead of the full model, so the parts (plus the shared
     * config) are what counts.
     */
    fun effectiveTotalSizeBytes(format: VoiceFormat, streaming: Boolean): Long {
        val split = if (streaming) streamingSplit(format) else null
        return if (split != null) split.totalSizeBytes + configSizeBytes
        else effectiveTotalSizeBytes(format)
    }

    /**
     * Hosted sample audio for listening before installing:
     * `sample.mp3` in the same catalog directory as the model file.
     * Empty for an installed-only entry, which has no catalog URLs.
     */
    val sampleUrl: String
        get() = if (onnxUrl.isEmpty()) ""
        else onnxUrl.substringBeforeLast("/") + "/sample.mp3"

    /**
     * Community sample (rhasspy piper-samples), used when the hosted
     * sample is missing. Empty for an installed-only entry: its
     * dataset/quality are not catalog coordinates, so no community
     * sample path can be derived for it.
     */
    val fallbackSampleUrl: String
        get() {
            if (isInstalledOnly) return ""
            val code = canonicalLanguageCode
            val family = code.substringBefore("_")
            return "https://rhasspy.github.io/piper-samples/samples/" +
                "$family/$code/$displayName/$quality/speaker_0.mp3"
        }
}
