/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.convx.music.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.convx.music.social.PartyInvite
import com.convx.music.social.SocialManager
import kotlinx.coroutines.launch

class SocialViewModel(private val manager: SocialManager) : ViewModel() {
    val state = manager.state
    val message = manager.message
    val chats = manager.chats
    val sentInvites = manager.sentInvites

    val myId: String get() = manager.myId

    var serverUrl: String
        get() = manager.serverUrl
        set(value) = manager.configure(value)

    fun start() = manager.start()

    fun dismissMessage() = manager.dismissMessage()

    fun signUp(name: String, avatarUrl: String?) = viewModelScope.launch { manager.signUp(name, avatarUrl) }

    fun signOut(deleteAccount: Boolean) = manager.signOut(deleteAccount)

    fun refresh() = viewModelScope.launch { manager.refresh() }

    /** Runs [then] with whether it worked, so a screen can clear its text field only on success. */
    fun addFriend(code: String, then: (Boolean) -> Unit = {}) =
        viewModelScope.launch { then(manager.addFriend(code)) }

    fun accept(id: String) = viewModelScope.launch { manager.accept(id) }

    fun decline(id: String) = viewModelScope.launch { manager.decline(id) }

    fun cancel(id: String) = viewModelScope.launch { manager.cancel(id) }

    fun remove(id: String) = viewModelScope.launch { manager.remove(id) }

    fun invite(friendId: String) = viewModelScope.launch { manager.inviteToParty(friendId) }

    fun joinFromInvite(invite: PartyInvite): Boolean = manager.joinFromInvite(invite)

    fun dismissInvite(invite: PartyInvite) = viewModelScope.launch { manager.dismissInvite(invite) }

    suspend fun openChat(friendId: String) = manager.openChat(friendId)

    fun closeChat(friendId: String) = manager.closeChat(friendId)

    suspend fun sendMessage(friendId: String, text: String): Boolean = manager.sendMessage(friendId, text)

    suspend fun openPartyChat(code: String) = manager.openPartyChat(code)

    fun closePartyChat() = manager.closeParty()

    suspend fun sendPartyMessage(code: String, text: String): Boolean = manager.sendPartyMessage(code, text)
}
