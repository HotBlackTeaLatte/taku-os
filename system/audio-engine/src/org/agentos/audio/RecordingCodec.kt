// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import android.os.SystemClock

/** Encodes a bounded segment. Callers publish it only after a successful EOS/muxer close. */
internal class RecordingCodec(file: File) : AutoCloseable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var closed = false
    private var ended = false
    var samples = 0L
        private set

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RecordingPolicy.RATE, 1)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, RecordingPolicy.BIT_RATE)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (error: Exception) {
            runCatching { codec.release() }
            throw error
        }
    }

    fun append(bytes: ByteArray, count: Int = bytes.size) {
        require(!closed && !ended && count in 0..bytes.size && count % 2 == 0)
        var offset = 0
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (offset < count) {
            check(SystemClock.elapsedRealtime() < deadline)
            drain()
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) continue
            val input = checkNotNull(codec.getInputBuffer(index))
            input.clear()
            val size = minOf(input.remaining(), count - offset) and -2
            check(size > 0)
            input.put(bytes, offset, size)
            codec.queueInputBuffer(index, 0, size, samples * 1_000_000 / RecordingPolicy.RATE, 0)
            samples += size / 2
            offset += size
        }
        drain()
    }

    fun finish(): Long {
        check(!closed && !ended && samples > 0)
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (true) {
            check(SystemClock.elapsedRealtime() < deadline)
            drain()
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) continue
            codec.queueInputBuffer(index, 0, 0, samples * 1_000_000 / RecordingPolicy.RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            break
        }
        while (!ended) {
            check(SystemClock.elapsedRealtime() < deadline)
            drain(10_000)
        }
        check(track >= 0)
        checkNotNull(muxer).stop()
        track = -1
        close()
        return samples * 1_000 / RecordingPolicy.RATE
    }

    private fun drain(timeout: Long = 0) {
        val info = MediaCodec.BufferInfo()
        while (!ended) {
            when (val index = codec.dequeueOutputBuffer(info, timeout)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(track < 0)
                    track = checkNotNull(muxer).addTrack(codec.outputFormat)
                    checkNotNull(muxer).start()
                }
                else -> if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            check(track >= 0)
                            val buffer = checkNotNull(codec.getOutputBuffer(index))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            checkNotNull(muxer).writeSampleData(track, buffer, info)
                        }
                        ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { codec.releaseOutputBuffer(index, false) }
                } else return
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        if (track >= 0) runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        muxer = null
    }
}
