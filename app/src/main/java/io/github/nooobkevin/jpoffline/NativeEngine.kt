package io.github.nooobkevin.jpoffline

import androidx.annotation.Keep

internal class NativeEngine {
    private var handle = 0L
    @Volatile private var cancelled = false

    private fun start(): Long {
        if (handle == 0L) {
            System.loadLibrary("jptranslator")
            val created = create()
            synchronized(this) {
                handle = created
                setCancelled(handle, cancelled)
            }
        }
        return handle
    }

    @Synchronized
    fun cancel(value: Boolean) {
        cancelled = value
        if (handle != 0L) setCancelled(handle, value)
    }

    fun isCancelled(): Boolean = cancelled

    fun load(path: String, reload: Boolean) = load(start(), path.encodeToByteArray(), reload)

    fun translate(prompt: String, threads: Int, sink: TokenSink): DoubleArray =
        translate(start(), prompt.encodeToByteArray(), threads, sink)

    @Synchronized
    fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0L
    }

    @Keep
    fun interface TokenSink {
        @Keep fun onBytes(bytes: ByteArray)
    }

    private external fun create(): Long
    private external fun destroy(handle: Long)
    private external fun setCancelled(handle: Long, cancelled: Boolean)
    private external fun load(handle: Long, path: ByteArray, reload: Boolean)
    private external fun translate(handle: Long, prompt: ByteArray, threads: Int, sink: TokenSink): DoubleArray
}
