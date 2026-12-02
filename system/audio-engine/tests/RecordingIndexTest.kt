// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.nio.file.Files

fun main() {
    val root = Files.createTempDirectory("recording-index-test").toFile()
    try {
        val index = RecordingIndex(root)
        val first = index.begin(100)
        first.file.writeBytes(ByteArray(100))
        check(index.list().isEmpty())
        val a = index.seal(first, 200, 100)
        val second = index.begin(300)
        second.file.writeBytes(ByteArray(200))
        val b = index.seal(second, 400, 100)
        check(index.list().map { it.id } == listOf(b.id, a.id))
        check(index.list(from = 201).single() == b)
        check(index.list(offset = 1, limit = 1).single() == a)
        check(index.updateTranscript(a.id, "transcribing")?.state == "transcribing")
        check(index.updateTranscript(a.id, "transcribing") == null)
        val incomplete = index.begin(500)
        incomplete.file.writeBytes(ByteArray(20))
        val recovered = RecordingIndex(root)
        recovered.recover()
        check(!incomplete.file.exists())
        check(recovered.read(a.id)?.state == "failed")
        check(recovered.updateTranscript(b.id, "transcribed", "test only") == null)
        check(recovered.updateTranscript(b.id, "transcribing") != null)
        check(recovered.updateTranscript(b.id, "transcribed", "test only")?.transcript == "test only")
        check(RecordingIndex(root).read(b.id)?.transcript == "test only")
        check(runCatching { recovered.read("../private") }.isFailure)
        val bytes = root.listFiles()!!.filter { it.name.startsWith(b.id) }.sumOf { it.length() }
        check(recovered.rotate(bytes))
        check(recovered.list().single().id == b.id)
        check(recovered.delete(b.id))
        check(recovered.list().isEmpty())
        println("RecordingIndexTest passed")
    } finally { root.deleteRecursively() }
}
