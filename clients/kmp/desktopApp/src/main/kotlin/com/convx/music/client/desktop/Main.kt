package com.convx.music.client.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.room.Room
import com.convx.music.account.MusicAccountState
import com.convx.music.account.SecureSessionStore
import com.convx.music.account.presentation.MusicAccountStateHolder
import com.convx.music.account.presentation.musicAccountPresentationModule
import com.convx.music.catalog.presentation.ConvxMusicClientShell
import com.convx.music.catalog.presentation.MusicBrowserScreen
import com.convx.music.catalog.presentation.catalogPresentationModule
import com.convx.music.library.data.MusicLibraryDatabase
import com.convx.music.library.data.buildMusicLibraryDatabase
import com.convx.music.library.data.libraryDataModule
import com.convx.music.library.libraryCoreModule
import com.convx.music.playback.AudioStreamResolver
import com.convx.music.playback.data.PlaybackSettingsDatabase
import com.convx.music.playback.data.buildPlaybackSettingsDatabase
import com.convx.music.playback.data.playbackDataModule
import com.convx.music.playback.presentation.playbackPresentationModule
import com.music.innertube.innertubeDataModule
import org.koin.compose.KoinApplication
import org.koin.compose.koinInject
import org.koin.dsl.module

fun main() = application {
    val windowState = rememberWindowState(size = DpSize(1280.dp, 800.dp))
    Window(
        onCloseRequest = ::exitApplication,
        title = "Convx",
        state = windowState,
    ) {
        ConvxDesktopApp(remember { DesktopPaths.resolve() })
    }
}

/**
 * Desktop composition root. It mirrors the Android host's `MainActivity`: the same shared Koin
 * modules and the same shared screens, with Windows adapters for storage, session and audio.
 */
@Composable
private fun ConvxDesktopApp(paths: DesktopPaths) {
    val libraryDatabase = remember(paths) {
        buildMusicLibraryDatabase(
            Room.databaseBuilder<MusicLibraryDatabase>(paths.libraryDatabase.absolutePath),
        )
    }
    val playbackDatabase = remember(paths) {
        buildPlaybackSettingsDatabase(
            Room.databaseBuilder<PlaybackSettingsDatabase>(paths.playbackDatabase.absolutePath),
        )
    }
    val libraryStorageModule = remember(libraryDatabase) { libraryDataModule(libraryDatabase) }
    val playbackStorageModule = remember(playbackDatabase) { playbackDataModule(playbackDatabase) }
    val playbackPresentation = remember { playbackPresentationModule() }
    val sessionStorageModule = remember(paths) {
        module { single<SecureSessionStore> { DesktopSecureSessionStore(paths.session) } }
    }

    KoinApplication(application = {
        modules(
            libraryStorageModule,
            playbackStorageModule,
            playbackPresentation,
            sessionStorageModule,
            // No WebView PoToken provider on desktop yet; the shared no-op default is used.
            innertubeDataModule(),
            libraryCoreModule,
            musicAccountPresentationModule,
            catalogPresentationModule,
        )
    }) {
        DisposableEffect(libraryDatabase, playbackDatabase) {
            onDispose {
                libraryDatabase.close()
                playbackDatabase.close()
            }
        }

        val streamResolver: AudioStreamResolver = koinInject()
        val playbackController = remember(streamResolver) { DesktopPlaybackController(streamResolver) }
        val accountHolder: MusicAccountStateHolder = koinInject()
        val account by accountHolder.state.collectAsState()

        DisposableEffect(playbackController, accountHolder) {
            onDispose {
                accountHolder.close()
                playbackController.release()
            }
        }

        val accountSubtitle = when (val accountState = account.account) {
            MusicAccountState.SignedOut -> "Guest"
            is MusicAccountState.ChoosingChannel -> "Choose a YouTube channel"
            is MusicAccountState.SignedIn -> accountState.account.name
        }
        // Interactive sign-in needs an embedded browser, which the desktop alpha does not have yet.
        val signedIn = account.account is MusicAccountState.SignedIn
        val accountActionLabel = when {
            account.isRestoring -> "Checking…"
            signedIn -> "Sign out"
            else -> "Sign-in unavailable"
        }

        ConvxMusicClientShell(
            accountSubtitle = accountSubtitle,
            accountActionLabel = accountActionLabel,
            accountActionEnabled = signedIn && !account.isRestoring && !account.isWorking,
            statusMessages = listOfNotNull(account.message),
            onAccountAction = { if (signedIn) accountHolder.signOut() },
        ) { contentModifier ->
            MusicBrowserScreen(
                playbackController = playbackController,
                crossfadeAvailable = false,
                equalizerAvailable = false,
                modifier = contentModifier,
                isSignedIn = signedIn,
            )
        }
    }
}
