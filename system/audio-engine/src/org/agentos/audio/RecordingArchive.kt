// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.KeyguardManager
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * On-device transcription of an already sealed, user-owned audio file.
 * No remote provider, automatic Memory writes, or transcript logging.
 */
internal object RecordingArchive {
    private val worker = Executors.newSingleThreadExecutor()
    fun unlocked(context: Context): Boolean =
        !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
        context.getSystemService(PowerManager::class.java).isInteractive

    fun transcribe(context: Context, index: RecordingIndex, id: String, language: String) {
        require(language in listOf("en-US", "zh-CN"))
        if (!unlocked(context)) throw AudioFailure("UNLOCK_REQUIRED", "Unlock the device first")
        val current = index.read(id) ?: throw AudioFailure("NOT_FOUND", "Recording not found")
        val file = index.sealedAudio(id) ?: throw AudioFailure("NOT_FOUND", "Recording not found")
        if (current.state == "transcribing" || index.updateTranscript(id, "transcribing") == null)
            throw AudioFailure("RESOURCE_BUSY", "Transcription already pending")
        worker.execute {
            try {
                // Do not begin or continue a content-reading operation after locking.
                check(unlocked(context))
                val parts = mutableListOf<String>()
                StreamingRecognizer(ModelResources.root(context), language) { text, final ->
                    if (final) parts.add(text)
                }.use { recognizer ->
                    decode(file, { unlocked(context) }) { pcm -> recognizer.accept(pcm) }
                    check(unlocked(context))
                    recognizer.finish()
                }
                check(unlocked(context))
                index.updateTranscript(id, "transcribed", parts.joinToString(" "))
                index.rotate(RecordingCapture.settings().maxBytes)
            } catch (_: Exception) { runCatching { index.updateTranscript(id, "failed") } }
        }
    }

    private fun decode(file: File, allowed: () -> Boolean, sink: (ShortArray) -> Unit) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track")
            val format = extractor.getTrackFormat(track)
            require(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == RecordingPolicy.RATE &&
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
            extractor.selectTrack(track)
            val codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var queuedEnd = false
            var done = false
            var lastProgress = SystemClock.elapsedRealtime()
            while (!done) {
                check(allowed())
                check(SystemClock.elapsedRealtime() - lastProgress < 5_000)
                if (!queuedEnd) {
                    val input = codec.dequeueInputBuffer(10_000)
                    if (input >= 0) {
                        lastProgress = SystemClock.elapsedRealtime()
                        val buffer = checkNotNull(codec.getInputBuffer(input))
                        val count = extractor.readSampleData(buffer, 0)
                        if (count < 0) {
                            codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            queuedEnd = true
                        } else {
                            codec.queueInputBuffer(input, 0, count, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val output = codec.dequeueOutputBuffer(info, 10_000)
                if (output >= 0) {
                    lastProgress = SystemClock.elapsedRealtime()
                    try {
                        if (info.size > 0) {
                            val buffer = checkNotNull(codec.getOutputBuffer(output))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val pcm = buffer.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val values = ShortArray(pcm.remaining())
                            pcm.get(values)
                            sink(values)
                        }
                        done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally { codec.releaseOutputBuffer(output, false) }
                }
            }
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            extractor.release()
        }
    }
}
