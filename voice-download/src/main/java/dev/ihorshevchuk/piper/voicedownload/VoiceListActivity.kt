package dev.ihorshevchuk.piper.voicedownload

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.ihorshevchuk.piper.engine.PiperCreateOptions
import dev.ihorshevchuk.piper.engine.PiperEngine
import dev.ihorshevchuk.piper.player.PiperPlayer
import dev.ihorshevchuk.piper.tts.EspeakDataInstaller
import dev.ihorshevchuk.piper.tts.FileVoiceStore
import dev.ihorshevchuk.piper.tts.VoiceListContract
import dev.ihorshevchuk.piper.tts.VoicePrefs
import java.io.File
import java.util.Locale

/**
 * Voice list screen, in two modes:
 *
 * - Language mode (launched with [EXTRA_LANGUAGE_CODE] from the unified
 *   main screen): the voices of ONE canonical language - the
 *   "not fully tested" warning ABOVE the voices and the "large files"
 *   warning BELOW, "No voices
 *   available" when the language has none. The same screen serves the
 *   "Installed languages" rows and the "All Languages" rows.
 * - Browse mode (no extra; launched from the TTS engine settings via
 *   [VoiceListContract.ACTION_MANAGE_VOICES], as before): installed /
 *   available / all filter + search over the whole catalog.
 *
 * Installed voices the catalog does not list (imported from files, or
 * removed from the catalog) appear as installed-only rows in both
 * modes - see [InstalledVoices.withInstalledOnly] - with the
 * installed actions (preview, set active, delete, detail on tap) and
 * no download or streamed-sample action, since they have no catalog
 * URLs. They also list when the catalog fails to load, so an
 * imported voice stays reachable offline; the load error still
 * shows in the status line.
 *
 * Rows: download with a circular progress
 * ring that IS the cancel control (tap it to cancel), delete,
 * set-active, preview (installed voices synthesize the sample locally),
 * and Play sample on not-installed rows, which streams the hosted
 * sample.mp3 (community sample as fallback) so a voice can
 * be heard before installing. A not-installed row's tap does nothing,
 * while an installed row's tap opens the voice detail in `:app` through
 * [VoiceListContract.ACTION_VOICE_DETAIL]), and a license line when
 * the catalog provides one. Row sizes follow the Voice format
 * setting, read when the list binds.
 *
 * Accessibility: the status line is a polite live region; every button
 * names its voice in its content description; download progress exposes
 * "Downloading <voice>, <n> percent" on focus; terminal states (done,
 * failed, deleted, active changed, preview errors) are announced.
 *
 * Plain Views, no Compose - matching the rest of the app.
 */
class VoiceListActivity : Activity() {

    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var warningTopView: TextView
    private lateinit var warningBottomView: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: VoiceListAdapter

    private lateinit var manager: VoiceDownloadManager
    private lateinit var prefs: VoicePrefs
    private lateinit var voicesDir: File
    private val player = PiperPlayer()

    /** Canonical language code in language mode; null in browse mode. */
    private var languageCode: String? = null
    private var allEntries: List<VoiceCatalogEntry> = emptyList()
    private var installedVoices: List<InstalledVoice> = emptyList()
    private var installedKeys: Set<String> = emptySet()
    /** True once a catalog load has finished, successfully or not. */
    private var catalogLoadFinished = false
    private var filterMode: VoiceFilterMode = VoiceFilterMode.ALL
    private var query: String = ""
    private val rowState = mutableMapOf<String, RowOverlay>()

    @Volatile
    private var previewEngine: PiperEngine? = null
    private var previewThread: Thread? = null

    // Streamed sample playback for not-installed voices.
    private var samplePlayer: MediaPlayer? = null
    private var sampleKey: String? = null
    private var sampleState: RowSampleState = RowSampleState.IDLE
    private var sampleFallbackTried: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        languageCode = intent.getStringExtra(EXTRA_LANGUAGE_CODE)
            ?.let { LanguageCodes.canonical(it) }

        voicesDir = File(filesDir, FileVoiceStore.VOICES_DIR_NAME).apply { mkdirs() }
        prefs = VoicePrefs(this)
        manager = VoiceDownloadManager(this)

