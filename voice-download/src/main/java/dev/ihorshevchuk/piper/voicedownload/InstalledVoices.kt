package dev.ihorshevchuk.piper.voicedownload

import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * One installed voice as plain data: its file-stem [name] (which is
 * also the catalog key for a downloaded voice) plus the fields read
 * from its config file, when it has a readable one. [sizeBytes] is
 * the on-disk size of the voice files, 0 when not measured.
 */
data class InstalledVoice(
    val name: String,
    /** `language.code` from the config, e.g. "es" or "en-gb-x-rp". */
    val configLanguageCode: String? = null,
    /** `dataset` from the config, e.g. "lessac". */
    val dataset: String? = null,
    /** `audio.quality` from the config, e.g. "medium". */
    val quality: String? = null,
    val sizeBytes: Long = 0
)

/** Installed voices of one canonical language code, names in input order. */
data class InstalledLanguageGroup(
    val languageCode: String,
    val voiceNames: List<String>
)

/**
 * How installed voices map onto catalog languages.
 *
 * A downloaded voice's config does not always carry the catalog's
 * language code: the config may say a bare "es" where the catalog
 * entry is es_ES, so grouping installed voices by config code splits
 * one language into two groups ("Spanish" next to "Spanish
 * (Spain)"). The installed name is the catalog key, so the catalog
 * entry - when there is one - decides the language; the config code
 * is only the fallback for voices the catalog does not list
 * (imported from files, or removed from the catalog).
 *
 * The same fallback drives the per-language voice list: an
 * installed voice with no catalog entry gets a synthesized
 * installed-only entry (see [VoiceCatalogEntry.isInstalledOnly]) so
 * it appears in the list its language group opens, instead of
 * counting towards the group but being absent from the list.
 *
 * Pure JVM - unit-testable, no Android dependencies. Callers pass
 * the catalog they have: with an empty catalog (not loaded yet)
 * grouping falls back to config codes, and regroups once the
 * catalog arrives.
 */
object InstalledVoices {

    private val QUALITIES = setOf("x_low", "low", "medium", "high")

    /**
     * Reads the config fields grouping and listing need. Lenient on
     * purpose: a config missing sections the voice detail screen
     * requires still contributes its language code here, and a
     * missing or malformed config yields a name-only voice.
     */
    fun fromFiles(
        name: String,
        configFile: File?,
        sizeBytes: Long = 0
    ): InstalledVoice {
        if (configFile == null || !configFile.isFile) {
            return InstalledVoice(name, sizeBytes = sizeBytes)
        }
        return try {
            val root = JSONObject(configFile.readText())
            InstalledVoice(
                name = name,
                configLanguageCode = root.optJSONObject("language")
                    ?.optString("code", "")?.ifEmpty { null },
                dataset = root.optString("dataset", "").ifEmpty { null },
                quality = root.optJSONObject("audio")
                    ?.optString("quality", "")?.ifEmpty { null },
                sizeBytes = sizeBytes
            )
        } catch (_: Exception) {
            InstalledVoice(name, sizeBytes = sizeBytes)
        }
    }

    /**
     * The canonical language code [voice] groups under: its catalog
     * entry's code when the catalog lists it, else its config code
     * canonicalized, else the language prefix of its name.
     */
    fun languageCodeFor(
        voice: InstalledVoice,
        catalog: List<VoiceCatalogEntry>
    ): String {
        val entry = catalog.firstOrNull { it.key == voice.name }
        if (entry != null) return entry.canonicalLanguageCode
        return LanguageCodes.canonical(rawLanguageCode(voice))
    }

