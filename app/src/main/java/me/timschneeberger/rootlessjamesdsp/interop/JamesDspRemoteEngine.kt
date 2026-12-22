package me.timschneeberger.rootlessjamesdsp.interop

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.audiofx.AudioEffect
import android.media.audiofx.AudioEffectHidden
import me.timschneeberger.rootlessjamesdsp.MainApplication
import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.getParameterInt
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameter
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameterCharBuffer
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameterFloatArray
import me.timschneeberger.rootlessjamesdsp.utils.extensions.AudioEffectExtensions.setParameterImpulseResponseBuffer
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.showAlert
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.crc
import me.timschneeberger.rootlessjamesdsp.utils.extensions.toShort
import timber.log.Timber
import java.util.UUID
import kotlin.math.roundToInt

class JamesDspRemoteEngine(
    context: Context,
    val sessionId: Int,
    val priority: Int,
    callbacks: JamesDspWrapper.JamesDspCallbacks? = null,
) : JamesDspBaseEngine(context, callbacks) {

    private var convolverSampleRate = 0
    /** Rate the head set on the effect was made for; 0 while none is. */
    private var binauralSampleRate = 0
    private var lastEqLinearPhase: Boolean? = null
    private var forceGraphicEqUpload = false

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Constants.ACTION_SAMPLE_RATE_UPDATED -> syncWithPreferences(arrayOf(Constants.PREF_CONVOLVER, Constants.PREF_PEQ, Constants.PREF_DYNAMICEQ, Constants.PREF_LOUDNESS, Constants.PREF_BINAURAL))
                Constants.ACTION_PREFERENCES_UPDATED -> syncWithPreferences()
                Constants.ACTION_SQUIG_PEQ_CHANGED -> syncWithPreferences(arrayOf(Constants.PREF_SQUIG, Constants.PREF_PEQ))
                Constants.ACTION_BINAURAL_SET_READY -> syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
                Constants.ACTION_SERVICE_RELOAD_LIVEPROG -> syncWithPreferences(arrayOf(Constants.PREF_LIVEPROG))
                Constants.ACTION_SERVICE_HARD_REBOOT_CORE -> rebootEngine()
                Constants.ACTION_SERVICE_SOFT_REBOOT_CORE -> { clearCache(); syncWithPreferences() }
            }
        }
    }

    var effect: AudioEffectHidden? = createEffect()

    override var enabled: Boolean
        set(value) { effect?.enabled = value }
        get() = effect?.enabled ?: false

    override var sampleRate: Float
        get() {
            super.sampleRate = effect.getParameterInt(20001)?.toFloat() ?: -0f
            return super.sampleRate
        }
        set(_){}

    init {
        syncWithPreferences()

        val filter = IntentFilter()
        filter.addAction(Constants.ACTION_PREFERENCES_UPDATED)
        filter.addAction(Constants.ACTION_SAMPLE_RATE_UPDATED)
        filter.addAction(Constants.ACTION_SQUIG_PEQ_CHANGED)
        filter.addAction(Constants.ACTION_BINAURAL_SET_READY)
        filter.addAction(Constants.ACTION_SERVICE_RELOAD_LIVEPROG)
        filter.addAction(Constants.ACTION_SERVICE_HARD_REBOOT_CORE)
        filter.addAction(Constants.ACTION_SERVICE_SOFT_REBOOT_CORE)
        context.registerLocalReceiver(broadcastReceiver, filter)
    }

    private fun createEffect(): AudioEffectHidden {
        return try {
            AudioEffectHidden(EFFECT_TYPE_CUSTOM, EFFECT_JAMESDSP, priority, sessionId)
        } catch (e: Exception) {
            Timber.e("Failed to create JamesDSP effect")
            Timber.e(e)
            throw IllegalStateException(e)
        }
    }

    private fun checkEngine() {
        if (!isPidValid) {
            Timber.e("PID ($pid) for session $sessionId invalid. Engine probably crashed or detached.")
            context.toast("Engine crashed. Rebooting JamesDSP.", false)
            rebootEngine()
        }

        if (isSampleRateAbnormal) {
            Timber.e("PID ($pid) for session $sessionId invalid. Engine crashed.")
            context.toast("Abnormal sampling rate. Rebooting JamesDSP.", false)
            rebootEngine()
        }
    }

    private fun rebootEngine() {
        try {
            effect?.release()
            effect = createEffect()
        }
        catch (ex: IllegalStateException) {
            Timber.e("Failed to re-instantiate JamesDSP effect")
            Timber.e(ex.cause)
            effect = null
            return
        }
    }

    override fun syncWithPreferences(forceUpdateNamespaces: Array<String>?) {
        if(effect == null) {
            Timber.d("Rejecting update due to disposed engine")
            return
        }

        checkEngine()
        super.syncWithPreferences(forceUpdateNamespaces)
    }

    override fun close() {
        context.unregisterLocalReceiver(broadcastReceiver)
        effect?.release()
        effect = null
        super.close()
    }

    override fun setOutputControl(enable: Boolean, threshold: Float, release: Float, postGain: Float): Boolean {
        return effect.setParameterFloatArray(
            1500,
            floatArrayOf(threshold, release, postGain, if (enable) 1f else 0f)
        ) == AudioEffect.SUCCESS
    }

    override fun setMonoDownmix(enable: Boolean, balance: Float): Boolean {
        return effect.setParameterFloatArray(
            1312,
            floatArrayOf(if (enable) 1f else 0f, balance)
        ) == AudioEffect.SUCCESS
    }

    override fun setSmoothVolumeDb(db: Double): Boolean {
        return effect.setParameterFloatArray(
            1501,
            floatArrayOf(db.toFloat())
        ) == AudioEffect.SUCCESS
    }

    override fun setCompanderInternal(
        enable: Boolean,
        timeConstant: Float,
        granularity: Int,
        tfTransforms: Int,
        bands: DoubleArray
    ): Boolean {
        return (effect.setParameterFloatArray(
            115,
            floatArrayOf(timeConstant, granularity.toFloat(), tfTransforms.toFloat()) + bands.map { it.toFloat() }
        ) == AudioEffect.SUCCESS) and (effect.setParameter(1200, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setReverb(enable: Boolean, preset: Int): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(128, preset.toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1203, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setCrossfeed(enable: Boolean, mode: Int): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(188, mode.toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1208, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setCrossfeedCustom(enable: Boolean, fcut: Int, feed: Int): Boolean {
        throw UnsupportedOperationException()
    }

    override fun setBassBoost(enable: Boolean, maxGain: Float): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(112, maxGain.roundToInt().toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1201, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setStereoEnhancement(enable: Boolean, level: Float): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(137, level.roundToInt().toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1204, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setVacuumTube(enable: Boolean, level: Float): Boolean {
        var ret = true
        if (enable)
            ret = effect.setParameter(150, (level * 1000).roundToInt().toShort()) == AudioEffect.SUCCESS
        return ret and (effect.setParameter(1206, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setHarmonicExpander(enable: Boolean, harmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean {
        if (enable) {
            val gains = FloatArray(9)
            for (i in harmonicGains.indices) gains[i] = harmonicGains[i]
            val data = FloatArray(11)
            for (i in 0 until 9) data[i] = gains[i]
            data[9] = crossoverFreq
            data[10] = mix
            val configResult = effect.setParameterFloatArray(1305, data) == AudioEffect.SUCCESS
            val enableResult = effect.setParameter(1216, enable.toShort()) == AudioEffect.SUCCESS
            return configResult && enableResult
        }
        return effect.setParameter(1216, enable.toShort()) == AudioEffect.SUCCESS
    }

    override fun setSubHarmonicExpander(enable: Boolean, subHarmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean {
        if (enable) {
            val gains = FloatArray(9)
            for (i in subHarmonicGains.indices) gains[i] = subHarmonicGains[i]
            val data = FloatArray(11)
            for (i in 0 until 9) data[i] = gains[i]
            data[9] = crossoverFreq
            data[10] = mix
            val configResult = effect.setParameterFloatArray(1306, data) == AudioEffect.SUCCESS
            val enableResult = effect.setParameter(1217, enable.toShort()) == AudioEffect.SUCCESS
            return configResult && enableResult
        }
        return effect.setParameter(1217, enable.toShort()) == AudioEffect.SUCCESS
    }

    override fun setNosR2R(enable: Boolean, targetRate: Double, bitDepth: Int,
                           resistorTolerance: Double, deviationGrowth: Int,
                           harmony: Int, serialNumber: Long,
                           jitterAmount: Double, harmonicsAmount: Double, invertPhase: Boolean): Boolean {
        if (enable) {
            val data = FloatArray(11)
            data[0] = targetRate.toFloat()
            data[1] = bitDepth.toFloat()
            data[2] = resistorTolerance.toFloat()
            data[3] = deviationGrowth.toFloat()
            data[4] = harmony.toFloat()
            data[5] = (serialNumber and 0xFFFFFFFFL).toFloat()
            data[6] = (serialNumber ushr 32).toFloat()
            data[7] = jitterAmount.toFloat()
            data[8] = harmonicsAmount.toFloat()
            data[9] = if (invertPhase) 1f else 0f
            data[10] = 0f
            val configResult = effect.setParameterFloatArray(1307, data) == AudioEffect.SUCCESS
            val enableResult = effect.setParameter(1218, enable.toShort()) == AudioEffect.SUCCESS
            return configResult && enableResult
        }
        return effect.setParameter(1218, enable.toShort()) == AudioEffect.SUCCESS
    }

    override fun setMultiEqualizerInternal(
        enable: Boolean,
        filterType: Int,
        interpolationMode: Int,
        bands: DoubleArray,
    ): Boolean {
        var ret = true

        if (enable) {
            val properties = floatArrayOf(
                filterType.toFloat(),
                if(interpolationMode == 1) 1.0f else -1.0f
            ) + bands.map { it.toFloat() }
            ret = effect.setParameterFloatArray(116, properties) == AudioEffect.SUCCESS
        }

        return ret and (effect.setParameter(1202, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setVdcInternal(enable: Boolean, vdc: String): Boolean {
        val prevCrc = this.ddcHash
        val currentCrc = vdc.crc()

        Timber.i("VDC hash before: $prevCrc, current: $currentCrc")
        if (prevCrc != currentCrc && enable) {
            effect.setParameterCharBuffer(12001, 10009, vdc)
            effect.setParameter(25001, currentCrc) // Commit hash
        }

        return effect.setParameter(1212, enable.toShort()) == AudioEffect.SUCCESS
    }

    override fun setConvolverInternal(
        enable: Boolean,
        impulseResponse: FloatArray,
        irChannels: Int,
        irFrames: Int,
        irCrc: Int,
        irSampleRate: Int,
    ): Boolean {

        convolverSampleRate = irSampleRate

        val prevCrc = this.convolverHash

        Timber.i("Convolver hash before: $prevCrc, current: $irCrc")
        if (prevCrc != irCrc && enable) {
            effect.setParameterImpulseResponseBuffer(12000, 10004, impulseResponse, irChannels)
            effect.setParameter(25003, irCrc) // Commit hash
        }

        return effect.setParameter(1205, enable.toShort()) == AudioEffect.SUCCESS
    }

    override fun setBinauralInternal(
        enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float,
        set: me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSets.ForRate?,
    ): Boolean {
        if (enable && set != null) {
            binauralSampleRate = set.fs
            val prev = this.binauralHash
            Timber.i("Binaural set hash before: $prev, current: ${set.hash}")
            if (prev != set.hash) {
                // Its own ids and buffer, so an impulse response and a head set
                // being sent at the same time cannot overwrite each other.
                effect.setParameterImpulseResponseBuffer(
                    PARAM_HRIR_PART, PARAM_HRIR_COMMIT, set.hrir, 0,
                    infoParameter = PARAM_HRIR_INFO,
                    info = intArrayOf(set.hrir.size, me.timschneeberger.rootlessjamesdsp.hrtf.BinauralSpeakers.COUNT,
                        set.taps, set.fs, set.cOff, partitionsFor(set.hrir.size)))
                effect.setParameter(PARAM_HRIR_HASH, set.hash)
            }
        } else {
            binauralSampleRate = 0
        }
        // The effect refuses the switch until a set has arrived.
        val paramsResult = if (enable)
            effect.setParameterFloatArray(PARAM_BINAURAL_PARAMS,
                floatArrayOf(amount, width, surround, height, room)) == AudioEffect.SUCCESS
        else true
        return paramsResult and (effect.setParameter(PARAM_BINAURAL_ENABLE, enable.toShort()) == AudioEffect.SUCCESS)
    }

    override fun setIemParam(param: Int, v1: Int, v2: Int, v3: Int): Boolean {
        // Three int values as a float payload; small integers are exact in
        // float32, and the effect casts them back.
        return effect.setParameterFloatArray(
            param, floatArrayOf(v1.toFloat(), v2.toFloat(), v3.toFloat())
        ) == AudioEffect.SUCCESS
    }

    fun reloadConvolverIfSampleRateChanged() {        val currentSampleRate = sampleRate.toInt()
        // The head set of the Binaural upmix is made for one rate too; the
        // effect plays nothing with a set for another rate until it is resent.
        if (currentSampleRate > 0 && binauralSampleRate > 0 && currentSampleRate != binauralSampleRate) {
            Timber.i("Binaural set rate changed from ${binauralSampleRate}Hz to ${currentSampleRate}Hz")
            syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
        }
        if (currentSampleRate > 0 && currentSampleRate != convolverSampleRate) {
            Timber.i(
                "Sample rate changed from ${convolverSampleRate}Hz to ${currentSampleRate}Hz; "
                + "re-syncing convolver, PEQ, and loudness with new sample rate"
            )
            syncWithPreferences(arrayOf(Constants.PREF_CONVOLVER, Constants.PREF_PEQ, Constants.PREF_DYNAMICEQ, Constants.PREF_LOUDNESS))
        }
    }

    override fun setGraphicEqInternal(enable: Boolean, bands: String): Boolean {
        val prevCrc = this.graphicEqHash
        val currentCrc = bands.crc()

        Timber.i("GraphicEQ hash before: $prevCrc, current: $currentCrc")
        if ((forceGraphicEqUpload || prevCrc != currentCrc) && enable) {
            effect.setParameterCharBuffer(12001, 10006, bands)
            effect.setParameter(25000, currentCrc) // Commit hash
            forceGraphicEqUpload = false
        }

        return effect.setParameter(1210, enable.toShort()) == AudioEffect.SUCCESS
    }

    /**
     * Root mode has no way to send two curves: the buffered payload carries one
     * string and the effect library applies it to both ears. Rather than pick a
     * side, send the left curve and say what happened, because applying a
     * correction meant for one ear to both is worse than not applying it.
     */
    override fun setGraphicEqStereoInternal(enable: Boolean, bandsLeft: String, bandsRight: String): Boolean {
        if (enable && bandsLeft != bandsRight)
            Timber.w("setGraphicEqStereo: root mode cannot carry two curves; using the left one for both ears")
        return setGraphicEqInternal(enable, bandsLeft)
    }

    override fun setEqPhaseMode(linearPhase: Boolean): Boolean {
        val result = effect.setParameter(1227, linearPhase.toShort()) == AudioEffect.SUCCESS
        if (result && lastEqLinearPhase != linearPhase) {
            // SetPhaseMode clears the coefficient generator. BaseEngine sends
            // the curve next, but the unchanged CRC would normally suppress
            // that upload and leave the old convolver in place.
            forceGraphicEqUpload = true
            lastEqLinearPhase = linearPhase
        }
        return result
    }

    override fun setLiveprogInternal(enable: Boolean, name: String, script: String): Boolean {
        val prevCrc = this.liveprogHash
        val currentCrc = script.crc()

        Timber.i("Liveprog hash before: $prevCrc, current: $currentCrc")
        if (prevCrc != currentCrc && enable) {
            effect.setParameterCharBuffer(12001, 10010, script)
            effect.setParameter(25002, currentCrc) // Commit hash
        }

        return effect.setParameter(1213, enable.toShort()) == AudioEffect.SUCCESS
    }

    // Feature support
    override fun supportsEelVmAccess(): Boolean { return false }
    override fun supportsCustomCrossfeed(): Boolean { return false }
    override fun supportsParametricEqCascade(): Boolean { return true }
    override fun supportsLoudnessCorrection(): Boolean { return true }

    // Time-domain parametric EQ cascade via AudioEffect parameter API.
    // Sends band configuration to the system effect (jamesdsp.c) which
    // applies a biquad cascade after the main JamesDSP chain.
    override fun setParametricEqCascade(
        enable: Boolean,
        sampleRate: Double,
        preampDb: Double,
        bands: List<me.timschneeberger.rootlessjamesdsp.model.ParametricEqBand>
    ): Boolean {
        // Build float array: [sampleRate, preampDb, band0(5 floats), band1(5 floats), ...]
        // Variable-size array: only send as many bands as configured (up to 64).
        val maxBands = 64
        val count = minOf(bands.size, maxBands)
        val data = FloatArray(2 + count * 5)
        data[0] = sampleRate.toFloat()
        data[1] = preampDb.toFloat()

        for (i in 0 until count) {
            val band = bands[i]
            val base = 2 + i * 5
            data[base + 0] = band.frequency.toFloat()
            data[base + 1] = band.gain.toFloat()
            data[base + 2] = band.q.toFloat()
            data[base + 3] = band.filterType.code.toFloat()
            data[base + 4] = band.channel.code.toFloat()
        }
        // Remaining slots have freq=0.0f (disabled)

        val configResult = effect.setParameterFloatArray(1300, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1214, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    // Dynamic EQ via AudioEffect parameter API (jamesdsp.c).
    // Payload: [mix, msMode, bandCount, band0(8 floats), ...], max 8 bands.
    override fun setDynamicEq(
        enable: Boolean,
        sampleRate: Double,
        bands: List<me.timschneeberger.rootlessjamesdsp.model.DynamicEqBand>,
        mix: Float,
        msMode: Int
    ): Boolean {
        val bandList = me.timschneeberger.rootlessjamesdsp.model.DynamicEqBandList()
        bandList.addAll(bands)
        val config = bandList.toNativeConfig()
        val count = config.size / me.timschneeberger.rootlessjamesdsp.model.DynamicEqBandList.VALUES_PER_BAND

        val data = FloatArray(3 + config.size)
        data[0] = mix
        data[1] = msMode.toFloat()
        data[2] = count.toFloat()
        config.copyInto(data, 3)

        val configResult = effect.setParameterFloatArray(1308, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1219, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    // Loudness correction via AudioEffect parameter API.
    // Sends configuration to the system effect (jamesdsp.c) which applies
    // Fletcher-Munson or ISO 226:2023 compensation after the main JamesDSP chain.
    // mode: 0 = classic (Fletcher-Munson), 1 = ISO 226:2023 (29-band)
    override fun setLoudnessCorrection(
        enable: Boolean,
        sampleRate: Double,
        referenceLevel: Double,
        referenceOffset: Double,
        attenuation: Double,
        currentVolumeDb: Double,
        mode: Int
    ): Boolean {
        // 6 floats: sampleRate, refLevel, refOffset, attenuation, volume, mode
        val data = floatArrayOf(
            sampleRate.toFloat(),
            referenceLevel.toFloat(),
            referenceOffset.toFloat(),
            attenuation.toFloat(),
            currentVolumeDb.toFloat(),
            mode.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1301, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1215, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setLoudnessCorrectionVolume(currentVolumeDb: Double): Boolean {
        return effect.setParameterFloatArray(1302, floatArrayOf(currentVolumeDb.toFloat())) == AudioEffect.SUCCESS
    }

    override fun setLoudnessTuning(
        lsFreq: Double, lsSlope: Double, lsRatio: Double,
        hsFreq: Double, hsSlope: Double, hsRatio: Double,
        isoBasePhon: Double, isoQ: Double
    ): Boolean {
        // 8 floats: lsFreq, lsSlope, lsRatio, hsFreq, hsSlope, hsRatio, isoBasePhon, isoQ
        val data = floatArrayOf(
            lsFreq.toFloat(), lsSlope.toFloat(), lsRatio.toFloat(),
            hsFreq.toFloat(), hsSlope.toFloat(), hsRatio.toFloat(),
            isoBasePhon.toFloat(), isoQ.toFloat()
        )
        return effect.setParameterFloatArray(1303, data) == AudioEffect.SUCCESS
    }

    override fun setLoudnessSubsonic(
        enable: Boolean, freq: Double, order: Int, qFactor: Double
    ): Boolean {
        // 4 floats: enable(0/1), freq, order, qFactor
        val data = floatArrayOf(
            if (enable) 1f else 0f,
            freq.toFloat(),
            order.toFloat(),
            qFactor.toFloat()
        )
        return effect.setParameterFloatArray(1304, data) == AudioEffect.SUCCESS
    }

    // LUFS normalizer via AudioEffect parameter API (jamesdsp.c).
    // The root effect measures with the real AudioFlinger rate (jdsp.fs), so
    // the config payload carries no sample rate.
    override fun setLufsNormalizer(
        enable: Boolean,
        sampleRate: Double,
        targetLufs: Double,
        maxGainDb: Double,
        mode: Int
    ): Boolean {
        // 3 floats: targetLufs, maxGainDb, mode (0 slow, 1 normal, 2 fast)
        val data = floatArrayOf(
            targetLufs.toFloat(),
            maxGainDb.toFloat(),
            mode.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1309, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1220, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    // ViPER extras via AudioEffect parameter API (jamesdsp.c). The root
    // effect applies with the real AudioFlinger rate (jdsp.fs), so the
    // config payloads carry no sample rate.
    override fun setFetCompressor(
        enable: Boolean,
        sampleRate: Double,
        thresholdDb: Double,
        ratio: Double,
        attackMs: Double,
        releaseMs: Double,
        makeupDb: Double
    ): Boolean {
        // 5 floats: thresholdDb, ratio, attackMs, releaseMs, makeupDb
        val data = floatArrayOf(
            thresholdDb.toFloat(),
            ratio.toFloat(),
            attackMs.toFloat(),
            releaseMs.toFloat(),
            makeupDb.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1310, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1221, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setViperClarity(
        enable: Boolean,
        sampleRate: Double,
        mode: Int,
        gainDb: Double
    ): Boolean {
        // 2 floats: mode, gainDb
        val data = floatArrayOf(mode.toFloat(), gainDb.toFloat())
        val configResult = effect.setParameterFloatArray(1311, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1222, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setFieldSurround(
        enable: Boolean,
        strengthPct: Double,
        midImagePct: Double
    ): Boolean {
        // 2 floats: strengthPct, midImagePct
        val data = floatArrayOf(strengthPct.toFloat(), midImagePct.toFloat())
        val configResult = effect.setParameterFloatArray(1312, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1223, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setPsychoacousticBass(
        enable: Boolean,
        sampleRate: Double,
        cutoffHz: Double,
        intensity: Double,
        harmonicOrder: Int,
        originalLevel: Double
    ): Boolean {
        // 4 floats: cutoffHz, intensity, harmonicOrder, originalLevel
        val data = floatArrayOf(
            cutoffHz.toFloat(), intensity.toFloat(),
            harmonicOrder.toFloat(), originalLevel.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1316, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1230, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setStereoImager(
        enable: Boolean,
        sampleRate: Double,
        lowWidth: Double,
        midWidth: Double,
        highWidth: Double,
        lowCrossoverHz: Double,
        highCrossoverHz: Double
    ): Boolean {
        // 5 floats: lowWidth, midWidth, highWidth, lowXover, highXover
        val data = floatArrayOf(
            lowWidth.toFloat(), midWidth.toFloat(), highWidth.toFloat(),
            lowCrossoverHz.toFloat(), highCrossoverHz.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1317, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1231, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setDiffSurround(
        enable: Boolean,
        sampleRate: Double,
        delayMs: Double,
        reverse: Boolean,
        wetDryMix: Double,
        lpCutoffHz: Double
    ): Boolean {
        // 4 floats: delayMs, reverse, wetDryMix, lpCutoffHz
        val data = floatArrayOf(
            delayMs.toFloat(), (if (reverse) 1f else 0f),
            wetDryMix.toFloat(), lpCutoffHz.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1318, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1232, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setViperBass(
        enable: Boolean,
        sampleRate: Double,
        mode: Int,
        freqHz: Double,
        gain: Double,
        antiPop: Boolean,
        mono: Boolean
    ): Boolean {
        // 4 floats: mode, freqHz, gain, antiPop
        val data = floatArrayOf(
            mode.toFloat(), freqHz.toFloat(),
            gain.toFloat(), (if (antiPop) 1f else 0f)
        )
        val configResult = effect.setParameterFloatArray(if (mono) 1320 else 1319, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(if (mono) 1234 else 1233, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setTubeSimulator(
        enable: Boolean,
        sampleRate: Double,
        model: Int,
        drive: Double,
        mix: Double
    ): Boolean {
        // 4 floats: model, drive, mix, reserved
        val data = floatArrayOf(model.toFloat(), drive.toFloat(), mix.toFloat(), 0f)
        val configResult = effect.setParameterFloatArray(1321, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1235, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setAnalogX(
        enable: Boolean,
        sampleRate: Double,
        mode: Int
    ): Boolean {
        // 4 floats: mode + reserved
        val data = floatArrayOf(mode.toFloat(), 0f, 0f, 0f)
        val configResult = effect.setParameterFloatArray(1322, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1236, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setDynamicSystem(
        enable: Boolean,
        sampleRate: Double,
        strength: Double,
        xLowHz: Double,
        xHighHz: Double,
        yLowHz: Double,
        yHighHz: Double,
        sideGainLow: Double,
        sideGainHigh: Double
    ): Boolean {
        // 7 floats: strength, xLow, xHigh, yLow, yHigh, sideLow, sideHigh
        val data = floatArrayOf(
            strength.toFloat(), xLowHz.toFloat(), xHighHz.toFloat(),
            yLowHz.toFloat(), yHighHz.toFloat(), sideGainLow.toFloat(),
            sideGainHigh.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1323, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1237, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setMbc(
        enable: Boolean,
        sampleRate: Double,
        params: FloatArray
    ): Boolean {
        // 89 floats per mbc.h: crossovers + per-band compressor surface.
        val configResult = effect.setParameterFloatArray(1324, params) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1238, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setViperAgc(
        enable: Boolean,
        sampleRate: Double,
        targetPct: Double,
        maxBoostDb: Double
    ): Boolean {
        // 2 floats: targetPct, maxBoostDb
        val data = floatArrayOf(targetPct.toFloat(), maxBoostDb.toFloat())
        val configResult = effect.setParameterFloatArray(1313, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1224, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setCure(
        enable: Boolean,
        sampleRate: Double,
        level: Int
    ): Boolean {
        // Sent as 2 floats for a uniform payload shape; only [0] = level is read.
        val data = floatArrayOf(level.toFloat(), 0f)
        val configResult = effect.setParameterFloatArray(1314, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1225, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    override fun setTape(
        enable: Boolean,
        sampleRate: Double,
        wowPct: Double,
        flutterPct: Double,
        saturationPct: Double,
        biasPct: Double,
        headBumpDb: Double,
        mixPct: Double
    ): Boolean {
        // 6 floats: wowPct, flutterPct, saturationPct, biasPct, headBumpDb, mixPct
        val data = floatArrayOf(
            wowPct.toFloat(),
            flutterPct.toFloat(),
            saturationPct.toFloat(),
            biasPct.toFloat(),
            headBumpDb.toFloat(),
            mixPct.toFloat()
        )
        val configResult = effect.setParameterFloatArray(1315, data) == AudioEffect.SUCCESS
        val enableResult = effect.setParameter(1226, enable.toShort()) == AudioEffect.SUCCESS
        return configResult && enableResult
    }

    // Voice Isolation needs an in-process ML runtime, which the system effect process cannot host
    override fun setVoiceIsolation(
        enable: Boolean,
        sampleRate: Double,
        reductionPct: Double,
        voiceReductionPct: Double,
        boostDb: Double,
        autoMode: Boolean,
        modelKey: String,
        channelModeKey: String
    ): Boolean {
        if (enable) Timber.i("Voice Isolation is unavailable in the root engine; keeping audio untouched")
        return !enable
    }

    // ---- Auto system volume tracking (root/remote engine) ----

    private var volumeReceiverRegistered = false
    private val audioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
    }

    /* The level smooth volume holds the playback at, in dB under the held
       media volume index (port of 659c5293). The index alone says nothing
       about the heard level while smooth volume holds it. */
    @Volatile
    private var smoothVolumeHoldDb = 0.0

    override fun setSmoothVolumeHoldDb(db: Double) {
        smoothVolumeHoldDb = db
        if (volumeReceiverRegistered)
            pushLoudnessVolume()
    }

    private fun pushLoudnessVolume() {
        val volDb = (getCurrentMediaVolumeDb() + smoothVolumeHoldDb).coerceIn(-100.0, 0.0)
        setLoudnessCorrectionVolume(volDb)
    }

    private val volumeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == VOLUME_CHANGED_ACTION) {
                pushLoudnessVolume()
            }
        }
    }

    override fun setLoudnessAutoVolume(enable: Boolean) {
        if (enable && !volumeReceiverRegistered) {
            val filter = android.content.IntentFilter(VOLUME_CHANGED_ACTION)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(volumeReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(volumeReceiver, filter)
            }
            volumeReceiverRegistered = true
            // Push initial volume
            pushLoudnessVolume()
            Timber.d("Loudness auto-volume tracking enabled (vol=%.1f dB)", getCurrentMediaVolumeDb() + smoothVolumeHoldDb)
        } else if (!enable && volumeReceiverRegistered) {
            try {
                context.unregisterReceiver(volumeReceiver)
            } catch (e: Exception) {
                Timber.w(e, "Failed to unregister volume receiver")
            }
            volumeReceiverRegistered = false
            Timber.d("Loudness auto-volume tracking disabled")
        }
    }

    override fun getCurrentMediaVolumeDb(): Double {
        val maxVol = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val curVol = audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        if (maxVol <= 0) return 0.0
        if (curVol <= 0) return -60.0 // mute → maximum correction
        val ratio = curVol.toDouble() / maxVol.toDouble()
        return 20.0 * kotlin.math.log10(ratio.coerceIn(0.001, 1.0))
    }

    // EEL VM utilities (unavailable)
    override fun enumerateEelVariables(): ArrayList<EelVmVariable> { return arrayListOf() }
    override fun manipulateEelVariable(name: String, value: Float): Boolean { return false }
    override fun freezeLiveprogExecution(freeze: Boolean) {}

    // Status
    val pid: Int
        get() = effect.getParameterInt(20002) ?: -1
    val isPidValid: Boolean
        get() = pid > 0
    val isSampleRateAbnormal: Boolean
        get() = sampleRate <= 0
    val paramCommitCount: Int
        get() = effect.getParameterInt(19998) ?: -1
    val isPresetInitialized: Boolean
        get() = paramCommitCount > 0
    val bufferLength: Int
        get() = effect.getParameterInt(19999) ?: -1
    val allocatedBlockLength: Int
        get() = effect.getParameterInt(20000) ?: -1
    val graphicEqHash: Int
        get() = effect.getParameterInt(30000) ?: -1
    val ddcHash: Int
        get() = effect.getParameterInt(30001) ?: -1
    val liveprogHash: Int
        get() = effect.getParameterInt(30002) ?: -1
    val convolverHash: Int
        get() = effect.getParameterInt(30003) ?: -1
    val binauralHash: Int
        get() = effect.getParameterInt(30004) ?: -1

    enum class PluginState {
        Unavailable,
        Available,
        Unsupported
    }

    companion object {
        private val EFFECT_TYPE_CUSTOM = UUID.fromString("f98765f4-c321-5de6-9a45-123459495ab2")
        private val EFFECT_JAMESDSP = UUID.fromString("f27317f4-c984-4de6-9a90-545759495bf2")

        /** Enable flag (short) for the Binaural upmix in the root-mode effect. */
        private const val PARAM_BINAURAL_ENABLE = 1229
        /** Five floats: amount, width, surround, height, room (percent). */
        private const val PARAM_BINAURAL_PARAMS = 1309
        /** The head set's payload: geometry, 4096-float parts, commit, hash. */
        private const val PARAM_HRIR_INFO = 9998
        private const val PARAM_HRIR_PART = 12002
        private const val PARAM_HRIR_COMMIT = 10011
        private const val PARAM_HRIR_HASH = 25004
        private fun partitionsFor(floats: Int) = (floats + 4095) / 4096
        // AudioManager.VOLUME_CHANGED_ACTION is a hidden API
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        fun isPluginInstalled(): PluginState {
            return try {
                AudioEffect
                    .queryEffects()
                    .orEmpty()
                    .firstOrNull { it.uuid == EFFECT_JAMESDSP }
                    ?.run {
                        if(name.contains("v3")) PluginState.Unsupported else PluginState.Available
                    } ?: PluginState.Unavailable
            } catch (e: Exception) {
                Timber.e("isPluginInstalled: exception raised")
                Timber.e(e)
                MainApplication.instance.showAlert(
                    "Error while checking audio effect status",
                    "Unexpected error while checking whether JamesDSP's audio effect library is installed. \n\n" +
                            "Error: $e",
                )
                PluginState.Unavailable
            }
        }
    }
}
