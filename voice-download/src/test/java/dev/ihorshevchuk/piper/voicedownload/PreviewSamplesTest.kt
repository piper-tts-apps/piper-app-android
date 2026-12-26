package dev.ihorshevchuk.piper.voicedownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * The preview line must come from the bundled Samples.json, looked
 * up by full locale code.
 */
class PreviewSamplesTest {

    @Test
    fun `exact locale code wins`() {
        val samples = mapOf("en_US" to "Hello.", "en_GB" to "Howdy.")
        assertEquals(
            "Hello.",
            PreviewSamples.sampleTextFor(samples, Locale("en", "US"), "default")
        )
    }

    @Test
    fun `missing code falls back to default`() {
        assertEquals(
            "default",
            PreviewSamples.sampleTextFor(emptyMap(), Locale("en", "US"), "default")
        )
    }

    @Test
    fun `no language-family fallback`() {
        val samples = mapOf("en_US" to "Hello.")
        assertEquals(
            "default",
            PreviewSamples.sampleTextFor(samples, Locale("en", "AU"), "default")
        )
    }

    @Test
    fun `parses samples json`() {
        val parsed = PreviewSamples.parseSamplesJson(
            """{"en_US":"Hello.","uk_UA":"Привіт."}"""
        )
        assertEquals(mapOf("en_US" to "Hello.", "uk_UA" to "Привіт."), parsed)
    }

    @Test
    fun `malformed json yields empty map`() {
        assertEquals(emptyMap<String, String>(), PreviewSamples.parseSamplesJson("not json"))
    }

    @Test
    fun `legacy language codes map to current sample keys`() {
        // Older Android versions report Hebrew/Indonesian/Yiddish with
        // the legacy codes; the bundled keys use the current ones.
        assertEquals("he_IL", PreviewSamples.sampleKey("iw", "IL"))
        assertEquals("id_ID", PreviewSamples.sampleKey("in", "ID"))
        assertEquals("yi", PreviewSamples.sampleKey("ji", ""))
        assertEquals("uk_UA", PreviewSamples.sampleKey("uk", "UA"))
        assertEquals("de", PreviewSamples.sampleKey("de", ""))
    }

    @Test
    fun `bundled samples cover every expected locale`() {
        val parsed = PreviewSamples.parseSamplesJson(bundledSamplesJson())
        assertEquals(EXPECTED_LOCALES.toSet(), parsed.keys)
        for (code in EXPECTED_LOCALES) {
            val parts = code.split('_')
            val locale = if (parts.size >= 2) Locale(parts[0], parts[1]) else Locale(parts[0])
            val text = PreviewSamples.sampleTextFor(parsed, locale, "default")
            assertNotEquals("no sample resolves for $code", "default", text)
            assertTrue("blank sample for $code", text.isNotBlank())
        }
    }

    /** The bundled asset, read from the module (Gradle) or repo root (IDE). */
    private fun bundledSamplesJson(): String {
        val candidates = listOf(
            File("src/main/assets/samples.json"),
            File("voice-download/src/main/assets/samples.json")
        )
        val file = candidates.firstOrNull { it.isFile }
        assertTrue(
            "samples.json not found from ${System.getProperty("user.dir")}: $candidates",
            file != null
        )
        return file!!.readText()
    }

    @Test
    fun `default source serves the quantized catalog`() {
        assertTrue(
            VoiceCatalogSource.DEFAULT.catalogUrl
                .contains("IhorShevchuk/piper1-voices-fp16-quantized")
        )
        assertTrue(
            VoiceCatalogSource.DEFAULT.filesBaseUrl
                .contains("IhorShevchuk/piper1-voices-fp16-quantized")
        )
    }

    private companion object {
        /**
         * Every locale the bundled samples.json must cover. Adding or
         * dropping a sample means updating this list in the same change.
         */
        val EXPECTED_LOCALES = listOf(
            "ar_JO", "bg_BG", "bn_BD", "ca_ES", "cs_CZ", "cy_GB",
            "da_DK", "de", "el_GR", "en_GB", "es_ES", "et_EE",
            "eu_ES", "fa_IR", "fi_FI", "fr_FR", "gu_IN", "he_IL",
            "hi_IN", "hu_HU", "hy_AM", "id_ID", "is_IS", "it_IT",
            "ja_JA", "ka_GE", "kk_KZ", "ko_KR", "ku_TR", "lb_LU",
            "lt_LT", "lv_LV", "ml_IN", "mr_IN", "ne_NP", "nl_BE",
            "nl_NL", "no_NO", "pl_PL", "pt_BR", "pt_PT", "ro_RO",
            "ru_RU", "sk_SK", "sl_SI", "sq_AL", "sr_RS", "sv_SE",
            "sw_CD", "te_IN", "th_TH", "tl_PH", "tr_TR", "uk_UA",
            "ur_PK", "vi_VN", "zh_CN"
        )
    }
}
