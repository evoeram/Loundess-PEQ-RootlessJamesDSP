package me.timschneeberger.rootlessjamesdsp.voiceisolation

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import me.timschneeberger.rootlessjamesdsp.utils.RealtimeAffinity
import java.util.concurrent.atomic.AtomicInteger

/**
 * One ONNX Runtime session shared between the channels that load the same
 * model (port of RootlessViPER4Android 62d44bd7: each channel opening its own
 * session parsed and optimised the model and prepacked its weights again).
 *
 * Everything that changes from hop to hop — the recurrent caches and the
 * input and output tensors — lives in each processor, and ONNX Runtime allows
 * concurrent runs on one session, so processors that load the same bytes
 * share the first session, counted by use and closed with the last.
 */
internal object OnnxSessionPool {
    internal class Key(val bytes: ByteArray, val intraOpThreads: Int) {
        override fun hashCode(): Int = 31 * bytes.contentHashCode() + intraOpThreads
        override fun equals(other: Any?): Boolean =
            other is Key && intraOpThreads == other.intraOpThreads && bytes.contentEquals(other.bytes)
    }

    internal class Entry(val key: Key, val session: OrtSession) {
        val refs = AtomicInteger(0)
    }

    private val lock = Any()
    private val pool = HashMap<Key, Entry>()

    /** Opens (or reuses) the session for [model] and takes one reference on it. */
    fun acquire(environment: OrtEnvironment, model: ByteArray, intraOpThreads: Int = 1): SharedSession {
        val key = Key(model, intraOpThreads)
        synchronized(lock) {
            val entry = pool.getOrPut(key) {
                val options = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(intraOpThreads)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    // ORT intra-op threads spin-wait between runs by default,
                    // burning a whole core per pool thread while the enhancer
                    // idles between hops (observed: one thread pinned at ~75%
                    // CPU on an otherwise idle device). Wake-up latency from a
                    // parked thread is microseconds against a 10 ms hop budget.
                    addConfigEntry("session.intra_op.allow_spinning", "0")
                }
                // The ORT thread pool inherits the creating thread's affinity;
                // creating the session from a big-core-pinned thread keeps the
                // pool off the LITTLE cluster
                val previousAffinity = RealtimeAffinity.pin()
                val session = options.use { environment.createSession(model, it) }
                RealtimeAffinity.restore(previousAffinity)
                Entry(key, session)
            }
            entry.refs.incrementAndGet()
            return SharedSession(entry)
        }
    }

    class SharedSession internal constructor(internal val entry: Entry) : AutoCloseable {
        val session: OrtSession get() = entry.session
        private var closed = false

        override fun close() {
            synchronized(OnnxSessionPool.lock) {
                if (closed) return
                closed = true
                if (entry.refs.decrementAndGet() == 0) {
                    // Out of the pool first: a later acquire must not hand
                    // out a session that is about to close.
                    pool.remove(entry.key)
                    entry.session.close()
                }
            }
        }
    }
}
