package dev.patrickgold.florisboard.dictate.provider

import android.os.Process

/** What the current app process can load, not every ABI supported by the device. */
internal object LocalModelRuntime {
    private const val ARM64 = "arm64-v8a"

    val abis: List<String> by lazy { processAbis(System.getProperty("os.arch"), Process.is64Bit()) }
    val supportsCrispAsr: Boolean get() = ARM64 in abis

    internal fun processAbis(arch: String?, is64Bit: Boolean): List<String> = when (arch) {
        "aarch64", "arm64" -> listOf(if (is64Bit) ARM64 else "armeabi-v7a")
        "arm", "armv7l", "armv8l" -> if (is64Bit) emptyList() else listOf("armeabi-v7a")
        "x86_64", "amd64" -> if (is64Bit) listOf("x86_64") else emptyList()
        else -> emptyList()
    }
}
