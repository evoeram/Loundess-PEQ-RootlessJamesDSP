package me.timschneeberger.rootlessjamesdsp.globalfx

import kotlin.math.max


/**
 * The dynamics cards' settings, as global mode reads them. Defaults are the
 * engine's fallbacks (JamesDspBaseEngine.syncWithPreferences).
 *
 * (Adapted from RootlessViPER4Android 929e77a: our fork has no maximiser and
 * no balance card, and its output control has no limiter mode switch, so the
 * limiter is always part of the plan when its card values apply.)
 */
data class DynamicsInputs(
    // Output control
    val outputPostGain: Double = 0.0,
    val limiterThreshold: Double = -0.1,
    val limiterRelease: Double = 60.0,
    // FET compressor
    val fetEnabled: Boolean = false,
    val fetThreshold: Double = -18.0,
    val fetRatio: Double = 4.0,
    val fetAttack: Double = 5.0,
    val fetRelease: Double = 120.0,
    val fetMakeup: Double = 0.0,
)

data class MbcPlan(
    val enabled: Boolean,
    val cutoffHz: Float,
    val attackMs: Float,
    val releaseMs: Float,
    val ratio: Float,
    val thresholdDb: Float,
    val kneeDb: Float,
    val noiseGateDb: Float,
    val expanderRatio: Float,
    val preGainDb: Float,
    val postGainDb: Float,
)

data class LimiterPlan(
    val enabled: Boolean,
    val linkGroup: Int,
    val attackMs: Float,
    val releaseMs: Float,
    val ratio: Float,
    val thresholdDb: Float,
    val postGainDb: Float,
)

/** Everything one DynamicsProcessing instance is told, per channel where it differs. */
data class DpPlan(
    val sampleRate: Int,
    val frameMs: Float,
    val blockSize: Int,
    val preEqLeft: List<DpEqBand>,
    val preEqRight: List<DpEqBand>,
    val preEqShared: List<DpEqBand>,
    val postEqEnabled: Boolean,
    val postEqGainDb: Float,
    val mbc: MbcPlan,
    val limiter: LimiterPlan,
    val inputGainLeftDb: Float,
    val inputGainRightDb: Float,
    val inputGainSharedDb: Float,
    val fitMaxErrorDb: Double,
    val preampDb: Float,
) {
    val bandCount get() = preEqLeft.size

    fun preEqFor(channel: Int) = when (channel) { 0 -> preEqLeft; 1 -> preEqRight; else -> preEqShared }
    fun inputGainFor(channel: Int) = when (channel) { 0 -> inputGainLeftDb; 1 -> inputGainRightDb; else -> inputGainSharedDb }
}

/**
 * Turns card settings into what Android's DynamicsProcessing is told.
 *
 * Its stages run in a fixed order, input gain, pre-EQ, multiband compressor,
 * post-EQ, limiter, so the cards map onto that order whatever the processing
 * order screen says:
 *
 *  - equaliser cards: one fitted curve on the pre-EQ (see DpEqFitter);
 *  - FET compressor: a single full-range compressor band;
 *  - Output control: limiter threshold and release, and the output gain on
 *    the input gain (Android has no gain stage after its limiter);
 *    (Adapted from RootlessViPER4Android 929e77a: our fork has no maximiser
 *    and no balance card, so their mappings are gone.)
 *
 * Every number is kept inside the ranges the AIDL effect HAL accepts
 * (aidl/DynamicsProcessing.cpp), because on Android 14 and later a value
 * outside them is refused outright rather than clamped.
 */
object DpPlanMapper {
    // AIDL limits
    const val GAIN_MIN = -200f
    const val GAIN_MAX = 200f
    const val RATIO_MIN = 1f
    const val RATIO_MAX = 50f
    const val TIME_MIN = 0f
    const val TIME_MAX = 60000f
    const val KNEE_MIN = 0f
    const val KNEE_MAX = 100f

    const val LIMITER_ATTACK_MS = 1f
    const val LIMITER_RATIO = 50f

    fun map(
        eq: EqTarget,
        dyn: DynamicsInputs,
        sampleRate: Int,
        frameMs: Float,
        maxBands: Int = DpEqFitter.MAX_BANDS,
        autoPreamp: Boolean = true,
    ): DpPlan {
        val n = DpEqFitter.blockSize(frameMs, sampleRate)
        val left = DpEqFitter.fit(eq.left, n, sampleRate, maxBands)
        val right = if (eq.right === eq.left) left else DpEqFitter.fit(eq.right, n, sampleRate, maxBands)
        val shared = if (eq.shared === eq.left) left else DpEqFitter.fit(eq.shared, n, sampleRate, maxBands)

        // Android's limiter follows loudness, not every sample, so a boost on
        // the curve can still clip. Taking the largest boost off the input
        // keeps the loudest frequency where it was.
        val maxBoost = listOf(left, right, shared).flatMap { f -> f.bands.map { it.gainDb } }.maxOrNull() ?: 0f
        val preamp = if (autoPreamp) -max(0f, maxBoost) else 0f

        val base = dyn.outputPostGain.toFloat() + preamp

        val limiter = LimiterPlan(
            enabled = true,
            linkGroup = 0,
            attackMs = LIMITER_ATTACK_MS,
            releaseMs = time(dyn.limiterRelease),
            ratio = LIMITER_RATIO,
            thresholdDb = gain(dyn.limiterThreshold),
            postGainDb = 0f,
        )

        val mbc = MbcPlan(
            enabled = dyn.fetEnabled,
            cutoffHz = DpEqFitter.TOP_CUTOFF_HZ,
            attackMs = time(dyn.fetAttack),
            releaseMs = time(dyn.fetRelease),
            ratio = ratio(dyn.fetRatio),
            thresholdDb = gain(dyn.fetThreshold),
            kneeDb = 0f,
            noiseGateDb = GAIN_MIN,
            expanderRatio = 1f,
            preGainDb = 0f,
            postGainDb = gain(dyn.fetMakeup),
        )

        return DpPlan(
            sampleRate = sampleRate,
            frameMs = frameMs,
            blockSize = n,
            preEqLeft = left.bands.map(::safeBand),
            preEqRight = right.bands.map(::safeBand),
            preEqShared = shared.bands.map(::safeBand),
            postEqEnabled = false,
            postEqGainDb = 0f,
            mbc = mbc,
            limiter = limiter,
            inputGainLeftDb = gain(base),
            inputGainRightDb = gain(base),
            inputGainSharedDb = gain(base),
            fitMaxErrorDb = maxOf(left.maxErrorDb, right.maxErrorDb, shared.maxErrorDb),
            preampDb = preamp,
        )
    }

    private fun safeBand(b: DpEqBand) = DpEqBand(
        cutoffHz = if (b.cutoffHz.isFinite()) b.cutoffHz.coerceIn(0f, DpEqFitter.TOP_CUTOFF_HZ) else DpEqFitter.TOP_CUTOFF_HZ,
        gainDb = gain(b.gainDb.toDouble()),
    )

    private fun gain(v: Double): Float = if (v.isFinite()) v.toFloat().coerceIn(GAIN_MIN, GAIN_MAX) else 0f
    private fun gain(v: Float): Float = gain(v.toDouble())
    private fun ratio(v: Double): Float = if (v.isFinite()) v.toFloat().coerceIn(RATIO_MIN, RATIO_MAX) else 1f
    private fun time(v: Double): Float = if (v.isFinite()) v.toFloat().coerceIn(TIME_MIN, TIME_MAX) else 0f
}
