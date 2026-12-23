package me.timschneeberger.rootlessjamesdsp.utils

import me.timschneeberger.rootlessjamesdsp.BuildConfig

object Constants {
    // App-relevant preference namespaces
    const val PREF_APP = "application"
    const val PREF_VAR = "variable"

    // DSP-relevant preference namespaces
    const val PREF_BASS = "dsp_bass"
    const val PREF_COMPANDER = "dsp_compander"
    const val PREF_CONVOLVER = "dsp_convolver"
    const val PREF_CROSSFEED = "dsp_crossfeed"
    const val PREF_DDC = "dsp_ddc"
    const val PREF_EQ = "dsp_equalizer"
    const val PREF_GEQ = "dsp_graphiceq"
    const val PREF_PEQ = "dsp_parametriceq"
    const val PREF_DYNAMICEQ = "dsp_dynamiceq"
    const val PREF_LIVEPROG = "dsp_liveprog"
    const val PREF_LOUDNESS = "dsp_loudness"
    const val PREF_FETCOMP = "dsp_fetcomp"
    const val PREF_CLARITY = "dsp_clarity"
    const val PREF_FIELDSURROUND = "dsp_fieldsurround"
    const val PREF_PSYCHOACOUSTIC_BASS = "dsp_psychoacousticbass"
    const val PREF_STEREO_IMAGER = "dsp_stereoimager"
    const val PREF_DIFFSURROUND = "dsp_diffsurround"
    const val PREF_VIPERBASS = "dsp_viperbass"
    const val PREF_BASSMONO = "dsp_bassmono"
    const val PREF_TUBESIM = "dsp_tubesim"
    const val PREF_ANALOGX = "dsp_analogx"
    const val PREF_DYN_SYSTEM = "dsp_dynsystem"
    const val PREF_MBC = "dsp_mbc"
    const val PREF_AGC = "dsp_agc"
    const val PREF_CURE = "dsp_cure"
    const val PREF_TAPE = "dsp_tape"
    const val PREF_VOICE_ISOLATION = "dsp_voice_isolation"
    const val PREF_OUTPUT = "dsp_output_control"
    const val PREF_REVERB = "dsp_reverb"
    const val PREF_STEREOWIDE = "dsp_stereowide"
    const val PREF_TUBE = "dsp_tube"
    const val PREF_HARMONIC_EXPANDER = "dsp_harmonic_expander"
    const val PREF_SUBHARMONIC_EXPANDER = "dsp_subharmonic_expander"
    const val PREF_NOSR2R = "dsp_nosr2r"
    const val PREF_MEASUREMENT = "dsp_measurement"
    const val PREF_SQUIG = "dsp_squig"
    const val PREF_BINAURAL = "dsp_binaural"
    const val PREF_IEM = "dsp_iem"

    // IEM spatial audio parameter block, the 0x12000..0x12103 range of
    // NEURAX-FX/ViPERFX_RE. Each command carries three int values (most use
    // only the first); both engines send them as a three-float payload.
    const val PARAM_IEM_ENABLE = 0x12000
    const val PARAM_IEM_WET = 0x12001
    const val PARAM_IEM_OUTPUT_GAIN = 0x12002
    const val PARAM_IEM_ORDER = 0x12003
    const val PARAM_IEM_ENCODER_MODE = 0x12004
    const val PARAM_IEM_LATENCY_PROFILE = 0x12005
    const val PARAM_IEM_LIMITER_ENABLE = 0x12006
    const val PARAM_IEM_LIMITER_CEILING = 0x12007
    const val PARAM_IEM_RENDER_MODE = 0x12008
    const val PARAM_IEM_STEREO_WIDTH = 0x12013
    const val PARAM_IEM_ROTATION_YAW = 0x12050
    const val PARAM_IEM_HEADPHONE_EQ = 0x12060

