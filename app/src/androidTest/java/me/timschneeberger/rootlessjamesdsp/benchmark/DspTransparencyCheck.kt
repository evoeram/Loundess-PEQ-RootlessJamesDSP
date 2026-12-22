package me.timschneeberger.rootlessjamesdsp.benchmark

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspHandle
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspWrapper
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Numerical transparency probe: with the master on and every card off, the
 * engine must return the input unchanged. Measures max |out - in| per case.
 *
 * Run:
 * gradlew :app:connectedRootlessFullDebugAndroidTest
 *   -Pandroid.testInstrumentationRunnerArguments.class=...DspTransparencyCheck
 */
@RunWith(AndroidJUnit4::class)
class DspTransparencyCheck {
    companion object {
        const val TAG = "DSP_TRANSPARENCY"
        const val FS_I = 48000
        const val BLOCK = 1024
        const val WARMUP_BLOCKS = 40
        const val MEASURE_BLOCKS = 200
    }

    private val noOpCallbacks = object : JamesDspWrapper.JamesDspCallbacks {
        override fun onLiveprogOutput(message: String) {}
        override fun onLiveprogExec(id: String) {}
        override fun onLiveprogResult(resultCode: Int, id: String, errorMessage: String?) {}
        override fun onVdcParseError() {}
        override fun onConvolverParseError(errorCode: me.timschneeberger.rootlessjamesdsp.model.ProcessorMessage.ConvolverErrorCode) {}
    }

    /** Alternating quiet (-24 dB) and full-scale broadband blocks, stereo asymmetry. */
    private fun makeBlock(phase: Int): FloatArray {
        val block = FloatArray(BLOCK * 2)
        var seed = (phase * 2654435761L).inv()
        val hot = (phase % 2 == 0)
        val amp = if (hot) 0.995 else 0.063
        for (f in 0 until BLOCK) {
            val t = (phase * BLOCK + f) / FS_I.toDouble()
            val tone = sin(2.0 * PI * 220.0 * t) + 0.5 * sin(2.0 * PI * 3100.0 * t) +
                0.3 * sin(2.0 * PI * 37.0 * t)
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val noise = ((seed shr 33).toInt() / Int.MAX_VALUE.toFloat())
            val v = (amp * (tone + noise)).toFloat()
            block[f * 2] = v
            block[f * 2 + 1] = v * 0.9f
        }
        return block
    }

    private fun runCase(name: String, sampleRate: Int, configure: (JamesDspHandle) -> Unit) {
        val self = JamesDspWrapper.alloc(noOpCallbacks)
        try {
            JamesDspWrapper.setSamplingRate(self, sampleRate.toFloat(), false)
            configure(self)

            val input = FloatArray(BLOCK * 2)
            val output = FloatArray(BLOCK * 2)
            for (i in 0 until WARMUP_BLOCKS) {
                System.arraycopy(makeBlock(i), 0, input, 0, BLOCK * 2)
                JamesDspWrapper.processFloat(self, input, output, 0, BLOCK * 2)
            }
            var maxErr = 0.0
            var errSumSq = 0.0
            var count = 0L
            var worstAt = -1
            for (i in 0 until MEASURE_BLOCKS) {
                System.arraycopy(makeBlock(i), 0, input, 0, BLOCK * 2)
                JamesDspWrapper.processFloat(self, input, output, 0, BLOCK * 2)
                for (s in 0 until BLOCK * 2) {
                    val e = abs(output[s].toDouble() - input[s].toDouble())
                    if (e > maxErr) { maxErr = e; worstAt = i }
                    errSumSq += e * e
                    count++
                }
            }
            val rms = kotlin.math.sqrt(errSumSq / count)
            val verdict = if (maxErr < 1e-6) "TRANSPARENT" else "NOT TRANSPARENT"
            Log.i(TAG, String.format(
                "CASE %-34s maxErr=%.6f (%.4f dBFS) rmsErr=%.6f worstBlock=%d -> %s",
                name, maxErr, 20 * Math.log10(maxErr.coerceAtLeast(1e-12)), rms, worstAt, verdict))
        } finally {
            JamesDspWrapper.free(self)
        }
    }

