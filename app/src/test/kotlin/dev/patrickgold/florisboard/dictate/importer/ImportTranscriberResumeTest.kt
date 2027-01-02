/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.importer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImportTranscriberResumeTest {

    @BeforeTest
    fun setUp() {
        ImportTranscriber.resetUnfinished()
    }

    @AfterTest
    fun tearDown() {
        ImportTranscriber.resetUnfinished()
    }

    @Test
    fun `retry sends only missing pieces, preserves silent parts, and cleans up temp chunks`() = runBlocking {
        withTempDir { dir ->
            val original = File(dir, "meeting.m4a").apply { writeText("original") }
            val jobKey = listOf(original.path, original.length(), original.lastModified(), 3, "openai", "", "whisper-1", "en", 100)

            // First attempt: piece 0 succeeds, piece 1 is silent (""), piece 2 fails.
            val partsDir1 = File(dir, "parts_1").apply { mkdirs() }
            val attempt1Pieces = (1..3).map { File(partsDir1, "part_$it.wav").apply { writeText("p$it") } }
            val sentAttempt1 = mutableListOf<Int>()
            assertFailsWith<IOException> {
                ImportTranscriber.transcribePieces(original, attempt1Pieces, jobKey, ownedDir = partsDir1) { index, _ ->
                    sentAttempt1.add(index)
                    when (index) {
                        0 -> "First part."
                        1 -> ""
                        else -> throw IOException("rate limit")
                    }
                }
            }
            assertEquals(listOf(0, 1, 2), sentAttempt1)
            // Temp chunk files and ownedDir must be cleaned up on failure, while the original remains untouched.
            assertTrue(original.exists())
            assertTrue(attempt1Pieces.none { it.exists() })
            assertFalse(partsDir1.exists())

            // Second attempt ("Try again"): resumes at index 2 and only sends piece 2.
            val partsDir2 = File(dir, "parts_2").apply { mkdirs() }
            val attempt2Pieces = (1..3).map { File(partsDir2, "part_$it.wav").apply { writeText("p$it") } }
            val sentAttempt2 = mutableListOf<Int>()
            var resumedFrom = -1
            val texts = ImportTranscriber.transcribePieces(
                audio = original,
                pieces = attempt2Pieces,
                job = jobKey,
                ownedDir = partsDir2,
                onResume = { done, _ -> resumedFrom = done },
            ) { index, _ ->
                sentAttempt2.add(index)
                "Third part."
            }
            assertEquals(2, resumedFrom)
            assertEquals(listOf(2), sentAttempt2)
            assertEquals(listOf("First part.", "", "Third part."), texts)
            assertTrue(original.exists())
            assertTrue(attempt2Pieces.none { it.exists() })
            assertFalse(partsDir2.exists())

            // After success, unfinished state is cleared so a fresh run starts from piece 0 again.
            val partsDir3 = File(dir, "parts_3").apply { mkdirs() }
            val attempt3Pieces = (1..3).map { File(partsDir3, "part_$it.wav").apply { writeText("p$it") } }
            val sentAttempt3 = mutableListOf<Int>()
            ImportTranscriber.transcribePieces(original, attempt3Pieces, jobKey, ownedDir = partsDir3) { index, _ ->
                sentAttempt3.add(index)
                "fresh-$index"
            }
            assertEquals(listOf(0, 1, 2), sentAttempt3)
            assertTrue(attempt3Pieces.none { it.exists() })
            assertFalse(partsDir3.exists())
        }
    }

    @Test
    fun `changed job parameters discard previous unfinished progress`() = runBlocking {
        withTempDir { dir ->
            val original = File(dir, "memo.m4a").apply { writeText("memo") }
            val jobEn = listOf(original.path, original.length(), original.lastModified(), 2, "groq", "", "whisper-large-v3", "en", 100)
            val jobDe = listOf(original.path, original.length(), original.lastModified(), 2, "groq", "", "whisper-large-v3", "de", 100)

            val firstPieces = (1..2).map { File(dir, "a_$it.wav").apply { writeText("a$it") } }
            assertFailsWith<IOException> {
                ImportTranscriber.transcribePieces(original, firstPieces, jobEn) { index, _ ->
                    if (index == 0) "English part" else throw IOException("fail")
                }
            }

            val secondPieces = (1..2).map { File(dir, "b_$it.wav").apply { writeText("b$it") } }
            val sent = mutableListOf<Int>()
            val texts = ImportTranscriber.transcribePieces(original, secondPieces, jobDe) { index, _ ->
                sent.add(index)
                "Deutsch-$index"
            }
            assertEquals(listOf(0, 1), sent)
            assertEquals(listOf("Deutsch-0", "Deutsch-1"), texts)
            assertTrue(secondPieces.none { it.exists() })
        }
    }

    @Test
    fun `cancellation deletes temp chunks while preserving per-file resume progress until screen closes`() = runBlocking {
        withTempDir { dir ->
            val original = File(dir, "single.wav").apply { writeText("orig") }
            val singleJob = listOf(original.path, original.length(), original.lastModified(), 1)
            assertFailsWith<CancellationException> {
                ImportTranscriber.transcribePieces(original, listOf(original), singleJob) { _, _ ->
                    throw CancellationException("user cancelled")
                }
            }
            assertTrue(original.exists(), "original audio must never be deleted")

            val partsDir = File(dir, "cancel_parts").apply { mkdirs() }
            val chunks = (1..2).map { File(partsDir, "c_$it.wav").apply { writeText("c$it") } }
            val multiJob = listOf(original.path, original.length(), original.lastModified(), 2)
            assertFailsWith<CancellationException> {
                ImportTranscriber.transcribePieces(original, chunks, multiJob, ownedDir = partsDir) { index, _ ->
                    if (index == 0) "done-0" else throw CancellationException("cancelled")
                }
            }
            assertTrue(original.exists())
            assertTrue(chunks.none { it.exists() })
            assertFalse(partsDir.exists())

            // Without manual reset, retrying resumes from completed piece 0.
            val retryDir = File(dir, "retry_parts").apply { mkdirs() }
            val retryChunks = (1..2).map { File(retryDir, "r_$it.wav").apply { writeText("r$it") } }
            val sent = mutableListOf<Int>()
            val result = ImportTranscriber.transcribePieces(original, retryChunks, multiJob, ownedDir = retryDir) { index, _ ->
                sent.add(index)
                "resumed-$index"
            }
            assertEquals(listOf(1), sent)
            assertEquals(listOf("done-0", "resumed-1"), result)
            assertFalse(retryChunks.any { it.exists() })
            assertFalse(retryDir.exists())
        }
    }

    @Test
    fun `overlapping concurrent imports isolate chunk dirs and resume state`() = runBlocking {
        withTempDir { dir ->
            val audioA = File(dir, "share_a/voice.ogg").apply { parentFile?.mkdirs(); writeText("A") }
            val audioB = File(dir, "share_b/voice.ogg").apply { parentFile?.mkdirs(); writeText("B") }
            val jobA = listOf(audioA.path, audioA.length(), audioA.lastModified(), 2, "openai", "", "whisper-1", "en", 100)
            val jobB = listOf(audioB.path, audioB.length(), audioB.lastModified(), 2, "openai", "", "whisper-1", "en", 100)

            val partsDirA = File(dir, "parts_a").apply { mkdirs() }
            val partsDirB = File(dir, "parts_b").apply { mkdirs() }
            val chunksA = (1..2).map { File(partsDirA, "part_$it.wav").apply { writeText("A$it") } }
            val chunksB = (1..2).map { File(partsDirB, "part_$it.wav").apply { writeText("B$it") } }

            val bStarted = CompletableDeferred<Unit>()
            val aFailed = CompletableDeferred<Unit>()

            val deferredA = async(Dispatchers.Default) {
                runCatching {
                    ImportTranscriber.transcribePieces(audioA, chunksA, jobA, ownedDir = partsDirA) { index, piece ->
                        assertEquals("A${index + 1}", piece.readText())
                        if (index == 0) {
                            bStarted.await()
                            "A-part-0"
                        } else {
                            throw IOException("import A failed on part 1")
                        }
                    }
                }.also { aFailed.complete(Unit) }
            }

            val deferredB = async(Dispatchers.Default) {
                ImportTranscriber.transcribePieces(audioB, chunksB, jobB, ownedDir = partsDirB) { index, piece ->
                    if (index == 0) {
                        bStarted.complete(Unit)
                        // Wait until import A has failed and cleaned up its own partsDirA.
                        aFailed.await()
                    }
                    // Import A's cleanup must not have deleted import B's chunks or directory.
                    assertTrue(piece.exists(), "import B chunk $index must survive import A's cleanup")
                    assertEquals("B${index + 1}", piece.readText())
                    "B-part-$index"
                }
            }

            val resultA = deferredA.await()
            val resultB = deferredB.await()
            assertTrue(resultA.exceptionOrNull() is IOException)
            assertEquals(listOf("B-part-0", "B-part-1"), resultB)
            assertFalse(partsDirA.exists())
            assertFalse(partsDirB.exists())
            assertTrue(audioA.exists())
            assertTrue(audioB.exists())

            // Import B's completion must NOT have wiped import A's saved resume progress.
            val retryDirA = File(dir, "parts_a_retry").apply { mkdirs() }
            val retryChunksA = (1..2).map { File(retryDirA, "part_$it.wav").apply { writeText("A$it") } }
            val resentA = mutableListOf<Int>()
            val resumedA = ImportTranscriber.transcribePieces(audioA, retryChunksA, jobA, ownedDir = retryDirA) { index, _ ->
                resentA.add(index)
                "A-part-1"
            }
            assertEquals(listOf(1), resentA)
            assertEquals(listOf("A-part-0", "A-part-1"), resumedA)
            assertFalse(retryDirA.exists())
        }
    }

    @Test
    fun `simultaneous imports with identical display names allocate isolated directories and independent cleanup`() = runBlocking {
        withTempDir { cacheDir ->
            val targetA = allocateShareCopyTarget(cacheDir, "voice_note.m4a").apply { writeText("audio-A") }
            val targetB = allocateShareCopyTarget(cacheDir, "voice_note.m4a").apply { writeText("audio-B") }

            // Distinct parent directories and files despite identical displayName.
            assertTrue(targetA.parentFile != targetB.parentFile)
            assertTrue(targetA.absolutePath != targetB.absolutePath)
            assertEquals("audio-A", targetA.readText())
            assertEquals("audio-B", targetB.readText())

            // Seed unfinished resume progress for both identical-filename imports.
            val jobA = listOf(targetA.path, targetA.length(), targetA.lastModified(), 2, "openai", "", "whisper-1", "en", 100)
            val jobB = listOf(targetB.path, targetB.length(), targetB.lastModified(), 2, "openai", "", "whisper-1", "en", 100)
            assertFailsWith<IOException> {
                ImportTranscriber.transcribePieces(targetA, listOf(targetA, targetA), jobA) { i, _ ->
                    if (i == 0) "A0" else throw IOException("fail A")
                }
            }
            assertFailsWith<IOException> {
                ImportTranscriber.transcribePieces(targetB, listOf(targetB, targetB), jobB) { i, _ ->
                    if (i == 0) "B0" else throw IOException("fail B")
                }
            }

            // Closing task A removes only A's directory and A's resume record; B's file and progress survive.
            ImportTranscriber.clearUnfinishedFor(targetA)
            targetA.parentFile!!.deleteRecursively()
            assertFalse(targetA.exists())
            assertTrue(targetB.exists())
            assertEquals("audio-B", targetB.readText())

            // Retrying B still resumes from piece 1 with B's audio intact.
            val sentB = mutableListOf<Int>()
            val textsB = ImportTranscriber.transcribePieces(targetB, listOf(targetB, targetB), jobB) { i, _ ->
                sentB.add(i)
                "B1"
            }
            assertEquals(listOf(1), sentB)
            assertEquals(listOf("B0", "B1"), textsB)

            // Closing task B removes B's directory cleanly.
            ImportTranscriber.clearUnfinishedFor(targetB)
            targetB.parentFile!!.deleteRecursively()
            assertFalse(targetB.exists())

            // Verify reverse closing order (closing D first keeps C's file and resume progress intact)
            // and verify converted target paths are strictly unique for identical basenames.
            val targetC = allocateShareCopyTarget(cacheDir, "same.ogg").apply { writeText("audio-C") }
            val targetD = allocateShareCopyTarget(cacheDir, "same.ogg").apply { writeText("audio-D") }
            val convC = dev.patrickgold.florisboard.dictate.audio.AudioConvert.allocateTargetFile(cacheDir, targetC, "m4a")
            val convD = dev.patrickgold.florisboard.dictate.audio.AudioConvert.allocateTargetFile(cacheDir, targetD, "m4a")
            assertTrue(convC.absolutePath != convD.absolutePath)

            val jobC = listOf(targetC.path, targetC.length(), targetC.lastModified(), 2, "openai", "", "whisper-1", "en", 100)
            val jobD = listOf(targetD.path, targetD.length(), targetD.lastModified(), 2, "openai", "", "whisper-1", "en", 100)
            assertFailsWith<IOException> {
                ImportTranscriber.transcribePieces(targetC, listOf(targetC, targetC), jobC) { i, _ ->
                    if (i == 0) "C0" else throw IOException("fail C")
                }
            }
            assertFailsWith<IOException> {
                ImportTranscriber.transcribePieces(targetD, listOf(targetD, targetD), jobD) { i, _ ->
                    if (i == 0) "D0" else throw IOException("fail D")
                }
            }

            // Closing task D first must leave C's file and saved piece-0 progress untouched.
            ImportTranscriber.clearUnfinishedFor(targetD)
            targetD.parentFile!!.deleteRecursively()
            assertFalse(targetD.exists())
            assertTrue(targetC.exists())
            assertEquals("audio-C", targetC.readText())

            // Retrying C submits only piece 1 and retains piece 0's original transcript.
            val sentC = mutableListOf<Int>()
            val textsC = ImportTranscriber.transcribePieces(targetC, listOf(targetC, targetC), jobC) { i, _ ->
                sentC.add(i)
                "C1"
            }
            assertEquals(listOf(1), sentC)
            assertEquals(listOf("C0", "C1"), textsC)

            ImportTranscriber.clearUnfinishedFor(targetC)
            targetC.parentFile!!.deleteRecursively()
            assertFalse(targetC.exists())
        }
    }

    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("dictate-import-resume").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
