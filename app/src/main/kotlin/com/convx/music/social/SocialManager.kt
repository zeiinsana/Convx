/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Friends, party invites and chat: keeps one account on the friends server and one live socket,
 * and turns what the server says into state the screens can draw.
 */

package com.convx.music.social

import android.content.Context
import com.convx.music.jam.JamManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

class SocialManager(
    context: Context,
    private val jam: JamManager,
) {
    companion object {
        /** Put the address of your deployed friends server here to skip the setup step in the app. */
        const val DEFAULT_SERVER = "https://convx-social.zeiinminee.workers.dev"

        private const val RECONNECT_MIN_MS = 2_000L
        private const val RECONNECT_MAX_MS = 30_000L
        private const val SENT_FLAG_MS = 20_000L

        fun dmKey(friendId: String) = "dm:$friendId"
        fun partyKey(code: String) = "party:$code"
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val client = SocialClient()
    private val prefs = context.getSharedPreferences("social", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(SocialState(server = serverUrl, signedUp = token != null))
    val state: StateFlow<SocialState> = _state.asStateFlow()

    /** The last thing worth telling the user: a refusal, a lost connection. */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** Conversations by key ([dmKey], [partyKey]); only the ones opened this session are loaded. */
    private val _chats = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val chats: StateFlow<Map<String, List<ChatMessage>>> = _chats.asStateFlow()

    /** Friends who were just invited, so the button can say so for a moment instead of inviting twice. */
    private val _sentInvites = MutableStateFlow<Set<String>>(emptySet())
    val sentInvites: StateFlow<Set<String>> = _sentInvites.asStateFlow()

    private var socket: WebSocket? = null
    private var socketGeneration = 0L
    private var reconnectJob: Job? = null
    private var reconnectDelayMs = RECONNECT_MIN_MS
    private var started = false
    private var openedBefore = false

    private var openDm: String? = null
    private var partySocket: WebSocket? = null
    private var partyGeneration = 0L
    private var partyCode: String? = null
    private var partyRetryJob: Job? = null

    // ---- configuration ---------------------------------------------------------------------

    var serverUrl: String
        get() = SocialClient.base(prefs.getString("server", null).orEmpty()).ifBlank { DEFAULT_SERVER }
        private set(value) = prefs.edit().putString("server", value).apply()

    private val token: String? get() = prefs.getString("token", null)

    val myId: String get() = prefs.getString("userId", null).orEmpty()

    fun dismissMessage() { _message.value = null }

    /** Points the app at a friends server. An account belongs to one server, so changing it signs out. */
    fun configure(url: String) {
        val cleaned = SocialClient.base(url)
        if (cleaned == serverUrl) return
        stop()
        prefs.edit().remove("token").remove("userId").apply()
        serverUrl = cleaned
        _chats.value = emptyMap()
        _state.value = SocialState(server = cleaned)
    }

    suspend fun signUp(name: String, avatarUrl: String?) {
        val server = serverUrl
        if (server.isBlank()) {
            _message.value = "Enter the friends server address first"
            return
        }
        _state.update { it.copy(loading = true) }
        try {
            val shown = name.trim().ifBlank { jam.displayName }.take(40)
            val account = client.register(server, shown, avatarUrl?.takeIf { it.startsWith("https://") })
            prefs.edit().putString("token", account.token).putString("userId", account.userId).apply()
            _state.update { it.copy(signedUp = true) }
            start()
        } catch (e: SocialException) {
            _message.value = e.message
        } finally {
            _state.update { it.copy(loading = false) }
        }
    }

    /** Signs out of this device. With [deleteAccount] the server forgets the account and tells friends. */
    fun signOut(deleteAccount: Boolean) {
        val server = serverUrl
        val current = token
        scope.launch {
            if (deleteAccount && current != null) {
                try { client.deleteAccount(server, current) } catch (e: SocialException) { _message.value = e.message }
            }
        }
        stop()
        prefs.edit().remove("token").remove("userId").apply()
        _chats.value = emptyMap()
        _state.value = SocialState(server = server)
    }

    // ---- connection ------------------------------------------------------------------------

    /** Safe to call from every screen that needs friends: only the first call does anything. */
    fun start() {
        if (started || token == null || serverUrl.isBlank()) return
        started = true
        scope.launch {
            refresh()
            connect()
        }
    }

    private fun stop() {
        started = false
        openedBefore = false
        socketGeneration++
        reconnectJob?.cancel()
        socket?.close(1000, "bye")
        socket = null
        closeParty()
        openDm = null
    }

    suspend fun refresh() {
        val current = token ?: return
        try {
            val sync = client.sync(serverUrl, current)
            _state.update {
                it.copy(
                    signedUp = true,
                    me = sync.me,
                    friends = sync.friends,
                    incoming = sync.incoming,
                    outgoing = sync.outgoing,
                    invites = sync.invites,
                )
            }
        } catch (e: SocialException) {
            if (e.code == "unauthorized") {
                // The server no longer knows this account (deleted, or the server was reset).
                signOut(deleteAccount = false)
                _message.value = e.message
            } else if (e.code != "unreachable") {
                _message.value = e.message
            }
        }
    }

    private fun connect() {
        val current = token ?: return
        val generation = ++socketGeneration
        socket = client.open(serverUrl, current, "/ws", object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (generation != socketGeneration) return@launch
                    reconnectDelayMs = RECONNECT_MIN_MS
                    _state.update { it.copy(connected = true) }
                    // Whatever happened while the socket was down is only visible in a fresh sync.
                    if (openedBefore) refresh()
                    openedBefore = true
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch { if (generation == socketGeneration) onEvent(text) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(generation)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 401) {
                    scope.launch { if (generation == socketGeneration) refresh() }
                }
                lost(generation)
            }
        })
    }

    private fun lost(generation: Long) {
        scope.launch {
            if (generation != socketGeneration || !started) return@launch
            _state.update { it.copy(connected = false) }
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(reconnectDelayMs)
                reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(RECONNECT_MAX_MS)
                if (started && generation == socketGeneration) connect()
            }
        }
    }

    private suspend fun onEvent(text: String) {
        val frame = try {
            client.json.parseToJsonElement(text).jsonObject
        } catch (_: Exception) {
            return
        }
        when (frame["type"]?.jsonPrimitive?.contentOrNull) {
            "presence" -> {
                val id = frame["id"]?.jsonPrimitive?.contentOrNull ?: return
                val online = frame["online"]?.jsonPrimitive?.booleanOrNull ?: return
                val at = frame["lastSeenMs"]?.jsonPrimitive?.longOrNull ?: 0L
                _state.update { s ->
                    s.copy(friends = s.friends.map { if (it.id == id) it.copy(online = online, lastSeenMs = at) else it })
                }
            }
            "message" -> {
                val friendId = frame["friendId"]?.jsonPrimitive?.contentOrNull ?: return
                val message = frame["message"]?.let { client.json.decodeFromJsonElement<ChatMessage>(it) } ?: return
                addMessage(dmKey(friendId), message)
                if (openDm == friendId) {
                    token?.let { runCatching { client.markRead(serverUrl, it, friendId) } }
                } else {
                    _state.update { s ->
                        s.copy(friends = s.friends.map { if (it.id == friendId) it.copy(unread = it.unread + 1) else it })
                    }
                }
            }
            "friend_request", "friend_accepted", "friend_removed", "friend_updated", "invite" -> refresh()
        }
    }

    // ---- friends ---------------------------------------------------------------------------

    /** @return true when the request went out (or the two of you became friends). */
    suspend fun addFriend(code: String): Boolean = act { client.requestFriend(serverUrl, it, code) }

    suspend fun accept(id: String): Boolean = act { client.accept(serverUrl, it, id) }

    suspend fun decline(id: String): Boolean = act { client.decline(serverUrl, it, id) }

    suspend fun cancel(id: String): Boolean = act { client.cancel(serverUrl, it, id) }

    suspend fun remove(id: String): Boolean = act { client.remove(serverUrl, it, id) }

    suspend fun rename(name: String, avatarUrl: String?): Boolean {
        val shown = name.trim()
        if (shown.isEmpty()) return false
        return act { client.updateProfile(serverUrl, it, shown, avatarUrl) }
    }

    private suspend fun act(call: suspend (String) -> Unit): Boolean {
        val current = token ?: return false
        return try {
            call(current)
            refresh()
            true
        } catch (e: SocialException) {
            _message.value = e.message
            false
        }
    }

    // ---- party invites ---------------------------------------------------------------------

    /** Asks [friendId] to join the party this device is in; they only have to tap to land in it. */
    suspend fun inviteToParty(friendId: String): Boolean {
        val code = jam.session.value?.code
        if (code == null) {
            _message.value = "Start or join a party first"
            return false
        }
        val sent = act { client.invite(serverUrl, it, friendId, code, jam.serverUrl) }
        if (sent) {
            _sentInvites.update { it + friendId }
            scope.launch {
                delay(SENT_FLAG_MS)
                _sentInvites.update { it - friendId }
            }
        }
        return sent
    }

    /**
     * Accepts an invite: the party screen takes it from here and joins as soon as it is up.
     * @return false if this device is already in a party, which must be left first.
     */
    fun joinFromInvite(invite: PartyInvite): Boolean {
        if (jam.session.value != null) {
            _message.value = "Leave your current party first"
            return false
        }
        jam.offerInvite(invite.code, invite.server)
        scope.launch { dismissInvite(invite) }
        return true
    }

    suspend fun dismissInvite(invite: PartyInvite) {
        act { client.dismissInvite(serverUrl, it, invite.fromId) }
    }

    // ---- direct messages -------------------------------------------------------------------

    suspend fun openChat(friendId: String) {
        openDm = friendId
        val current = token ?: return
        try {
            val key = dmKey(friendId)
            val known = _chats.value[key]?.maxOfOrNull { it.id } ?: 0L
            client.history(serverUrl, current, friendId, known).forEach { addMessage(key, it) }
            client.markRead(serverUrl, current, friendId)
            _state.update { s -> s.copy(friends = s.friends.map { if (it.id == friendId) it.copy(unread = 0) else it }) }
        } catch (e: SocialException) {
            _message.value = e.message
        }
    }

    fun closeChat(friendId: String) {
        if (openDm == friendId) openDm = null
    }

    suspend fun sendMessage(friendId: String, text: String): Boolean {
        val current = token ?: return false
        return try {
            addMessage(dmKey(friendId), client.send(serverUrl, current, friendId, text))
            true
        } catch (e: SocialException) {
            _message.value = e.message
            false
        }
    }

    // ---- party chat ------------------------------------------------------------------------

    /** Opens the chat of a party by its code: anyone who has the code and an account can read and write. */
    suspend fun openPartyChat(code: String) {
        val current = token ?: return
        closeParty()
        partyCode = code
        val key = partyKey(code)
        try {
            val known = _chats.value[key]?.maxOfOrNull { it.id } ?: 0L
            client.partyHistory(serverUrl, current, code, known).forEach { addMessage(key, it) }
        } catch (e: SocialException) {
            _message.value = e.message
        }
        connectParty(code, current)
    }

    private fun connectParty(code: String, current: String) {
        val generation = ++partyGeneration
        partySocket = client.open(serverUrl, current, "/ws/party/$code", object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                scope.launch {
                    if (generation != partyGeneration) return@launch
                    val frame = try { client.json.parseToJsonElement(text).jsonObject } catch (_: Exception) { return@launch }
                    if (frame["type"]?.jsonPrimitive?.contentOrNull != "message") return@launch
                    frame["message"]?.let { addMessage(partyKey(code), client.json.decodeFromJsonElement<ChatMessage>(it)) }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = partyLost(generation)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = partyLost(generation)
        })
    }

    private fun partyLost(generation: Long) {
        scope.launch {
            if (generation != partyGeneration) return@launch
            val code = partyCode ?: return@launch
            partyRetryJob?.cancel()
            partyRetryJob = scope.launch {
                delay(3_000)
                val current = token
                if (generation == partyGeneration && current != null) {
                    // Catch up on anything said while the socket was down, then listen again.
                    runCatching {
                        val key = partyKey(code)
                        val known = _chats.value[key]?.maxOfOrNull { it.id } ?: 0L
                        client.partyHistory(serverUrl, current, code, known).forEach { addMessage(key, it) }
                    }
                    connectParty(code, current)
                }
            }
        }
    }

    fun closeParty() {
        partyGeneration++
        partyRetryJob?.cancel()
        partySocket?.close(1000, "bye")
        partySocket = null
        partyCode = null
    }

    suspend fun sendPartyMessage(code: String, text: String): Boolean {
        val current = token ?: return false
        return try {
            addMessage(partyKey(code), client.partySend(serverUrl, current, code, text))
            true
        } catch (e: SocialException) {
            _message.value = e.message
            false
        }
    }

    /** Messages arrive both over the socket and as the answer to a send, so the same one can come twice. */
    private fun addMessage(key: String, message: ChatMessage) {
        _chats.update { all ->
            val existing = all[key].orEmpty()
            if (existing.any { it.id == message.id }) all else all + (key to (existing + message).sortedBy { it.id }.takeLast(200))
        }
    }
}
