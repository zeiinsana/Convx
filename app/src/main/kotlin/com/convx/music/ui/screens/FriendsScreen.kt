/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Friends: a friend code to share, requests to answer, party invites to accept, and the list itself.
 */

package com.convx.music.ui.screens

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.convx.music.R
import com.convx.music.social.SocialFriend
import com.convx.music.ui.component.AccountAvatar
import com.convx.music.ui.component.ScreenPage
import com.convx.music.ui.component.SymbolIcon
import com.convx.music.ui.component.sf
import com.convx.music.ui.component.shapes.ContinuousRoundedRectangle
import com.convx.music.ui.ios.compat.Button
import com.convx.music.ui.ios.compat.CircularProgressIndicator
import com.convx.music.ui.ios.compat.HorizontalDivider
import com.convx.music.ui.ios.compat.OutlinedButton
import com.convx.music.ui.ios.compat.Text
import com.convx.music.ui.ios.foundation.IosMetrics
import com.convx.music.ui.ios.foundation.IosTheme
import com.convx.music.ui.ios.foundation.iosRowPress
import com.convx.music.ui.utils.backToMain
import com.convx.music.viewmodels.HomeViewModel
import com.convx.music.viewmodels.JamViewModel
import com.convx.music.viewmodels.SocialViewModel
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel

private const val FRIEND_CODE_LENGTH = 8

/** Friends, requests and party invites. Also where a friends server is set up the first time. */
@Composable
fun FriendsScreen(navController: NavController) {
    val viewModel: SocialViewModel = koinViewModel()
    val jamViewModel: JamViewModel = koinViewModel()
    val homeViewModel: HomeViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val sentInvites by viewModel.sentInvites.collectAsStateWithLifecycle()
    val party by jamViewModel.session.collectAsStateWithLifecycle()
    val accountName by homeViewModel.accountName.collectAsStateWithLifecycle()
    val accountImageUrl by homeViewModel.accountImageUrl.collectAsStateWithLifecycle()
    val avatarUrl = accountImageUrl.takeIf { accountName.isNotBlank() && !accountName.equals("Guest", ignoreCase = true) }

    LaunchedEffect(Unit) { viewModel.start() }

    ScreenPage(
        title = stringResource(R.string.friends_title),
        onBack = { navController.navigateUp(); Unit },
        onBackLongClick = navController::backToMain,
        pageColor = IosTheme.colors.systemGroupedBackground,
        horizontalPadding = 16.dp,
    ) {
        message?.let { SocialBanner(it, onDismiss = viewModel::dismissMessage) }

        val me = state.me
        when {
            state.server.isBlank() -> ServerSetup(viewModel)
            !state.signedUp -> CreateProfile(viewModel, jamViewModel.displayName, avatarUrl, state.loading)
            else -> {
                if (me != null) MyCode(me.friendCode, state.connected)
                AddFriend(viewModel)
                if (state.invites.isNotEmpty()) {
                    SocialSection(title = stringResource(R.string.friends_invites_section)) {
                        state.invites.forEachIndexed { index, invite ->
                            if (index > 0) SocialDivider()
                            PersonRow(
                                name = invite.fromName,
                                avatarUrl = invite.fromAvatarUrl,
                                subtitle = stringResource(R.string.friends_invited_you),
                            ) {
                                SmallAction(stringResource(R.string.friends_join), IosTheme.tint) {
                                    if (viewModel.joinFromInvite(invite)) navController.navigate("listen_together/party")
                                }
                                SmallAction(stringResource(R.string.jam_dismiss), IosTheme.colors.secondaryLabel) {
                                    viewModel.dismissInvite(invite)
                                }
                            }
                        }
                    }
                }
                if (state.incoming.isNotEmpty() || state.outgoing.isNotEmpty()) {
                    SocialSection(title = stringResource(R.string.friends_requests_section)) {
                        state.incoming.forEachIndexed { index, request ->
                            if (index > 0) SocialDivider()
                            PersonRow(request.name, request.avatarUrl, stringResource(R.string.friends_wants_you)) {
                                SmallAction(stringResource(R.string.friends_accept), IosTheme.tint) { viewModel.accept(request.id) }
                                SmallAction(stringResource(R.string.friends_decline), IosTheme.colors.secondaryLabel) { viewModel.decline(request.id) }
                            }
                        }
                        if (state.incoming.isNotEmpty() && state.outgoing.isNotEmpty()) SocialDivider()
                        state.outgoing.forEachIndexed { index, request ->
                            if (index > 0) SocialDivider()
                            PersonRow(request.name, request.avatarUrl, stringResource(R.string.friends_waiting)) {
                                SmallAction(stringResource(R.string.friends_cancel), IosTheme.colors.secondaryLabel) { viewModel.cancel(request.id) }
                            }
                        }
                    }
                }
                FriendList(navController, viewModel, state.friends, sentInvites, inParty = party != null)
                AccountSection(viewModel, state.server)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

// ---- setup ----------------------------------------------------------------------------------

@Composable
private fun ServerSetup(viewModel: SocialViewModel) {
    var address by remember { mutableStateOf(viewModel.serverUrl) }
    SocialSection(
        title = stringResource(R.string.friends_server_section),
        footer = stringResource(R.string.friends_server_desc),
    ) {
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.friends_server_label),
                style = IosTheme.typography.body,
                color = IosTheme.colors.label,
                modifier = Modifier.width(88.dp),
            )
            BasicTextField(
                value = address,
                onValueChange = { address = it },
                singleLine = true,
                textStyle = IosTheme.typography.body.copy(color = IosTheme.colors.label),
                cursorBrush = SolidColor(IosTheme.tint),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.weight(1f),
            )
        }
    }
    Spacer(Modifier.height(16.dp))
    val trimmed = address.trim()
    Button(
        onClick = { viewModel.serverUrl = trimmed },
        enabled = trimmed.startsWith("https://") || trimmed.startsWith("wss://") || trimmed.startsWith("http://"),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.friends_server_save)) }
}

