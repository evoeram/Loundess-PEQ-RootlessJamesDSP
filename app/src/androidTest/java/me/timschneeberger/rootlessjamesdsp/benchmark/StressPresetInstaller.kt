package me.timschneeberger.rootlessjamesdsp.benchmark

import android.content.Intent
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Installs the "Stress All On" preset: every effect enabled, heaviest modes,
 * an 8 second convolution IR, the heaviest liveprog script, binaural upmix
 * and the IEM renderer at third order through the KU100 head.
 *
 * The preferences are written through the SharedPreferences API with the
 * exact types the engine reads, then packed with the app's own preset
 * writer, so the result is a normal preset file any build can load:
 * <external>/Presets/StressAllOn.jdsp
 *
 * The generated IR (external files/Convolver/stress_ir.wav) and the
 * liveprog script are device files referenced by the preset; the preset
 * tar embeds the liveprog script state but not the IR.
 */
@RunWith(AndroidJUnit4::class)
class StressPresetInstaller {
    companion object {
        const val TAG = "DSP_STRESS"
        const val FS = 48000
    }

    private val ctx by lazy { InstrumentationRegistry.getInstrumentation().targetContext }
    private fun k(res: Int) = ctx.getString(res)

    private fun prefs(namespace: String) =
        ctx.getSharedPreferences(namespace, android.content.Context.MODE_MULTI_PROCESS)

    private fun edit(namespace: String, block: (android.content.SharedPreferences.Editor) -> Unit) {
        val e = prefs(namespace).edit()
        block(e)
        e.commit()
    }

    private fun boolean(ns: String, key: Int, value: Boolean) =
        edit(ns) { it.putBoolean(k(key), value) }

    private fun float(ns: String, key: Int, value: Float) =
        edit(ns) { it.remove(k(key)).putFloat(k(key), value) }

    private fun string(ns: String, key: Int, value: String) =
        edit(ns) { it.putString(k(key), value) }

