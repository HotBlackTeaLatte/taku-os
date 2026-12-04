// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** Local only; the vocabulary is an explicitly selected pronunciation preset. */
internal class StandbyKeywordSpotter(base: File, keywords: List<String>, cache: File) : AutoCloseable {
    private val spotter: KeywordSpotter
    private val stream: com.k2fsa.sherpa.onnx.OnlineStream
    init {
        check(ModelResources.kwsReady(base))
        val dir=File(base,"kws")
        val file=File.createTempFile("kws-", ".txt", cache)
        try {
            file.writeText(WakeKeywords.encoded(keywords)+"\n")
            spotter=KeywordSpotter(null, KeywordSpotterConfig(
                modelConfig=OnlineModelConfig(transducer=OnlineTransducerModelConfig(
                    encoder=File(dir,"encoder.onnx").path, decoder=File(dir,"decoder.onnx").path,
                    joiner=File(dir,"joiner.onnx").path), tokens=File(dir,"tokens.txt").path,
                    modelType="zipformer2", numThreads=1), keywordsFile=file.path,
                keywordsScore=WakeKeywords.SCORE, keywordsThreshold=WakeKeywords.THRESHOLD))
            stream=try { spotter.createStream() } catch(error: Throwable) { spotter.release(); throw error }
        } finally { file.delete() }
    }
    fun accept(samples: FloatArray): Boolean {
        stream.acceptWaveform(samples,16000)
        while(spotter.isReady(stream)) {
            spotter.decode(stream)
            if(spotter.getResult(stream).keyword.isNotEmpty()) return true
        }
        return false
    }
    fun reset() { spotter.reset(stream) }
    override fun close() { stream.release(); spotter.release() }
}
