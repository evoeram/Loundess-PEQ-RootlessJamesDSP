package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.interop.structure.EelVmVariable
import me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage

typealias JamesDspHandle = Long

object JamesDspWrapper {
    // Memory management
    external fun alloc(callbacks: JamesDspCallbacks): JamesDspHandle
    external fun free(self: JamesDspHandle)
    external fun isHandleValid(self: JamesDspHandle): Boolean

    // Crash diagnostics (K11): installs the native signal recorder; the
    // test hook is for the on-device acceptance only and is removed before
    // release.
    external fun initCrashGuard(path: String)
    external fun testNativeCrash()

    // Benchmarking
    external fun getBenchmarkSize(): Int
    external fun runBenchmark(c0: DoubleArray, c1: DoubleArray)
    external fun loadBenchmark(c0: DoubleArray, c1: DoubleArray)

    // Thread affinity (real-time threads on big cores); pid 0 = calling thread
    external fun nativeSetThreadAffinity(mask: Long): Boolean
    external fun nativeGetThreadAffinity(): Long

    // Processing (interleaved)
    external fun processInt16(self: JamesDspHandle, input: ShortArray, output: ShortArray, offset: Int = -1, length: Int = -1)
    external fun processInt8U24(self: JamesDspHandle, input: IntArray): IntArray
    external fun processInt24Packed(self: JamesDspHandle, input: BooleanArray): BooleanArray
    external fun processInt32(self: JamesDspHandle, input: IntArray, output: IntArray, offset: Int = -1, length: Int = -1)
    external fun processFloat(self: JamesDspHandle, input: FloatArray, output: FloatArray, offset: Int = -1, length: Int = -1)

    // Engine config
    external fun setSamplingRate(self: JamesDspHandle, sampleRate: Float, forceRefresh: Boolean)

    // Effect config
    external fun setLimiter(self: JamesDspHandle, enable: Boolean, threshold: Float, release: Float): Boolean
    external fun setPostGain(self: JamesDspHandle, postGain: Float): Boolean
    external fun setSmoothVolumeGain(self: JamesDspHandle, gainDb: Double): Boolean
    external fun setMultiEqualizer(self: JamesDspHandle, enable: Boolean, filterType: Int, interpolationMode: Int, bands: DoubleArray): Boolean
    external fun setVdc(self: JamesDspHandle, enable: Boolean, vdcContents: String): Boolean
    external fun setCompander(self: JamesDspHandle, enable: Boolean, timeConstant: Float, granularity: Int, tfResolution: Int, bands: DoubleArray): Boolean
    external fun setReverb(self: JamesDspHandle, enable: Boolean, preset: Int): Boolean
    external fun setConvolver(self: JamesDspHandle, enable: Boolean, impulseResponse: FloatArray, irChannels: Int, irFrames: Int): Boolean
    external fun setEqPhaseMode(self: JamesDspHandle, linearPhase: Boolean): Boolean
    external fun setGraphicEq(self: JamesDspHandle, enable: Boolean, graphicEq: String): Boolean
    /** One curve per ear, for a parametric EQ with bands assigned to a single channel. */
    external fun setGraphicEqStereo(self: JamesDspHandle, enable: Boolean, eqLeft: String, eqRight: String): Boolean
    external fun setCrossfeed(self: JamesDspHandle, enable: Boolean, mode: Int, customFcut: Int, customFeed: Int): Boolean
    external fun setBassBoost(self: JamesDspHandle, enable: Boolean, maxGain: Float): Boolean
    external fun setStereoEnhancement(self: JamesDspHandle, enable: Boolean, level: Float): Boolean
    external fun setBinaural(self: JamesDspHandle, enable: Boolean, amount: Float, width: Float, surround: Float, height: Float, room: Float): Boolean

    external fun setIemParameter(self: JamesDspHandle, param: Int, v1: Int, v2: Int, v3: Int): Boolean

