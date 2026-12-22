package me.timschneeberger.rootlessjamesdsp.voiceisolation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * Streaming GTCRN speech enhancer: STFT in, enhanced voice spectrum out, with the model's recurrent
 * caches held between frames. Ported from Voice Isolation for Android
 * (https://github.com/sk2andy/android-realtime-voice-isolation, MIT).
 *
 * Every tensor, inputs and outputs alike, wraps a direct buffer made once, and the outputs are
 * handed to ONNX Runtime pinned, so a hop costs no native tensor and no copy of the caches. There
 * are two sets of caches used in turn: a hop reads one and the model writes the next state into
 * the other. The model emits the enhanced voice only; background suppression is done downstream by
 * [IsolationIntensityMixer].
 */
internal class GtcrnProcessor(model: ByteArray) : EnhancerBackend {
    private val environment = OrtEnvironment.getEnvironment()
    private val sharedSession = OnnxSessionPool.acquire(environment, model)
    private val session: OrtSession get() = sharedSession.session
    private val stft = StftProcessor(FFT_SIZE, HOP_SIZE, WindowType.SqrtHann)

    private val mixBuffer = directFloatBuffer(SPECTRUM_SIZE)
    private val enhancedBuffer = directFloatBuffer(SPECTRUM_SIZE)

    /* A cache cannot be an input and an output of the same run, so there are
       two sets used in turn: a hop reads one and the model writes the next
       state into the other (ported from cb62361e). */
    private val cacheBuffers = Array(2) { CACHE_SHAPES.map { directFloatBuffer(it.fold(1L, Long::times).toInt()) } }

    private val tensors = ArrayList<OnnxTensor>()

    /** Inputs and pinned outputs for a hop that reads cache set 0 and for one that reads set 1. */
    private val inputs: Array<Map<String, OnnxTensor>>
    private val outputs: Array<Map<String, OnnxTensor>>
    private var cacheSet = 0

    private val inputSpectrum = FloatArray(SPECTRUM_SIZE)
    private val enhancedSpectrum = FloatArray(SPECTRUM_SIZE)
    private val interleavedSpectrum = FloatArray(SPECTRUM_SIZE)

    private var smoothedInferenceMs = 0f

    override val modelSampleRate: Int = SAMPLE_RATE
    override val hopSize: Int = HOP_SIZE

    init {
        val mix = tensor(mixBuffer, MIX_SHAPE)
        val enhanced = tensor(enhancedBuffer, MIX_SHAPE)
        val caches = Array(2) { set ->
            CACHE_SHAPES.mapIndexed { index, shape -> tensor(cacheBuffers[set][index], shape) }
        }
        inputs = Array(2) { set ->
            mapOf("mix" to mix) + CACHE_NAMES.indices.associate { CACHE_NAMES[it] to caches[set][it] }
        }
        outputs = Array(2) { set ->
            mapOf("enh" to enhanced) + CACHE_NAMES.indices.associate { CACHE_NAMES[it] + "_out" to caches[1 - set][it] }
        }
    }

    override fun process(input: FloatArray, output: FloatArray) {
        require(input.size == HOP_SIZE && output.size == HOP_SIZE)
        stft.analyze(input, inputSpectrum)

        mixBuffer.clear()
        for (bin in 0 until BIN_COUNT) {
            mixBuffer.put(inputSpectrum[bin])
            mixBuffer.put(inputSpectrum[bin + BIN_COUNT])
        }
        mixBuffer.rewind()

        val startedAt = System.nanoTime()
        // The result only lists the pinned tensors, so closing it frees nothing of ours.
        session.run(inputs[cacheSet], outputs[cacheSet]).close()
        cacheSet = 1 - cacheSet
        trackInferenceTime(startedAt)

        enhancedBuffer.rewind()
        enhancedBuffer.get(interleavedSpectrum)
        enhancedBuffer.rewind()
        for (bin in 0 until BIN_COUNT) {
            enhancedSpectrum[bin] = interleavedSpectrum[bin * 2]
            enhancedSpectrum[bin + BIN_COUNT] = interleavedSpectrum[bin * 2 + 1]
        }
        stft.synthesize(enhancedSpectrum, output)
        limit(output)
    }

    override fun inferenceMs(): Float = smoothedInferenceMs

    override fun reset() {
        cacheBuffers.forEach { set -> set.forEach(::clearBuffer) }
        cacheSet = 0
        stft.reset()
        smoothedInferenceMs = 0f
    }

    override fun close() {
        tensors.forEach { it.close() }
        tensors.clear()
        sharedSession.close()
    }

    private fun tensor(buffer: FloatBuffer, shape: LongArray): OnnxTensor =
        OnnxTensor.createTensor(environment, buffer, shape).also { tensors += it }

    private fun trackInferenceTime(startedAtNanos: Long) {
        val inferenceMs = (System.nanoTime() - startedAtNanos) / 1_000_000f
        smoothedInferenceMs = if (smoothedInferenceMs == 0f) {
            inferenceMs
        } else {
            smoothedInferenceMs * 0.9f + inferenceMs * 0.1f
        }
    }

    private fun limit(frame: FloatArray) {
        var peak = 0f
        for (sample in frame) peak = maxOf(peak, abs(sample))
        if (peak > 0.98f) {
            val scale = 0.98f / peak
            for (index in frame.indices) frame[index] *= scale
        }
    }

    private fun directFloatBuffer(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

    private fun clearBuffer(buffer: FloatBuffer) {
        buffer.clear()
        while (buffer.hasRemaining()) buffer.put(0f)
        buffer.rewind()
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FFT_SIZE = 512
        const val HOP_SIZE = 256
        const val BIN_COUNT = FFT_SIZE / 2 + 1
        const val SPECTRUM_SIZE = BIN_COUNT * 2
        internal const val MODEL_ASSET = "gtcrn.onnx"

        private val MIX_SHAPE = longArrayOf(1, 257, 1, 2)

        /** The model's caches; each has an input of this name and an output named with "_out". */
        private val CACHE_NAMES = arrayOf("conv_cache", "tra_cache", "inter_cache")
        private val CACHE_SHAPES = listOf(
            longArrayOf(2, 1, 16, 16, 33),
            longArrayOf(2, 3, 1, 1, 16),
            longArrayOf(2, 1, 33, 16),
        )
    }
}
