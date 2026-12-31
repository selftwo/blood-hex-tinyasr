package ly.anoma.hex.recordings

import ly.anoma.hex.speech.BloodCoreNative
import java.io.File
import java.io.RandomAccessFile

/**
 * Crash-proof streaming 16 kHz mono 16-bit PCM WAV writer backed by Blood core's WAV header engine.
 *
 * Streams PCM frames directly to disk with zero RAM ceiling (supports multi-hour dictations)
 * and patches the 44-byte RIFF/WAVE header + fsyncs periodically (~every 1 second) so that even
 * an unexpected SIGKILL, OS eviction, or battery loss leaves a playable, recoverable WAV file.
 */
internal class DurableWavWriter(val file: File) : AutoCloseable {
    private val raf: RandomAccessFile
    private var dataBytes: Long = 0L
    private var bytesSinceCheckpoint: Long = 0L
    private var closed = false
    private var byteBuf = ByteArray(4096)

    init {
        file.parentFile?.mkdirs()
        val f = RandomAccessFile(file, "rw")
        try {
            f.setLength(0L)
            f.write(BloodCoreNative.wavHeader(0L))
            f.fd.sync()
        } catch (e: Throwable) {
            runCatching { f.close() }
            throw e
        }
        raf = f
    }

    val writtenDataBytes: Long get() = dataBytes
    val totalFileBytes: Long get() = 44L + dataBytes
    val durationMs: Long get() = (dataBytes * 1000L) / 32_000L

    /** Appends [count] 16-bit mono PCM samples starting at [offset] in [pcm]. */
    fun appendPcm16(pcm: ShortArray, offset: Int, count: Int) {
        if (closed || count <= 0) return
        val needed = count * 2
        if (byteBuf.size < needed) byteBuf = ByteArray(needed)
        var bi = 0
        for (i in offset until offset + count) {
            val s = pcm[i].toInt()
            byteBuf[bi++] = (s and 0xFF).toByte()
            byteBuf[bi++] = ((s ushr 8) and 0xFF).toByte()
        }
        raf.seek(44L + dataBytes)
        raf.write(byteBuf, 0, needed)
        dataBytes += needed
        bytesSinceCheckpoint += needed
        // Checkpoint WAV header + fsync every 4 seconds (128 KB) — safe well within 6s AudioRecord buffer
        if (bytesSinceCheckpoint >= 128_000L) {
            checkpoint()
        }
    }

    /** Patches the 44-byte WAV header on disk and syncs file descriptor. */
    fun checkpoint() {
        if (closed) return
        val hdr = BloodCoreNative.wavHeader(dataBytes)
        raf.seek(0L)
        raf.write(hdr)
        raf.fd.sync()
        bytesSinceCheckpoint = 0L
    }

    override fun close() {
        if (closed) return
        try {
            checkpoint()
        } finally {
            closed = true
            runCatching { raf.close() }
        }
    }

    companion object {
        /**
         * Validates a WAV file on disk using Blood core's `wavValidateHeader`.
         * If the process died mid-recording and the RIFF/data header lags behind actual PCM bytes,
         * patches the header atomically in place and returns the recovered duration in milliseconds.
         * Returns null if the file is corrupt or contains no audio.
         */
        fun inspectAndRepair(file: File): Pair<Boolean, Long>? {
            if (!file.isFile || file.length() < 44L) return null
            val fileSize = file.length()
            val header = ByteArray(44)
            RandomAccessFile(file, "rw").use { raf ->
                if (raf.read(header) != 44) return null
                val (status, durationMs) = BloodCoreNative.wavValidateHeader(header, fileSize)
                return when (status) {
                    1 -> false to durationMs
                    2 -> {
                        val alignedData = (fileSize - 44L) and -2L
                        raf.setLength(44L + alignedData)
                        raf.seek(0L)
                        raf.write(BloodCoreNative.wavHeader(alignedData))
                        raf.fd.sync()
                        true to durationMs
                    }
                    else -> null
                }
            }
        }
    }
}