    /** 8 s exponential decay noise, 16-bit PCM stereo WAV. */
    private fun writeStressIr(file: File) {
        val frames = FS * 8
        val data = java.nio.ByteBuffer.allocate(frames * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var seed = 12345L
        for (f in 0 until frames) {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val decay = exp(-3.0 * f / frames).toFloat()
            val v = ((seed shr 33).toInt() / Int.MAX_VALUE.toFloat()) * decay * 0.35f
            data.putShort((v * 32767).toInt().toShort())
            data.putShort((v * 0.97f * 32767).toInt().toShort())
        }
        val pcm = data.array()
        val out = ByteArrayOutputStreamLike()
        out.ascii("RIFF"); out.le32(36 + pcm.size); out.ascii("WAVE")
        out.ascii("fmt "); out.le32(16); out.le16(1); out.le16(2)
        out.le32(FS); out.le32(FS * 4); out.le16(4); out.le16(16)
        out.ascii("data"); out.le32(pcm.size); out.raw(pcm)
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { it.write(out.bytes()) }
        Log.i(TAG, "Stress IR written: ${file.absolutePath} (${pcm.size / 4} frames)")
    }

    private class ByteArrayOutputStreamLike {
        private val buf = java.io.ByteArrayOutputStream()
        fun ascii(s: String) = buf.write(s.toByteArray(Charsets.US_ASCII))
        fun raw(a: ByteArray) = buf.write(a)
        fun le32(v: Int) { buf.write(v and 0xFF); buf.write((v shr 8) and 0xFF); buf.write((v shr 16) and 0xFF); buf.write((v shr 24) and 0xFF) }
        fun le16(v: Int) { buf.write(v and 0xFF); buf.write((v shr 8) and 0xFF) }
        fun bytes() = buf.toByteArray()
    }

    private fun peqBandString(): String {
        val sb = StringBuilder("PEQ: ")
        for (i in 0 until 20) {
            val freq = 40.0 * Math.pow(2.0, i * 0.42)
            val gain = if (i % 2 == 0) 4.0 else -3.0
            val channel = if (i % 5 == 4) 1 else 0 // a few left-only bands
            sb.append("%.2f %.1f 1.2 0 $channel; ".format(freq, gain))
        }
        return sb.toString()
    }

    private fun geqString(): String {
        val freqs = doubleArrayOf(20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0,
            160.0, 200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0, 1000.0, 1250.0,
            1600.0, 2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0,
            12500.0, 16000.0, 20000.0)
        return "GraphicEQ: " + freqs.mapIndexed { i, f -> "$f ${if (i % 2 == 0) 3.5 else -2.5}" }
            .joinToString("; ") + ";"
    }

    private fun dynEqString(): String {
        val sb = StringBuilder("DEQ: ")
        for (b in 0 until 8) {
            sb.append("${60 * (b + 1)} 1.4 -30 3 15 150 -6 ${b % 2}")
            if (b < 7) sb.append("; ")
        }
        return sb.toString()
    }

    private fun multiEq30(): String {
        val freqs = doubleArrayOf(25.0, 40.0, 63.0, 100.0, 160.0, 250.0, 400.0, 630.0,
            1000.0, 1600.0, 2500.0, 4000.0, 6300.0, 10000.0, 16000.0)
        val gains = doubleArrayOf(4.0, 3.0, 2.5, 2.0, 1.5, 1.0, 0.5, 0.0, 0.0, 0.0,
            0.5, 1.0, 1.5, 2.0, 3.0)
        return (freqs + gains).joinToString(";")
    }

    @Test
    fun installStressPreset() {
        // --- files referenced by the preset
        val irFile = File(ctx.getExternalFilesDir(null)!!.absolutePath + "/Convolver/stress_ir.wav")
        writeStressIr(irFile)

        val liveprogName = "fftConvolution2x4x2.eel"
        val liveprogDir = File(ctx.getExternalFilesDir(null)!!.absolutePath + "/Liveprog")
        liveprogDir.mkdirs()
        val liveprogFile = File(liveprogDir, liveprogName)
        ctx.assets.open("Liveprog/$liveprogName").use { input ->
            FileOutputStream(liveprogFile).use { input.copyTo(it) }
        }

        // --- heavy preferences, typed exactly as the engine reads them
        float(Constants.PREF_OUTPUT, R.string.key_limiter_threshold, -0.1f)
        float(Constants.PREF_OUTPUT, R.string.key_limiter_release, 60f)
        float(Constants.PREF_OUTPUT, R.string.key_output_postgain, 0f)
        boolean(Constants.PREF_OUTPUT, R.string.key_output_mono, true)
        float(Constants.PREF_OUTPUT, R.string.key_output_mono_balance, -40f)
        boolean(Constants.PREF_OUTPUT, R.string.key_output_control_enable, true)

        boolean(Constants.PREF_COMPANDER, R.string.key_compander_enable, true)
        float(Constants.PREF_COMPANDER, R.string.key_compander_timeconstant, 0.22f)
        // The engine reads the granularity as a Float (then toInt()), so it
        // must be stored as one; a string here crashes every sync.
        float(Constants.PREF_COMPANDER, R.string.key_compander_granularity, 2f)
        string(Constants.PREF_COMPANDER, R.string.key_compander_tftransforms, "1")
        string(Constants.PREF_COMPANDER, R.string.key_compander_response,
            "95.0;200.0;400.0;800.0;1600.0;3400.0;7500.0;0;0;0;0;0;0;0")

        boolean(Constants.PREF_BASS, R.string.key_bass_enable, true)
        float(Constants.PREF_BASS, R.string.key_bass_max_gain, 15f)

        boolean(Constants.PREF_EQ, R.string.key_eq_enable, true)
        string(Constants.PREF_EQ, R.string.key_eq_filter_type, "0")
        string(Constants.PREF_EQ, R.string.key_eq_interpolation, "1")
        string(Constants.PREF_EQ, R.string.key_eq_bands, multiEq30())

        boolean(Constants.PREF_GEQ, R.string.key_geq_enable, true)
        boolean(Constants.PREF_GEQ, R.string.key_geq_linear_phase, true)
        string(Constants.PREF_GEQ, R.string.key_geq_nodes, geqString())

        boolean(Constants.PREF_PEQ, R.string.key_peq_enable, true)
        string(Constants.PREF_PEQ, R.string.key_peq_bands, peqBandString())
        float(Constants.PREF_PEQ, R.string.key_peq_preamp, 0f)

        boolean(Constants.PREF_DYNAMICEQ, R.string.key_dynamiceq_enable, true)
        string(Constants.PREF_DYNAMICEQ, R.string.key_dynamiceq_bands, dynEqString())
        float(Constants.PREF_DYNAMICEQ, R.string.key_dynamiceq_mix, 100f)
        string(Constants.PREF_DYNAMICEQ, R.string.key_dynamiceq_msmode, "0")

        boolean(Constants.PREF_REVERB, R.string.key_reverb_enable, true)
        string(Constants.PREF_REVERB, R.string.key_reverb_preset, "9")

        boolean(Constants.PREF_STEREOWIDE, R.string.key_stereowide_enable, true)
        float(Constants.PREF_STEREOWIDE, R.string.key_stereowide_mode, 100f)

        boolean(Constants.PREF_CROSSFEED, R.string.key_crossfeed_enable, true)
        string(Constants.PREF_CROSSFEED, R.string.key_crossfeed_mode, "5")

        boolean(Constants.PREF_TUBE, R.string.key_tube_enable, true)
        float(Constants.PREF_TUBE, R.string.key_tube_drive, 24f)

        boolean(Constants.PREF_HARMONIC_EXPANDER, R.string.key_harmonic_expander_enable, true)
        val harmGains = floatArrayOf(6f, 6f, 6f, 5f, 5f, 4f, 4f, 3f, 3f)
        intArrayOf(R.string.key_harmonic_expander_gain_2, R.string.key_harmonic_expander_gain_3,
            R.string.key_harmonic_expander_gain_4, R.string.key_harmonic_expander_gain_5,
            R.string.key_harmonic_expander_gain_6, R.string.key_harmonic_expander_gain_7,
            R.string.key_harmonic_expander_gain_8, R.string.key_harmonic_expander_gain_9,
            R.string.key_harmonic_expander_gain_10
        ).forEachIndexed { i, keyRes -> float(Constants.PREF_HARMONIC_EXPANDER, keyRes, harmGains[i]) }
        float(Constants.PREF_HARMONIC_EXPANDER, R.string.key_harmonic_expander_crossover, 6000f)
        float(Constants.PREF_HARMONIC_EXPANDER, R.string.key_harmonic_expander_mix, 80f)

        boolean(Constants.PREF_SUBHARMONIC_EXPANDER, R.string.key_subharmonic_expander_enable, true)
        val subGains = floatArrayOf(8f, 8f, 7f, 7f, 6f, 5f, 4f, 3f, 2f)
        intArrayOf(R.string.key_subharmonic_expander_gain_1, R.string.key_subharmonic_expander_gain_2,
            R.string.key_subharmonic_expander_gain_3, R.string.key_subharmonic_expander_gain_4,
            R.string.key_subharmonic_expander_gain_5, R.string.key_subharmonic_expander_gain_6,
            R.string.key_subharmonic_expander_gain_7, R.string.key_subharmonic_expander_gain_8,
            R.string.key_subharmonic_expander_gain_9
        ).forEachIndexed { i, keyRes -> float(Constants.PREF_SUBHARMONIC_EXPANDER, keyRes, subGains[i]) }
        float(Constants.PREF_SUBHARMONIC_EXPANDER, R.string.key_subharmonic_expander_crossover, 350f)
        float(Constants.PREF_SUBHARMONIC_EXPANDER, R.string.key_subharmonic_expander_mix, 80f)

        boolean(Constants.PREF_NOSR2R, R.string.key_nosr2r_enable, true)
        string(Constants.PREF_NOSR2R, R.string.key_nosr2r_target_rate, "44100")
        float(Constants.PREF_NOSR2R, R.string.key_nosr2r_bit_depth, 24f)
        float(Constants.PREF_NOSR2R, R.string.key_nosr2r_tolerance, 10f)
        float(Constants.PREF_NOSR2R, R.string.key_nosr2r_deviation_growth, 3f)
        string(Constants.PREF_NOSR2R, R.string.key_nosr2r_harmony, "2")
        string(Constants.PREF_NOSR2R, R.string.key_nosr2r_serial, "74830")
        float(Constants.PREF_NOSR2R, R.string.key_nosr2r_jitter, 60f)
        float(Constants.PREF_NOSR2R, R.string.key_nosr2r_add_harmonics, 40f)
        boolean(Constants.PREF_NOSR2R, R.string.key_nosr2r_invert_phase, false)

        boolean(Constants.PREF_LOUDNESS, R.string.key_loudness_enable, true)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_reference_level, 0f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_reference_offset, 0f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_attenuation, 100f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_volume, 0f)
        boolean(Constants.PREF_LOUDNESS, R.string.key_loudness_auto_volume, false)
        string(Constants.PREF_LOUDNESS, R.string.key_loudness_mode, "1")
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_ls_freq, 350f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_ls_slope, 60f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_ls_ratio, 55f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_hs_freq, 10000f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_hs_slope, 90f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_hs_ratio, 225f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_iso_base_phon, 80f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_iso_q, 432f)
        boolean(Constants.PREF_LOUDNESS, R.string.key_loudness_subsonic_enable, true)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_subsonic_freq, 20f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_subsonic_order, 4f)
        float(Constants.PREF_LOUDNESS, R.string.key_loudness_subsonic_q, 707f)
        boolean(Constants.PREF_LOUDNESS, R.string.key_lufs_enable, true)
        float(Constants.PREF_LOUDNESS, R.string.key_lufs_target, -140f)
        float(Constants.PREF_LOUDNESS, R.string.key_lufs_max_gain, 6f)
        string(Constants.PREF_LOUDNESS, R.string.key_lufs_mode, "1")

        boolean(Constants.PREF_FETCOMP, R.string.key_fetcomp_enable, true)
        float(Constants.PREF_FETCOMP, R.string.key_fetcomp_threshold, -180f)
        float(Constants.PREF_FETCOMP, R.string.key_fetcomp_ratio, 40f)
        float(Constants.PREF_FETCOMP, R.string.key_fetcomp_attack, 50f)
        float(Constants.PREF_FETCOMP, R.string.key_fetcomp_release, 1200f)
        float(Constants.PREF_FETCOMP, R.string.key_fetcomp_makeup, 30f)

        boolean(Constants.PREF_CLARITY, R.string.key_clarity_enable, true)
        string(Constants.PREF_CLARITY, R.string.key_clarity_mode, "1")
        float(Constants.PREF_CLARITY, R.string.key_clarity_gain, 140f)

        boolean(Constants.PREF_FIELDSURROUND, R.string.key_fieldsurround_enable, true)
        float(Constants.PREF_FIELDSURROUND, R.string.key_fieldsurround_strength, 100f)
        float(Constants.PREF_FIELDSURROUND, R.string.key_fieldsurround_mid, 100f)

        boolean(Constants.PREF_AGC, R.string.key_agc_enable, true)
        float(Constants.PREF_AGC, R.string.key_agc_target, 60f)
        float(Constants.PREF_AGC, R.string.key_agc_maxboost, 120f)

        boolean(Constants.PREF_CURE, R.string.key_cure_enable, true)
        string(Constants.PREF_CURE, R.string.key_cure_level, "2")

        boolean(Constants.PREF_TAPE, R.string.key_tape_enable, true)
        float(Constants.PREF_TAPE, R.string.key_tape_wow, 40f)
        float(Constants.PREF_TAPE, R.string.key_tape_flutter, 30f)
        float(Constants.PREF_TAPE, R.string.key_tape_saturation, 80f)
        float(Constants.PREF_TAPE, R.string.key_tape_bias, 30f)
        float(Constants.PREF_TAPE, R.string.key_tape_headbump, 60f)
        float(Constants.PREF_TAPE, R.string.key_tape_mix, 100f)

        boolean(Constants.PREF_VOICE_ISOLATION, R.string.key_voice_isolation_enable, true)
        string(Constants.PREF_VOICE_ISOLATION, R.string.key_voice_isolation_model, "gtcrn")
        float(Constants.PREF_VOICE_ISOLATION, R.string.key_voice_isolation_reduction, 65f)

        boolean(Constants.PREF_CONVOLVER, R.string.key_convolver_enable, true)
        string(Constants.PREF_CONVOLVER, R.string.key_convolver_file, irFile.absolutePath)
        string(Constants.PREF_CONVOLVER, R.string.key_convolver_mode, "0")

        boolean(Constants.PREF_LIVEPROG, R.string.key_liveprog_enable, true)
        string(Constants.PREF_LIVEPROG, R.string.key_liveprog_file, "Liveprog/$liveprogName")

        boolean(Constants.PREF_BINAURAL, R.string.key_binaural_enable, true)
        float(Constants.PREF_BINAURAL, R.string.key_binaural_amount, 100f)
        float(Constants.PREF_BINAURAL, R.string.key_binaural_width, 40f)
        float(Constants.PREF_BINAURAL, R.string.key_binaural_surround, 60f)
        float(Constants.PREF_BINAURAL, R.string.key_binaural_height, 40f)
        float(Constants.PREF_BINAURAL, R.string.key_binaural_room, 25f)
        string(Constants.PREF_BINAURAL, R.string.key_binaural_source, "0")

        boolean(Constants.PREF_IEM, R.string.key_iem_enable, true)
        string(Constants.PREF_IEM, R.string.key_iem_encoder_mode, "3")
        string(Constants.PREF_IEM, R.string.key_iem_render_mode, "2")
        string(Constants.PREF_IEM, R.string.key_iem_order, "3")
        string(Constants.PREF_IEM, R.string.key_iem_headphone_eq, "21")
        float(Constants.PREF_IEM, R.string.key_iem_width, 60f)
        float(Constants.PREF_IEM, R.string.key_iem_yaw, 0f)
        float(Constants.PREF_IEM, R.string.key_iem_wet, 100f)
        float(Constants.PREF_IEM, R.string.key_iem_output_gain, 0f)
        boolean(Constants.PREF_IEM, R.string.key_iem_limiter_enable, true)
        float(Constants.PREF_IEM, R.string.key_iem_limiter_ceiling, -0.3f)

        // --- pack with the app's own writer and tell everyone to reload
        val preset = Preset("StressAllOn.jdsp")
        val ok = preset.save()
        Log.i(TAG, "Stress preset saved: $ok -> ${preset.file().absolutePath}")

        // Local broadcasts, the same way the preset screens announce a load
        ctx.sendLocalBroadcast(Intent(Constants.ACTION_PREFERENCES_UPDATED))
        ctx.sendLocalBroadcast(Intent(Constants.ACTION_PRESET_LOADED))
    }
}
