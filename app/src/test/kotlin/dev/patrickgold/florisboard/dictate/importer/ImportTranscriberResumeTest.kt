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
            val attempt1Pieces = (1..3).map { File(dir, "part_$it.wav").apply { writeText("p$it") } }
            val sentAttempt1 = mutableListOf<Int>()
            assertFailsWith<IOException> {
                ImportTranscriber.transcribePieces(original, attempt1Pieces, jobKey) { index, _ ->
                    sentAttempt1.add(index)
                    when (index) {
                        0 -> "First part."
                        1 -> ""
                        else -> throw IOException("rate limit")
                    }
                }
            }
            assertEquals(listOf(0, 1, 2), sentAttempt1)
            // Temp chunk files must be cleaned up on failure, while the original remains untouched.
            assertTrue(original.exists())
            assertTrue(attempt1Pieces.none { it.exists() })

            // Second attempt ("Try again"): resumes at index 2 and only sends piece 2.
            val attempt2Pieces = (1..3).map { File(dir, "part_$it.wav").apply { writeText("p$it") } }
            val sentAttempt2 = mutableListOf<Int>()
            var resumedFrom = -1
            val texts = ImportTranscriber.transcribePieces(
                audio = original,
                pieces = attempt2Pieces,
                job = jobKey,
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

            // After success, unfinished state is cleared so a fresh run starts from piece 0 again.
            val attempt3Pieces = (1..3).map { File(dir, "part_$it.wav").apply { writeText("p$it") } }
            val sentAttempt3 = mutableListOf<Int>()
            ImportTranscriber.transcribePieces(original, attempt3Pieces, jobKey) { index, _ ->
                sentAttempt3.add(index)
                "fresh-$index"
            }
            assertEquals(listOf(0, 1, 2), sentAttempt3)
            assertTrue(attempt3Pieces.none { it.exists() })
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
    fun `cancellation deletes temp chunks and never deletes the original audio`() = runBlocking {
        withTempDir { dir ->
            val original = File(dir, "single.wav").apply { writeText("orig") }
            val singleJob = listOf(original.path, original.length(), original.lastModified(), 1)
            assertFailsWith<CancellationException> {
                ImportTranscriber.transcribePieces(original, listOf(original), singleJob) { _, _ ->
                    throw CancellationException("user cancelled")
                }
            }
            assertTrue(original.exists(), "original audio must never be deleted")

            val chunks = (1..2).map { File(dir, "c_$it.wav").apply { writeText("c$it") } }
            val multiJob = listOf(original.path, original.length(), original.lastModified(), 2)
            assertFailsWith<CancellationException> {
                ImportTranscriber.transcribePieces(original, chunks, multiJob) { index, _ ->
                    if (index == 0) "done" else throw CancellationException("cancelled")
                }
            }
            assertTrue(original.exists())
            assertTrue(chunks.none { it.exists() })

            // Resetting clears the saved partial state.
            ImportTranscriber.resetUnfinished()
            val retryChunks = (1..2).map { File(dir, "r_$it.wav").apply { writeText("r$it") } }
            val sent = mutableListOf<Int>()
            ImportTranscriber.transcribePieces(original, retryChunks, multiJob) { index, _ ->
                sent.add(index)
                "p$index"
            }
            assertEquals(listOf(0, 1), sent)
            assertFalse(retryChunks.any { it.exists() })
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