@Composable
private fun CreateProfile(viewModel: SocialViewModel, defaultName: String, avatarUrl: String?, loading: Boolean) {
    var name by remember { mutableStateOf(defaultName) }
    SocialSection(
        title = stringResource(R.string.friends_profile_section),
        footer = stringResource(R.string.friends_profile_desc),
    ) {
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.friends_name_label),
                style = IosTheme.typography.body,
                color = IosTheme.colors.label,
                modifier = Modifier.width(88.dp),
            )
            BasicTextField(
                value = name,
                onValueChange = { name = it.take(40) },
                singleLine = true,
                textStyle = IosTheme.typography.body.copy(color = IosTheme.colors.label),
                cursorBrush = SolidColor(IosTheme.tint),
                modifier = Modifier.weight(1f),
            )
        }
    }
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = { viewModel.signUp(name, avatarUrl) },
        enabled = !loading && name.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (loading) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        else Text(stringResource(R.string.friends_create))
    }
}

// ---- my code and adding people ---------------------------------------------------------------

@Composable
private fun MyCode(friendCode: String, connected: Boolean) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_500)
            copied = false
        }
    }
    val codeSpacing = 6.sp

    Spacer(Modifier.height(12.dp))
    SocialCard {
        Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(if (connected) IosTheme.colors.systemGreen else IosTheme.colors.systemOrange, CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(if (connected) R.string.friends_connected else R.string.friends_reconnecting),
                    style = IosTheme.typography.footnote,
                    color = IosTheme.colors.secondaryLabel,
                )
            }
            Text(
                stringResource(R.string.friends_your_code),
                style = IosTheme.typography.footnote,
                color = IosTheme.colors.secondaryLabel,
                modifier = Modifier.padding(top = 12.dp),
            )
            // Letter spacing is also added after the last glyph, which would pull the code off-centre.
            Text(
                friendCode,
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = codeSpacing,
                textAlign = TextAlign.Center,
                color = IosTheme.colors.label,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = with(LocalDensity.current) { codeSpacing.toDp() }, top = 4.dp, bottom = 18.dp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(friendCode))
                        copied = true
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    SymbolIcon(symbol = sf(if (copied) "checkmark" else "doc.on.doc"), contentDescription = null, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (copied) R.string.jam_copied else R.string.jam_copy))
                }
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val text = context.getString(R.string.friends_share_text, friendCode)
                        context.startActivity(
                            Intent.createChooser(
                                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
                                null,
                            ),
                        )
                    },
                ) {
                    SymbolIcon(symbol = sf("square.and.arrow.up"), contentDescription = null, size = 16.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.jam_share))
                }
            }
        }
    }
}