    /**
     * Installed voices grouped by [languageCodeFor]. Groups are
     * sorted by language code; voice names keep their input order
     * within a group (the voice store lists them name-sorted).
     * Callers that display language names re-sort by those.
     */
    fun groupByLanguage(
        installed: List<InstalledVoice>,
        catalog: List<VoiceCatalogEntry>
    ): List<InstalledLanguageGroup> {
        val catalogByKey = catalog.associateBy { it.key }
        val byCode = LinkedHashMap<String, MutableList<String>>()
        for (voice in installed) {
            val code = catalogByKey[voice.name]?.canonicalLanguageCode
                ?: LanguageCodes.canonical(rawLanguageCode(voice))
            byCode.getOrPut(code) { mutableListOf() }.add(voice.name)
        }
        return byCode.entries
            .map { InstalledLanguageGroup(it.key, it.value.toList()) }
            .sortedBy { it.languageCode }
    }

    /**
     * [catalog] plus a synthesized installed-only entry for every
     * installed voice the catalog does not list, so per-language
     * lists, browse filtering and search cover those voices too.
     * Catalog entries keep their order and are never duplicated;
     * synthesized entries follow, sorted by voice name.
     *
     * A synthesized entry's language code is the voice's config code
     * resolved against the catalog's languages
     * ([LanguageCodes.resolve]) - the same resolution the installed
     * language group applies when it opens the per-language list, so
     * the voice lands in the list its group opens even when the
     * config code is bare ("uk" with only uk_UA in the catalog) or
     * names a region the catalog does not carry.
     */
    fun withInstalledOnly(
        catalog: List<VoiceCatalogEntry>,
        installed: List<InstalledVoice>
    ): List<VoiceCatalogEntry> {
        val catalogKeys = catalog.map { it.key }.toSet()
        val catalogCodes = catalog.map { it.canonicalLanguageCode }.toSet()
        val extra = installed
            .filter { it.name !in catalogKeys }
            .distinctBy { it.name }
            .sortedBy { it.name }
            .map { synthesize(it, catalogCodes) }
        return catalog + extra
    }

    /** Config language code, or the name's language prefix without one. */
    private fun rawLanguageCode(voice: InstalledVoice): String =
        voice.configLanguageCode?.takeIf { it.isNotEmpty() }
            ?: voice.name.substringBefore('-')

    private fun synthesize(
        voice: InstalledVoice,
        catalogCodes: Set<String>
    ): VoiceCatalogEntry {
        val code = LanguageCodes.resolve(rawLanguageCode(voice), catalogCodes)
        val family = LanguageCodes.family(code)
        val region = code.substringAfter('_', "")
        val (nameDataset, nameQuality) = nameParts(voice.name)
        return VoiceCatalogEntry(
            key = voice.name,
            displayName = voice.dataset?.takeIf { it.isNotEmpty() }
                ?: nameDataset
                ?: voice.name,
            languageCode = code,
            languageEnglish = Locale(family)
                .getDisplayLanguage(Locale.ENGLISH).ifEmpty { family },
            languageNative = Locale(family)
                .getDisplayLanguage(Locale(family)),
            countryEnglish = if (region.isEmpty()) ""
            else Locale("", region).getDisplayCountry(Locale.ENGLISH),
            quality = voice.quality?.takeIf { it.isNotEmpty() }
                ?: nameQuality
                ?: "",
            numSpeakers = 1,
            // No catalog URLs: download and streamed-sample actions
            // are guarded off for installed-only entries.
            onnxUrl = "",
            configUrl = null,
            onnxSizeBytes = voice.sizeBytes,
            onnxMd5 = null,
            configSizeBytes = 0,
            configMd5 = null,
            isInstalledOnly = true
        )
    }

    /**
     * Dataset and quality from a `<language>-<dataset>-<quality>`
     * voice name, for configs that do not carry them. Either part is
     * null when the name does not have that shape.
     */
    private fun nameParts(name: String): Pair<String?, String?> {
        val parts = name.split('-').filter { it.isNotEmpty() }
        if (parts.size < 2) return null to null
        val last = parts.last()
        return if (parts.size >= 3 && last in QUALITIES) {
            parts.subList(1, parts.size - 1).joinToString("-") to last
        } else {
            parts.drop(1).joinToString("-") to null
        }
    }
}