    @Test
    fun transparencyProbe() {
        // Fresh engine, everything off: this is what "DSP on, all cards off" runs.
        runCase("all_off_48k", FS_I) {}

        // Output control card defaults (enabled=true, -0.1 dB, 60 ms)
        runCase("outputctl_default_48k", FS_I) { self ->
            JamesDspWrapper.setLimiter(self, true, -0.1f, 60f)
        }

        // Output control explicitly off
        runCase("outputctl_off_48k", FS_I) { self ->
            JamesDspWrapper.setLimiter(self, false, -0.1f, 60f)
        }

        // Non-48k rates: ASRC path in the core
        runCase("all_off_44100", 44100) {}
        runCase("all_off_96000", 96000) {}

        // Realistic levels with the default output-control limiter engaged
        runCase("limiter_peak_1.0", FS_I) { self ->
            JamesDspWrapper.setLimiter(self, true, -0.1f, 60f)
        }
    }

    private var realisticScale = 1.0

    @Test
    fun transparencyRealisticLevels() {
        // Peak-normalized versions: measure with a signal whose crest factor
        // matches music (~12 dB) at 0 dBFS, -3 dBFS and 1.5x float hot.
        for (scale in listOf(0.55, 0.39, 0.85)) {
            realisticScale = scale
            val name = String.format("limiter_music_peak_%.2f", scale * 1.8)
            val self = JamesDspWrapper.alloc(noOpCallbacks)
            try {
                JamesDspWrapper.setSamplingRate(self, FS_I.toFloat(), false)
                JamesDspWrapper.setLimiter(self, true, -0.1f, 60f)
                val input = FloatArray(BLOCK * 2)
                val output = FloatArray(BLOCK * 2)
                for (i in 0 until WARMUP_BLOCKS) {
                    System.arraycopy(makeMusicBlock(i), 0, input, 0, BLOCK * 2)
                    JamesDspWrapper.processFloat(self, input, output, 0, BLOCK * 2)
                }
                var maxErr = 0.0
                var rmsIn = 0.0
                var rmsErr = 0.0
                var count = 0L
                for (i in 0 until MEASURE_BLOCKS) {
                    System.arraycopy(makeMusicBlock(i), 0, input, 0, BLOCK * 2)
                    JamesDspWrapper.processFloat(self, input, output, 0, BLOCK * 2)
                    for (s in 0 until BLOCK * 2) {
                        val e = abs(output[s].toDouble() - input[s].toDouble())
                        if (e > maxErr) maxErr = e
                        rmsIn += input[s].toDouble() * input[s].toDouble()
                        rmsErr += e * e
                        count++
                    }
                }
                val rms = kotlin.math.sqrt(rmsErr / count)
                val rmsInD = kotlin.math.sqrt(rmsIn / count)
                val loudnessDelta = 20 * Math.log10((rmsInD - rms * 0.0).coerceAtLeast(1e-12) / rmsInD)
                Log.i(TAG, String.format(
                    "CASE %-34s maxErr=%.6f rmsErr=%.6f rmsIn=%.4f -> errRatio=%.4f dB",
                    name, maxErr, rms, rmsInD, 20 * Math.log10(rms / rmsInD)))
            } finally {
                JamesDspWrapper.free(self)
            }
        }
    }

    private fun makeMusicBlock(phase: Int): FloatArray {
        val block = FloatArray(BLOCK * 2)
        var seed = (phase * 2654435761L).inv()
        for (f in 0 until BLOCK) {
            val t = (phase * BLOCK + f) / FS_I.toDouble()
            val tone = sin(2.0 * PI * 110.0 * t) + 0.5 * sin(2.0 * PI * 220.0 * t) +
                0.4 * sin(2.0 * PI * 2793.0 * t) + 0.3 * sin(2.0 * PI * 440.0 * t)
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val noise = ((seed shr 33).toInt() / Int.MAX_VALUE.toFloat()) * 0.3
            val v = (realisticScale * (tone + noise)).toFloat()
            block[f * 2] = v
            block[f * 2 + 1] = v * 0.9f
        }
        return block
    }
}