    // Default string values
    const val DEFAULT_CONVOLVER_ADVIMP = "-80;-100;0;0;0;0"
    const val DEFAULT_GEQ = "GraphicEQ: "
    const val DEFAULT_GEQ_INTERNAL = "GraphicEQ: 0.0 0.0;"
    const val DEFAULT_PEQ = "PEQ: "
    const val DEFAULT_DYNAMICEQ =
        "DEQ: 180 1 -22 3 15 150 -6 0; 3200 1.4 -26 3 3 80 -5 0; 6800 3 -30 4 1 40 -8 0; "
    const val DEFAULT_EQ = "25.0;40.0;63.0;100.0;160.0;250.0;400.0;630.0;1000.0;1600.0;2500.0;4000.0;6300.0;10000.0;16000.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0;0.0"

    // Intent actions
    const val ACTION_PREFERENCES_UPDATED = BuildConfig.APPLICATION_ID + ".action.preferences.UPDATED"
    const val ACTION_SAMPLE_RATE_UPDATED = BuildConfig.APPLICATION_ID + ".action.sample_rate.UPDATED"
    /** A head set for the Binaural upmix finished preparing, or failed to. */
    const val ACTION_BINAURAL_SET_READY = BuildConfig.APPLICATION_ID + ".action.binaural.SET_READY"
    const val ACTION_PRESET_LOADED = BuildConfig.APPLICATION_ID + ".action.preset.LOADED"
    const val ACTION_GRAPHIC_EQ_CHANGED = BuildConfig.APPLICATION_ID + ".action.preferences.graphiceq.CHANGED"
    /** The graphic EQ was switched on from outside its card (Match EQ); the card should show it. (Port 63877116.) */
    const val ACTION_GRAPHIC_EQ_SWITCHED_ON = BuildConfig.APPLICATION_ID + ".action.preferences.graphiceq.SWITCHED_ON"
    /** Match EQ settings and curves. No card and no engine side: it writes into the graphic EQ. (Port f15413db.) */
    const val PREF_MATCHEQ = "dsp_matcheq"
    /** Both EQ switches were set from outside their cards (graphic EQ to PEQ); the cards should reread them. */
    const val ACTION_EQ_SWITCHES_CHANGED = BuildConfig.APPLICATION_ID + ".action.preferences.eq.SWITCHES_CHANGED"
    const val ACTION_PARAMETRIC_EQ_CHANGED = BuildConfig.APPLICATION_ID + ".action.preferences.parametriceq.CHANGED"
    const val ACTION_SQUIG_PEQ_CHANGED = BuildConfig.APPLICATION_ID + ".action.preferences.squigpeq.CHANGED"
    const val ACTION_SESSION_CHANGED = BuildConfig.APPLICATION_ID + ".action.session.CHANGED"
    const val ACTION_SERVICE_STARTED = BuildConfig.APPLICATION_ID + ".action.service.STARTED"
    const val ACTION_SERVICE_STOPPED = BuildConfig.APPLICATION_ID + ".action.service.STOPPED"
    const val ACTION_SERVICE_RELOAD_LIVEPROG = BuildConfig.APPLICATION_ID + ".action.service.RELOAD_LIVEPROG"
    const val ACTION_SERVICE_HARD_REBOOT_CORE = BuildConfig.APPLICATION_ID + ".action.service.HARD_REBOOT_CORE"
    const val ACTION_SERVICE_SOFT_REBOOT_CORE = BuildConfig.APPLICATION_ID + ".action.service.SOFT_REBOOT_CORE"
    const val ACTION_PROCESSOR_MESSAGE = BuildConfig.APPLICATION_ID + ".action.service.PROCESSOR_MESSAGE"
    const val ACTION_DISCARD_AUTHORIZATION = BuildConfig.APPLICATION_ID + ".action.service.DISCARD_AUTHORIZATION"
    const val ACTION_REPORT_SAMPLE_RATE = BuildConfig.APPLICATION_ID + ".action.service.REPORT_SAMPLE_RATE"
    const val ACTION_BACKUP_RESTORED = BuildConfig.APPLICATION_ID + ".action.backup.RESTORED"

    // Intent extras
    const val EXTRA_SAMPLE_RATE = BuildConfig.APPLICATION_ID + ".extra.service.SAMPLE_RATE"
}