package me.timschneeberger.rootlessjamesdsp.fragment

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import android.media.AudioManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.ParametricEqualizerActivity
import me.timschneeberger.rootlessjamesdsp.fragment.LiveEqBottomSheet
import me.timschneeberger.rootlessjamesdsp.adapter.ParametricEqBandAdapter
import me.timschneeberger.rootlessjamesdsp.databinding.FragmentParametricEqBinding
import me.timschneeberger.rootlessjamesdsp.model.ApoImportResult
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqFilterType
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showInputAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showYesNoAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import timber.log.Timber
import java.util.UUID

class ParametricEqualizerFragment : Fragment() {
    private lateinit var binding: FragmentParametricEqBinding

    private val adapter: ParametricEqBandAdapter
        get() = binding.bandList.adapter as ParametricEqBandAdapter

    private var editorBandBackup: ParametricEqBand? = null
    private var editorBandUuid: UUID? = null
    private var editorActive = false
        set(value) {
            field = value
            binding.add.isEnabled = !value
            binding.reset.isEnabled = !value
            binding.importFile.isEnabled = !value
            binding.exportFile.isEnabled = !value
            binding.editString.isEnabled = !value
            binding.liveEq!!.isEnabled = !value && adapter.bands.isNotEmpty()
        }

    private val importFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@registerForActivityResult
            try {
                val text = requireContext().contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.use { it.readText() } ?: return@registerForActivityResult
                val result = adapter.bands.fromApoString(text)

                // Apply imported preamp
                binding.preampInput.value = result.preampDb.toFloat()
                binding.equalizerSurface.setPreampDb(result.preampDb)

                save()
                updateViewState()
                val msg = getString(R.string.peq_import_success, adapter.bands.size)
                var toast = msg
                if (result.skippedFilters > 0) {
                    toast += " (${result.skippedFilters} unsupported filters skipped)"
                }
                importWarnings(result)?.let { toast += "\n$it" }
                requireContext().toast(toast)
            } catch (e: Exception) {
                Timber.e(e, "Failed to import PEQ file")
                requireContext().toast(R.string.peq_import_error)
            }
        }

    private val exportFileLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            uri ?: return@registerForActivityResult
            try {
                val apoString = adapter.bands.toApoString(binding.preampInput.value.toDouble())
                requireContext().contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(apoString)
                }
                requireContext().toast(R.string.peq_export_success)
            } catch (e: Exception) {
                Timber.e(e, "Failed to export PEQ file")
                requireContext().toast("Export failed: ${e.message}")
            }
        }

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Constants.ACTION_PRESET_LOADED -> {
                    activity?.finish()
                    startActivity(Intent(requireContext(), ParametricEqualizerActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP
                    })
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requireContext().registerLocalReceiver(broadcastReceiver, IntentFilter(Constants.ACTION_PRESET_LOADED))
        super.onCreate(savedInstanceState)
    }

    override fun onDestroy() {
        requireContext().unregisterLocalReceiver(broadcastReceiver)
        super.onDestroy()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        binding = FragmentParametricEqBinding.inflate(layoutInflater, container, false)

        binding.previewCard.setOnClickListener {
            if (resources.configuration.orientation != ORIENTATION_LANDSCAPE) {
                val newState = !binding.equalizerSurface.isVisible
                collapsePreview(newState)
            }
        }

        binding.reset.setOnClickListener {
            requireContext().showYesNoAlert(
                R.string.peq_reset_confirm_title,
                R.string.peq_reset_confirm,
            ) {
                if (it) {
                    adapter.bands.deserialize(Constants.DEFAULT_PEQ)
                    binding.preampInput.value = 0f
                    binding.equalizerSurface.setBands(adapter.bands, 0.0)
                    updateViewState()
                    editorDiscard()
                    save()
                }
            }
        }

        binding.editString.setOnClickListener {
            requireContext().showInputAlert(
                layoutInflater,
                R.string.peq_edit_as_string,
                R.string.peq_edit_hint,
                adapter.bands.toApoString(binding.preampInput.value.toDouble()),
                false,
                null
            ) {
                it?.let { text ->
                    val result = adapter.bands.fromApoString(text)
                    // Apply parsed preamp
                    binding.preampInput.value = result.preampDb.toFloat()
                    binding.equalizerSurface.setPreampDb(result.preampDb)
                    importWarnings(result)?.let { requireContext().toast(it) }
                }
                save()
            }
        }

        binding.add.setOnClickListener {
            if (editorActive) return@setOnClickListener

            // Limit to 64 bands maximum (PEQ_MAX_BANDS in native code)
            if (adapter.bands.size >= 64) {
                requireContext().toast(R.string.peq_max_bands_reached)
                return@setOnClickListener
            }

            editorBandBackup = null
            editorBandUuid = null
            editorActive = true

            binding.freqInput.value = 1000f
            binding.gainInput.value = 0f
            binding.qInput.value = 1.41f
            setFilterTypeSelection(ParametricEqFilterType.PEAKING)
            setChannelSelection(ParametricEqChannel.LEFT_RIGHT)
            updateEditorInputsVisibility()
            updateViewState()
        }

        binding.importFile.setOnClickListener {
            importFileLauncher.launch(arrayOf("text/plain", "text/*"))
        }

        binding.exportFile.setOnClickListener {
            exportFileLauncher.launch("parametric_eq.txt")
        }

        // Live EQ — открытие bottom sheet с интерактивными слайдерами для настройки полос
        binding.liveEq!!.setOnClickListener {
            LiveEqBottomSheet.newInstance(
                bands = adapter.bands,
                preampDb = binding.preampInput.value.toDouble(),
                onLiveUpdate = { bands ->
                    binding.equalizerSurface.setBands(bands, binding.preampInput.value.toDouble())
                },
                onCommit = {
                    // Изменённые полосы уже записаны в adapter.bands через ссылку;
                    // обновляем UI и сохраняем
                    if (isAdded && view != null)
                        updateViewState()
                }
            ).show(parentFragmentManager, "live_eq")
        }

        binding.freqInput.setOnValueChangedListener { editorApply() }
        binding.gainInput.setOnValueChangedListener { editorApply() }
        binding.qInput.setOnValueChangedListener { editorApply() }

        // Filter type spinner
        val filterTypeLabels = ParametricEqFilterType.entries.map { type ->
            when (type) {
                ParametricEqFilterType.PEAKING -> getString(R.string.peq_filter_type_peaking)
                ParametricEqFilterType.LOW_SHELF -> getString(R.string.peq_filter_type_low_shelf)
                ParametricEqFilterType.HIGH_SHELF -> getString(R.string.peq_filter_type_high_shelf)
                ParametricEqFilterType.LOW_PASS -> getString(R.string.peq_filter_type_low_pass)
                ParametricEqFilterType.HIGH_PASS -> getString(R.string.peq_filter_type_high_pass)
                ParametricEqFilterType.BAND_PASS -> getString(R.string.peq_filter_type_band_pass)
                ParametricEqFilterType.NOTCH -> getString(R.string.peq_filter_type_notch)
                ParametricEqFilterType.ALL_PASS -> getString(R.string.peq_filter_type_all_pass)
                ParametricEqFilterType.PREAMP -> getString(R.string.peq_filter_type_preamp)
            }
        }
        binding.filterTypeSpinner.adapter = android.widget.ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item, filterTypeLabels
        )
        binding.filterTypeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateEditorInputsVisibility()
                editorApply()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        binding.channelModeGroup.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) editorApply()
        }

        binding.freqInput.customStepScale = { value: Float, _: Boolean ->
            when (value) {
                in 0f..400f -> 10f
                in 400f..600f -> 20f
                in 600f..1000f -> 50f
                in 1000f..5000f -> 100f
                in 5000f..Float.MAX_VALUE -> 500f
                else -> 10f
            }
        }

        binding.qInput.customStepScale = { value: Float, _: Boolean ->
            when (value) {
                in 0f..1f -> 0.05f
                in 1f..5f -> 0.1f
                in 5f..10f -> 0.5f
                in 10f..Float.MAX_VALUE -> 1f
                else -> 0.1f
            }
        }

        binding.confirm.setOnClickListener {
            editorSave()
        }

        binding.cancel.setOnClickListener {
            editorDiscard()
        }

        // Preamp listener
        binding.preampInput.setOnValueChangedListener {
            binding.equalizerSurface.setPreampDb(binding.preampInput.value.toDouble())
            savePreamp()
        }

        // Load band data
        binding.bandList.layoutManager = LinearLayoutManager(requireContext())
        loadBands(savedInstanceState)

        updateViewState()
        return binding.root
    }

    private fun loadBands(savedInstanceState: Bundle?) {
        val bands = ParametricEqBandList()
        val prefs = requireContext().getSharedPreferences(Constants.PREF_PEQ, Context.MODE_PRIVATE)
        val dataSaved = savedInstanceState?.getBundle(STATE_BANDS)
        if (dataSaved != null) {
            bands.fromBundle(dataSaved)
        } else {
            val bandString = prefs?.getString(getString(R.string.key_peq_bands), Constants.DEFAULT_PEQ)!!
            bands.deserialize(bandString)
        }

        // Load preamp
        val preampDb = prefs?.getFloat(getString(R.string.key_peq_preamp), 0f) ?: 0f
        binding.preampInput.value = preampDb
        binding.equalizerSurface.setBands(bands, preampDb.toDouble())
        setupClippingCallback()

        binding.bandList.adapter = ParametricEqBandAdapter(bands).apply {
            onItemsChanged = {
                binding.equalizerSurface.setBands(it.bands, binding.preampInput.value.toDouble())
                updateViewState()
                save()
            }

            onItemClicked = { band: ParametricEqBand, _: Int ->
                editorBandBackup = band
                editorBandUuid = band.uuid
                editorActive = true

                binding.freqInput.value = band.frequency.toFloat()
                binding.gainInput.value = band.gain.toFloat()
                binding.qInput.value = band.q.toFloat()
                setFilterTypeSelection(band.filterType)
                setChannelSelection(band.channel)
                updateEditorInputsVisibility()
                updateViewState()
            }
        }
    }

    private fun setupClippingCallback() {
        binding.equalizerSurface.onClippingChanged = { isClipping ->
            val inputLayout = binding.preampInput
                .findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.inputLayout)
            if (isClipping) {
                inputLayout.boxBackgroundColor = android.graphics.Color.parseColor("#33FF0000")
            } else {
                inputLayout.boxBackgroundColor = android.graphics.Color.TRANSPARENT
            }
        }
    }

    private fun getSelectedFilterType(): ParametricEqFilterType {
        val pos = binding.filterTypeSpinner.selectedItemPosition
        return ParametricEqFilterType.entries.getOrElse(pos) { ParametricEqFilterType.PEAKING }
    }

    private fun setFilterTypeSelection(type: ParametricEqFilterType) {
        binding.filterTypeSpinner.setSelection(type.ordinal)
    }

    /**
     * Show/hide editor inputs that are irrelevant for the selected filter type.
     * Preamp is a flat frequency-independent gain stage, so frequency and Q
     * have no effect and are hidden to avoid confusing the user.
     */
    private fun updateEditorInputsVisibility() {
        val flatGain = getSelectedFilterType().isFlatGain
        binding.freqInput.visibility = if (flatGain) View.GONE else View.VISIBLE
        binding.qInput.visibility = if (flatGain) View.GONE else View.VISIBLE
    }

    private fun getSelectedChannel(): ParametricEqChannel {
        return when (binding.channelModeGroup.checkedButtonId) {
            R.id.channel_left -> ParametricEqChannel.LEFT
            R.id.channel_right -> ParametricEqChannel.RIGHT
            else -> ParametricEqChannel.LEFT_RIGHT
        }
    }

    private fun setChannelSelection(channel: ParametricEqChannel) {
        val buttonId = when (channel) {
            ParametricEqChannel.LEFT_RIGHT -> R.id.channel_both
            ParametricEqChannel.LEFT -> R.id.channel_left
            ParametricEqChannel.RIGHT -> R.id.channel_right
        }
        binding.channelModeGroup.check(buttonId)
    }

    private fun updateViewState() {
        val empty = adapter.bands.isEmpty()
        binding.emptyView.isVisible = empty && !editorActive
        binding.bandList.isVisible = !empty && !editorActive
        binding.bandEdit.isVisible = editorActive
        binding.bandDetailContextButtons.visibility = if (editorActive) View.VISIBLE else View.INVISIBLE
        binding.editCardTitle.text = getString(if (editorActive) R.string.peq_band_editor else R.string.peq_band_list)
        binding.liveEq!!.isEnabled = !empty && !editorActive
    }

    override fun onStop() {
        if (editorActive) {
            Timber.d("onStop: discarding unsaved changes")
            editorDiscard()
        }
        super.onStop()
    }

    private fun editorCanSave(): Boolean {
        val freqValid = binding.freqInput.isCurrentValueValid()
        val gainValid = binding.gainInput.isCurrentValueValid()
        val qValid = binding.qInput.isCurrentValueValid()
        return freqValid && gainValid && qValid
    }

    private fun editorApply() {
        if (editorCanSave()) {
            val uuid = editorBandUuid
            val freq = binding.freqInput.value.toDouble()
            val gain = binding.gainInput.value.toDouble()
            val q = binding.qInput.value.toDouble()
            val filterType = getSelectedFilterType()
            val channel = getSelectedChannel()

            if (uuid == null) {
                val band = ParametricEqBand(freq, gain, q, filterType, channel)
                adapter.bands.add(band)
                editorBandUuid = band.uuid
                Timber.d("editorApply: tracking new band $editorBandUuid for $freq Hz $gain dB Q$q $filterType $channel")
            } else {
                Timber.d("editorApply: modifying band $editorBandUuid")
                val index = adapter.bands.indexOfFirst { it.uuid == uuid }
                if (index < 0)
                    Timber.e("editorApply: failed to find matching band UUID")
                else
                    adapter.bands[index] = ParametricEqBand(freq, gain, q, filterType, channel, uuid)
            }
        }
    }

    private fun editorDiscard() {
        val uuid = editorBandUuid
        if (editorBandBackup != null && uuid != null) {
            Timber.d("editorDiscard: reverting modifications to band $uuid")
            val index = adapter.bands.indexOfFirst { it.uuid == uuid }
            if (index < 0)
                Timber.e("editorDiscard: failed to find matching band UUID")
            else
                adapter.bands[index] = editorBandBackup
        } else if (uuid != null) {
            Timber.d("editorDiscard: reverting addition of band $uuid")
            adapter.bands.removeAll { it.uuid == uuid }
        }

        editorBandBackup = null
        editorBandUuid = null
        editorActive = false
        updateViewState()
    }

    @SuppressLint("NotifyDataSetChanged")
    private fun editorSave() {
        if (!editorCanSave()) {
            requireContext().showYesNoAlert(
                R.string.peq_discard_changes_title,
                R.string.peq_discard_changes
            ) {
                if (it) {
                    editorDiscard()
                }
            }
            return
        }

        Timber.d("editorSave: confirming changes to band $editorBandUuid")
        val savedUuid = editorBandUuid
        editorBandBackup = null
        editorBandUuid = null
        editorActive = false

        adapter.notifyDataSetChanged()
        updateViewState()

        // Warn once per confirmed band when it is near instability; do not block saving
        savedUuid?.let { uuid ->
            adapter.bands.firstOrNull { it.uuid == uuid }?.let { band ->
                if (!BiquadUtils.isBandStable(band, outputSampleRate()))
                    requireContext().toast(R.string.peq_stability_warning_single)
            }
        }
    }

    /** Best-effort output sample rate for stability checks; 48 kHz when undetectable. */
    private fun outputSampleRate(): Double {
        val audioManager = requireContext().getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return 48000.0
        return AudioSampleRateDetector.getActiveOutputSampleRate(audioManager).toDouble()
    }

    /** Warning lines for an imported band list; null when nothing to report. */
    private fun importWarnings(result: ApoImportResult): String? {
        val lines = mutableListOf<String>()
        if (result.problematicFilters > 0)
            lines += getString(R.string.peq_import_invalid_params, result.problematicFilters)
        val unstable = adapter.bands.count { !BiquadUtils.isBandStable(it, outputSampleRate()) }
        if (unstable > 0)
            lines += getString(R.string.peq_stability_warning, unstable)
        return if (lines.isEmpty()) null else lines.joinToString("\n")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (newConfig.orientation == ORIENTATION_LANDSCAPE) {
            collapsePreview(false)
        }
        super.onConfigurationChanged(newConfig)
    }

    private fun collapsePreview(collapsed: Boolean) {
        binding.equalizerSurface.isVisible = collapsed
        binding.previewTitle.text =
            getString(if (collapsed) R.string.peq_preview else R.string.peq_preview_collapsed)
    }

    // apply(), not commit(): the band editor saves on every knob step, and commit() writes the
    // file on the main thread each time. The in-memory copy that listeners and the engine read is
    // updated at once, and Android waits for pending writes when the screen stops.
    private fun save() {
        requireContext().getSharedPreferences(Constants.PREF_PEQ, Context.MODE_PRIVATE)
            .edit()
            .putString(getString(R.string.key_peq_bands), adapter.bands.serialize())
            .putFloat(getString(R.string.key_peq_preamp), binding.preampInput.value)
            .apply()
        requireContext().sendLocalBroadcast(Intent(Constants.ACTION_PARAMETRIC_EQ_CHANGED))
    }

    private fun savePreamp() {
        requireContext().getSharedPreferences(Constants.PREF_PEQ, Context.MODE_PRIVATE)
            .edit()
            .putFloat(getString(R.string.key_peq_preamp), binding.preampInput.value)
            .apply()
        requireContext().sendLocalBroadcast(Intent(Constants.ACTION_PARAMETRIC_EQ_CHANGED))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (editorActive)
            editorDiscard()

        super.onSaveInstanceState(outState)
    }

    companion object {
        const val STATE_BANDS = "bands"

        fun newInstance(): ParametricEqualizerFragment {
            return ParametricEqualizerFragment()
        }
    }
}