@Composable
private fun AddFriend(viewModel: SocialViewModel) {
    var code by remember { mutableStateOf("") }
    val spacing = 6.sp
    val spacingDp = with(LocalDensity.current) { spacing.toDp() }
    SocialSection(
        title = stringResource(R.string.friends_add_section),
        footer = stringResource(R.string.friends_add_desc),
    ) {
        Box(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            BasicTextField(
                value = code,
                onValueChange = { code = it.filter(Char::isLetterOrDigit).uppercase().take(FRIEND_CODE_LENGTH) },
                singleLine = true,
                textStyle = IosTheme.typography.title2.copy(
                    color = IosTheme.colors.label,
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = spacing,
                ),
                cursorBrush = SolidColor(IosTheme.tint),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp + spacingDp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                decorationBox = { field ->
                    if (code.isEmpty()) {
                        Text(
                            stringResource(R.string.friends_code_hint),
                            style = IosTheme.typography.body,
                            color = IosTheme.colors.placeholderText,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(end = spacingDp),
                        )
                    }
                    field()
                },
            )
        }
        SocialDivider()
        Box(Modifier.padding(12.dp)) {
            OutlinedButton(
                onClick = { viewModel.addFriend(code) { ok -> if (ok) code = "" } },
                enabled = code.length == FRIEND_CODE_LENGTH,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.friends_add)) }
        }
    }
}

// ---- the list --------------------------------------------------------------------------------

