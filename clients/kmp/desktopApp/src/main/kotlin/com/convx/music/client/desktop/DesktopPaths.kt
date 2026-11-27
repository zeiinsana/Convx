package com.convx.music.client.desktop

import java.io.File

/** Per-user data locations. Everything lives under %APPDATA%\Convx on Windows. */
class DesktopPaths(val root: File) {
    val libraryDatabase: File = File(root, "convx-client-library.db")
    val playbackDatabase: File = File(root, "convx-client-playback-settings.db")
    val session: File = File(root, "session.bin")

    companion object {
        fun resolve(): DesktopPaths {
            val base = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }?.let(::File)
                ?: File(System.getProperty("user.home"), ".config")
            val root = File(base, "Convx")
            check(root.isDirectory || root.mkdirs()) { "Unable to create the Convx data directory: $root" }
            return DesktopPaths(root)
        }
    }
}
