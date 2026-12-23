package me.timschneeberger.rootlessjamesdsp.globalfx

import me.timschneeberger.rootlessjamesdsp.utils.Constants

/**
 * Which cards still work in global mode, and which of their rows do not.
 *
 * Global mode cannot run this app's engine at all; it can only set Android's
 * own DynamicsProcessing effect, which has an equaliser, a compressor and a
 * limiter. So a card either maps onto those (FULL), maps with some rows left
 * over (PARTIAL), or has nothing to map onto (NONE) and is greyed out with its
 * settings kept for when capture mode comes back.
 *
 * Every namespace in EffectCards must appear here. GlobalCardsTest enforces
 * that, so a card added later forces someone to decide, instead of sitting
 * enabled on screen while doing nothing.
 *
 * (Adapted from RootlessViPER4Android 929e77a: our fork's card set differs -
 * no maximiser, no balance, no limiter mode switch, but a multiband
 * compressor card that maps straight onto DynamicsProcessing's MBC stage.)
 */
object GlobalCards {
    enum class Support { FULL, PARTIAL, NONE }

    val support: Map<String, Support> = mapOf(
        Constants.PREF_EQ to Support.FULL,
        Constants.PREF_GEQ to Support.FULL,
        Constants.PREF_PEQ to Support.FULL,
        Constants.PREF_FETCOMP to Support.FULL,
        Constants.PREF_BASS to Support.PARTIAL,
        Constants.PREF_OUTPUT to Support.PARTIAL,

        Constants.PREF_COMPANDER to Support.NONE,
        Constants.PREF_AGC to Support.NONE,
        Constants.PREF_ANALOGX to Support.NONE,
        Constants.PREF_BASSMONO to Support.NONE,
        Constants.PREF_BINAURAL to Support.NONE,
        Constants.PREF_CLARITY to Support.NONE,
        Constants.PREF_CONVOLVER to Support.NONE,
        Constants.PREF_CROSSFEED to Support.NONE,
        Constants.PREF_CURE to Support.NONE,
        Constants.PREF_DDC to Support.NONE,
        Constants.PREF_DIFFSURROUND to Support.NONE,
        Constants.PREF_DYNAMICEQ to Support.NONE,
        Constants.PREF_DYN_SYSTEM to Support.NONE,
        Constants.PREF_FIELDSURROUND to Support.NONE,
        Constants.PREF_HARMONIC_EXPANDER to Support.NONE,
        Constants.PREF_IEM to Support.NONE,
        Constants.PREF_LIVEPROG to Support.NONE,
        // It follows the media volume, and global mode has nothing that can
        // redesign an equaliser whenever that moves.
        Constants.PREF_LOUDNESS to Support.NONE,
        Constants.PREF_MBC to Support.NONE,
        Constants.PREF_MEASUREMENT to Support.NONE,
        Constants.PREF_NOSR2R to Support.NONE,
        Constants.PREF_PSYCHOACOUSTIC_BASS to Support.NONE,
        Constants.PREF_REVERB to Support.NONE,
        Constants.PREF_SQUIG to Support.NONE,
        Constants.PREF_STEREO_IMAGER to Support.NONE,
        Constants.PREF_STEREOWIDE to Support.NONE,
        Constants.PREF_SUBHARMONIC_EXPANDER to Support.NONE,
        Constants.PREF_TAPE to Support.NONE,
        Constants.PREF_TUBE to Support.NONE,
        Constants.PREF_TUBESIM to Support.NONE,
        Constants.PREF_VIPERBASS to Support.NONE,
        Constants.PREF_VOICE_ISOLATION to Support.NONE,
    )

    /**
     * Rows that do nothing in global mode, by string resource NAME (not value),
     * so they can be checked against the card XML without Android.
     */
    val ignoredRows: Map<String, List<String>> = mapOf(
        // Android's equaliser is its own filter, so the engine's filter choice has no say.
        Constants.PREF_EQ to listOf("key_eq_filter_type"),
        // An FFT gain table has no phase to choose.
        Constants.PREF_GEQ to listOf("key_geq_linear_phase"),
        // Android has no mono sum and no pan to put on its effect.
        Constants.PREF_OUTPUT to listOf("key_output_mono", "key_output_mono_balance"),
    )

    /** The card XML each namespace with ignored rows lives in, for the test. */
    val cardXml: Map<String, String> = mapOf(
        Constants.PREF_EQ to "dsp_equalizer_preferences",
        Constants.PREF_GEQ to "dsp_graphiceq_preferences",
        Constants.PREF_OUTPUT to "dsp_output_control_preferences",
    )

    fun supportOf(namespace: String?): Support = support[namespace] ?: Support.NONE
}
