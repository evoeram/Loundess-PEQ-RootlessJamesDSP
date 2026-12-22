package me.timschneeberger.rootlessjamesdsp.benchmark

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspHandle
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspWrapper
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Stress profiler for the whole DSP chain (issue wave: app profiling).
 *
 * Builds the heaviest possible configuration stage by stage, times block
 * processing on the device and logs a per-stage cost table under the
 * "DSP_STRESS" tag. Run with:
 *
 *   gradlew :app:connectedRootlessFullDebugAndroidTest
 *   adb logcat -s DSP_STRESS
 *
 * Realtime factor (RTx) is processing time / audio time; anything below
 * 1.0 keeps up in real time on its own thread. Stage cost shares are
 * derived by diffing against the baseline, since stages run isolated.
 */
@RunWith(AndroidJUnit4::class)
class DspStressBenchmark {
    companion object {
        const val TAG = "DSP_STRESS"
        const val FS = 48000f
        const val FS_I = 48000
        const val BLOCK = 1024          // frames per process call
        const val AUDIO_SECONDS = 8     // measured audio per stage
        const val WARMUP_BLOCKS = 60
    }

    private val noOpCallbacks = object : JamesDspWrapper.JamesDspCallbacks {
        override fun onLiveprogOutput(message: String) {}
        override fun onLiveprogExec(id: String) {}
        override fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?) {}
        override fun onVdcParseError() {}
        override fun onConvolverParseError(errorCode: me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage.ConvolverErrorCode) {}
    }

    /** Deterministic broadband test signal: sine sweep-ish + noise, full scale-ish. */
    private fun makeBlock(phase: Int): FloatArray {
        val block = FloatArray(BLOCK * 2)
        var seed = (phase * 2654435761L).inv()
        for (f in 0 until BLOCK) {
            val t = (phase * BLOCK + f) / FS_I.toDouble()
            val tone = 0.3 * sin(2.0 * PI * 220.0 * t) +
                0.2 * sin(2.0 * PI * 3100.0 * t)
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val noise = ((seed shr 33).toInt() / Int.MAX_VALUE.toFloat()) * 0.25f
            val v = (tone + noise).toFloat()
            block[f * 2] = v
            block[f * 2 + 1] = v * 0.9f   // slightly asymmetric, keeps M/S paths busy
        }
        return block
    }

    private fun timeStage(name: String, configure: (JamesDspHandle) -> Boolean): Double {
        val self = JamesDspWrapper.alloc(noOpCallbacks)
        try {
            JamesDspWrapper.setSamplingRate(self, FS, false)
            val ok = configure(self)
            if (!ok) {
                Log.w(TAG, "STAGE $name: configuration FAILED, skipping")
                return Double.NaN
            }

            val input = FloatArray(BLOCK * 2)
            val output = FloatArray(BLOCK * 2)
            val totalBlocks = FS_I * AUDIO_SECONDS / BLOCK

            // Warmup: convolver partitioning, EEL JIT warm paths, etc.
            for (i in 0 until WARMUP_BLOCKS) {
                System.arraycopy(makeBlock(i), 0, input, 0, BLOCK * 2)
                JamesDspWrapper.processFloat(self, input, output, 0, BLOCK * 2)
            }

            var worstBlock = 0.0
            val start = System.nanoTime()
            for (i in 0 until totalBlocks) {
                System.arraycopy(makeBlock(i), 0, input, 0, BLOCK * 2)
                val blockStart = System.nanoTime()
                JamesDspWrapper.processFloat(self, input, output, 0, BLOCK * 2)
                val blockMs = (System.nanoTime() - blockStart) / 1e6
                if (blockMs > worstBlock) worstBlock = blockMs
            }
            val elapsedS = (System.nanoTime() - start) / 1e9

            val rtx = elapsedS / AUDIO_SECONDS
            val cpuPct = rtx * 100.0
            Log.i(TAG, String.format(
                "STAGE %-30s %8.1f ms total  RTx=%5.2f  cpu=%6.2f%%  worstBlock=%6.2f ms",
                name, elapsedS * 1e3, rtx, cpuPct, worstBlock))
            return rtx
        } finally {
            JamesDspWrapper.free(self)
        }
    }

    /** MBC max-stress params: 89 floats per mbc.h. Heaviest settings:
     * slope 2 (raw -2), knee 12 dB + multi 4, makeup 24 dB, crest 300 ms,
     * adapt 16 s, all autos + no-clip on, all bands enabled. */
    private fun mbcMaxParams(): FloatArray {
        val p = FloatArray(4 + 5 * 17)
        p[0] = 120f; p[1] = 500f; p[2] = 4000f; p[3] = 8000f
        for (b in 0..4) {
            val o = 4 + b * 17
            p[o + 0] = -18f * 0.11512925f   // threshold raw
            p[o + 1] = -2f                  // slope 2
            p[o + 2] = 12f * 0.11512925f    // knee raw
            p[o + 3] = 4f                   // knee multi
            p[o + 4] = 24f * 0.11512925f    // gain raw
            p[o + 5] = 0.001f               // attack
            p[o + 6] = 0.100f               // max attack
            p[o + 7] = 0.500f               // release
            p[o + 8] = 0.500f               // max release
            p[o + 9] = 0.300f               // crest
            p[o + 10] = 16f                 // adapt seconds
            p[o + 11] = 1f; p[o + 12] = 1f; p[o + 13] = 1f
            p[o + 14] = 1f; p[o + 15] = 1f; p[o + 16] = 1f
        }
        return p
    }

    private fun graphicEq31(): String {
        val bands = mutableListOf<String>()
        val freqs = doubleArrayOf(20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0,
            160.0, 200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0, 1000.0, 1250.0,
            1600.0, 2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0,
            12500.0, 16000.0, 20000.0)
        freqs.forEachIndexed { i, f -> bands.add("$f ${if (i % 2 == 0) 3.5 else -2.5}") }
        return "GraphicEQ: " + bands.joinToString("; ") + ";"
    }

    /** Synthetic 9-speaker HRIR, 256 taps, the shape the binaural upmix expects. */
    private fun syntheticHrir(taps: Int = 256): FloatArray {
        val hrir = FloatArray(9 * 2 * taps)
        val itds = intArrayOf(0, -10, 10, -20, 20, -35, 35, -15, 15) // samples of ITD
        for (sp in 0 until 9) {
            for (ear in 0 until 2) {
                val off = (sp * 2 + ear) * taps
                val delay = if (ear == 0) kotlin.math.abs(itds[sp]) else 0
                for (i in delay until taps) {
                    val decay = exp(-(i - delay) / 24.0)
                    hrir[off + i] = (if (i == delay) 0.9 else 0.35 * decay *
                        sin(2.0 * PI * 800.0 * i / FS_I)).toFloat()
                }
            }
        }
        return hrir
    }

    /** 8 second exponential decay noise IR, stereo — a worst-case concert hall. */
    private fun longImpulseResponse(): FloatArray {
        val frames = FS_I * 8
        val ir = FloatArray(frames * 2)
        var seed = 12345L
        for (f in 0 until frames) {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val decay = exp(-3.0 * f / frames.toDouble()).toFloat()
            val v = ((seed shr 33).toInt() / Int.MAX_VALUE.toFloat()) * decay * 0.35f
            ir[f * 2] = v
            ir[f * 2 + 1] = v * 0.97f
        }
        return ir
    }

    private val targetContext by lazy { InstrumentationRegistry.getInstrumentation().targetContext }

    private fun eelScript(name: String): String? = runCatching {
        targetContext.assets
            .open("Liveprog/$name").bufferedReader().use { it.readText() }
    }.getOrNull()

    // ---------------------------------------------------------------- stages

    private fun peq20(self: JamesDspHandle): Boolean {
        val n = 20
        val freq = DoubleArray(n) { 40.0 * Math.pow(2.0, it * 0.42) }
        val gain = DoubleArray(n) { if (it % 2 == 0) 4.0 else -3.0 }
        val q = DoubleArray(n) { 1.2 }
        val type = IntArray(n) { 0 }                       // peaking
        val chan = IntArray(n) { if (it % 5 == 4) 3 else 0 } // a few single-channel bands
        return JamesDspWrapper.setParametricEq(self, true, FS.toDouble(), 0.0, freq, gain, q, type, chan)
    }

    /** MultiEQ payload: 15 freq/gain pairs. */
    private fun multiEq30(): DoubleArray {
        val freqs = doubleArrayOf(25.0, 40.0, 63.0, 100.0, 160.0, 250.0, 400.0, 630.0,
            1000.0, 1600.0, 2500.0, 4000.0, 6300.0, 10000.0, 16000.0)
        val gains = doubleArrayOf(4.0, 3.0, 2.5, 2.0, 1.5, 1.0, 0.5, 0.0, 0.0, 0.0,
            0.5, 1.0, 1.5, 2.0, 3.0)
        return freqs + gains
    }

    @Test
    fun stressProfile() {
        val results = LinkedHashMap<String, Double>()

        results["00_baseline"] = timeStage("00_baseline") { true }

        results["01_peq20"] = timeStage("01_peq_20bands") { self -> peq20(self) }

        results["02_geq31_linear"] = timeStage("02_geq_31band_linear_phase") { self ->
            JamesDspWrapper.setEqPhaseMode(self, true) &&
                JamesDspWrapper.setGraphicEq(self, true, graphicEq31())
        }

        results["03_convolver_8s"] = timeStage("03_convolver_8s_ir") { self ->
            val ir = longImpulseResponse()
            JamesDspWrapper.setConvolver(self, true, ir, 2, ir.size / 2)
        }

        results["04_compander"] = timeStage("04_compander_gran2_tf1") { self ->
            val response = doubleArrayOf(95.0, 200.0, 400.0, 800.0, 1600.0, 3400.0, 7500.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            JamesDspWrapper.setCompander(self, true, 0.22f, 2, 1, response) &&
                JamesDspWrapper.setMultiEqualizer(self, true, 0, 1, multiEq30())
        }

        results["05_reverb_large"] = timeStage("05_reverb_preset") { self ->
            JamesDspWrapper.setReverb(self, true, 9)
        }

        results["06_crossfeed_custom"] = timeStage("06_crossfeed_custom") { self ->
            JamesDspWrapper.setCrossfeed(self, true, 99, 700, 60)
        }

        results["07_bassboost_max"] = timeStage("07_bass_boost") { self ->
            JamesDspWrapper.setBassBoost(self, true, 15f)
        }

        results["08_stereowide_max"] = timeStage("08_stereo_wide_max") { self ->
            JamesDspWrapper.setStereoEnhancement(self, true, 100f)
        }

        results["09_dyneq_8band"] = timeStage("09_dynamic_eq_8band") { self ->
            val cfg = FloatArray(8 * 8)
            for (b in 0 until 8) {
                val o = b * 8
                cfg[o + 0] = 60f * (b + 1)      // freq
                cfg[o + 1] = 1.4f               // q
                cfg[o + 2] = -30f               // threshold
                cfg[o + 3] = 3f                 // ratio
                cfg[o + 4] = 15f                // attack
                cfg[o + 5] = 150f               // release
                cfg[o + 6] = -6f                // range
                cfg[o + 7] = (b % 2).toFloat()  // mode
            }
            JamesDspWrapper.setDynamicEq(self, true, FS.toDouble(), cfg, 100f, 0)
        }

        results["10_fetcomp"] = timeStage("10_fet_compressor") { self ->
            JamesDspWrapper.setFetCompressor(self, true, FS.toDouble(), -20.0, 4.0, 5.0, 120.0, 3.0)
        }

        results["11_clarity_max"] = timeStage("11_viper_clarity_max") { self ->
            JamesDspWrapper.setViperClarity(self, true, FS.toDouble(), 1, 14.0)
        }

        results["12_fieldsurround_max"] = timeStage("12_field_surround_max") { self ->
            JamesDspWrapper.setFieldSurround(self, true, 100.0, 100.0)
        }

        results["13_agc"] = timeStage("13_agc") { self ->
            JamesDspWrapper.setViperAgc(self, true, FS.toDouble(), 60.0, 12.0)
        }

        results["14_cure_high"] = timeStage("14_cure_high") { self ->
            JamesDspWrapper.setCure(self, true, FS.toDouble(), 2)
        }

        results["15_tape_heavy"] = timeStage("15_tape_heavy") { self ->
            JamesDspWrapper.setTape(self, true, FS.toDouble(), 4.0, 3.0, 80.0, 30.0, 6.0, 100.0)
        }

        results["16_tube_max"] = timeStage("16_vacuum_tube_max") { self ->
            JamesDspWrapper.setVacuumTube(self, true, 100f)
        }

        results["17_harmonic_expander"] = timeStage("17_harmonic_expander") { self ->
            JamesDspWrapper.setHarmonicExpander(self, true,
                floatArrayOf(6f, 6f, 6f, 5f, 5f, 4f, 4f, 3f, 3f), 6000f, 80f)
        }

        results["18_subharmonic"] = timeStage("18_subharmonic_expander") { self ->
            JamesDspWrapper.setSubHarmonicExpander(self, true,
                floatArrayOf(8f, 8f, 7f, 7f, 6f, 5f, 4f, 3f, 2f), 350f, 80f)
        }

        results["19_nosr2r"] = timeStage("19_nos_r2r") { self ->
            JamesDspWrapper.setNosR2R(self, true, 44100.0, 24, 0.01, 3, 2, 74830L,
                0.6, 0.4, false)
        }

        results["20_loudness_iso"] = timeStage("20_loudness_iso_subsonic") { self ->
            JamesDspWrapper.setLoudnessTuning(self, 350.0, 0.6, 0.5, 2500.0, 0.8, 0.4, 60.0, 1.0) &&
                JamesDspWrapper.setLoudnessSubsonic(self, true, 25.0, 2, 0.7) &&
                JamesDspWrapper.setLoudnessCorrection(self, true, FS.toDouble(), 85.0, 0.0, 0.0, -20.0, 1)
        }

        results["21_lufs"] = timeStage("21_lufs_normalizer") { self ->
            JamesDspWrapper.setLufsNormalizer(self, true, FS.toDouble(), -14.0, 6.0, 1)
        }

        results["22_binaural"] = timeStage("22_binaural_upmix") { self ->
            JamesDspWrapper.setBinauralHrir(self, syntheticHrir(), 9, 256, FS_I, 0) &&
                JamesDspWrapper.setBinaural(self, true, 100f, 40f, 60f, 40f, 25f)
        }

        results["23_iem_halo_ku100"] = timeStage("23_iem_halo_ku100_ord3") { self ->
            JamesDspWrapper.setIemParameter(self, 0x12004, 3, 0, 0) &&  // Halo encoder (FANN dialog)
                JamesDspWrapper.setIemParameter(self, 0x12008, 2, 0, 0) &&  // KU100 render
                JamesDspWrapper.setIemParameter(self, 0x12003, 3, 0, 0) &&  // third order
                JamesDspWrapper.setIemParameter(self, 0x12060, 21, 0, 0) && // HD650 compensation
                JamesDspWrapper.setIemParameter(self, 0x12013, 6000, 0, 0) &&
                JamesDspWrapper.setIemParameter(self, 0x12000, 1, 0, 0)     // enable last
        }

        results["24_mono"] = timeStage("24_mono_downmix") { self ->
            JamesDspWrapper.setMonoDownmix(self, true, -40f)
        }

        // --- New extras (wave L1): psychoacoustic bass, stereo imager,
        // differential surround
        results["24a_psycho_bass"] = timeStage("24a_psycho_bass_max") { self ->
            JamesDspWrapper.setPsychoacousticBass(self, true, FS.toDouble(),
                150.0, 1.0, 5, 1.0)
        }
        results["24b_imager"] = timeStage("24b_stereo_imager_max") { self ->
            JamesDspWrapper.setStereoImager(self, true, FS.toDouble(),
                2.0, 0.0, 2.0, 80.0, 8000.0)
        }
        results["24c_diffsurround"] = timeStage("24c_diff_surround_max") { self ->
            JamesDspWrapper.setDiffSurround(self, true, FS.toDouble(),
                20.0, true, 1.0, 20000.0)
        }
        results["24d_viper_bass"] = timeStage("24d_viper_bass_max") { self ->
            JamesDspWrapper.setViperBass(self, true, FS.toDouble(),
                2, 150.0, 10.0, true, false)
        }
        results["24e_bass_mono"] = timeStage("24e_bass_mono_max") { self ->
            JamesDspWrapper.setViperBass(self, true, FS.toDouble(),
                2, 150.0, 10.0, true, true)
        }
        results["24f_tubesim"] = timeStage("24f_tube_simulator_max") { self ->
            JamesDspWrapper.setTubeSimulator(self, true, FS.toDouble(), 0, 1.0, 1.0)
        }
        results["24g_analogx"] = timeStage("24g_analogx_max") { self ->
            JamesDspWrapper.setAnalogX(self, true, FS.toDouble(), 2)
        }
        results["24h_dynsystem"] = timeStage("24h_dynamic_system_max") { self ->
            JamesDspWrapper.setDynamicSystem(self, true, FS.toDouble(),
                1.0, 2400.0, 12000.0, 200.0, 300.0, 1.0, 1.0)
        }
        results["24i_mbc"] = timeStage("24i_mbc_max") { self ->
            JamesDspWrapper.setMbc(self, true, FS.toDouble(), mbcMaxParams())
        }

        // --- Liveprog sweep: one slot in the engine, so measure candidates
        // separately; these are the heaviest scripts shipped in assets.
        val eelCandidates = listOf(
            "fftConvolution2x4x2.eel", "hadamVerb.eel", "polyphaseFilterbank.eel",
            "stftDenoise.eel", "stftFilter.eel", "metallic-reverb.eel",
            "firlsProc.eel", "viper_dynamicbass.eel")
        for (script in eelCandidates) {
            val content = eelScript(script)
            if (content == null) {
                Log.w(TAG, "STAGE eel_$script: asset not found, skipping")
                continue
            }
            results["eel_$script"] = timeStage("eel_$script") { self ->
                JamesDspWrapper.setLiveprog(self, true, script, content)
            }
        }

        // --- Full stack: everything on, heaviest modes, heaviest EEL on top
        results["25_full_stack"] = timeStage("25_FULL_STACK_heaviest") { self ->
            val ir = longImpulseResponse()
            val response = doubleArrayOf(95.0, 200.0, 400.0, 800.0, 1600.0, 3400.0, 7500.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            val cfg = FloatArray(8 * 8)
            for (b in 0 until 8) {
                val o = b * 8
                cfg[o + 0] = 60f * (b + 1); cfg[o + 1] = 1.4f; cfg[o + 2] = -30f
                cfg[o + 3] = 3f; cfg[o + 4] = 15f; cfg[o + 5] = 150f
                cfg[o + 6] = -6f; cfg[o + 7] = (b % 2).toFloat()
            }
            val eel = eelScript("fftConvolution2x4x2.eel") ?: ""

            JamesDspWrapper.setEqPhaseMode(self, true) &&
                JamesDspWrapper.setGraphicEq(self, true, graphicEq31()) &&
                peq20(self) &&
                JamesDspWrapper.setConvolver(self, true, ir, 2, ir.size / 2) &&
                JamesDspWrapper.setCompander(self, true, 0.22f, 2, 1, response) &&
                JamesDspWrapper.setMultiEqualizer(self, true, 0, 1, multiEq30()) &&
                JamesDspWrapper.setReverb(self, true, 9) &&
                JamesDspWrapper.setCrossfeed(self, true, 99, 700, 60) &&
                JamesDspWrapper.setBassBoost(self, true, 15f) &&
                JamesDspWrapper.setStereoEnhancement(self, true, 100f) &&
                JamesDspWrapper.setDynamicEq(self, true, FS.toDouble(), cfg, 100f, 0) &&
                JamesDspWrapper.setFetCompressor(self, true, FS.toDouble(), -20.0, 4.0, 5.0, 120.0, 3.0) &&
                JamesDspWrapper.setViperClarity(self, true, FS.toDouble(), 1, 14.0) &&
                JamesDspWrapper.setFieldSurround(self, true, 100.0, 100.0) &&
                JamesDspWrapper.setPsychoacousticBass(self, true, FS.toDouble(), 150.0, 1.0, 5, 1.0) &&
                JamesDspWrapper.setStereoImager(self, true, FS.toDouble(), 2.0, 0.0, 2.0, 80.0, 8000.0) &&
                JamesDspWrapper.setDiffSurround(self, true, FS.toDouble(), 20.0, true, 1.0, 20000.0) &&
                JamesDspWrapper.setViperBass(self, true, FS.toDouble(), 2, 150.0, 10.0, true, false) &&
                JamesDspWrapper.setViperBass(self, true, FS.toDouble(), 2, 150.0, 10.0, true, true) &&
                JamesDspWrapper.setDynamicSystem(self, true, FS.toDouble(),
                    1.0, 2400.0, 12000.0, 200.0, 300.0, 1.0, 1.0) &&
                JamesDspWrapper.setTubeSimulator(self, true, FS.toDouble(), 0, 1.0, 1.0) &&
                JamesDspWrapper.setAnalogX(self, true, FS.toDouble(), 2) &&
                JamesDspWrapper.setMbc(self, true, FS.toDouble(), mbcMaxParams()) &&
                JamesDspWrapper.setViperAgc(self, true, FS.toDouble(), 60.0, 12.0) &&
                JamesDspWrapper.setCure(self, true, FS.toDouble(), 2) &&
                JamesDspWrapper.setTape(self, true, FS.toDouble(), 4.0, 3.0, 80.0, 30.0, 6.0, 100.0) &&
                JamesDspWrapper.setVacuumTube(self, true, 100f) &&
                JamesDspWrapper.setHarmonicExpander(self, true,
                    floatArrayOf(6f, 6f, 6f, 5f, 5f, 4f, 4f, 3f, 3f), 6000f, 80f) &&
                JamesDspWrapper.setSubHarmonicExpander(self, true,
                    floatArrayOf(8f, 8f, 7f, 7f, 6f, 5f, 4f, 3f, 2f), 350f, 80f) &&
                JamesDspWrapper.setNosR2R(self, true, 44100.0, 24, 0.01, 3, 2, 74830L, 0.6, 0.4, false) &&
                JamesDspWrapper.setLoudnessCorrection(self, true, FS.toDouble(), 85.0, 0.0, 0.0, -20.0, 1) &&
                JamesDspWrapper.setLufsNormalizer(self, true, FS.toDouble(), -14.0, 6.0, 1) &&
                JamesDspWrapper.setBinauralHrir(self, syntheticHrir(), 9, 256, FS_I, 0) &&
                JamesDspWrapper.setBinaural(self, true, 100f, 40f, 60f, 40f, 25f) &&
                JamesDspWrapper.setLiveprog(self, true, "fftConvolution2x4x2.eel", eel) &&
                JamesDspWrapper.setIemParameter(self, 0x12004, 3, 0, 0) &&
                JamesDspWrapper.setIemParameter(self, 0x12008, 2, 0, 0) &&
                JamesDspWrapper.setIemParameter(self, 0x12003, 3, 0, 0) &&
                JamesDspWrapper.setIemParameter(self, 0x12060, 21, 0, 0) &&
                JamesDspWrapper.setIemParameter(self, 0x12013, 6000, 0, 0) &&
                JamesDspWrapper.setIemParameter(self, 0x12000, 1, 0, 0) &&
                JamesDspWrapper.setMonoDownmix(self, true, -40f)
        }

        val baseline = results["00_baseline"] ?: 0.0
        val sb = StringBuilder("SUMMARY (RTx, share vs baseline, CPU%):\n")
        for ((name, rtx) in results) {
            if (rtx.isNaN()) { sb.append("  $name: FAILED\n"); continue }
            val share = if (baseline > 0) rtx / baseline * 100.0 else 0.0
            sb.append(String.format("  %-34s RTx=%5.2f  vsBase=%5.1f%%  cpu=%6.2f%%%n",
                name, rtx, share, rtx * 100.0))
        }
        Log.i(TAG, sb.toString())
    }

    /**
     * Full IEM parameter set, structural params first and enable last so the
     * bridge rebuilds the engine exactly once per stage configuration.
     * Units match the engine sync: width degrees*100, wet percent,
     * output gain dB*10.
     */
    private fun iemHeavy(
        self: JamesDspHandle,
        encoder: Int = 3,          // 0 stereo, 1 multi, 2 granular, 3 halo 7.1
        order: Int = 3,            // ambisonics order 1..3
        render: Int = 2,           // 0 plain speakers, 1 halo downmix, 2 KU100
        headphoneEq: Int = 21,     // -1 off, 21 HD650
        latencyProfile: Int = 1,   // 0 low, 1 balanced, 2 stable
        limiter: Boolean = true,
    ): Boolean =
        JamesDspWrapper.setIemParameter(self, 0x12005, latencyProfile, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12004, encoder, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12008, render, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12003, order, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12060, headphoneEq, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12006, if (limiter) 1 else 0, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12007, -30, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12001, 100, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12002, 0, 0, 0) &&
            JamesDspWrapper.setIemParameter(self, 0x12013, 10000, 0, 0) && // 100 deg width
            JamesDspWrapper.setIemParameter(self, 0x12000, 1, 0, 0)

    private fun logSummary(results: LinkedHashMap<String, Double>, baselineKey: String) {
        val baseline = results[baselineKey] ?: 0.0
        val sb = StringBuilder("SUMMARY (RTx, share vs $baselineKey, CPU%):\n")
        for ((name, rtx) in results) {
            if (rtx.isNaN()) { sb.append("  $name: FAILED\n"); continue }
            val share = if (baseline > 0) rtx / baseline * 100.0 else 0.0
            sb.append(String.format("  %-34s RTx=%5.2f  vsBase=%5.1f%%  cpu=%6.2f%%%n",
                name, rtx, share, rtx * 100.0))
        }
        Log.i(TAG, sb.toString())
    }

    /**
     * Stress sweep for the spatial stages only: binaural upmix HRIR length and
     * spread parameters, the full IEM encoder/render/order/EQ/limiter/latency
     * matrix, and every spatializer chained at once. Run standalone with:
     *
     *   gradlew :app:connectedRootlessFullDebugAndroidTest
     *     -Pandroid.testInstrumentationRunnerArguments.class=\
     *       me.timschneeberger.rootlessjamesdsp.benchmark.DspStressBenchmark#spatialProfile
     */
    @Test
    fun spatialProfile() {
        val results = LinkedHashMap<String, Double>()

        // --- Binaural upmix: HRIR length drives the upmix convolution cost
        for (taps in intArrayOf(64, 128, 256, 512)) {
            results["bin_${taps}t"] = timeStage("binaural_${taps}taps_max") { self ->
                JamesDspWrapper.setBinauralHrir(self, syntheticHrir(taps), 9, taps, FS_I, 0) &&
                    JamesDspWrapper.setBinaural(self, true, 100f, 100f, 100f, 100f, 100f)
            }
        }

        // --- IEM: encoder modes at third order through the KU100 head
        val encoderNames = listOf("stereo", "multi", "granular", "halo")
        for (mode in encoderNames.indices) {
            results["iem_enc_$mode"] = timeStage("iem_encoder_${encoderNames[mode]}_ord3") { self ->
                iemHeavy(self, encoder = mode)
            }
        }

        // --- IEM: render modes with the heaviest encoder
        val renderNames = listOf("plain", "haloMix", "ku100")
        for (render in renderNames.indices) {
            results["iem_render_$render"] = timeStage("iem_render_${renderNames[render]}") { self ->
                iemHeavy(self, render = render)
            }
        }

        // --- IEM: ambisonics order sweep (channel count 4/9/16)
        for (order in 1..3) {
            results["iem_ord_$order"] = timeStage("iem_halo_ku100_ord$order") { self ->
                iemHeavy(self, order = order)
            }
        }

        // --- IEM: headphone EQ and limiter
        results["iem_hq_off"] = timeStage("iem_hq_off") { self -> iemHeavy(self, headphoneEq = -1) }
        results["iem_lim_off"] = timeStage("iem_limiter_off") { self -> iemHeavy(self, limiter = false) }

        // --- IEM: latency profiles (block sizing inside the engine)
        val latencyNames = listOf("low", "balanced", "stable")
        for (profile in latencyNames.indices) {
            results["iem_lat_$profile"] = timeStage("iem_latency_${latencyNames[profile]}") { self ->
                iemHeavy(self, latencyProfile = profile)
            }
        }

        // --- Every spatializer chained at once, heaviest settings
        results["spatial_stack"] = timeStage("SPATIAL_STACK_max") { self ->
            JamesDspWrapper.setBinauralHrir(self, syntheticHrir(512), 9, 512, FS_I, 0) &&
                JamesDspWrapper.setBinaural(self, true, 100f, 100f, 100f, 100f, 100f) &&
                JamesDspWrapper.setCrossfeed(self, true, 99, 700, 60) &&
                JamesDspWrapper.setStereoEnhancement(self, true, 100f) &&
                iemHeavy(self)
        }

        logSummary(results, "bin_64t")
    }
}
