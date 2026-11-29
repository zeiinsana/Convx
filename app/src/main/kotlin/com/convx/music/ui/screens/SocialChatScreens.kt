/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Chat with a friend, and chat with everyone in the party you are in.
 */

package com.convx.music.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.convx.music.LocalPlayerAwareWindowInsets
import com.convx.music.R
import com.convx.music.social.ChatMessage
import com.convx.music.social.SocialManager
import com.convx.music.ui.component.SymbolIcon
import com.convx.music.ui.component.sf
import com.convx.music.ui.ios.compat.AppTheme
import com.convx.music.viewmodels.SocialViewModel
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One-to-one chat with a friend. New messages arrive live; opening the chat marks them read. */
@Composable
fun FriendChatScreen(navController: NavController, friendId: String) {
    val viewModel: SocialViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val chats by viewModel.chats.collectAsStateWithLifecycle()
    val friend = state.friends.firstOrNull { it.id == friendId }

    LaunchedEffect(friendId) {
        viewModel.start()
        viewModel.openChat(friendId)
    }
    DisposableEffect(friendId) { onDispose { viewModel.closeChat(friendId) } }

    // The friend removed you (or you removed them elsewhere): there is no one left to talk to.
    LaunchedEffect(friend == null, state.me == null) {
        if (friend == null && state.me != null) navController.navigateUp()
    }

    ChatContent(
        title = friend?.name.orEmpty(),
        subtitle = friend?.let { stringResource(if (it.online) R.string.friends_online else R.string.friends_offline) },
        myId = viewModel.myId,
        messages = chats[SocialManager.dmKey(friendId)].orEmpty(),
        showNames = false,
        emptyText = stringResource(R.string.friends_chat_empty),
        onBack = { navController.navigateUp() },
        onSend = { text -> viewModel.sendMessage(friendId, text) },
    )
}

/** Chat for everyone in the party. Anyone with the party code and a friends account can join in. */
@Composable
fun PartyChatScreen(navController: NavController, code: String) {
    val viewModel: SocialViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val chats by viewModel.chats.collectAsStateWithLifecycle()

    LaunchedEffect(code, state.signedUp) {
        viewModel.start()
        if (state.signedUp) viewModel.openPartyChat(code)
    }
    DisposableEffect(code) { onDispose { viewModel.closePartyChat() } }

    ChatContent(
        title = stringResource(R.string.friends_chat_section),
        subtitle = code,
        myId = viewModel.myId,
        messages = chats[SocialManager.partyKey(code)].orEmpty(),
        showNames = true,
        emptyText = stringResource(if (state.signedUp) R.string.friends_chat_empty else R.string.friends_setup_row),
        onBack = { navController.navigateUp() },
        onSend = { text -> viewModel.sendPartyMessage(code, text) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatContent(
    title: String,
    subtitle: String?,
    myId: String,
    messages: List<ChatMessage>,
    showNames: Boolean,
    emptyText: String,
    onBack: () -> Unit,
    onSend: suspend (String) -> Boolean,
) {
    val windowInsets = LocalPlayerAwareWindowInsets.current
    var input by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    val send: () -> Unit = {
        val text = input.trim()
        if (text.isNotEmpty() && !sending) {
            sending = true
            scope.launch {
                // Keep what was typed if it did not go through, so nothing has to be retyped.
                if (onSend(text)) {
                    input = ""
                    focusManager.clearFocus()
                }
                sending = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(text = title, style = AppTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
                        if (subtitle != null) {
                            Text(
                                text = subtitle,
                                style = AppTheme.typography.labelMedium,
                                color = AppTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        SymbolIcon(symbol = sf("SFChevronLeft"), contentDescription = null)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = AppTheme.colorScheme.surface,
                    titleContentColor = AppTheme.colorScheme.onSurface,
                ),
            )
        },
        bottomBar = {
            Surface(
                color = AppTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(28.dp),
                modifier = Modifier.fillMaxWidth().imePadding().padding(16.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it.take(500) },
                        placeholder = { Text(stringResource(R.string.type_message)) },
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color.Transparent,
                            unfocusedBorderColor = Color.Transparent,
                        ),
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, keyboardType = KeyboardType.Text),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                    )
                    FloatingActionButton(
                        onClick = send,
                        shape = CircleShape,
                        containerColor = AppTheme.colorScheme.primary,
                        contentColor = AppTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(48.dp),
                        elevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp),
                    ) {
                        SymbolIcon(symbol = sf("SFPaperplane"), contentDescription = stringResource(R.string.send), size = 24.dp)
                    }
                }
            }
        },
        contentWindowInsets = windowInsets,
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).background(AppTheme.colorScheme.surface)) {
            if (messages.isEmpty()) {
                Text(
                    text = emptyText,
                    style = AppTheme.typography.bodyMedium,
                    color = AppTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items = messages, key = { it.id }) { message ->
                        MessageBubble(message, mine = message.sender == myId, showName = showNames)
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage, mine: Boolean, showName: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
    ) {
        if (showName && !mine) {
            Text(
                text = message.name,
                style = AppTheme.typography.labelMedium,
                color = AppTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
            )
        }
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = if (mine) AppTheme.colorScheme.primary else AppTheme.colorScheme.surfaceVariant,
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Text(
                text = message.text,
                style = AppTheme.typography.bodyLarge,
                color = if (mine) AppTheme.colorScheme.onPrimary else AppTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            )
        }
        Text(
            text = remember(message.at) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(message.at)) },
            style = AppTheme.typography.labelSmall,
            color = AppTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 2.dp),
        )
    }
}
