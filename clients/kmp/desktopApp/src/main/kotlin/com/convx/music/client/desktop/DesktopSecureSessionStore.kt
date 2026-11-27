package com.convx.music.client.desktop

import com.convx.music.account.SecureSessionStore
import com.sun.jna.platform.win32.Crypt32Util
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Keeps the signed-in session encrypted with the current Windows user's DPAPI key, so the file is
 * useless if copied to another account or machine. Windows only.
 */
class DesktopSecureSessionStore(private val file: File) : SecureSessionStore {
    override suspend fun read(): String? = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext null
        runCatching { String(Crypt32Util.cryptUnprotectData(file.readBytes()), Charsets.UTF_8) }.getOrNull()
    }

    override suspend fun write(value: String) {
        withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.writeBytes(Crypt32Util.cryptProtectData(value.toByteArray(Charsets.UTF_8)))
        }
    }

    override suspend fun clear() {
        withContext(Dispatchers.IO) {
            file.delete()
        }
    }
}