    external fun setMonoDownmix(self: JamesDspHandle, enable: Boolean, balance: Float): Boolean
    /** The nine pairs of the head set, left ear then right, taps each, already at the engine's rate. */
    external fun setBinauralHrir(self: JamesDspHandle, hrir: FloatArray, speakers: Int, taps: Int, fs: Int, cOff: Int): Boolean
    external fun setVacuumTube(self: JamesDspHandle, enable: Boolean, level: Float): Boolean
    external fun setHarmonicExpander(self: JamesDspHandle, enable: Boolean, harmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean
    external fun setSubHarmonicExpander(self: JamesDspHandle, enable: Boolean, subHarmonicGains: FloatArray, crossoverFreq: Float, mix: Float): Boolean
    external fun setNosR2R(self: JamesDspHandle, enable: Boolean, targetRate: Double, bitDepth: Int,
                           resistorTolerance: Double, deviationGrowth: Int,
                           harmony: Int, serialNumber: Long,
                           jitterAmount: Double, harmonicsAmount: Double, invertPhase: Boolean): Boolean
    external fun setLiveprog(self: JamesDspHandle, enable: Boolean, id: String, liveprogContent: String): Boolean

    // Time-domain parametric EQ (biquad cascade)
    external fun setParametricEq(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        preampDb: Double,
        freq: DoubleArray,
        gain: DoubleArray,
        q: DoubleArray,
        filterType: IntArray,
        channelMode: IntArray
    ): Boolean

    // Dynamic EQ (frequency-dependent dynamics, biquad sidechain per band)
    // config: [frequency, q, thresholdDb, ratio, attackMs, releaseMs, rangeDb, mode] * N
    // mode: 0 = compressor, 1 = expander; msMode: 0 = stereo, 1 = mid, 2 = side
    external fun setDynamicEq(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        config: FloatArray,
        mix: Float,
        msMode: Int
    ): Boolean

    // Loudness correction (Fletcher-Munson compensation, ported from EqualizerAPO)
    // mode: 0 = classic (Fletcher-Munson two-shelf), 1 = ISO 226:2023 (29-band)
    external fun setLoudnessCorrection(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        referenceLevel: Double,
        referenceOffset: Double,
        attenuation: Double,
        currentVolumeDb: Double,
        mode: Int
    ): Boolean

    // Update only the current playback volume (dB) without reconfiguring.
    // Lightweight — can be called frequently when system volume changes.
    external fun setLoudnessCorrectionVolume(
        self: JamesDspHandle,
        currentVolumeDb: Double
    ): Boolean

    // Set user-tunable loudness shelf/contour parameters.
    external fun setLoudnessTuning(
        self: JamesDspHandle,
        lsFreq: Double, lsSlope: Double, lsRatio: Double,
        hsFreq: Double, hsSlope: Double, hsRatio: Double,
        isoBasePhon: Double, isoQ: Double
    ): Boolean

    // Set subsonic (infrasonic) high-pass filter for loudness module.
    external fun setLoudnessSubsonic(
        self: JamesDspHandle,
        enable: Boolean,
        freq: Double,
        order: Int,
        qFactor: Double
    ): Boolean

    // LUFS normalizer (BS.1770 loudness targeting with K-weighting + gating).
    // mode: 0 = slow, 1 = normal, 2 = fast gain smoothing.
    external fun setLufsNormalizer(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        targetLufs: Double,
        maxGainDb: Double,
        mode: Int
    ): Boolean

    // FET compressor (peak-sensing, log-domain gain computer).
    external fun setFetCompressor(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        thresholdDb: Double,
        ratio: Double,
        attackMs: Double,
        releaseMs: Double,
        makeupDb: Double
    ): Boolean

    // ViPER Clarity. mode: 0 = natural (sharpening), 1 = natural + shelf,
    // 2 = shelf only; gain 0..14 dB.
    external fun setViperClarity(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        mode: Int,
        gainDb: Double
    ): Boolean

    // Field Surround (mid/side reshaping); no sample-rate-dependent state.
    external fun setFieldSurround(
        self: JamesDspHandle,
        enable: Boolean,
        strengthPct: Double,
        midImagePct: Double
    ): Boolean

    // Psychoacoustic bass: low band + regenerated harmonics for small speakers.
    external fun setPsychoacousticBass(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        cutoffHz: Double,
        intensity: Double,
        harmonicOrder: Int,
        originalLevel: Double
    ): Boolean

    // Three-band stereo imager (LR4 crossovers, per-band side width).
    external fun setStereoImager(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        lowWidth: Double,
        midWidth: Double,
        highWidth: Double,
        lowCrossoverHz: Double,
        highCrossoverHz: Double
    ): Boolean

    // Differential surround: delayed, filtered side signal out of phase.
    external fun setDiffSurround(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        delayMs: Double,
        reverse: Boolean,
        wetDryMix: Double,
        lpCutoffHz: Double
    ): Boolean

    // ViPER bass enhancement (mono = BassMono variant: bass band summed to mono).
    // mode: 0 natural, 1 pure bass+, 2 subwoofer; freqHz 15..150; gain 0.5..10.
    external fun setViperBass(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        mode: Int,
        freqHz: Double,
        gain: Double,
        antiPop: Boolean,
        mono: Boolean
    ): Boolean

    // Quadric tube simulator: model 0 12AX7 / 1 12AU7 / 2 6N1P, drive/mix 0..1.
    external fun setTubeSimulator(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        model: Int,
        drive: Double,
        mix: Double
    ): Boolean

    // AnalogX coloration: mode 0 mild / 1 medium / 2 strong.
    external fun setAnalogX(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        mode: Int
    ): Boolean

    // Dynamic System: sub-band bass impact (x/y ranges, side gains, strength).
    external fun setDynamicSystem(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        strength: Double,
        xLowHz: Double,
        xHighHz: Double,
        yLowHz: Double,
        yHighHz: Double,
        sideGainLow: Double,
        sideGainHigh: Double
    ): Boolean

    // 5-band multiband compressor; params is the MBC_PARAM_COUNT float layout
    // documented in mbc.h (crossovers + per-band compressor surface).
    external fun setMbc(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        params: FloatArray
    ): Boolean

    // AGC (slow envelope follower driving an even slower gain glide).
    external fun setViperAgc(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        targetPct: Double,
        maxBoostDb: Double
    ): Boolean

    // Cure (auditory-protection crossfeed). level: 0 / 1 / 2.
    external fun setCure(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        level: Int
    ): Boolean

    // Vintage tape: wow, flutter, saturation, bias, head bump.
    // bias: -100..100 (negative = brighter), headBump: 0..9 dB.
    external fun setTape(
        self: JamesDspHandle,
        enable: Boolean,
        sampleRate: Double,
        wowPct: Double,
        flutterPct: Double,
        saturationPct: Double,
        biasPct: Double,
        headBumpDb: Double,
        mixPct: Double
    ): Boolean

    // EEL VM utilities
    external fun enumerateEelVariables(self: JamesDspHandle): ArrayList<EelVmVariable>
    external fun manipulateEelVariable(self: JamesDspHandle, name: String, value: Float): Boolean
    external fun freezeLiveprogExecution(self: JamesDspHandle, freeze: Boolean)
    external fun eelErrorCodeToString(errorCode: Int): String

    // Callbacks
    interface JamesDspCallbacks
    {
        fun onLiveprogOutput(message: String)
        fun onLiveprogExec(id: String)
        fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?)
        fun onVdcParseError()
        fun onConvolverParseError(errorCode: ProcessorMessage.ConvolverErrorCode)
    }

    init
    {
        System.loadLibrary("jamesdsp-wrapper")
    }
}