@Composable
private fun FriendList(
    navController: NavController,
    viewModel: SocialViewModel,
    friends: List<SocialFriend>,
    sentInvites: Set<String>,
    inParty: Boolean,
) {
    var menuFor by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(confirming) {
        if (confirming != null) {
            delay(3_000)
            confirming = null
        }
    }

    SocialSection(title = stringResource(R.string.friends_list_section, friends.size)) {
        if (friends.isEmpty()) {
            Text(
                stringResource(R.string.friends_empty),
                style = IosTheme.typography.subheadline,
                color = IosTheme.colors.secondaryLabel,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(20.dp),
            )
        }
        friends.forEachIndexed { index, friend ->
            if (index > 0) SocialDivider(start = 68.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .iosRowPress(onClick = { navController.navigate("social/chat/${friend.id}") })
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    AccountAvatar(imageUrl = friend.avatarUrl, name = friend.name, size = 40.dp)
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(12.dp)
                            .background(IosTheme.colors.secondarySystemGroupedBackground, CircleShape)
                            .padding(2.dp)
                            .background(if (friend.online) IosTheme.colors.systemGreen else IosTheme.colors.quaternaryLabel, CircleShape),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        friend.name,
                        style = IosTheme.typography.body,
                        color = IosTheme.colors.label,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        stringResource(if (friend.online) R.string.friends_online else R.string.friends_offline),
                        style = IosTheme.typography.footnote,
                        color = IosTheme.colors.secondaryLabel,
                        maxLines = 1,
                    )
                }
                if (friend.unread > 0) {
                    Box(
                        Modifier
                            .defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                            .clip(CircleShape)
                            .background(IosTheme.tint)
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(friend.unread.toString(), style = IosTheme.typography.footnote, color = IosTheme.colors.systemBackground)
                    }
                    Spacer(Modifier.width(8.dp))
                }
                if (inParty) {
                    val sent = friend.id in sentInvites
                    SmallAction(
                        stringResource(if (sent) R.string.friends_invited else R.string.friends_invite),
                        if (sent) IosTheme.colors.secondaryLabel else IosTheme.tint,
                        enabled = !sent,
                    ) { viewModel.invite(friend.id) }
                }
                Box(
                    Modifier.size(40.dp).clickable(role = Role.Button) { menuFor = if (menuFor == friend.id) null else friend.id },
                    contentAlignment = Alignment.Center,
                ) {
                    SymbolIcon(symbol = sf("ellipsis"), contentDescription = null, size = 18.dp, tint = IosTheme.colors.secondaryLabel)
                }
            }
            if (menuFor == friend.id) {
                Text(
                    stringResource(if (confirming == friend.id) R.string.jam_remove_confirm else R.string.friends_remove),
                    style = IosTheme.typography.subheadline,
                    color = IosTheme.colors.systemRed,
                    modifier = Modifier
                        .fillMaxWidth()
                        .iosRowPress(onClick = {
                            if (confirming == friend.id) {
                                confirming = null
                                menuFor = null
                                viewModel.remove(friend.id)
                            } else {
                                confirming = friend.id
                            }
                        })
                        .padding(start = 68.dp, top = 8.dp, bottom = 12.dp, end = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun AccountSection(viewModel: SocialViewModel, server: String) {
    var confirmingDelete by remember { mutableStateOf(false) }
    LaunchedEffect(confirmingDelete) {
        if (confirmingDelete) {
            delay(3_000)
            confirmingDelete = false
        }
    }
    SocialSection(
        title = stringResource(R.string.friends_account_section),
        footer = stringResource(R.string.friends_server_footer, server),
    ) {
        Text(
            stringResource(R.string.friends_sign_out),
            style = IosTheme.typography.body,
            color = IosTheme.colors.label,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().iosRowPress(onClick = { viewModel.signOut(deleteAccount = false) }).padding(vertical = 15.dp),
        )
        SocialDivider()
        Text(
            stringResource(if (confirmingDelete) R.string.friends_delete_confirm else R.string.friends_delete),
            style = IosTheme.typography.body,
            color = IosTheme.colors.systemRed,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .iosRowPress(onClick = {
                    if (confirmingDelete) viewModel.signOut(deleteAccount = true) else confirmingDelete = true
                })
                .padding(vertical = 15.dp),
        )
    }
}

// ---- party screen additions ------------------------------------------------------------------

/**
 * Shown inside a party: open the party's chat, and invite friends with one tap each. A friend
 * who accepts lands in the party without ever seeing its code.
 */
@Composable
internal fun PartyFriendsSections(navController: NavController, viewModel: SocialViewModel, partyCode: String) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sentInvites by viewModel.sentInvites.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.start() }

    SocialSection(title = stringResource(R.string.friends_chat_section), footer = stringResource(R.string.friends_chat_desc)) {
        NavigationRow(
            symbol = "quote.bubble",
            title = stringResource(if (state.signedUp) R.string.friends_chat_open else R.string.friends_setup_row),
        ) {
            navController.navigate(if (state.signedUp) "social/party_chat/$partyCode" else "social/friends")
        }
    }

    SocialSection(title = stringResource(R.string.friends_invite_section), footer = stringResource(R.string.friends_invite_desc)) {
        when {
            !state.signedUp -> NavigationRow("person.2.fill", stringResource(R.string.friends_setup_row)) { navController.navigate("social/friends") }
            state.friends.isEmpty() -> NavigationRow("person.2.fill", stringResource(R.string.friends_add_row)) { navController.navigate("social/friends") }
            else -> state.friends.forEachIndexed { index, friend ->
                if (index > 0) SocialDivider(start = 68.dp)
                val sent = friend.id in sentInvites
                PersonRow(
                    name = friend.name,
                    avatarUrl = friend.avatarUrl,
                    subtitle = stringResource(if (friend.online) R.string.friends_online else R.string.friends_offline),
                ) {
                    SmallAction(
                        stringResource(if (sent) R.string.friends_invited else R.string.friends_invite),
                        if (sent) IosTheme.colors.secondaryLabel else IosTheme.tint,
                        enabled = !sent,
                    ) { viewModel.invite(friend.id) }
                }
            }
        }
    }
}

/** The "Friends" entry at the top of the party screen, with what needs attention as a badge. */
@Composable
internal fun FriendsEntryRow(badge: Int, onClick: () -> Unit) {
    SocialSection(title = null) {
        NavigationRow("person.2.fill", stringResource(R.string.friends_title), badge = badge, onClick = onClick)
    }
}

// ---- building blocks -------------------------------------------------------------------------

@Composable
internal fun NavigationRow(symbol: String, title: String, badge: Int = 0, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().iosRowPress(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SymbolIcon(symbol = sf(symbol), contentDescription = null, size = 22.dp, tint = IosTheme.tint)
        Spacer(Modifier.width(12.dp))
        Text(title, style = IosTheme.typography.body, color = IosTheme.colors.label, modifier = Modifier.weight(1f))
        if (badge > 0) {
            Box(
                Modifier
                    .defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                    .clip(CircleShape)
                    .background(IosTheme.colors.systemRed)
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(badge.toString(), style = IosTheme.typography.footnote, color = IosTheme.colors.systemBackground)
            }
            Spacer(Modifier.width(8.dp))
        }
        SymbolIcon(symbol = sf("chevron.right"), contentDescription = null, size = 14.dp, tint = IosTheme.colors.tertiaryLabel)
    }
}

@Composable
private fun PersonRow(
    name: String,
    avatarUrl: String?,
    subtitle: String,
    actions: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AccountAvatar(imageUrl = avatarUrl, name = name, size = 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = IosTheme.typography.body, color = IosTheme.colors.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = IosTheme.typography.footnote, color = IosTheme.colors.secondaryLabel, maxLines = 1)
        }
        actions()
    }
}

