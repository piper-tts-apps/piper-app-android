package dev.ihorshevchuk.piper.voicedownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Tests for [InstalledVoices]: grouping installed voices by catalog
 * language, and synthesizing list entries for installed voices the
 * catalog does not list.
 */
class InstalledVoicesTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun entry(
        key: String,
        languageCode: String,
        languageEnglish: String = "Spanish",
        countryEnglish: String = "Spain"
    ) = VoiceCatalogEntry(
        key = key,
        displayName = key.substringAfter('-').substringBefore('-'),
        languageCode = languageCode,
        languageEnglish = languageEnglish,
        languageNative = languageEnglish,
        countryEnglish = countryEnglish,
        quality = "medium",
        numSpeakers = 1,
        onnxUrl = "https://example.invalid/$key.onnx",
        configUrl = null,
        onnxSizeBytes = 10,
        onnxMd5 = null,
        configSizeBytes = 0,
        configMd5 = null
    )

    private val catalog = listOf(
        entry("es_ES-uno-medium", "es_ES"),
        entry("es_ES-dos-medium", "es_ES"),
        entry("es_MX-tres-medium", "es_MX", countryEnglish = "Mexico"),
        entry("uk_UA-lada-x_low", "uk_UA", "Ukrainian", "Ukraine")
    )

    // ---- Grouping (installed languages) ----

    @Test
    fun `config bare es groups under catalog es_ES`() {
        // The split case: the downloaded config says "es" while the
        // catalog entry is es_ES, so grouping by config code alone
        // would put this voice in its own "Spanish" group.
        val installed = listOf(
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es")
        )
        val groups = InstalledVoices.groupByLanguage(installed, catalog)
        assertEquals(
            listOf(InstalledLanguageGroup("es_ES", listOf("es_ES-uno-medium"))),
            groups
        )
    }

    @Test
    fun `several bare-es configs merge into the one catalog group`() {
        val installed = listOf(
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es"),
            InstalledVoice("es_ES-dos-medium", configLanguageCode = "es_ES")
        )
        val groups = InstalledVoices.groupByLanguage(installed, catalog)
        assertEquals(1, groups.size)
        assertEquals("es_ES", groups[0].languageCode)
        assertEquals(
            listOf("es_ES-uno-medium", "es_ES-dos-medium"),
            groups[0].voiceNames
        )
    }

    @Test
    fun `catalog language wins over an ambiguous bare config code`() {
        // Both configs say "es"; the catalog separates Spain and
        // Mexico, and the grouping follows the catalog.
        val installed = listOf(
            InstalledVoice("es_MX-tres-medium", configLanguageCode = "es"),
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es")
        )
        val groups = InstalledVoices.groupByLanguage(installed, catalog)
        assertEquals(
            listOf(
                InstalledLanguageGroup("es_ES", listOf("es_ES-uno-medium")),
                InstalledLanguageGroup("es_MX", listOf("es_MX-tres-medium"))
            ),
            groups
        )
    }

    @Test
    fun `import with no catalog entry falls back to canonical config code`() {
        val installed = listOf(
            InstalledVoice("fr_FR-import-medium", configLanguageCode = "fr-fr-x-foo"),
            InstalledVoice("uk-import-medium", configLanguageCode = "uk")
        )
        val groups = InstalledVoices.groupByLanguage(installed, catalog)
        assertEquals(
            listOf(
                InstalledLanguageGroup("fr_FR", listOf("fr_FR-import-medium")),
                InstalledLanguageGroup("uk", listOf("uk-import-medium"))
            ),
            groups
        )
    }

    @Test
    fun `no config code falls back to the name language prefix`() {
        val installed = listOf(InstalledVoice("de_DE-import-medium"))
        val groups = InstalledVoices.groupByLanguage(installed, catalog)
        assertEquals(
            listOf(InstalledLanguageGroup("de_DE", listOf("de_DE-import-medium"))),
            groups
        )
    }

    @Test
    fun `grouping before the catalog loads uses config, then regroups`() {
        val installed = listOf(
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es")
        )
        // Catalog not loaded yet: the only code available is the
        // config's, as before.
        assertEquals(
            listOf("es"),
            InstalledVoices.groupByLanguage(installed, emptyList())
                .map { it.languageCode }
        )
        // Once the catalog arrives the same voice regroups under
        // the catalog language.
        assertEquals(
            listOf("es_ES"),
            InstalledVoices.groupByLanguage(installed, catalog)
                .map { it.languageCode }
        )
    }

    @Test
    fun `group ordering is stable by code, names keep input order`() {
        val installed = listOf(
            InstalledVoice("uk_UA-lada-x_low", configLanguageCode = "uk"),
            InstalledVoice("es_ES-dos-medium", configLanguageCode = "es"),
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es")
        )
        val groups = InstalledVoices.groupByLanguage(installed, catalog)
        assertEquals(listOf("es_ES", "uk_UA"), groups.map { it.languageCode })
        assertEquals(
            listOf("es_ES-dos-medium", "es_ES-uno-medium"),
            groups[0].voiceNames
        )
    }

    // ---- Installed-only list entries ----

    @Test
    fun `installed-only voice appears in its language list`() {
        val installed = listOf(
            InstalledVoice("uk_UA-mysky-medium", configLanguageCode = "uk_UA")
        )
        val merged = InstalledVoices.withInstalledOnly(catalog, installed)
        val uk = VoiceListFilter.voicesForLanguage(merged, "uk_UA")
        assertEquals(
            listOf("uk_UA-lada-x_low", "uk_UA-mysky-medium"),
            uk.map { it.key }
        )
        assertTrue(uk[1].isInstalledOnly)
    }

    @Test
    fun `bare config code resolves into the catalog language list`() {
        // Config says "uk", the catalog only carries uk_UA: the
        // installed group opens the uk_UA list, and the voice is in
        // that list, not stranded under a bare "uk".
        val installed = listOf(
            InstalledVoice("uk_UA-import-medium", configLanguageCode = "uk")
        )
        val merged = InstalledVoices.withInstalledOnly(catalog, installed)
        val uk = VoiceListFilter.voicesForLanguage(merged, "uk_UA")
        assertEquals(
            listOf("uk_UA-lada-x_low", "uk_UA-import-medium"),
            uk.map { it.key }
        )
    }

    @Test
    fun `ambiguous bare config code keeps its own language list`() {
        // Config says "es" and the catalog carries both es_ES and
        // es_MX, so there is no single catalog language to resolve
        // to: the voice lists under "es", where its group opens.
        val installed = listOf(
            InstalledVoice("es_ES-mi_voz-medium", configLanguageCode = "es")
        )
        val merged = InstalledVoices.withInstalledOnly(catalog, installed)
        assertEquals(
            listOf("es_ES-mi_voz-medium"),
            VoiceListFilter.voicesForLanguage(merged, "es").map { it.key }
        )
        assertEquals(
            listOf("es_ES-uno-medium", "es_ES-dos-medium"),
            VoiceListFilter.voicesForLanguage(merged, "es_ES").map { it.key }
        )
    }

    @Test
    fun `region the catalog does not carry resolves to its only language`() {
        val spainOnly = catalog.filter { it.languageCode != "es_MX" }
        val installed = listOf(
            InstalledVoice("es_MX-import-medium", configLanguageCode = "es_MX")
        )
        val merged = InstalledVoices.withInstalledOnly(spainOnly, installed)
        assertEquals(
            listOf("es_ES-uno-medium", "es_ES-dos-medium", "es_MX-import-medium"),
            VoiceListFilter.voicesForLanguage(merged, "es_ES").map { it.key }
        )
    }

    @Test
    fun `installed catalog voice does not duplicate`() {
        val installed = listOf(
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es"),
            InstalledVoice("uk_UA-lada-x_low", configLanguageCode = "uk")
        )
        val merged = InstalledVoices.withInstalledOnly(catalog, installed)
        assertEquals(catalog.map { it.key }, merged.map { it.key })
        assertTrue(merged.none { it.isInstalledOnly })
    }

    @Test
    fun `merge ordering keeps catalog order, installed-only sorted after`() {
        val installed = listOf(
            InstalledVoice("uk_UA-zeta-medium", configLanguageCode = "uk_UA"),
            InstalledVoice("es_ES-alfa-medium", configLanguageCode = "es_ES"),
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es")
        )
        val merged = InstalledVoices.withInstalledOnly(catalog, installed)
        assertEquals(
            catalog.map { it.key } +
                listOf("es_ES-alfa-medium", "uk_UA-zeta-medium"),
            merged.map { it.key }
        )
    }

    @Test
    fun `synthesized entry has no catalog URLs and carries local facts`() {
        val installed = listOf(
            InstalledVoice(
                "es_ES-mi_voz-medium",
                configLanguageCode = "es_ES",
                dataset = "mi_voz",
                quality = "medium",
                sizeBytes = 12345
            )
        )
        val entry = InstalledVoices.withInstalledOnly(catalog, installed).last()
        assertTrue(entry.isInstalledOnly)
        assertEquals("", entry.onnxUrl)
        assertNull(entry.configUrl)
        assertEquals("", entry.sampleUrl)
        assertEquals("", entry.fallbackSampleUrl)
        assertNull(entry.int8Variant)
        assertNull(entry.split)
        assertEquals("mi_voz", entry.displayName)
        assertEquals("medium", entry.quality)
        assertEquals(12345L, entry.totalSizeBytes)
        assertEquals("Spanish", entry.languageEnglish)
        assertEquals("Spain", entry.countryEnglish)
        assertEquals("es_ES", entry.canonicalLanguageCode)
    }

    @Test
    fun `synthesized entry derives dataset and quality from the name`() {
        val installed = listOf(
            InstalledVoice("uk_UA-mysky-x_low", configLanguageCode = "uk")
        )
        val entry = InstalledVoices.withInstalledOnly(catalog, installed).last()
        assertEquals("mysky", entry.displayName)
        assertEquals("x_low", entry.quality)
        assertEquals("Ukrainian", entry.languageEnglish)
        assertEquals("Ukraine", entry.countryEnglish)
    }

    @Test
    fun `installed-only voice is searchable and filters as installed`() {
        val installed = listOf(
            InstalledVoice(
                "uk_UA-mysky-medium",
                configLanguageCode = "uk",
                dataset = "mysky"
            )
        )
        val merged = InstalledVoices.withInstalledOnly(catalog, installed)
        val installedKeys = setOf("uk_UA-mysky-medium")
        assertEquals(
            listOf("uk_UA-mysky-medium"),
            VoiceListFilter.search(merged, "mysky").map { it.key }
        )
        assertEquals(
            listOf("uk_UA-lada-x_low", "uk_UA-mysky-medium"),
            VoiceListFilter.search(merged, "ukrainian").map { it.key }.sorted()
        )
        assertEquals(
            listOf("uk_UA-mysky-medium"),
            VoiceListFilter.filter(
                merged, installedKeys, VoiceFilterMode.INSTALLED, ""
            ).map { it.key }
        )
        assertFalse(
            VoiceListFilter.filter(
                merged, installedKeys, VoiceFilterMode.AVAILABLE, ""
            ).any { it.key == "uk_UA-mysky-medium" }
        )
    }

    @Test
    fun `with no catalog every installed voice is installed-only`() {
        // Catalog load failed: installed voices still list, under
        // their canonical config codes.
        val installed = listOf(
            InstalledVoice("es_ES-uno-medium", configLanguageCode = "es"),
            InstalledVoice("uk_UA-lada-x_low", configLanguageCode = "uk_UA")
        )
        val merged = InstalledVoices.withInstalledOnly(emptyList(), installed)
        assertEquals(
            listOf("es_ES-uno-medium", "uk_UA-lada-x_low"),
            merged.map { it.key }
        )
        assertTrue(merged.all { it.isInstalledOnly })
        assertEquals(
            listOf("es", "uk_UA"),
            merged.map { it.canonicalLanguageCode }
        )
    }

    // ---- Config reading ----

    @Test
    fun `fromFiles reads language dataset and quality`() {
        val config = File(temp.root, "es_ES-uno-medium.onnx.json")
        config.writeText(
            """
            {
              "dataset": "uno",
              "language": {"code": "es", "family": "es"},
              "audio": {"quality": "medium", "sample_rate": 22050}
            }
            """.trimIndent()
        )
        val voice = InstalledVoices.fromFiles("es_ES-uno-medium", config, 42)
        assertEquals("es", voice.configLanguageCode)
        assertEquals("uno", voice.dataset)
        assertEquals("medium", voice.quality)
        assertEquals(42L, voice.sizeBytes)
    }

    @Test
    fun `fromFiles keeps language code from a partial config`() {
        // No audio section: the detail screen rejects this config,
        // but grouping still gets its language code.
        val config = File(temp.root, "partial.onnx.json")
        config.writeText("""{"language": {"code": "uk"}}""")
        val voice = InstalledVoices.fromFiles("uk_UA-partial-medium", config)
        assertEquals("uk", voice.configLanguageCode)
        assertNull(voice.dataset)
        assertNull(voice.quality)
    }

    @Test
    fun `fromFiles tolerates missing and malformed configs`() {
        assertNull(
            InstalledVoices.fromFiles("en_US-x-medium", null).configLanguageCode
        )
        assertNull(
            InstalledVoices.fromFiles(
                "en_US-x-medium", File(temp.root, "nope.onnx.json")
            ).configLanguageCode
        )
        val bad = File(temp.root, "bad.onnx.json")
        bad.writeText("not json")
        val voice = InstalledVoices.fromFiles("en_US-x-medium", bad, 7)
        assertNull(voice.configLanguageCode)
        assertEquals(7L, voice.sizeBytes)
    }
}
