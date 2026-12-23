package me.timschneeberger.rootlessjamesdsp.interop

import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSets
import me.timschneeberger.rootlessjamesdsp.voiceisolation.IsolationChannelMode
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.model.DynamicEqBand
import me.timschneeberger.rootlessjamesdsp.model.DynamicEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqBandList
import me.timschneeberger.rootlessjamesdsp.model.ParametricEqChannel
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.BiquadUtils
import me.timschneeberger.rootlessjamesdsp.utils.ConvolverSampleRateFiles
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import timber.log.Timber
import java.io.File
import java.io.FileNotFoundException
import kotlin.math.exp
import kotlin.math.roundToInt
import java.io.FileReader

/** Raw-domain conversion used by their CompressorUnits: dB * ln(10)/20. */
private const val MBC_LOG_GAIN = 0.11512925464970229

/** Builds the 89-float MBC config (see libjamesdsp jdsp/Effects/mbc.h):
 * crossovers Hz + 5 bands x (thresholdRaw, ratioRaw, kneeRaw, kneeMulti,
 * gainRaw, attack, maxAttack, release, maxRelease, crest, adapt, and the
 * six 0/1 flags kneeAuto/gainAuto/attackAuto/releaseAuto/noClip/enable). */
private fun buildMbcParams(
    crossovers: FloatArray,
    kneeDb: Double,
    kneeMulti: Double,
    attackMs: Float,
    maxAttackMs: Float,
    releaseMs: Float,
    maxReleaseMs: Float,
    crestMs: Float,
    adaptAmount: Double,
    kneeAuto: Boolean,
    gainAuto: Boolean,
    attackAuto: Boolean,
    releaseAuto: Boolean,
    noClip: Boolean,
    bandEnable: Array<Boolean>,
    bandThresholdDb: Array<Double>,
    bandRatio: Array<Double>,
    bandGainDb: Array<Float>
): FloatArray {
    val params = FloatArray(4 + 5 * 17)
    for (k in 0..3)
        params[k] = crossovers[k]
    val adaptSeconds = exp(adaptAmount * 0.6931471805599453 * 2.0) // 4^amount
    for (b in 0..4) {
        val o = 4 + b * 17
        params[o + 0] = (bandThresholdDb[b] * MBC_LOG_GAIN).toFloat()
        val ratio = if (bandRatio[b] < 1.0) 1.0 else bandRatio[b]
        params[o + 1] = (-(1.0 / ratio)).toFloat()
        params[o + 2] = (kneeDb * MBC_LOG_GAIN).toFloat()
        params[o + 3] = kneeMulti.toFloat()
        params[o + 4] = bandGainDb[b] * MBC_LOG_GAIN.toFloat()
        params[o + 5] = attackMs / 1000f
        params[o + 6] = maxAttackMs / 1000f
        params[o + 7] = releaseMs / 1000f
        params[o + 8] = maxReleaseMs / 1000f
        params[o + 9] = crestMs / 1000f
        params[o + 10] = adaptSeconds.toFloat()
        params[o + 11] = if (kneeAuto) 1f else 0f
        params[o + 12] = if (gainAuto) 1f else 0f
        params[o + 13] = if (attackAuto) 1f else 0f
        params[o + 14] = if (releaseAuto) 1f else 0f
        params[o + 15] = if (noClip) 1f else 0f
        params[o + 16] = if (bandEnable[b]) 1f else 0f
    }
    return params
}

abstract class JamesDspBaseEngine(val context: Context, val callbacks: JamesDspWrapper.JamesDspCallbacks? = null) : AutoCloseable {
    abstract var enabled: Boolean
    open var sampleRate: Float = 0.0f
        set(value) {
            field = value
            reportSampleRate(value)
        }

    private val syncScope = CoroutineScope(Dispatchers.IO)
    private val syncMutex = Mutex()
    protected val cache = PreferenceCache(context) { keyName(it) }

    /** The preference key behind a string resource. Open so tests need no resources. */
    protected open fun keyName(@StringRes res: Int): String = context.getString(res)

    /**
     * Every write on an effect screen asks for a sync, a slider drag many
     * times a second. Requests are merged: one sync runs at a time, and one
     * more follows if anything arrived meanwhile, reading the latest values.
     * (Ported from RootlessViPER4Android 81aecc9c.)
     */
    private val syncCoalescer = SyncCoalescer(syncScope, SyncCoalescer.DEFAULT_MIN_INTERVAL_MS) { forced ->
        syncWithPreferencesAsync(forced)
    }