@Composable
private fun SmallAction(
    label: String,
    color: androidx.compose.ui.graphics.Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        label,
        style = IosTheme.typography.subheadline,
        fontWeight = FontWeight.SemiBold,
        color = color,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    )
}

@Composable
private fun SocialCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(ContinuousRoundedRectangle(IosMetrics.GroupedCornerRadius))
            .background(IosTheme.colors.secondarySystemGroupedBackground),
        content = content,
    )
}

@Composable
internal fun SocialSection(title: String?, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.padding(top = 24.dp)) {
        if (title != null) {
            Text(
                title,
                style = IosTheme.typography.footnote,
                fontWeight = FontWeight.SemiBold,
                color = IosTheme.colors.secondaryLabel,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
            )
        }
        SocialCard(content = content)
        if (footer != null) {
            Text(
                footer,
                style = IosTheme.typography.footnote,
                color = IosTheme.colors.secondaryLabel,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp),
            )
        }
    }
}

@Composable
internal fun SocialDivider(start: androidx.compose.ui.unit.Dp = 16.dp) {
    HorizontalDivider(Modifier.padding(start = start))
}

@Composable
private fun SocialBanner(text: String, onDismiss: () -> Unit) {
    Row(
        Modifier
            .padding(top = 12.dp)
            .fillMaxWidth()
            .clip(ContinuousRoundedRectangle(IosMetrics.GroupedCornerRadius))
            .background(IosTheme.colors.systemOrange.copy(alpha = 0.16f))
            .padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SymbolIcon(
            symbol = sf("exclamationmark.circle.fill"),
            contentDescription = null,
            size = 20.dp,
            tint = IosTheme.colors.systemOrange,
        )
        Spacer(Modifier.width(12.dp))
        Text(text, style = IosTheme.typography.subheadline, color = IosTheme.colors.label, modifier = Modifier.weight(1f))
        Box(
            Modifier.size(44.dp).clickable(role = Role.Button, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            SymbolIcon(
                symbol = sf("xmark"),
                contentDescription = stringResource(R.string.jam_dismiss),
                size = 14.dp,
                tint = IosTheme.colors.secondaryLabel,
            )
        }
    }
}
