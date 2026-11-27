package com.convx.music.client.desktop

import java.io.File

/**
 * Finds ffmpeg, which decodes the Opus/AAC streams YouTube serves into PCM.
 * Order: CONVX_FFMPEG, the app's bundled resources, the working directory, then PATH.
 */
object FfmpegLocator {
    private val executableNames = listOf("ffmpeg.exe", "ffmpeg")

    fun find(): String? {
        System.getenv("CONVX_FFMPEG")?.let(::File)?.takeIf { it.isFile }?.let { return it.absolutePath }

        val directories = buildList {
            System.getProperty("compose.application.resources.dir")?.let { add(File(it)) }
            add(File("."))
            System.getenv("PATH").orEmpty()
                .split(File.pathSeparatorChar)
                .filter { it.isNotBlank() }
                .forEach { add(File(it)) }
        }
        for (directory in directories) {
            for (name in executableNames) {
                val candidate = File(directory, name)
                if (candidate.isFile) return candidate.absolutePath
            }
        }
        return null
    }
}
