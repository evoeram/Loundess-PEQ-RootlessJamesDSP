package me.timschneeberger.rootlessjamesdsp.utils

import android.util.Log
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspWrapper
import java.io.File

/**
 * Pins the calling thread to the big CPU cluster.
 *
 * The scheduler happily places real-time audio threads on a little A55 core,
 * where the heavy ONNX enhancer runs ~2x slower than on the prime cluster
 * (observed on SD888: inference 12 ms on cpu1 vs ~6 ms on cpu5, budget 10 ms
 * — audible stutter). There is no public affinity API, so this goes through
 * the wrapper's sched_setaffinity JNI hook.
 *
 * Big cores are detected from cpufreq; the mask is intersected with the
 * thread's current affinity, and every failure degrades to a no-op.
 */
object RealtimeAffinity {
    private const val TAG = "RealtimeAffinity"

    /** Mask of cores with a max frequency close to the fastest cluster, or null if unknown. */
    val bigCoreMask: Long? by lazy {
        runCatching { detect() }.getOrNull()
    }

    private fun detect(): Long? {
        val freqs = HashMap<Int, Int>()
        File("/sys/devices/system/cpu").listFiles { file ->
            file.name.matches(Regex("cpu\\d+"))
        }?.forEach { cpuDir ->
            val index = cpuDir.name.removePrefix("cpu").toIntOrNull() ?: return@forEach
            val freqFile = File(cpuDir, "cpufreq/cpuinfo_max_freq")
            val freq = freqFile.readText().trim().toIntOrNull() ?: return@forEach
            freqs[index] = freq
        }
        if (freqs.isEmpty()) return null
        val max = freqs.values.max()
        // The prime cluster is within ~15% of the top frequency on big.LITTLE
        // SoCs; LITTLE cores sit at 50-70%. Includes prime + big, excludes LITTLE.
        val big = freqs.filterValues { it >= max * 0.8 }.keys
        if (big.isEmpty() || big.size == freqs.size) return null
        var mask = 0L
        big.forEach { mask = mask or (1L shl it) }

        // Stay inside the thread's allowed set (hotplug / restricted cgroups)
        val allowed = JamesDspWrapper.nativeGetThreadAffinity()
        if (allowed != 0L) mask = mask and allowed
        if (mask == 0L) return null
        Log.i(TAG, "Big cores detected: $big (mask 0x${mask.toString(16)})")
        return mask
    }

    /**
     * Pins the calling thread to the big cores.
     * @return the previous mask to pass into [restore], or null when unsupported.
     */
    fun pin(): Long? {
        val mask = bigCoreMask ?: return null
        val previous = JamesDspWrapper.nativeGetThreadAffinity()
        if (!JamesDspWrapper.nativeSetThreadAffinity(mask)) {
            Log.w(TAG, "sched_setaffinity failed; keeping scheduler default")
            return null
        }
        return previous
    }

    /** Restores a mask previously returned by [pin]; null/no-op safe. */
    fun restore(previous: Long?) {
        if (previous != null && previous != 0L)
            JamesDspWrapper.nativeSetThreadAffinity(previous)
    }
}