        buildLayout()
        setContentView(root)
        loadCatalog(forceRefresh = false)
    }

    override fun onResume() {
        super.onResume()
        // Returning from Settings (or a detail screen) can change the
        // Voice format and the installed set: rebind so sizes and row
        // states follow. Also after a failed catalog load, when the
        // list holds installed-only rows only.
        if (::adapter.isInitialized && catalogLoadFinished) {
            refreshInstalled()
            applyFilter()
        }
    }

    override fun onDestroy() {
        stopSample()
        stopPreview()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Layout
    // ------------------------------------------------------------------

    private fun buildLayout() {
        val pad = dp(16)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = languageCode?.let { languageTitle(it) }
                ?: getString(R.string.voice_list_title)
            textSize = 20f
        }
        this.title = title.text
        statusView = TextView(this).apply {
            textSize = 14f
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        warningTopView = warningView(R.string.warning_not_tested_voices)
        warningBottomView = warningView(R.string.warning_big_voice_files)

        adapter = VoiceListAdapter(
            onDownload = ::startDownload,
            onCancel = ::cancelDownload,
            onRetry = ::startDownload,
            onDelete = ::confirmDelete,
            onPreview = ::preview,
            onSetActive = ::setActive,
            onSampleClick = ::toggleSample,
            onRowClick = ::openRow
        )
        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@VoiceListActivity)
            adapter = this@VoiceListActivity.adapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        emptyView = TextView(this).apply {
            text = getString(
                if (languageCode != null) R.string.no_voices_available
                else R.string.voice_list_empty
            )
            textSize = 16f
            visibility = View.GONE
        }

        root.addView(title)
        root.addView(statusView)
        if (languageCode == null) {
            root.addView(filterRow())
            root.addView(searchField())
        }
        root.addView(warningTopView)
        root.addView(recycler)
        root.addView(warningBottomView)
        root.addView(emptyView)
    }

    private fun warningView(textRes: Int): TextView = TextView(this).apply {
        text = getString(textRes)
        textSize = 14f
        setPadding(0, dp(8), 0, dp(8))
        visibility = View.GONE
    }

    private fun filterRow(): RadioGroup {
        val filters = RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val allId = View.generateViewId()
        val installedId = View.generateViewId()
        val availableId = View.generateViewId()
        filters.addView(filterButton(allId, R.string.voice_filter_all))
        filters.addView(filterButton(installedId, R.string.voice_filter_installed))
        filters.addView(filterButton(availableId, R.string.voice_filter_available))
        filters.check(allId)
        filters.setOnCheckedChangeListener { _, checkedId ->
            filterMode = when (checkedId) {
                installedId -> VoiceFilterMode.INSTALLED
                availableId -> VoiceFilterMode.AVAILABLE
                else -> VoiceFilterMode.ALL
            }
            applyFilter()
        }
        return filters
    }

    private fun searchField(): EditText = EditText(this).apply {
        hint = getString(R.string.voice_search_hint)
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                applyFilter()
            }
        })
    }

    private fun filterButton(id: Int, textRes: Int): RadioButton =
        RadioButton(this).apply {
            this.id = id
            text = getString(textRes)
        }

    private fun languageTitle(code: String): String {
        val family = LanguageCodes.family(code)
        val region = code.substringAfter('_', "")
        val locale = if (region.isNotEmpty()) Locale(family, region) else Locale(family)
        return locale.getDisplayName(Locale.getDefault()).ifEmpty { code }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------
    // Catalog + filtering
    // ------------------------------------------------------------------

    private fun loadCatalog(forceRefresh: Boolean) {
        statusView.text = getString(R.string.voice_list_loading_catalog)
        Thread {
            try {
                val entries = manager.fetchCatalog(forceRefresh)
                runOnUiThread {
                    allEntries = entries
                    catalogLoadFinished = true
                    refreshInstalled()
                    applyFilter()
                }
            } catch (e: Exception) {
                Log.w(TAG, "catalog load failed", e)
                runOnUiThread {
                    // Installed voices still list (as installed-only
                    // rows) so they stay previewable and deletable
                    // without a catalog; the error goes in the status
                    // line after applyFilter, which would overwrite it.
                    catalogLoadFinished = true
                    refreshInstalled()
                    applyFilter()
                    val msg = getString(
                        R.string.voice_list_catalog_error, e.message ?: "?"
                    )
                    statusView.text = msg
                    root.announceForAccessibility(msg)
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Re-reads the installed set: keys for row state, plus the
     * config fields and on-disk sizes installed-only rows are built
     * from.
     */
    private fun refreshInstalled() {
        val infos = try {
            FileVoiceStore(voicesDir).listVoices()
        } catch (e: Exception) {
            Log.w(TAG, "listing installed voices failed", e)
            emptyList()
        }
        installedVoices = infos.map { info ->
            InstalledVoices.fromFiles(
                info.name, info.configFile, installedSizeBytes(info.name)
            )
        }
        installedKeys = installedVoices.map { it.name }.toSet()
    }

    /** On-disk size of every file form a voice can take. */
    private fun installedSizeBytes(name: String): Long =
        listOf(
            File(voicesDir, "$name.onnx"),
            File(voicesDir, "$name.onnx.json"),
            File(voicesDir, FileVoiceStore.encoderFileName(name)),
            File(voicesDir, FileVoiceStore.decoderFileName(name))
        ).sumOf { if (it.isFile) it.length() else 0L }

    private fun applyFilter() {
        val code = languageCode
        // Catalog entries plus installed-only rows for installed
        // voices the catalog does not list, so the per-language list
        // contains every voice its installed-language group counted.
        val entries = InstalledVoices.withInstalledOnly(allEntries, installedVoices)
        val filtered = if (code != null) {
            VoiceListFilter.voicesForLanguage(entries, code)
        } else {
            VoiceListFilter.filter(entries, installedKeys, filterMode, query)
        }
        val active = prefs.activeVoiceName
        // Sizes follow the Voice format setting (read at bind time, so a
        // change in Settings shows as soon as the user returns here).
        val format = VoiceFormatStore(this).current
        val streaming = StreamingVoicesStore(this).enabled
        adapter.submitList(filtered.map { entry ->
            val overlay = rowState[entry.key]
            VoiceRow(
                entry = entry,
                isInstalled = entry.key in installedKeys,
                isActive = entry.key == active,
                displaySizeBytes = entry.effectiveTotalSizeBytes(format, streaming),
                downloadState = overlay?.state ?: RowDownloadState.IDLE,
                progressPercent = overlay?.percent ?: 0,
                errorMessage = overlay?.error,
                sampleState = if (entry.key == sampleKey) sampleState
                    else RowSampleState.IDLE
            )
        })
        val empty = filtered.isEmpty() && catalogLoadFinished
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        recycler.visibility = if (empty) View.GONE else View.VISIBLE
        // Language mode: warnings frame the voices; with no voices
        // the screen shows just the empty text.
        val warnings = if (code != null && filtered.isNotEmpty()) View.VISIBLE else View.GONE
        warningTopView.visibility = warnings
        warningBottomView.visibility = warnings
        statusView.text = if (code != null) {
            ""
        } else {
            getString(
                R.string.voice_list_status,
                allEntries.size,
                allEntries.map { it.languageEnglish }.distinct().size,
                installedKeys.size
            )
        }
    }

    /** Installed rows open the voice detail; other rows are action-only. */
    private fun openRow(entry: VoiceCatalogEntry) {
        if (entry.key !in installedKeys) return
        try {
            startActivity(
                Intent(VoiceListContract.ACTION_VOICE_DETAIL)
                    .putExtra(VoiceListContract.EXTRA_VOICE_NAME, entry.key)
            )
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "voice detail screen not available", e)
        }
    }

    // ------------------------------------------------------------------
    // Downloads
    // ------------------------------------------------------------------

    private val downloadListener = object : VoiceDownloadManager.Listener {
        private val lastPercent = mutableMapOf<String, Int>()

        override fun onProgress(entry: VoiceCatalogEntry, bytesDownloaded: Long, totalBytes: Long) {
            val pct = DownloadProgress.percent(bytesDownloaded, totalBytes)
            if (lastPercent[entry.key] == pct) return
            lastPercent[entry.key] = pct
            rowState[entry.key] = RowOverlay(RowDownloadState.DOWNLOADING, pct, null)
            adapter.updateRow(entry.key) {
                it.copy(downloadState = RowDownloadState.DOWNLOADING, progressPercent = pct)
            }
        }

        override fun onComplete(entry: VoiceCatalogEntry) {
            lastPercent.remove(entry.key)
            rowState.remove(entry.key)
            refreshInstalled()
            if (prefs.activeVoiceName == null) {
                prefs.activeVoiceName = entry.key
            }
            applyFilter()
            root.announceForAccessibility(
                getString(R.string.voice_download_done_announcement, entry.displayName)
            )
        }

        override fun onError(entry: VoiceCatalogEntry, message: String) {
            lastPercent.remove(entry.key)
            rowState[entry.key] = RowOverlay(RowDownloadState.FAILED, 0, message)
            applyFilter()
            root.announceForAccessibility(
                getString(
                    R.string.voice_download_error_announcement,
                    entry.displayName, message
                )
            )
        }
    }

    private fun startDownload(entry: VoiceCatalogEntry) {
        // Installed-only rows have no catalog URLs to download from;
        // the adapter offers them no download action, this is the
        // belt to that braces.
        if (entry.isInstalledOnly) return
        rowState[entry.key] = RowOverlay(RowDownloadState.DOWNLOADING, 0, null)
        applyFilter()
        if (!manager.download(entry, downloadListener)) {
            // Already installed or already downloading; re-sync the row.
            rowState.remove(entry.key)
            applyFilter()
        }
    }

    private fun cancelDownload(entry: VoiceCatalogEntry) {
        manager.cancel(entry.key)
        rowState.remove(entry.key)
        applyFilter()
    }

    private fun confirmDelete(entry: VoiceCatalogEntry) {
        AlertDialog.Builder(this)
            .setTitle(R.string.voice_delete_title)
            .setMessage(getString(R.string.voice_delete_message, entry.displayName))
            .setPositiveButton(R.string.voice_delete_confirm) { _, _ -> deleteVoice(entry) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteVoice(entry: VoiceCatalogEntry) {
        Thread {
            val ok = manager.delete(entry.key)
            runOnUiThread {
                if (!ok) return@runOnUiThread
                refreshInstalled()
                rowState.remove(entry.key)
                applyFilter()
                root.announceForAccessibility(
                    getString(R.string.voice_deleted_announcement, entry.displayName)
                )
            }
        }.apply { isDaemon = true; start() }
    }

    private fun setActive(entry: VoiceCatalogEntry) {
        prefs.activeVoiceName = entry.key
        applyFilter()
        root.announceForAccessibility(
            getString(R.string.voice_set_active_announcement, entry.displayName)
        )
    }

    // ------------------------------------------------------------------
    // Streamed samples for not-installed voices
    // ------------------------------------------------------------------

    /** Play sample toggles: tapping the playing row's Stop ends it. */
    private fun toggleSample(entry: VoiceCatalogEntry) {
        // No hosted sample exists for an installed-only voice.
        if (entry.isInstalledOnly) return
        if (sampleKey == entry.key && sampleState != RowSampleState.IDLE) {
            stopSample()
            applyFilter()
        } else {
            playSample(entry)
        }
    }

    private fun playSample(entry: VoiceCatalogEntry) {
        stopPreview()
        stopSample()
        sampleKey = entry.key
        sampleState = RowSampleState.LOADING
        sampleFallbackTried = false
        statusView.text = getString(R.string.voice_sample_loading)
        applyFilter()
        startSamplePlayer(entry, entry.sampleUrl)
    }

    private fun startSamplePlayer(entry: VoiceCatalogEntry, url: String) {
        val mp = MediaPlayer()
        samplePlayer = mp
        try {
            mp.setDataSource(url)
        } catch (e: Exception) {
            onSampleError(entry, e.message ?: "cannot open sample")
            return
        }
        mp.setOnPreparedListener { player ->
            if (sampleKey != entry.key) return@setOnPreparedListener
            sampleState = RowSampleState.PLAYING
            statusView.text =
                getString(R.string.voice_sample_playing, entry.displayName)
            adapter.updateRow(entry.key) { it.copy(sampleState = sampleState) }
            player.start()
        }
        mp.setOnCompletionListener {
            if (sampleKey == entry.key) {
                stopSample()
                applyFilter()
            }
        }
        mp.setOnErrorListener { _, what, extra ->
            Log.w(TAG, "sample failed for ${entry.key}: what=$what extra=$extra")
            onSampleError(entry, "media error $what/$extra")
            true
        }
        mp.prepareAsync()
    }

    private fun onSampleError(entry: VoiceCatalogEntry, message: String) {
        if (sampleKey != entry.key) return
        // Our hosted sample may be missing; retry once with the community
        // sample.
        if (!sampleFallbackTried) {
            sampleFallbackTried = true
            releaseSamplePlayer()
            startSamplePlayer(entry, entry.fallbackSampleUrl)
            return
        }
        stopSample()
        applyFilter()
        val msg = getString(R.string.voice_sample_error_announcement, message)
        root.announceForAccessibility(msg)
    }

    private fun stopSample() {
        releaseSamplePlayer()
        sampleKey = null
        sampleState = RowSampleState.IDLE
        sampleFallbackTried = false
    }

    private fun releaseSamplePlayer() {
        val mp = samplePlayer ?: return
        samplePlayer = null
        try {
            mp.stop()
        } catch (_: Exception) {
        }
        mp.release()
    }

    // ------------------------------------------------------------------
    // Preview through :piper-player
    // ------------------------------------------------------------------

    private fun preview(entry: VoiceCatalogEntry) {
        stopSample()
        stopPreview()
        val model = File(voicesDir, entry.modelFileName)
        // Installed means a model file OR a complete split pair: a
        // streaming download stores no model file, and the engine
        // loads the pair from the model path's stem.
        if (!model.isFile && !FileVoiceStore.hasCompleteSplitPair(voicesDir, entry.key)) {
            val msg = getString(R.string.voice_preview_error_announcement, "not installed")
            root.announceForAccessibility(msg)
            return
        }
        statusView.text = getString(R.string.voice_preview_loading)
        val thread = Thread {
            var engine: PiperEngine? = null
            try {
                // First preview stages espeak-ng-data (~25 MB); later ones reuse it.
                val espeakDir = EspeakDataInstaller.ensure(this@VoiceListActivity)
                val config = File(voicesDir, entry.configFileName).takeIf { it.isFile }
                engine = PiperEngine(
                    PiperCreateOptions(
                        modelPath = model.absolutePath,
                        configPath = config?.absolutePath,
                        espeakDataPath = espeakDir?.takeIf { it.isDirectory }?.absolutePath
                    ),
                    filesDir
                )
                previewEngine = engine
                val text = PreviewSamples.sampleTextFor(resources, entry.languageCode)
                runOnUiThread {
                    statusView.text =
                        getString(R.string.voice_preview_playing, entry.displayName)
                }
                // Async: the player owns its worker thread; the engine must
                // stay open until stopPreview() closes it.
                player.play(engine, text, 1.0f)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                closeQuietly(engine)
            } catch (e: Exception) {
                Log.w(TAG, "preview failed: ${entry.key}", e)
                closeQuietly(engine)
                runOnUiThread {
                    val msg = getString(
                        R.string.voice_preview_error_announcement, e.message ?: "?"
                    )
                    root.announceForAccessibility(msg)
                }
            }
        }
        previewThread = thread
        thread.isDaemon = true
        thread.start()
    }

    private fun stopPreview() {
        previewThread?.interrupt()
        previewThread = null
        try {
            player.stop()
        } catch (_: Exception) {
        }
        closeQuietly(previewEngine)
        previewEngine = null
    }

    private fun closeQuietly(engine: PiperEngine?) {
        try {
            engine?.close()
        } catch (_: Exception) {
        }
    }

    private data class RowOverlay(
        val state: RowDownloadState,
        val percent: Int,
        val error: String?
    )

    companion object {
        /** Canonical language code for language mode (see class doc). */
        const val EXTRA_LANGUAGE_CODE = "language_code"
        private const val TAG = "VoiceListActivity"
    }
}
