package me.timschneeberger.rootlessjamesdsp.utils

/**
 * Which effect card belongs to which preference namespace.
 *
 * (Adapted from RootlessViPER4Android 929e77a: our fork's card list lives in
 * DspFragment keyed by view id; the correspondence is written out here so code
 * outside the fragment, such as GlobalCards, can check completeness without
 * the fragment or resources.)
 */
object EffectCards {

    /** Preference namespace (the shared_prefs file name) to layout card key. */
    val cardKeyByNamespace: Map<String, String> = mapOf(
        Constants.PREF_OUTPUT to "card_output_control",
        Constants.PREF_COMPANDER to "card_compressor",
        Constants.PREF_BASS to "card_bass",
        Constants.PREF_BASSMONO to "card_bassmono",
        Constants.PREF_BINAURAL to "card_binaural",
        Constants.PREF_CLARITY to "card_clarity",
        Constants.PREF_CONVOLVER to "card_convolver",
        Constants.PREF_CROSSFEED to "card_crossfeed",
        Constants.PREF_CURE to "card_cure",
        Constants.PREF_DDC to "card_ddc",
        Constants.PREF_DIFFSURROUND to "card_diffsurround",
        Constants.PREF_DYNAMICEQ to "card_dynamiceq",
        Constants.PREF_DYN_SYSTEM to "card_dynsystem",
        Constants.PREF_EQ to "card_eq",
        Constants.PREF_FETCOMP to "card_fetcomp",
        Constants.PREF_FIELDSURROUND to "card_fieldsurround",
        Constants.PREF_GEQ to "card_geq",
        Constants.PREF_HARMONIC_EXPANDER to "card_harmonic_expander",
        Constants.PREF_IEM to "card_iem",
        Constants.PREF_LIVEPROG to "card_liveprog",
        Constants.PREF_LOUDNESS to "card_loudness",
        Constants.PREF_MBC to "card_mbc",
        Constants.PREF_MEASUREMENT to "card_measurement",
        Constants.PREF_NOSR2R to "card_nosr2r",
        Constants.PREF_PEQ to "card_peq",
        Constants.PREF_PSYCHOACOUSTIC_BASS to "card_psychoacousticbass",
        Constants.PREF_REVERB to "card_reverb",
        Constants.PREF_SQUIG to "card_squig",
        Constants.PREF_STEREO_IMAGER to "card_stereoimager",
        Constants.PREF_STEREOWIDE to "card_stereowide",
        Constants.PREF_SUBHARMONIC_EXPANDER to "card_subharmonic_expander",
        Constants.PREF_TAPE to "card_tape",
        Constants.PREF_TUBE to "card_tube",
        Constants.PREF_TUBESIM to "card_tubesim",
        Constants.PREF_VIPERBASS to "card_viperbass",
        Constants.PREF_VOICE_ISOLATION to "card_voice_isolation",
        Constants.PREF_AGC to "card_agc",
        Constants.PREF_ANALOGX to "card_analogx",
    )
}
