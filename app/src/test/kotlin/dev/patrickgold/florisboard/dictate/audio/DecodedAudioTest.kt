/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Long recordings, which used to be decoded into one array and ended the app's memory after eleven minutes
 * (issue #537). What matters is that nobody can tell the difference: the same samples, however the audio was
 * delivered and wherever it is kept.
 */
class DecodedAudioTest {

    private fun decoded(samples: FloatArray, memorySamples: Int, step: Int = 8_192): DecodedAudio =
        DecodedAudio.Builder(memorySamples).use { builder ->
            for (start in samples.indices step step) {
                val part = samples.copyOfRange(start, minOf(start + step, samples.size))
                builder.append(part, part.size)
            }
            builder.build()
        }

    /** Values 16 bits can hold and give back exactly, so memory and disk must agree to the bit. */
    private fun noise(count: Int): FloatArray {
        val random = Random(537)
        return FloatArray(count) { random.nextInt(-32_000, 32_000) / 32_768f }
    }

    @Test
    fun `audio on disk reads like audio in memory`() {
        val samples = noise(300_000)
        decoded(samples, memorySamples = 1_000_000).use { memory ->
            decoded(samples, memorySamples = 100_000).use { disk ->
                assertFalse(memory.isLong)
                assertTrue(disk.isLong)
                assertEquals(samples.size, memory.size)
                assertEquals(samples.size, disk.size)
                assertContentEquals(samples, memory.toFloatArray())
                // Forwards in windows, as the VAD reads, and jumping about, as the cutter does.
                for (from in 0 until samples.size step 512) {
                    assertNear(memory.slice(from, from + 512), disk.slice(from, from + 512))
                }
                for ((from, to) in listOf(250_000 to 299_999, 10 to 70_000, 65_535 to 65_537, 131_072 to 131_073)) {
                    assertContentEquals(samples.copyOfRange(from, to), memory.slice(from, to))
                    assertNear(memory.slice(from, to), disk.slice(from, to))
                }
                assertEquals(memory.peak(), disk.peak(), STEP)
            }
        }
    }

    @Test
    fun `a slice ends where the audio does`() {
        for (limit in listOf(100, 10)) {
            decoded(FloatArray(50) { it / 100f }, memorySamples = limit).use { audio ->
                assertEquals(5, audio.slice(45, 60).size)
                assertEquals(0, audio.slice(50, 60).size)
                assertEquals(0, audio.slice(-5, 0).size)
            }
        }
        DecodedAudio.Builder().use { it.build() }.use { empty ->
            assertEquals(0, empty.size)
            assertEquals(0, empty.toFloatArray().size)
            assertEquals(0f, empty.peak())
        }
    }

    @Test
    fun `the copy on disk leaves nothing behind`() {
        val temp = File(System.getProperty("java.io.tmpdir")!!)
        fun leftovers() = temp.listFiles { file -> file.name.startsWith("decoded_") }.orEmpty().toSet()
        val before = leftovers()
        decoded(noise(1_000), memorySamples = 100).use { audio ->
            assertEquals(before, leftovers(), "still listed while in use")
            assertEquals(1_000, audio.toFloatArray().size)
        }
        assertEquals(before, leftovers())
    }

    @Test
    fun `abandoned builder on disk cleans up without build`() {
        val temp = File(System.getProperty("java.io.tmpdir")!!)
        fun leftovers() = temp.listFiles { file -> file.name.startsWith("decoded_") }.orEmpty().toSet()
        val before = leftovers()
        assertFailsWith<IllegalStateException> {
            DecodedAudio.Builder(memorySamples = 100).use { builder ->
                val chunk = noise(500)
                builder.append(chunk, chunk.size)
                error("abort mid-decode")
            }
        }
        assertEquals(before, leftovers())
    }

    @Test
    fun `peak scan honours checkpoint cancellation`() {
        val samples = noise(200_000)
        decoded(samples, memorySamples = 50_000).use { disk ->
            var calls = 0
            val thrown = assertFailsWith<CancellationException> {
                disk.peak {
                    if (++calls == 2) throw CancellationException("cancelled")
                }
            }
            assertEquals("cancelled", thrown.message)
            assertEquals(2, calls)
        }
    }

    /** What the decoder did before it was a stream, kept here as the reference. */
    private fun resampleAtOnce(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        val outLen = ((input.size.toLong() * dstRate) / srcRate).toInt()
        val step = srcRate.toDouble() / dstRate
        return FloatArray(outLen) { i ->
            val srcPos = i * step
            val idx = srcPos.toInt()
            val frac = (srcPos - idx).toFloat()
            val a = input[idx]
            val b = if (idx + 1 < input.size) input[idx + 1] else a
            a + (b - a) * frac
        }
    }

    private fun resampled(input: FloatArray, srcRate: Int, dstRate: Int = 16_000): FloatArray {
        val out = ArrayList<Float>()
        val resampler = LinearResampler(srcRate, dstRate) { block, count -> repeat(count) { out.add(block[it]) } }
        input.forEach(resampler::push)
        resampler.finish()
        return out.toFloatArray()
    }

    @Test
    fun `resampling on the way gives what resampling at the end gave`() {
        for (rate in listOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 96_000)) {
            for (count in listOf(0, 1, 2, 3, 100, rate, rate + 1, rate * 2 + 7)) {
                val input = FloatArray(count) { (0.5 * sin(2 * PI * 200 * it / rate)).toFloat() }
                val expected = resampleAtOnce(input, rate, 16_000)
                val actual = resampled(input, rate)
                // The old one rounded down and could drop the last sample of a file. Every position counts now.
                assertEquals((count * 16_000L + rate - 1) / rate, actual.size.toLong(), "$count samples at $rate Hz")
                assertTrue(actual.size - expected.size in 0..1)
                for (i in expected.indices) {
                    assertTrue(abs(expected[i] - actual[i]) < 1e-4f, "sample $i of $count at $rate Hz")
                }
            }
        }
    }

    @Test
    fun `resampler validates rates and handles empty, same-rate, and repeated finish`() {
        assertFailsWith<IllegalArgumentException> { LinearResampler(0, 16_000) { _, _ -> } }
        assertFailsWith<IllegalArgumentException> { LinearResampler(-8_000, 16_000) { _, _ -> } }
        assertFailsWith<IllegalArgumentException> { LinearResampler(16_000, 0) { _, _ -> } }
        assertFailsWith<IllegalArgumentException> { LinearResampler(16_000, -16_000) { _, _ -> } }

        // Empty input emits nothing, even if finish() is called twice.
        var sinkCalls = 0
        val emptyResampler = LinearResampler(48_000, 16_000) { _, _ -> sinkCalls++ }
        emptyResampler.finish()
        emptyResampler.finish()
        assertEquals(0, sinkCalls)

        // Exact same rate preserves every sample verbatim without drift, and finish() is idempotent.
        val exact = FloatArray(20_000) { ((it % 97) - 48) / 100f }
        val out = ArrayList<Float>()
        val passthrough = LinearResampler(16_000, 16_000) { block, count -> repeat(count) { out.add(block[it]) } }
        exact.forEach(passthrough::push)
        passthrough.finish()
        passthrough.finish()
        assertContentEquals(exact, out.toFloatArray())
    }

    @Test
    fun `a long recording of our own is read from where it lies`() {
        withTempDir { dir ->
            val count = DecodedAudio.MEMORY_SAMPLES + 12_345
            val wav = File(dir, "long.wav")
            assertTrue(
                AudioWav.write(wav, 16_000) { append ->
                    for (start in 0 until count step 100_000) {
                        append(FloatArray(minOf(100_000, count - start)) { ((start + it) % 1_000) / 2_000f })
                    }
                },
            )
            AudioDecode.decode(wav).use { audio ->
                assertTrue(audio.isLong)
                assertEquals(count, audio.size)
                assertNear(FloatArray(500) { ((count - 500 + it) % 1_000) / 2_000f }, audio.slice(count - 500, count))
                // Cutting it, as an import over the upload limit does.
                val piece = File(dir, "piece.wav")
                assertTrue(AudioWav.write(audio, piece, listOf(intArrayOf(1_000_000, 1_200_000))))
                assertEquals(44L + 400_000L, piece.length())
                assertNear(audio.slice(1_000_000, 1_200_000), AudioDecode.decodeToMono16k(piece))
            }
        }
    }

    @Test
    fun `a stereo wav at another rate comes out mono at ours`() {
        withTempDir { dir ->
            val frames = 48_000
            val wav = File(dir, "stereo.wav")
            wav.outputStream().buffered().use { out ->
                out.write(AudioWav.header(48_000, channels = 2, bitsPerSample = 16, dataLen = frames * 4L))
                repeat(frames) {
                    for (value in intArrayOf(8_000, 4_000)) {
                        out.write(value and 0xff)
                        out.write(value shr 8)
                    }
                }
            }
            val samples = AudioDecode.decodeToMono16k(wav)
            assertEquals(16_000, samples.size)
            assertTrue(samples.all { abs(it - 6_000 / 32_768f) <= STEP })
        }
    }

    @Test
    fun `an 8-bit stereo wav downmixes and resamples to 16 kHz mono`() {
        withTempDir { dir ->
            val frames = 8_000
            val wav = File(dir, "stereo8.wav")
            wav.outputStream().buffered().use { out ->
                out.write(AudioWav.header(8_000, channels = 2, bitsPerSample = 8, dataLen = frames * 2L))
                repeat(frames) {
                    // Unsigned 8-bit PCM: 192 -> +64, 160 -> +32; average = +48 -> 48/128 = 0.375
                    out.write(192)
                    out.write(160)
                }
            }
            val samples = AudioDecode.decodeToMono16k(wav)
            assertEquals(16_000, samples.size)
            assertTrue(samples.all { abs(it - 48f / 128f) <= 1e-4f })
        }
    }

    @Test
    fun `a decode can be stopped on the way`() {
        withTempDir { dir ->
            val wav = File(dir, "some.wav")
            // 8 kHz, so it has to be read through rather than used where it lies.
            assertTrue(AudioWav.write(wav, 8_000) { append -> append(FloatArray(200_000)) })
            var calls = 0
            val stopped = runCatching {
                AudioDecode.decode(wav) { if (++calls == 3) error("stop") }
            }
            assertEquals("stop", stopped.exceptionOrNull()?.message)
            assertEquals(3, calls)
        }
    }

    @Test
    fun `speedUp process and windowed wav write delete partial files when cancelled mid-write`() = runBlocking {
        withTempDir { dir ->
            // 1. Mid-write cancellation inside AudioWav.write after the file has already been created on disk.
            val partial = File(dir, "partial.wav")
            val samples = FloatArray(150_000) { 0.25f }
            val audio = DecodedAudio.Builder().use { builder ->
                builder.append(samples, samples.size)
                builder.build()
            }
            var windowsSeen = 0
            var existedMidWrite = false
            val wavCancelled = runCatching {
                audio.use {
                    AudioWav.write(it, partial) {
                        windowsSeen++
                        // Checkpoint 1 = before window 1 slice, 2 = before window 1 write, 3 = after window 1 wrote to disk.
                        if (windowsSeen == 3) {
                            existedMidWrite = partial.exists() && partial.length() > AudioWav.HEADER_SIZE
                            throw CancellationException("mid-write cancel")
                        }
                    }
                }
            }
            assertTrue(wavCancelled.exceptionOrNull() is CancellationException)
            assertTrue(existedMidWrite, "partial file should exist on disk before mid-write cancellation")
            assertFalse(partial.exists(), "partial file must be deleted on mid-write cancellation")

            // 2. AudioSpeedUp.process cancellation mid-processing leaves no partial output file.
            val input = File(dir, "in.wav")
            val output = File(dir, "out.wav")
            assertTrue(
                AudioWav.write(input, 16_000) { append ->
                    // > 5 minutes of 16 kHz audio so AudioSpeedUp processes multiple 5-minute chunks.
                    val chunk = FloatArray(16_000 * 60) { (0.5 * sin(2 * PI * 200 * it / 16_000)).toFloat() }
                    repeat(6) { append(chunk) }
                },
            )
            var sawCancel = false
            val job = launch(Dispatchers.Default) {
                try {
                    AudioSpeedUp.process(input, output, 1.5f)
                } catch (_: CancellationException) {
                    sawCancel = true
                }
            }
            // Wait briefly until output starts being written (or job progresses), then cancel mid-run.
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!output.exists() && job.isActive && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            job.cancel()
            job.join()
            assertTrue(sawCancel || job.isCancelled)
            assertFalse(output.exists(), "AudioSpeedUp must leave no partial output after cancellation")
        }
    }

    @Test
    fun `chunk planner midpoint does not overflow past half of Int MAX_VALUE`() {
        // Past 18h38m at 16 kHz (1_073_741_824 samples), naive (gapStart + gapEnd) / 2 overflows Int.
        val total = Int.MAX_VALUE
        val s1 = 1_200_000_000..1_200_100_000
        val s2 = 1_400_000_000..1_400_100_000
        val s3 = 2_100_000_000..2_100_100_000
        val ranges = dev.patrickgold.florisboard.dictate.importer.ImportChunkPlanner.plan(
            segments = listOf(s1, s2, s3),
            totalSamples = total,
            maxSamples = 500_000_000,
        )
        assertEquals(3, ranges.size)
        assertEquals(0, ranges.first().first)
        assertEquals(total - 1, ranges.last().last)
        for (i in ranges.indices) {
            assertTrue(ranges[i].first >= 0)
            assertTrue(ranges[i].last >= ranges[i].first)
            if (i > 0) assertEquals(ranges[i - 1].last + 1, ranges[i].first)
        }
        // Cut between s1 and s2 lands halfway in the gap without wrapping negative.
        assertEquals(1_300_050_000, ranges[0].last + 1)
        // Cut between s2 and s3 lands halfway in the gap without wrapping negative.
        assertEquals(1_750_050_000, ranges[1].last + 1)
    }

    private fun assertNear(expected: FloatArray, actual: FloatArray) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertTrue(abs(expected[i] - actual[i]) <= STEP * 1.01f, "sample $i: ${expected[i]} != ${actual[i]}")
        }
    }

    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("dictate-decoded").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        /** One 16-bit step, plus the hair by which 32767 on the way out differs from 32768 on the way in. */
        const val STEP = 2f / 32_768f
    }
}