    /**
     * The Binaural upmix can switch itself off on the phone's speaker and on
     * HDMI, so a change of output has to reach it. Registered on the main
     * thread, where the observer delivers its callbacks.
     */
    private val routingCallback = object : RoutingObserver.RoutingChangedCallback {
        override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
            // Nothing to do unless the card is on and set to follow the output.
            val p = context.getSharedPreferences(Constants.PREF_BINAURAL, Context.MODE_PRIVATE)
            if (p.getBoolean(context.getString(R.string.key_binaural_enable), false) &&
                p.getBoolean(context.getString(R.string.key_binaural_speaker_off), true))
                syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
        }
    }
    private val routingObserver: RoutingObserver? =
        try { org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<RoutingObserver>() } catch (_: Exception) { null }

    init {
        routingObserver?.let { obs ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                obs.registerOnRoutingChangeListener(routingCallback)
            }
        }
    }

    override fun close() {
        Timber.d("Closing engine")
        routingObserver?.let { obs ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                obs.unregisterOnRoutingChangeListener(routingCallback)
            }
        }
        reportSampleRate(0f)
        syncScope.cancel()
    }

    open fun syncWithPreferences(forceUpdateNamespaces: Array<String>? = null) {
        syncCoalescer.request(forceUpdateNamespaces?.asList())
    }

    fun clearCache() {
        cache.clear()
    }

    private fun reportSampleRate(value: Float) {
        context.sendLocalBroadcast(Intent(Constants.ACTION_REPORT_SAMPLE_RATE).apply {
            putExtra(Constants.EXTRA_SAMPLE_RATE, value)
        })
    }

    private suspend fun syncWithPreferencesAsync(forceUpdateNamespaces: Set<String> = emptySet()) {
        Timber.d("Synchronizing with preferences... (forced: %s)", forceUpdateNamespaces.joinToString(";"))

        syncMutex.withLock {
            cache.select(Constants.PREF_OUTPUT)
            val outputControlEnabled = cache.get(R.string.key_output_control_enable, true)
            val outputPostGain = cache.get(R.string.key_output_postgain, 0f)
            val limiterThreshold = cache.get(R.string.key_limiter_threshold, -0.1f)
            val limiterRelease = cache.get(R.string.key_limiter_release, 60f)
            val monoDownmix = cache.get(R.string.key_output_mono, false)
            val monoBalance = cache.get(R.string.key_output_mono_balance, 0f)

            cache.select(Constants.PREF_COMPANDER)
            val compEnabled = cache.get(R.string.key_compander_enable, false)
            val compTimeConst = cache.get(R.string.key_compander_timeconstant, 0.22f)
            val compGranularity = cache.get(R.string.key_compander_granularity, 2f).toInt()
            val compTfTransforms = cache.get(R.string.key_compander_tftransforms, "0").toInt()
            val compResponse = cache.get(R.string.key_compander_response, "95.0;200.0;400.0;800.0;1600.0;3400.0;7500.0;0;0;0;0;0;0;0")

            cache.select(Constants.PREF_BASS)
            val bassEnabled = cache.get(R.string.key_bass_enable, false)
            val bassMaxGain = cache.get(R.string.key_bass_max_gain, 5f)

            cache.select(Constants.PREF_EQ)
            val eqEnabled = cache.get(R.string.key_eq_enable, false)
            val eqFilterType = cache.get(R.string.key_eq_filter_type, "0").toInt()
            val eqInterpolationMode = cache.get(R.string.key_eq_interpolation, "0").toInt()
            val eqBands = cache.get(R.string.key_eq_bands, Constants.DEFAULT_EQ)

            cache.select(Constants.PREF_GEQ)
            val geqEnabled = cache.get(R.string.key_geq_enable, false)
            val geqLinearPhase = cache.get(R.string.key_geq_linear_phase, false)
            val geqBands = cache.get(R.string.key_geq_nodes, Constants.DEFAULT_GEQ_INTERNAL)

            cache.select(Constants.PREF_PEQ)
            val peqEnabled = cache.get(R.string.key_peq_enable, false)
            val peqBandsStr = cache.get(R.string.key_peq_bands, Constants.DEFAULT_PEQ)
            val peqPreamp = cache.get(R.string.key_peq_preamp, 0f)

            cache.select(Constants.PREF_DYNAMICEQ)
            val dynEqEnabled = cache.get(R.string.key_dynamiceq_enable, false)
            val dynEqBandsStr = cache.get(R.string.key_dynamiceq_bands, Constants.DEFAULT_DYNAMICEQ)
            val dynEqMix = cache.get(R.string.key_dynamiceq_mix, 100f)
            val dynEqMsMode = cache.get(R.string.key_dynamiceq_msmode, "0").toInt()

            // Squig Live plugin PEQ (independent namespace; merged with main PEQ)
            cache.select(Constants.PREF_SQUIG)
            val squigEnabled = cache.get(R.string.key_squig_peq_enable, false)
            val squigBandsStr = cache.get(R.string.key_squig_peq_bands, Constants.DEFAULT_PEQ)
            val squigPreamp = cache.get(R.string.key_squig_peq_preamp, 0f)

            cache.select(Constants.PREF_REVERB)
            val reverbEnabled = cache.get(R.string.key_reverb_enable, false)
            val reverbPreset = cache.get(R.string.key_reverb_preset, "0").toInt()

            cache.select(Constants.PREF_STEREOWIDE)
            val swEnabled = cache.get(R.string.key_stereowide_enable, false)
            val swMode = cache.get(R.string.key_stereowide_mode, 60f)

            cache.select(Constants.PREF_CROSSFEED)
            val crossfeedEnabled = cache.get(R.string.key_crossfeed_enable, false)
            val crossfeedMode = cache.get(R.string.key_crossfeed_mode, "0").toInt()

            cache.select(Constants.PREF_TUBE)
            val tubeEnabled = cache.get(R.string.key_tube_enable, false)
            val tubeDrive = cache.get(R.string.key_tube_drive, 2f)

            // Harmonic Expander
            cache.select(Constants.PREF_HARMONIC_EXPANDER)
            val harmExpEnabled = cache.get(R.string.key_harmonic_expander_enable, false)
            val harmExpGainIds = intArrayOf(
                R.string.key_harmonic_expander_gain_2, R.string.key_harmonic_expander_gain_3,
                R.string.key_harmonic_expander_gain_4, R.string.key_harmonic_expander_gain_5,
                R.string.key_harmonic_expander_gain_6, R.string.key_harmonic_expander_gain_7,
                R.string.key_harmonic_expander_gain_8, R.string.key_harmonic_expander_gain_9,
                R.string.key_harmonic_expander_gain_10
            )
            val harmExpGains = FloatArray(9) { idx -> cache.get(harmExpGainIds[idx], 0.001f) }
            val harmExpCrossover = cache.get(R.string.key_harmonic_expander_crossover, 2000f)
            val harmExpMix = cache.get(R.string.key_harmonic_expander_mix, 50f)

            // Sub-Harmonic Expander. Only f/2..f/4 are exposed in the UI;
            // deeper sub-harmonics (f/5..f/10) are subsonic for typical bass
            // and are forced to zero so stale prefs cannot ghost-apply.
            cache.select(Constants.PREF_SUBHARMONIC_EXPANDER)
            val subHarmExpEnabled = cache.get(R.string.key_subharmonic_expander_enable, false)
            val subHarmExpGains = floatArrayOf(
                cache.get(R.string.key_subharmonic_expander_gain_1, 0.001f),
                cache.get(R.string.key_subharmonic_expander_gain_2, 0.001f),
                cache.get(R.string.key_subharmonic_expander_gain_3, 0.001f),
                0f, 0f, 0f, 0f, 0f, 0f
            )
            val subHarmExpCrossover = cache.get(R.string.key_subharmonic_expander_crossover, 120f)
            val subHarmExpMix = cache.get(R.string.key_subharmonic_expander_mix, 50f)

            // NOS R2R Simulator
            cache.select(Constants.PREF_NOSR2R)
            val nosR2REnabled = cache.get(R.string.key_nosr2r_enable, false)
            val nosR2RTargetRate = cache.get(R.string.key_nosr2r_target_rate, "44100").toDouble()
            val nosR2RBitDepth = cache.get(R.string.key_nosr2r_bit_depth, 24f).toInt()
            val nosR2RTolerance = cache.get(R.string.key_nosr2r_tolerance, 0f) / 100.0
            val nosR2RDeviationGrowth = cache.get(R.string.key_nosr2r_deviation_growth, 1f).toInt()
            val nosR2RHarmony = cache.get(R.string.key_nosr2r_harmony, "0").toInt()
            val nosR2RSerial = cache.get(R.string.key_nosr2r_serial, "11").toLongOrNull() ?: 11L
            val nosR2RJitter = cache.get(R.string.key_nosr2r_jitter, 0f) / 100.0
            val nosR2RAddHarmonics = cache.get(R.string.key_nosr2r_add_harmonics, 0f) / 100.0
            val nosR2RInvertPhase = cache.get(R.string.key_nosr2r_invert_phase, false)

            cache.select(Constants.PREF_DDC)
            val ddcEnabled = cache.get(R.string.key_ddc_enable, false)
            val ddcFile = cache.get(R.string.key_ddc_file, "")

            cache.select(Constants.PREF_LIVEPROG)
            val liveProgEnabled = cache.get(R.string.key_liveprog_enable, false)
            val liveprogFile = cache.get(R.string.key_liveprog_file, "")

            cache.select(Constants.PREF_LOUDNESS)
            val loudnessEnabled = cache.get(R.string.key_loudness_enable, false)
            val loudnessRefLevel = cache.get(R.string.key_loudness_reference_level, 0f)
            val loudnessRefOffset = cache.get(R.string.key_loudness_reference_offset, 0f)
            val loudnessAttenuation = cache.get(R.string.key_loudness_attenuation, 100f) / 100f
            val loudnessVolume = cache.get(R.string.key_loudness_volume, 0f)
            val loudnessAutoVolume = cache.get(R.string.key_loudness_auto_volume, false)
            val loudnessMode = cache.get(R.string.key_loudness_mode, "0").toInt()
            // Tunable shelf/contour parameters (defaults match original hardcoded values)
            val lsFreq = cache.get(R.string.key_loudness_ls_freq, 75f).toDouble()
            val lsSlope = cache.get(R.string.key_loudness_ls_slope, 52f).toDouble() / 100.0
            val lsRatio = cache.get(R.string.key_loudness_ls_ratio, 55f).toDouble() / 100.0
            val hsFreq = cache.get(R.string.key_loudness_hs_freq, 10000f).toDouble()
            val hsSlope = cache.get(R.string.key_loudness_hs_slope, 90f).toDouble() / 100.0
            val hsRatio = cache.get(R.string.key_loudness_hs_ratio, 225f).toDouble() / 1000.0
            val isoBasePhon = cache.get(R.string.key_loudness_iso_base_phon, 80f).toDouble()
            val isoQ = cache.get(R.string.key_loudness_iso_q, 432f).toDouble() / 100.0
            val subsonicEnabled = cache.get(R.string.key_loudness_subsonic_enable, false)
            val subsonicFreq = cache.get(R.string.key_loudness_subsonic_freq, 20f).toDouble()
            val subsonicOrder = cache.get(R.string.key_loudness_subsonic_order, 4f).toInt()
            val subsonicQ = cache.get(R.string.key_loudness_subsonic_q, 707f).toDouble() / 1000.0

            // LUFS normalizer (BS.1770 targeting); stored in the loudness
            // namespace because it lives on the loudness settings screen.
            val lufsEnabled = cache.get(R.string.key_lufs_enable, false)
            val lufsTarget = cache.get(R.string.key_lufs_target, -140f) / 10.0
            val lufsMaxGain = cache.get(R.string.key_lufs_max_gain, 6f).toDouble()
            val lufsMode = cache.get(R.string.key_lufs_mode, "1").toInt()

            // ViPER extras; each effect has its own dsp_* namespace so presets
            // (whole shared_prefs XML files) carry them individually.
            cache.select(Constants.PREF_FETCOMP)
            val fetCompEnabled = cache.get(R.string.key_fetcomp_enable, false)
            val fetCompThreshold = cache.get(R.string.key_fetcomp_threshold, -180f) / 10.0
            val fetCompRatio = cache.get(R.string.key_fetcomp_ratio, 40f) / 10.0
            val fetCompAttack = cache.get(R.string.key_fetcomp_attack, 50f) / 10.0
            val fetCompRelease = cache.get(R.string.key_fetcomp_release, 1200f) / 10.0
            val fetCompMakeup = cache.get(R.string.key_fetcomp_makeup, 0f).toDouble()

            cache.select(Constants.PREF_CLARITY)
            val clarityEnabled = cache.get(R.string.key_clarity_enable, false)
            val clarityMode = cache.get(R.string.key_clarity_mode, "0").toInt()
            val clarityGain = cache.get(R.string.key_clarity_gain, 40f) / 10.0

            cache.select(Constants.PREF_FIELDSURROUND)
            val fieldSurroundEnabled = cache.get(R.string.key_fieldsurround_enable, false)
            val fieldSurroundStrength = cache.get(R.string.key_fieldsurround_strength, 30f).toDouble()
            val fieldSurroundMid = cache.get(R.string.key_fieldsurround_mid, 50f).toDouble()

            cache.select(Constants.PREF_PSYCHOACOUSTIC_BASS)
            val psychoBassEnabled = cache.get(R.string.key_psycho_bass_enable, false)
            val psychoBassCutoff = cache.get(R.string.key_psycho_bass_cutoff, 80f).toDouble()
            val psychoBassIntensity = cache.get(R.string.key_psycho_bass_intensity, 50f) / 100.0
            val psychoBassOrder = cache.get(R.string.key_psycho_bass_order, "3").toInt()
            val psychoBassOriginal = cache.get(R.string.key_psycho_bass_original, 100f) / 100.0

            cache.select(Constants.PREF_STEREO_IMAGER)
            val imagerEnabled = cache.get(R.string.key_stereo_imager_enable, false)
            val imagerLowWidth = cache.get(R.string.key_stereo_imager_low_width, 100f) / 100.0
            val imagerMidWidth = cache.get(R.string.key_stereo_imager_mid_width, 100f) / 100.0
            val imagerHighWidth = cache.get(R.string.key_stereo_imager_high_width, 100f) / 100.0
            val imagerLowXover = cache.get(R.string.key_stereo_imager_low_xover, 200f).toDouble()
            val imagerHighXover = cache.get(R.string.key_stereo_imager_high_xover, 4000f).toDouble()

            cache.select(Constants.PREF_DIFFSURROUND)
            val diffSurroundEnabled = cache.get(R.string.key_diffsurround_enable, false)
            val diffSurroundDelay = cache.get(R.string.key_diffsurround_delay, 50f) / 10.0
            val diffSurroundReverse = cache.get(R.string.key_diffsurround_reverse, false)
            val diffSurroundMix = cache.get(R.string.key_diffsurround_mix, 100f) / 100.0
            val diffSurroundLp = cache.get(R.string.key_diffsurround_lp, 0f).toDouble()

            cache.select(Constants.PREF_VIPERBASS)
            val viperBassEnabled = cache.get(R.string.key_viper_bass_enable, false)
            val viperBassMode = cache.get(R.string.key_viper_bass_mode, "0").toInt()
            val viperBassFreq = cache.get(R.string.key_viper_bass_freq, 60f).toDouble()
            val viperBassGain = cache.get(R.string.key_viper_bass_gain, 50f) / 100.0
            val viperBassAntiPop = cache.get(R.string.key_viper_bass_antipop, false)

            cache.select(Constants.PREF_BASSMONO)
            val bassMonoEnabled = cache.get(R.string.key_bass_mono_enable, false)
            val bassMonoMode = cache.get(R.string.key_bass_mono_mode, "0").toInt()
            val bassMonoFreq = cache.get(R.string.key_bass_mono_freq, 60f).toDouble()
            val bassMonoGain = cache.get(R.string.key_bass_mono_gain, 50f) / 100.0
            val bassMonoAntiPop = cache.get(R.string.key_bass_mono_antipop, false)

            cache.select(Constants.PREF_TUBESIM)
            val tubeSimEnabled = cache.get(R.string.key_tubesim_enable, false)
            val tubeSimModel = cache.get(R.string.key_tubesim_model, "0").toInt()
            val tubeSimDrive = cache.get(R.string.key_tubesim_drive, 50f) / 100.0
            val tubeSimMix = cache.get(R.string.key_tubesim_mix, 30f) / 100.0

            cache.select(Constants.PREF_ANALOGX)
            val analogXEnabled = cache.get(R.string.key_analogx_enable, false)
            val analogXMode = cache.get(R.string.key_analogx_mode, "0").toInt()

            cache.select(Constants.PREF_DYN_SYSTEM)
            val dynSysEnabled = cache.get(R.string.key_dynsystem_enable, false)
            val dynSysStrength = cache.get(R.string.key_dynsystem_strength, 50f) / 100.0
            val dynSysXLow = cache.get(R.string.key_dynsystem_x_low, 100f).toDouble()
            val dynSysXHigh = cache.get(R.string.key_dynsystem_x_high, 5600f).toDouble()
            val dynSysYLow = cache.get(R.string.key_dynsystem_y_low, 40f).toDouble()
            val dynSysYHigh = cache.get(R.string.key_dynsystem_y_high, 80f).toDouble()
            val dynSysSideLow = cache.get(R.string.key_dynsystem_side_low, 50f) / 100.0
            val dynSysSideHigh = cache.get(R.string.key_dynsystem_side_high, 50f) / 100.0

            cache.select(Constants.PREF_MBC)
            val mbcEnabled = cache.get(R.string.key_mbc_enable, false)
            val mbcX1 = cache.get(R.string.key_mbc_x1, 120f)
            val mbcX2 = cache.get(R.string.key_mbc_x2, 500f)
            val mbcX3 = cache.get(R.string.key_mbc_x3, 4000f)
            val mbcX4 = cache.get(R.string.key_mbc_x4, 8000f)
            val mbcKnee = cache.get(R.string.key_mbc_knee, 0f) / 10.0
            val mbcKneeMulti = cache.get(R.string.key_mbc_knee_multi, 0f) / 10.0
            val mbcKneeAuto = cache.get(R.string.key_mbc_knee_auto, true)
            val mbcGainAuto = cache.get(R.string.key_mbc_gain_auto, true)
            val mbcAttackAuto = cache.get(R.string.key_mbc_attack_auto, true)
            val mbcReleaseAuto = cache.get(R.string.key_mbc_release_auto, true)
            val mbcNoClip = cache.get(R.string.key_mbc_noclip, true)
            val mbcAttack = cache.get(R.string.key_mbc_attack, 1f)
            val mbcMaxAttack = cache.get(R.string.key_mbc_max_attack, 44f)
            val mbcRelease = cache.get(R.string.key_mbc_release, 100f)
            val mbcMaxRelease = cache.get(R.string.key_mbc_max_release, 200f)
            val mbcCrest = cache.get(R.string.key_mbc_crest, 100f)
            val mbcAdapt = cache.get(R.string.key_mbc_adapt, 5f) / 10.0
            val mbcBandEnable = arrayOf(
                cache.get(R.string.key_mbc_b1_enable, true),
                cache.get(R.string.key_mbc_b2_enable, true),
                cache.get(R.string.key_mbc_b3_enable, true),
                cache.get(R.string.key_mbc_b4_enable, true),
                cache.get(R.string.key_mbc_b5_enable, true)
            )
            val mbcBandThr = arrayOf(
                cache.get(R.string.key_mbc_b1_threshold, -180f) / 10.0,
                cache.get(R.string.key_mbc_b2_threshold, -180f) / 10.0,
                cache.get(R.string.key_mbc_b3_threshold, -180f) / 10.0,
                cache.get(R.string.key_mbc_b4_threshold, -180f) / 10.0,
                cache.get(R.string.key_mbc_b5_threshold, -180f) / 10.0
            )
            val mbcBandRatio = arrayOf(
                cache.get(R.string.key_mbc_b1_ratio, 20f) / 10.0,
                cache.get(R.string.key_mbc_b2_ratio, 20f) / 10.0,
                cache.get(R.string.key_mbc_b3_ratio, 20f) / 10.0,
                cache.get(R.string.key_mbc_b4_ratio, 20f) / 10.0,
                cache.get(R.string.key_mbc_b5_ratio, 20f) / 10.0
            )
            val mbcBandGain = arrayOf(
                cache.get(R.string.key_mbc_b1_gain, 0f),
                cache.get(R.string.key_mbc_b2_gain, 0f),
                cache.get(R.string.key_mbc_b3_gain, 0f),
                cache.get(R.string.key_mbc_b4_gain, 0f),
                cache.get(R.string.key_mbc_b5_gain, 0f)
            )
            val mbcParams = buildMbcParams(
                floatArrayOf(mbcX1, mbcX2, mbcX3, mbcX4),
                mbcKnee, mbcKneeMulti, mbcAttack, mbcMaxAttack,
                mbcRelease, mbcMaxRelease, mbcCrest, mbcAdapt,
                mbcKneeAuto, mbcGainAuto, mbcAttackAuto, mbcReleaseAuto,
                mbcNoClip, mbcBandEnable, mbcBandThr, mbcBandRatio, mbcBandGain
            )

            cache.select(Constants.PREF_AGC)
            val agcEnabled = cache.get(R.string.key_agc_enable, false)
            val agcTarget = cache.get(R.string.key_agc_target, 30f).toDouble()
            val agcMaxBoost = cache.get(R.string.key_agc_maxboost, 120f) / 10.0

            cache.select(Constants.PREF_CURE)
            val cureEnabled = cache.get(R.string.key_cure_enable, false)
            val cureLevel = cache.get(R.string.key_cure_level, "0").toInt()

            cache.select(Constants.PREF_TAPE)
            val tapeEnabled = cache.get(R.string.key_tape_enable, false)
            val tapeWow = cache.get(R.string.key_tape_wow, 25f).toDouble()
            val tapeFlutter = cache.get(R.string.key_tape_flutter, 30f).toDouble()
            val tapeSaturation = cache.get(R.string.key_tape_saturation, 35f).toDouble()
            val tapeBias = cache.get(R.string.key_tape_bias, -20f).toDouble()
            val tapeHeadBump = cache.get(R.string.key_tape_headbump, 30f) / 10.0
            val tapeMix = cache.get(R.string.key_tape_mix, 100f).toDouble()

            cache.select(Constants.PREF_VOICE_ISOLATION)
            val voiceIsolationEnabled = cache.get(R.string.key_voice_isolation_enable, false)
            val voiceIsolationModel = cache.get(R.string.key_voice_isolation_model, "gtcrn")
            val voiceIsolationReduction = cache.get(R.string.key_voice_isolation_reduction, 65f).toDouble()
            val voiceIsolationVoiceReduction = cache.get(R.string.key_voice_isolation_voice_reduction, 0f).toDouble()
            val voiceIsolationBoost = cache.get(R.string.key_voice_isolation_boost, 0f).toDouble()
            val voiceIsolationAuto = cache.get(R.string.key_voice_isolation_auto, false)
            // Must be read in this phase: a value change is what marks the
            // namespace as needing a commit below; reading it inside the
            // handler would silently drop a mode-only switch
            val voiceIsolationChannelMode = cache.get(R.string.key_voice_isolation_channel_mode, IsolationChannelMode.AUTO.key)

            cache.select(Constants.PREF_BINAURAL)
            val binEnabled = cache.get(R.string.key_binaural_enable, false)
            val binAmount = cache.get(R.string.key_binaural_amount, 100f)
            val binWidth = cache.get(R.string.key_binaural_width, 40f)
            val binSurround = cache.get(R.string.key_binaural_surround, 60f)
            val binHeight = cache.get(R.string.key_binaural_height, 40f)
            val binRoom = cache.get(R.string.key_binaural_room, 25f)
            val binSource = cache.get(R.string.key_binaural_source, BinauralSets.SOURCE_BUILTIN)
            val binFile = cache.get(R.string.key_binaural_file, "")
            val binEvenOut = cache.get(R.string.key_binaural_even_out, true)
            val binSpeakerOff = cache.get(R.string.key_binaural_speaker_off, true)

            cache.select(Constants.PREF_IEM)
            val iemEnabled = cache.get(R.string.key_iem_enable, false)
            val iemEncoderMode = cache.get(R.string.key_iem_encoder_mode, "0").toInt()
            val iemRenderMode = cache.get(R.string.key_iem_render_mode, "2").toInt()
            val iemOrder = cache.get(R.string.key_iem_order, "3").toInt()
            val iemHeadphoneEq = cache.get(R.string.key_iem_headphone_eq, "-1").toInt()
            val iemWidth = cache.get(R.string.key_iem_width, 60f)
            val iemYaw = cache.get(R.string.key_iem_yaw, 0f)
            val iemWet = cache.get(R.string.key_iem_wet, 100f)
            val iemOutputGain = cache.get(R.string.key_iem_output_gain, 0f)
            val iemLimiterEnabled = cache.get(R.string.key_iem_limiter_enable, true)
            val iemLimiterCeiling = cache.get(R.string.key_iem_limiter_ceiling, -0.3f)

            cache.select(Constants.PREF_CONVOLVER)
            val convolverEnabled = cache.get(R.string.key_convolver_enable, false)
            val convolverFile = cache.get(R.string.key_convolver_file, "")
            val convolverSampleRateFiles = cache.get(R.string.key_convolver_sample_rate_files, "")
            val convolverAdvImp = cache.get(R.string.key_convolver_adv_imp, Constants.DEFAULT_CONVOLVER_ADVIMP)
            val convolverMode = cache.get(R.string.key_convolver_mode, "0").toInt()

            val targets = (cache.changedNamespaces + forceUpdateNamespaces).toMutableList()
            // Deduplicate: a namespace appearing in both changed + forced would
            // otherwise be applied twice; for PEQ/SQUIG that means the second
            // pass overwrites the merged cascade from the first pass with
            // main-PEQ-only bands, silently dropping Squig Live EQ.
            val seen = HashSet<String>()
            targets.retainAll { seen.add(it) }
            targets.forEach {
                Timber.i("Committing new changes in namespace '$it'")

                val result = when (it) {
                    Constants.PREF_OUTPUT -> {
                        setOutputControl(outputControlEnabled, limiterThreshold, limiterRelease, outputPostGain)
                        setMonoDownmix(monoDownmix, monoBalance)
                    }
                    Constants.PREF_COMPANDER -> setCompander(compEnabled, compTimeConst, compGranularity, compTfTransforms, compResponse)
                    Constants.PREF_BASS -> setBassBoost(bassEnabled, bassMaxGain)
                    Constants.PREF_EQ -> setMultiEqualizer(eqEnabled, eqFilterType, eqInterpolationMode, eqBands)
                    Constants.PREF_GEQ -> {
                        // GEQ and PEQ are now independent: GEQ uses frequency-domain,
                        // PEQ uses time-domain biquad cascade (if supported).
                        // For engines without native PEQ support, fall back to GEQ+PEQ merge.
                        // Phase mode first: it rebuilds the coefficient
                        // generator, so the nodes must be re-sent after it.
                        setEqPhaseMode(geqLinearPhase)
                        if (supportsParametricEqCascade()) {
                            setGraphicEq(geqEnabled, geqBands)
                        } else {
                            setGraphicEqCombined(geqEnabled, geqBands, peqEnabled, peqBandsStr, peqPreamp)
                        }
                    }
                    Constants.PREF_PEQ -> {
                        // Main PEQ and Squig Live PEQ are a single biquad cascade:
                        // changing either namespace must apply both together.
                        // Without this, a PREF_PEQ commit after a PREF_SQUIG commit
                        // would overwrite the merged cascade with main-PEQ-only
                        // bands and silently drop the Squig Live EQ.
                        if (supportsParametricEqCascade()) {
                            val mergedBands = ParametricEqBandList()
                            if (peqEnabled) {
                                mergedBands.deserialize(peqBandsStr)
                            }
                            if (squigEnabled) {
                                val squigBandList = ParametricEqBandList()
                                squigBandList.deserialize(squigBandsStr)
                                mergedBands.addAll(squigBandList.toList())
                            }
                            val mergedPreamp = (if (peqEnabled) peqPreamp else 0f) +
                                (if (squigEnabled) squigPreamp else 0f)
                            val anyEnabled = peqEnabled || squigEnabled
                            setParametricEqCascade(anyEnabled, sampleRate.toDouble(), mergedPreamp.toDouble(), mergedBands.toList())
                        } else {
                            // Fallback: merge PEQ into GraphicEQ for engines without native PEQ.
                            // Squig bands are merged into the PEQ band string so they reach the
                            // graphic-eq combined path too.
                            // Phase mode first: it rebuilds the coefficient generator, so the
                            // nodes must be re-sent after it.
                            setEqPhaseMode(geqLinearPhase)
                            val combinedBandsStr = if (squigEnabled) {
                                val merged = ParametricEqBandList()
                                if (peqEnabled) merged.deserialize(peqBandsStr)
                                val squigBandList = ParametricEqBandList()
                                squigBandList.deserialize(squigBandsStr)
                                merged.addAll(squigBandList.toList())
                                merged.serialize()
                            } else peqBandsStr
                            val combinedPreamp = (if (peqEnabled) peqPreamp else 0f) +
                                (if (squigEnabled) squigPreamp else 0f)
                            setGraphicEqCombined(geqEnabled, geqBands, peqEnabled || squigEnabled, combinedBandsStr, combinedPreamp)
                        }
                    }
                    Constants.PREF_DYNAMICEQ -> {
                        val bands = DynamicEqBandList()
                        bands.deserialize(dynEqBandsStr)
                        setDynamicEq(
                            dynEqEnabled && bands.isNotEmpty(),
                            sampleRate.toDouble(),
                            bands.toList(),
                            dynEqMix,
                            dynEqMsMode
                        )
                    }
                    Constants.PREF_REVERB -> setReverb(reverbEnabled, reverbPreset)
                    Constants.PREF_STEREOWIDE -> setStereoEnhancement(swEnabled, swMode)
                    Constants.PREF_BINAURAL -> setBinaural(
                        binEnabled, binAmount, binWidth, binSurround, binHeight, binRoom,
                        binSource, binFile, binEvenOut, binSpeakerOff
                    )
                    Constants.PREF_IEM -> setIem(
                        iemEnabled, iemEncoderMode, iemRenderMode, iemOrder, iemHeadphoneEq,
                        iemWidth, iemYaw, iemWet, iemOutputGain, iemLimiterEnabled, iemLimiterCeiling
                    )
                    Constants.PREF_CROSSFEED -> setCrossfeed(crossfeedEnabled, crossfeedMode)
                    Constants.PREF_TUBE -> setVacuumTube(tubeEnabled, tubeDrive)
                    Constants.PREF_HARMONIC_EXPANDER -> setHarmonicExpander(harmExpEnabled, harmExpGains, harmExpCrossover, harmExpMix)
                    Constants.PREF_SUBHARMONIC_EXPANDER -> setSubHarmonicExpander(subHarmExpEnabled, subHarmExpGains, subHarmExpCrossover, subHarmExpMix)
                    Constants.PREF_NOSR2R -> setNosR2R(nosR2REnabled, nosR2RTargetRate, nosR2RBitDepth,
                        nosR2RTolerance, nosR2RDeviationGrowth, nosR2RHarmony, nosR2RSerial,
                        nosR2RJitter, nosR2RAddHarmonics, nosR2RInvertPhase)
                    Constants.PREF_DDC -> setVdc(ddcEnabled, ddcFile)
                    Constants.PREF_LIVEPROG ->
                        // A script that is switched off is not compiled; that
                        // costs a compile, its @init and a large memory clear
                        // for nothing. A reload asked for on purpose from the
                        // editor or the parameter screen (forced) still
                        // compiles it, because those show the result.
                        // (Adapted from RootlessViPER4Android 6db1c5b6.)
                        if (!liveProgEnabled && Constants.PREF_LIVEPROG !in forceUpdateNamespaces)
                            setLiveprogInternal(false, "", "")
                        else
                            setLiveprog(liveProgEnabled, liveprogFile)
                    Constants.PREF_SQUIG -> {
                        // Squig Live plugin: independent PEQ stored in the
                        // PREF_SQUIG namespace (key_squig_peq_*). Both main PEQ
                        // and Squig PEQ form a single biquad cascade; this
                        // handler mirrors PREF_PEQ so a Squig-only change still
                        // applies the merged (main + squig) band list. Does NOT
                        // mutate the PREF_PEQ namespace.
                        if (supportsParametricEqCascade()) {
                            val mergedBands = ParametricEqBandList()
                            if (peqEnabled) {
                                mergedBands.deserialize(peqBandsStr)
                            }
                            if (squigEnabled) {
                                val squigBandList = ParametricEqBandList()
                                squigBandList.deserialize(squigBandsStr)
                                mergedBands.addAll(squigBandList.toList())
                            }
                            val mergedPreamp = (if (peqEnabled) peqPreamp else 0f) +
                                (if (squigEnabled) squigPreamp else 0f)
                            val anyEnabled = peqEnabled || squigEnabled
                            setParametricEqCascade(anyEnabled, sampleRate.toDouble(), mergedPreamp.toDouble(), mergedBands.toList())
                        } else {
                            // Fallback for engines without native PEQ cascade:
                            // merge squig bands into the graphic-eq combined path.
                            // Phase mode first: it rebuilds the coefficient generator,
                            // so the nodes must be re-sent after it.
                            setEqPhaseMode(geqLinearPhase)
                            val combinedBandsStr = if (squigEnabled) {
                                val merged = ParametricEqBandList()
                                if (peqEnabled) merged.deserialize(peqBandsStr)
                                val squigBandList = ParametricEqBandList()
                                squigBandList.deserialize(squigBandsStr)
                                merged.addAll(squigBandList.toList())
                                merged.serialize()
                            } else peqBandsStr
                            val combinedPreamp = (if (peqEnabled) peqPreamp else 0f) +
                                (if (squigEnabled) squigPreamp else 0f)
                            setGraphicEqCombined(geqEnabled, geqBands, peqEnabled || squigEnabled, combinedBandsStr, combinedPreamp)
                        }
                        true
                    }
                    Constants.PREF_LOUDNESS -> {
                        if (supportsLoudnessCorrection()) {
                            // Apply user-tunable shelf/contour parameters
                            setLoudnessTuning(
                                lsFreq, lsSlope, lsRatio,
                                hsFreq, hsSlope, hsRatio,
                                isoBasePhon, isoQ
                            )
                            // Apply subsonic filter parameters
                            setLoudnessSubsonic(
                                subsonicEnabled, subsonicFreq, subsonicOrder, subsonicQ
                            )
                            // Enable/disable system volume tracking
                            setLoudnessAutoVolume(loudnessEnabled && loudnessAutoVolume)
                            // Determine the effective volume: auto-tracked or manual
                            val effectiveVolume = if (loudnessEnabled && loudnessAutoVolume)
                                getCurrentMediaVolumeDb() else loudnessVolume.toDouble()
                            setLoudnessCorrection(
                                loudnessEnabled, sampleRate.toDouble(),
                                loudnessRefLevel.toDouble(), loudnessRefOffset.toDouble(),
                                loudnessAttenuation.toDouble(), effectiveVolume,
                                loudnessMode
                            )
                            // LUFS targeting runs after loudness correction
                            setLufsNormalizer(
                                lufsEnabled, sampleRate.toDouble(),
                                lufsTarget, lufsMaxGain, lufsMode
                            )
                        } else {
                            true
                        }
                    }
                    Constants.PREF_FETCOMP -> {
                        setFetCompressor(
                            fetCompEnabled, sampleRate.toDouble(),
                            fetCompThreshold, fetCompRatio,
                            fetCompAttack, fetCompRelease, fetCompMakeup
                        )
                    }
                    Constants.PREF_CLARITY -> {
                        setViperClarity(
                            clarityEnabled, sampleRate.toDouble(),
                            clarityMode, clarityGain
                        )
                    }
                    Constants.PREF_FIELDSURROUND -> {
                        setFieldSurround(
                            fieldSurroundEnabled,
                            fieldSurroundStrength, fieldSurroundMid
                        )
                    }
                    Constants.PREF_PSYCHOACOUSTIC_BASS -> {
                        setPsychoacousticBass(
                            psychoBassEnabled, sampleRate.toDouble(),
                            psychoBassCutoff, psychoBassIntensity,
                            psychoBassOrder, psychoBassOriginal
                        )
                    }
                    Constants.PREF_STEREO_IMAGER -> {
                        setStereoImager(
                            imagerEnabled, sampleRate.toDouble(),
                            imagerLowWidth, imagerMidWidth, imagerHighWidth,
                            imagerLowXover, imagerHighXover
                        )
                    }
                    Constants.PREF_DIFFSURROUND -> {
                        setDiffSurround(
                            diffSurroundEnabled, sampleRate.toDouble(),
                            diffSurroundDelay, diffSurroundReverse,
                            diffSurroundMix, diffSurroundLp
                        )
                    }
                    Constants.PREF_VIPERBASS -> {
                        setViperBass(
                            viperBassEnabled, sampleRate.toDouble(),
                            viperBassMode, viperBassFreq, viperBassGain,
                            viperBassAntiPop, false
                        )
                    }
                    Constants.PREF_BASSMONO -> {
                        setViperBass(
                            bassMonoEnabled, sampleRate.toDouble(),
                            bassMonoMode, bassMonoFreq, bassMonoGain,
                            bassMonoAntiPop, true
                        )
                    }
                    Constants.PREF_TUBESIM -> {
                        setTubeSimulator(
                            tubeSimEnabled, sampleRate.toDouble(),
                            tubeSimModel, tubeSimDrive, tubeSimMix
                        )
                    }
                    Constants.PREF_ANALOGX -> {
                        setAnalogX(analogXEnabled, sampleRate.toDouble(), analogXMode)
                    }
                    Constants.PREF_DYN_SYSTEM -> {
                        setDynamicSystem(
                            dynSysEnabled, sampleRate.toDouble(),
                            dynSysStrength, dynSysXLow, dynSysXHigh,
                            dynSysYLow, dynSysYHigh, dynSysSideLow, dynSysSideHigh
                        )
                    }
                    Constants.PREF_MBC -> {
                        setMbc(mbcEnabled, sampleRate.toDouble(), mbcParams)
                    }
                    Constants.PREF_AGC -> {
                        setViperAgc(
                            agcEnabled, sampleRate.toDouble(),
                            agcTarget, agcMaxBoost
                        )
                    }
                    Constants.PREF_CURE -> {
                        setCure(cureEnabled, sampleRate.toDouble(), cureLevel)
                    }
                    Constants.PREF_TAPE -> {
                        setTape(
                            tapeEnabled, sampleRate.toDouble(),
                            tapeWow, tapeFlutter, tapeSaturation,
                            tapeBias, tapeHeadBump, tapeMix
                        )
                    }
                    Constants.PREF_VOICE_ISOLATION -> {
                        setVoiceIsolation(
                            voiceIsolationEnabled, sampleRate.toDouble(),
                            voiceIsolationReduction, voiceIsolationVoiceReduction,
                            voiceIsolationBoost, voiceIsolationAuto, voiceIsolationModel,
                            voiceIsolationChannelMode
                        )
                    }
                    Constants.PREF_CONVOLVER -> {
                        val mappedFile = ConvolverSampleRateFiles.resolve(
                            convolverSampleRateFiles,
                            sampleRate.toInt(),
                            convolverFile,
                        )
                        val selectedFile = mappedFile.takeIf {
                            File(FileLibraryPreference.createFullPathCompat(context, it)).isFile
                        } ?: convolverFile
                        setConvolver(convolverEnabled, selectedFile, convolverMode, convolverAdvImp)
                    }
                    else -> true
                }

                if(!result) {
                    Timber.e("Failed to apply $it")
                }
            }

            cache.markChangesAsCommitted()
            Timber.i("Preferences synchronized")
        }
    }

    fun setMultiEqualizer(enable: Boolean, filterType: Int, interpolationMode: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(30)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setFirEqualizer: malformed EQ string")
                return false
            }
            doubleArray[i] = number
        }

        return setMultiEqualizerInternal(enable, filterType, interpolationMode, doubleArray)
    }

    fun setCompander(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: String): Boolean
    {
        val doubleArray = DoubleArray(14)
        val array = bands.split(";")
        for((i, str) in array.withIndex())
        {
            val number = str.toDoubleOrNull()
            if(number == null) {
                Timber.e("setCompander: malformed string")
                return false
            }
            doubleArray[i] = number
        }

        return setCompanderInternal(enable, timeConstant, granularity, tfTransforms, doubleArray)
    }

    fun setVdc(enable: Boolean, vdcPath: String): Boolean
    {
        val fullPath = FileLibraryPreference.createFullPathCompat(context, vdcPath)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setVdc: file does not exist")
            setVdcInternal(false, "")
            return true /* non-critical */
        }

        return safeFileReader(fullPath)?.use {
            setVdcInternal(enable, it.readText())
        } ?: false
    }

    /**
     * The Binaural upmix needs a head set before it can do anything. It comes
     * from a small prepared copy; when there is none yet, the set is read in
     * the background (in an isolated helper process) and the effect stays off
     * until [Constants.ACTION_BINAURAL_SET_READY] brings this back here.
     */
    fun setBinaural(
        enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float,
        source: String, file: String, evenOut: Boolean, speakerOff: Boolean,
    ): Boolean {
        val group = routingObserver?.currentDevice?.group
        val onSpeakers = speakerOff &&
            (group == RoutingObserver.DeviceGroup.SPEAKER || group == RoutingObserver.DeviceGroup.HDMI)
        if (!enable || onSpeakers)
            return setBinauralInternal(false, amount, width, surround, height, room, null)
        val src = BinauralSets.source(context, source, file)
            ?: return setBinauralInternal(false, amount, width, surround, height, room, null)
        val set = BinauralSets.cached(context, src, evenOut)
        if (set == null) {
            BinauralSets.request(context, src, evenOut)
            return setBinauralInternal(false, amount, width, surround, height, room, null)
        }
        // Before the first stream the rate is not known yet; the engine runs
        // at 48 kHz until then, and a rate change brings this back.
        val rate = sampleRate.toInt().takeIf { it in 8000..384000 } ?: 48000
        val forRate = BinauralSets.forRate(set, rate)
        if (forRate == null) {
            Timber.e("setBinaural: could not bring the set to $rate Hz")
            return setBinauralInternal(false, amount, width, surround, height, room, null)
        }
        return setBinauralInternal(true, amount, width, surround, height, room, forRate)
    }

    /**
     * [set] is null when switching off; otherwise it is loaded (if it is not
     * the one already loaded) before the switch goes on.
     */
    protected abstract fun setBinauralInternal(
        enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float,
        set: BinauralSets.ForRate?,
    ): Boolean

    /**
     * The IEM spatial renderer takes (id, value, value, value) commands, the
     * 0x12000 block it shares with the root-mode effect. Structural changes
     * (encoder, render mode, order, headphone EQ) go first so the engine
     * rebuilds once, the switch goes last so nothing runs half configured.
     */
    fun setIem(
        enable: Boolean, encoderMode: Int, renderMode: Int, order: Int, headphoneEq: Int,
        widthDeg: Float, yawDeg: Float, wetPercent: Float, outputGainDb: Float,
        limiterEnabled: Boolean, limiterCeilingDb: Float,
    ): Boolean {
        var ok = true
        ok = setIemParam(Constants.PARAM_IEM_ENCODER_MODE, encoderMode, 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_RENDER_MODE, renderMode, 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_ORDER, order, 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_HEADPHONE_EQ, headphoneEq, 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_STEREO_WIDTH, (widthDeg * 100).roundToInt(), 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_ROTATION_YAW, (yawDeg * 100).roundToInt(), 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_WET, wetPercent.roundToInt(), 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_OUTPUT_GAIN, (outputGainDb * 10).roundToInt(), 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_LIMITER_ENABLE, if (limiterEnabled) 1 else 0, 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_LIMITER_CEILING, (limiterCeilingDb * 100).roundToInt(), 0, 0) && ok
        ok = setIemParam(Constants.PARAM_IEM_ENABLE, if (enable) 1 else 0, 0, 0) && ok
        return ok
    }

    protected abstract fun setIemParam(param: Int, v1: Int, v2: Int, v3: Int): Boolean

    fun setConvolver(enable: Boolean, impulseResponsePath: String, optimizationMode: Int, waveEditStr: String): Boolean
    {
        val path = FileLibraryPreference.createFullPathCompat(context, impulseResponsePath)
        val targetSampleRate = sampleRate.toInt()

        // Handle disabled state before everything else
        if(!enable || !File(path).exists() || File(path).isDirectory) {
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            return true
        }

        val advConv = waveEditStr.split(";")
        val advSetting = IntArray(6)
        advSetting.fill(0)
        advSetting[0] = -80
        advSetting[1] = -100
        try
        {
            if (advConv.size == 6)
            {
                for (i in advConv.indices) advSetting[i] = Integer.valueOf(advConv[i])
            }
            else {
                Timber.w("setConvolver: AdvImp setting has the wrong size (${advConv.size})")
                callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
            }
        }
        catch(ex: NumberFormatException) {
            Timber.e("setConvolver: NumberFormatException while parsing AdvImp setting. Using defaults.")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        val info = IntArray(4)
        val imp = JdspImpResToolbox.ReadImpulseResponseToFloat(
            path,
            targetSampleRate,
            info,
            optimizationMode,
            advSetting
        )

        if(imp == null) {
            Timber.e("setConvolver: Failed to read IR")
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.Corrupted)
            return false
        }

        // check frame count
        if(info[1] == 0) {
            Timber.e("setConvolver: IR has no frames")
            setConvolverInternal(false, FloatArray(0), 0, 0, 0, targetSampleRate)
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.NoFrames)
            return false
        }

        // check if advSetting was invalid
        if(info[3] == 0) {
            Timber.w("setConvolver: advSetting was invalid")
            callbacks?.onConvolverParseError(ProcessorMessage.ConvolverErrorCode.AdvParamsInvalid)
        }

        return setConvolverInternal(true, imp, info[0], info[1], info[2], targetSampleRate)
    }

    fun setGraphicEq(enable: Boolean, bands: String): Boolean
    {
        // Sanity check
        if(!bands.contains("GraphicEQ:", true)) {
            Timber.e("setGraphicEq: malformed string")
            setGraphicEqInternal(false, "")
            return false
        }

        return setGraphicEqInternal(enable, bands)
    }

    fun setGraphicEqCombined(
        geqEnabled: Boolean, geqBands: String,
        peqEnabled: Boolean, peqBandsStr: String,
        peqPreamp: Float = 0f
    ): Boolean {
        val peqBands = ParametricEqBandList()
        peqBands.deserialize(peqBandsStr)
        val hasPeqBands = peqEnabled && peqBands.isNotEmpty()
        // Per-channel PEQ responses: LEFT → L+L+R bands, RIGHT → R+L+R bands
        val leftPeqResponse = if (hasPeqBands) {
            val sr = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0
            BiquadUtils.computeCombinedResponse(peqBands, numPoints = 512, sampleRate = sr, channel = ParametricEqChannel.LEFT)
        } else {
            emptyList()
        }
        val rightPeqResponse = if (hasPeqBands) {
            val sr = if (sampleRate > 0f) sampleRate.toDouble() else 48000.0
            BiquadUtils.computeCombinedResponse(peqBands, numPoints = 512, sampleRate = sr, channel = ParametricEqChannel.RIGHT)
        } else {
            emptyList()
        }

        val hasGeq = geqEnabled && geqBands.contains("GraphicEQ:", true)
        val anyEnabled = hasGeq || leftPeqResponse.isNotEmpty() || rightPeqResponse.isNotEmpty()
        if (!anyEnabled) {
            return setGraphicEqInternal(false, "")
        }

        val preampOffset = if (hasPeqBands) peqPreamp.toDouble() else 0.0
        val geqNodes = if (hasGeq) parseGeqNodes(geqBands) else emptyList()

        val leftString = buildChannelGraphicEqString(
            peqResponse = leftPeqResponse,
            otherPeqResponse = rightPeqResponse,
            geqBands = geqBands,
            geqNodes = geqNodes,
            hasGeq = hasGeq,
            preampOffset = preampOffset
        )
        val rightString = buildChannelGraphicEqString(
            peqResponse = rightPeqResponse,
            otherPeqResponse = leftPeqResponse,
            geqBands = geqBands,
            geqNodes = geqNodes,
            hasGeq = hasGeq,
            preampOffset = preampOffset
        )

        // Two different curves go to the engine as one per ear; the native
        // path loads them into the 2x2 convolver it has always had. The
        // joined payload is still built for callers that only understand a
        // single string (Android EQ direct mode splits it again).
        if (leftString != null && rightString != null && leftString != rightString) {
            return setGraphicEqStereoInternal(true, leftString, rightString)
        }
        val graphicEqPayload = leftString ?: rightString ?: ""

        return setGraphicEqInternal(graphicEqPayload.isNotBlank(), graphicEqPayload)
    }

    private fun buildChannelGraphicEqString(
        peqResponse: List<Pair<Double, Double>>,
        otherPeqResponse: List<Pair<Double, Double>>,
        geqBands: String,
        geqNodes: List<Pair<Double, Double>>,
        hasGeq: Boolean,
        preampOffset: Double
    ): String? {
        // A channel without its own PEQ bands still gets the preamp, so both sides stay level-matched
        val flatPeq = otherPeqResponse.map { it.first to 0.0 }
        return when {
            peqResponse.isNotEmpty() && hasGeq -> mergeGeqWithPeq(geqNodes, peqResponse, preampOffset)
            peqResponse.isNotEmpty() -> BiquadUtils.toGraphicEqString(peqResponse, preampOffset)
            flatPeq.isNotEmpty() && hasGeq -> mergeGeqWithPeq(geqNodes, flatPeq, preampOffset)
            hasGeq -> geqBands
            flatPeq.isNotEmpty() -> BiquadUtils.toGraphicEqString(flatPeq, preampOffset)
            else -> null
        }
    }

    private fun parseGeqNodes(geqBands: String): List<Pair<Double, Double>> {
        val geqNodes = mutableListOf<Pair<Double, Double>>()
        val content = geqBands.replace("GraphicEQ:", "").trim()
        content.split(";").map { it.trim() }.filter { it.isNotBlank() }.forEach { s ->
            val parts = s.split(" ").filter { it.isNotBlank() }
            val freq = parts.getOrNull(0)?.toDoubleOrNull()
            val gain = parts.getOrNull(1)?.toDoubleOrNull()
            if (freq != null && gain != null) {
                geqNodes.add(Pair(freq, gain))
            }
        }
        geqNodes.sortBy { it.first }
        return geqNodes
    }

    private fun mergeGeqWithPeq(
        geqNodes: List<Pair<Double, Double>>,
        peqResponse: List<Pair<Double, Double>>,
        preampOffset: Double = 0.0
    ): String {
        val sb = StringBuilder("GraphicEQ: ")
        for ((peqFreq, peqGain) in peqResponse) {
            val geqGain = interpolateGeq(geqNodes, peqFreq)
            sb.append("${dfMergeFreq.format(peqFreq)} ${dfMergeGain.format(peqGain + geqGain + preampOffset)}; ")
        }

        return sb.toString()
    }

    protected fun buildStereoGraphicEqPayload(leftBands: String, rightBands: String): String {
        return leftBands.trim() + STEREO_GRAPHIC_EQ_SPLIT + rightBands.trim()
    }

    private fun interpolateGeq(nodes: List<Pair<Double, Double>>, freq: Double): Double {
        if (nodes.isEmpty()) return 0.0
        if (freq <= nodes.first().first) return nodes.first().second
        if (freq >= nodes.last().first) return nodes.last().second

        // Find surrounding nodes and do log-linear interpolation
        for (i in 0 until nodes.size - 1) {
            val (f0, g0) = nodes[i]
            val (f1, g1) = nodes[i + 1]
            if (freq in f0..f1) {
                if (f1 <= f0) return g0
                val logF = kotlin.math.ln(freq)
                val logF0 = kotlin.math.ln(f0)
                val logF1 = kotlin.math.ln(f1)
                val t = (logF - logF0) / (logF1 - logF0)
                return g0 + t * (g1 - g0)
            }
        }
        return 0.0
    }

    fun setLiveprog(enable: Boolean, path: String): Boolean
    {
        val fullPath = FileLibraryPreference.createFullPathCompat(context, path)

        if(!File(fullPath).exists() || File(fullPath).isDirectory) {
            Timber.w("setLiveprog: file does not exist")
            return setLiveprogInternal(false, "", "")
        }

        return safeFileReader(fullPath)?.use {
            val name = File(fullPath).name
            setLiveprogInternal(enable, name, it.readText())
        } ?: false
    }

    private fun safeFileReader(path: String) =
        try { FileReader(path) }
        catch (ex: FileNotFoundException) {
            /* Exception may occur when old presets created with version <1.4.3 are swapped
               between root, rootless, debug, or release builds due to path name differences. */
            Timber.w(ex)
            null
        }

    // Effect config
    abstract fun setOutputControl(enable: Boolean, threshold: Float, release: Float, postGain: Float): Boolean

    /**
     * Mono downmix, the last stage of the whole chain (issue #6). Balance is
     * -100..100 %; a negative value attenuates the right channel before the
     * sum, so an uneven stereo mix can be evened out in mono.
     */
    abstract fun setMonoDownmix(enable: Boolean, balance: Float): Boolean

    // Smooth volume (root mode): separate output gain stage that stays active
    // even when the user disables the output control card
    open fun setSmoothVolumeDb(db: Double): Boolean = false

    // The level smooth volume holds the playback at, in dB under the held
    // media volume index (port of 659c5293). While smooth volume holds, the
    // system index stays put and the level moves under it, so the loudness
    // correction follows index + held level. 0 when smooth volume is not
    // holding.
    open fun setSmoothVolumeHoldDb(db: Double) {}
    abstract fun setReverb(enable: Boolean, preset: Int): Boolean
    abstract fun setCrossfeed(enable: Boolean, mode: Int): Boolean
    abstract fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean
    abstract fun setBassBoost(enable: Boolean, maxGain: Float): Boolean
    abstract fun setStereoEnhancement(enable: Boolean, level: Float): Boolean
    abstract fun setVacuumTube(enable: Boolean, level: Float): Boolean
    abstract fun setHarmonicExpander(enable: Boolean, harmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean
    abstract fun setSubHarmonicExpander(enable: Boolean, subHarmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean
    abstract fun setNosR2R(enable: Boolean, targetRate: Double, bitDepth: Int,
                           resistorTolerance: Double, deviationGrowth: Int,
                           harmony: Int, serialNumber: Long,
                           jitterAmount: Double, harmonicsAmount: Double, invertPhase: Boolean): Boolean

    protected abstract fun setMultiEqualizerInternal(enable: Boolean, filterType: Int, interpolationMode: Int, bands: DoubleArray): Boolean
    protected abstract fun setCompanderInternal(enable: Boolean, timeConstant: Float, granularity: Int, tfTransforms: Int, bands: DoubleArray): Boolean
    protected abstract fun setVdcInternal(enable: Boolean, vdc: String): Boolean
    protected abstract fun setConvolverInternal(
        enable: Boolean,
        impulseResponse: FloatArray,
        irChannels: Int,
        irFrames: Int,
        irCrc: Int,
        irSampleRate: Int,
    ): Boolean
    protected abstract fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean

    /**
     * FIR equalizer phase mode: false = minimum phase (no added latency),
     * true = linear phase (constant group delay). Rebuilding the coefficient
     * generator invalidates the current filter, so implementations must
     * expect the node string to be re-sent right after this call.
     */
    abstract fun setEqPhaseMode(linearPhase: Boolean): Boolean

    /**
     * One curve per ear. Only called when the combined PEQ/GEQ response
     * actually differs between channels; everything else keeps going through
     * [setGraphicEqInternal], so the ordinary case is untouched.
     *
     * Root mode has no way to send two curves: its buffered payload carries
     * one string and the effect library applies it to both ears, so its
     * override folds them back into one and says so rather than applying a
     * correction meant for one ear to both.
     */
    protected abstract fun setGraphicEqStereoInternal(enable: Boolean, bandsLeft: String, bandsRight: String): Boolean
    protected abstract fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean

    // Time-domain parametric EQ (biquad cascade, all 8 filter types, L+R/L/R per band)
    abstract fun setParametricEqCascade(
        enable: Boolean,
        sampleRate: Double,
        preampDb: Double,
        bands: List<me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand>
    ): Boolean

    // Dynamic EQ: per-band frequency-dependent dynamics.
    // mix is dry/wet in percent (0..100); msMode is 0 = stereo, 1 = mid, 2 = side.
    abstract fun setDynamicEq(
        enable: Boolean,
        sampleRate: Double,
        bands: List<DynamicEqBand>,
        mix: Float,
        msMode: Int
    ): Boolean

    // Loudness correction (Fletcher-Munson compensation, local engine only)
    // mode: 0 = classic (Fletcher-Munson two-shelf), 1 = ISO 226:2023 (29-band)
    abstract fun setLoudnessCorrection(
        enable: Boolean,
        sampleRate: Double,
        referenceLevel: Double,
        referenceOffset: Double,
        attenuation: Double,
        currentVolumeDb: Double,
        mode: Int
    ): Boolean

    // Push a volume-only update without full reconfiguration.
    open fun setLoudnessCorrectionVolume(currentVolumeDb: Double): Boolean = false

    // Set user-tunable loudness shelf/contour parameters.
    open fun setLoudnessTuning(
        lsFreq: Double, lsSlope: Double, lsRatio: Double,
        hsFreq: Double, hsSlope: Double, hsRatio: Double,
        isoBasePhon: Double, isoQ: Double
    ): Boolean = false

    // Set subsonic (infrasonic) high-pass filter for loudness module.
    open fun setLoudnessSubsonic(
        enable: Boolean, freq: Double, order: Int, qFactor: Double
    ): Boolean = false

    // LUFS normalizer: BS.1770 integrated-loudness targeting with K-weighting
    // and gating. mode: 0 = slow, 1 = normal, 2 = fast gain smoothing.
    open fun setLufsNormalizer(
        enable: Boolean,
        sampleRate: Double,
        targetLufs: Double,
        maxGainDb: Double,
        mode: Int
    ): Boolean = false

    // ViPER extras (ported from RootlessViPER4Android).
    // FET compressor: peak-sensing log-domain gain computer.
    open fun setFetCompressor(
        enable: Boolean,
        sampleRate: Double,
        thresholdDb: Double,
        ratio: Double,
        attackMs: Double,
        releaseMs: Double,
        makeupDb: Double
    ): Boolean = false

    // ViPER Clarity: transient sharpening + 4.5 kHz high shelf.
    // mode: 0 = natural, 1 = natural + shelf, 2 = shelf.
    open fun setViperClarity(
        enable: Boolean,
        sampleRate: Double,
        mode: Int,
        gainDb: Double
    ): Boolean = false

    // Field Surround: mid/side reshaping.
    open fun setFieldSurround(
        enable: Boolean,
        strengthPct: Double,
        midImagePct: Double
    ): Boolean = false

    // Psychoacoustic bass: low band + regenerated harmonics for small speakers.
    // cutoffHz: 60..150, intensity: 0..1, harmonicOrder: 2..5, originalLevel: 0..1.
    open fun setPsychoacousticBass(
        enable: Boolean,
        sampleRate: Double,
        cutoffHz: Double,
        intensity: Double,
        harmonicOrder: Int,
        originalLevel: Double
    ): Boolean = false

    // Three-band stereo imager. widths: 0..2 per band, crossovers in Hz.
    open fun setStereoImager(
        enable: Boolean,
        sampleRate: Double,
        lowWidth: Double,
        midWidth: Double,
        highWidth: Double,
        lowCrossoverHz: Double,
        highCrossoverHz: Double
    ): Boolean = false

    // Differential surround: delayed, filtered side signal out of phase.
    // delayMs: 1..20, wetDryMix: 0..1, lpCutoffHz: 0 (off) or 20..20000.
    open fun setDiffSurround(
        enable: Boolean,
        sampleRate: Double,
        delayMs: Double,
        reverse: Boolean,
        wetDryMix: Double,
        lpCutoffHz: Double
    ): Boolean = false

    // ViPER bass enhancement; mono = BassMono variant. mode 0..2,
    // freqHz 15..150, gain 0.5..10 linear.
    open fun setViperBass(
        enable: Boolean,
        sampleRate: Double,
        mode: Int,
        freqHz: Double,
        gain: Double,
        antiPop: Boolean,
        mono: Boolean
    ): Boolean = false

    // Quadric tube simulator: model 0..2, drive/mix 0..1.
    open fun setTubeSimulator(
        enable: Boolean,
        sampleRate: Double,
        model: Int,
        drive: Double,
        mix: Double
    ): Boolean = false

    // AnalogX coloration: mode 0..2.
    open fun setAnalogX(
        enable: Boolean,
        sampleRate: Double,
        mode: Int
    ): Boolean = false

    // Dynamic System: sub-band bass impact.
    open fun setDynamicSystem(
        enable: Boolean,
        sampleRate: Double,
        strength: Double,
        xLowHz: Double,
        xHighHz: Double,
        yLowHz: Double,
        yHighHz: Double,
        sideGainLow: Double,
        sideGainHigh: Double
    ): Boolean = false

    // 5-band multiband compressor; params laid out per mbc.h (89 floats).
    open fun setMbc(
        enable: Boolean,
        sampleRate: Double,
        params: FloatArray
    ): Boolean = false

    // AGC: slow envelope follower driving an even slower gain glide.
    open fun setViperAgc(
        enable: Boolean,
        sampleRate: Double,
        targetPct: Double,
        maxBoostDb: Double
    ): Boolean = false

    // Cure: auditory-protection crossfeed. level: 0 / 1 / 2.
    open fun setCure(
        enable: Boolean,
        sampleRate: Double,
        level: Int
    ): Boolean = false

    // Vintage tape: wow, flutter, saturation, bias, head bump.
    // bias: -100..100 (negative = brighter), headBump: 0..9 dB.
    open fun setTape(
        enable: Boolean,
        sampleRate: Double,
        wowPct: Double,
        flutterPct: Double,
        saturationPct: Double,
        biasPct: Double,
        headBumpDb: Double,
        mixPct: Double
    ): Boolean = false

    // Voice isolation: streaming ML enhancer (rootless engine only).
    // reductionPct/voiceReductionPct: 0..100 background/voice attenuation, boostDb: 0..6 voice gain.
    // channelModeKey: auto | mono | stereo — mono runs one shared chain on the downmix.
    open fun setVoiceIsolation(
        enable: Boolean,
        sampleRate: Double,
        reductionPct: Double,
        voiceReductionPct: Double,
        boostDb: Double,
        autoMode: Boolean,
        modelKey: String,
        channelModeKey: String = IsolationChannelMode.AUTO.key
    ): Boolean = false

    /** Whether this engine can run the ML Voice Isolation stage in its own process. */
    open fun supportsVoiceIsolation(): Boolean = false

    /** True while the Voice Isolation stage is actually processing blocks. */
    open fun isVoiceIsolationActive(): Boolean = false

    /** Duration of one enhancer hop in milliseconds; 0 when the stage is inactive. */
    open fun voiceIsolationHopMs(): Float = 0f

    // Enable/disable automatic system media volume tracking for loudness correction.
    open fun setLoudnessAutoVolume(enable: Boolean) {}

    // Get the current system media volume in dB (for auto-volume mode).
    open fun getCurrentMediaVolumeDb(): Double = 0.0

    // Feature support
    abstract fun supportsEelVmAccess(): Boolean
    abstract fun supportsCustomCrossfeed(): Boolean

    /** Whether this engine supports the time-domain parametric EQ biquad cascade */
    open fun supportsParametricEqCascade(): Boolean = false

    /** Whether this engine supports loudness correction */
    open fun supportsLoudnessCorrection(): Boolean = false

    // EEL VM utilities
    abstract fun enumerateEelVariables(): ArrayList<EelVmVariable>
    abstract fun manipulateEelVariable(name: String, value: Float): Boolean
    abstract fun freezeLiveprogExecution(freeze: Boolean)

    protected inner class DummyCallbacks : JamesDspWrapper.JamesDspCallbacks
    {
        override fun onLiveprogOutput(message: String) {}
        override fun onLiveprogExec(id: String) {}
        override fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?) {}
        override fun onVdcParseError() {}
        override fun onConvolverParseError(errorCode: ProcessorMessage.ConvolverErrorCode) {}
    }

    companion object {
        /** Separates the left and right curve when a GraphicEQ payload differs per channel. */
        const val STEREO_GRAPHIC_EQ_SPLIT = "\n#CHANNEL_SPLIT#\n"
        private val dfMergeFreq = java.text.DecimalFormat("0.00", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))
        private val dfMergeGain = java.text.DecimalFormat("0.000000", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ENGLISH))
    }
}
