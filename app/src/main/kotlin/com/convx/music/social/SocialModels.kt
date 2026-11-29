/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Wire types for the friends server (social-server/). Field names match the server one-for-one.
 */

package com.convx.music.social

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Registration(val userId: String, val token: String, val friendCode: String)

@Serializable
data class SocialMe(
    val id: String = "",
    val name: String = "",
    val avatarUrl: String? = null,
    val friendCode: String = "",
)

@Serializable
data class SocialFriend(
    val id: String,
    val name: String = "",
    val avatarUrl: String? = null,
    val online: Boolean = false,
    val lastSeenMs: Long = 0,
    val unread: Int = 0,
)

/** A pending friend request, in either direction. */
@Serializable
data class FriendRequest(
    val id: String,
    val name: String = "",
    val avatarUrl: String? = null,
    val atMs: Long = 0,
)

/** A friend asking this person to join their party; [code] and [server] are all it takes to join. */
@Serializable
data class PartyInvite(
    val fromId: String,
    val fromName: String = "",
    val fromAvatarUrl: String? = null,
    val code: String,
    val server: String? = null,
    val atMs: Long = 0,
    val expiresMs: Long = 0,
)

@Serializable
data class SocialSync(
    val me: SocialMe = SocialMe(),
    val friends: List<SocialFriend> = emptyList(),
    val incoming: List<FriendRequest> = emptyList(),
    val outgoing: List<FriendRequest> = emptyList(),
    val invites: List<PartyInvite> = emptyList(),
    val serverMs: Long = 0,
)

@Serializable
data class ChatMessage(
    val id: Long,
    val sender: String,
    val name: String = "",
    val text: String,
    val at: Long = 0,
)

@Serializable
internal data class MessageEnvelope(val message: ChatMessage)

@Serializable
internal data class MessageList(val messages: List<ChatMessage> = emptyList())

@Serializable
internal data class SocialError(
    @SerialName("error") val code: String = "",
    val message: String = "",
)

/** Everything the screens draw, in one value so a screen can never show half of an update. */
data class SocialState(
    val server: String = "",
    val signedUp: Boolean = false,
    val connected: Boolean = false,
    val loading: Boolean = false,
    val me: SocialMe? = null,
    val friends: List<SocialFriend> = emptyList(),
    val incoming: List<FriendRequest> = emptyList(),
    val outgoing: List<FriendRequest> = emptyList(),
    val invites: List<PartyInvite> = emptyList(),
) {
    /** What deserves a badge: requests to answer, invites to accept, messages to read. */
    val badge: Int get() = incoming.size + invites.size + friends.sumOf { it.unread }
}
