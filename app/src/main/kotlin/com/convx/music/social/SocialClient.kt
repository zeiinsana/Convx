/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * HTTP and WebSocket access to the friends server. No state lives here; see [SocialManager].
 */

package com.convx.music.social

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A refusal from the friends server, or a transport failure turned into one. */
class SocialException(val code: String, message: String) : IOException(message)

class SocialClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build(),
) {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private val jsonType = "application/json".toMediaType()

    suspend fun register(server: String, name: String, avatarUrl: String?): Registration =
        decode(request(server, null, "POST", "/api/register", buildJsonObject {
            put("displayName", name)
            if (avatarUrl != null) put("avatarUrl", avatarUrl)
        }))

    suspend fun sync(server: String, token: String): SocialSync = decode(request(server, token, "GET", "/api/sync"))

    suspend fun updateProfile(server: String, token: String, name: String, avatarUrl: String?) {
        request(server, token, "PATCH", "/api/me", buildJsonObject {
            put("displayName", name)
            if (avatarUrl != null) put("avatarUrl", avatarUrl)
        })
    }

    suspend fun deleteAccount(server: String, token: String) {
        request(server, token, "POST", "/api/me/delete")
    }

    suspend fun requestFriend(server: String, token: String, friendCode: String) {
        request(server, token, "POST", "/api/friends/request", buildJsonObject { put("friendCode", friendCode) })
    }

    suspend fun accept(server: String, token: String, id: String) = friendAction(server, token, "accept", id)

    suspend fun decline(server: String, token: String, id: String) = friendAction(server, token, "decline", id)

    suspend fun cancel(server: String, token: String, id: String) = friendAction(server, token, "cancel", id)

    suspend fun remove(server: String, token: String, id: String) = friendAction(server, token, "remove", id)

    private suspend fun friendAction(server: String, token: String, action: String, id: String) {
        request(server, token, "POST", "/api/friends/$action", buildJsonObject { put("id", id) })
    }

    suspend fun invite(server: String, token: String, friendId: String, code: String, partyServer: String) {
        request(server, token, "POST", "/api/invites", buildJsonObject {
            put("friendId", friendId)
            put("code", code)
            put("server", partyServer)
        })
    }

    suspend fun dismissInvite(server: String, token: String, fromId: String) {
        request(server, token, "POST", "/api/invites/dismiss", buildJsonObject { put("id", fromId) })
    }

    suspend fun send(server: String, token: String, friendId: String, text: String): ChatMessage =
        decode<MessageEnvelope>(request(server, token, "POST", "/api/chat/send", buildJsonObject {
            put("friendId", friendId)
            put("text", text)
        })).message

    suspend fun history(server: String, token: String, friendId: String, after: Long): List<ChatMessage> =
        decode<MessageList>(request(server, token, "GET", "/api/chat/history?friendId=$friendId&after=$after")).messages

    suspend fun markRead(server: String, token: String, friendId: String) {
        request(server, token, "POST", "/api/chat/read", buildJsonObject { put("id", friendId) })
    }

    suspend fun partyHistory(server: String, token: String, code: String, after: Long): List<ChatMessage> =
        decode<MessageList>(request(server, token, "GET", "/api/party/$code/chat?after=$after")).messages

    suspend fun partySend(server: String, token: String, code: String, text: String): ChatMessage =
        decode<MessageEnvelope>(request(server, token, "POST", "/api/party/$code/chat", buildJsonObject { put("text", text) })).message

    /** Opens a socket; the token travels in the handshake header, never the URL. */
    fun open(server: String, token: String, path: String, listener: WebSocketListener): WebSocket {
        val url = base(server).replaceFirst("http", "ws") + path
        return http.newWebSocket(Request.Builder().url(url).header("Authorization", "Bearer $token").build(), listener)
    }

    private inline fun <reified T> decode(text: String): T = try {
        json.decodeFromString<T>(text)
    } catch (_: SerializationException) {
        throw SocialException("invalid_response", "The friends server returned an invalid response")
    }

    private suspend fun request(server: String, token: String?, method: String, path: String, body: JsonObject? = null): String =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(base(server) + path)
            if (token != null) builder.header("Authorization", "Bearer $token")
            val payload = (body ?: JsonObject(emptyMap())).toString().toRequestBody(jsonType)
            when (method) {
                "GET" -> builder.get()
                "PATCH" -> builder.patch(payload)
                else -> builder.post(payload)
            }
            val result = try {
                execute(builder.build())
            } catch (e: IOException) {
                throw SocialException("unreachable", "Could not reach the friends server")
            }
            if (result.status !in 200..299) {
                val error = runCatching { json.decodeFromString<SocialError>(result.body) }.getOrNull()
                throw SocialException(error?.code ?: "http_${result.status}", error?.message?.ifBlank { null } ?: describe(result.status))
            }
            result.body
        }

    private data class HttpResult(val status: Int, val body: String)

    /** Cancellation closes the underlying call, including a response body still being read. */
    private suspend fun execute(request: Request): HttpResult = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use { HttpResult(it.code, it.body?.string().orEmpty()) }
                    if (continuation.isActive) continuation.resume(result)
                } catch (e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }
        })
    }

    private fun describe(status: Int) = when (status) {
        401 -> "Sign in again"
        404 -> "Not found"
        429 -> "Too many requests, try again in a minute"
        else -> "The friends server answered $status"
    }

    companion object {
        /** `wss://host` and `https://host` both name the same server; REST always goes over http(s). */
        fun base(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            return when {
                trimmed.startsWith("wss://") -> "https://" + trimmed.removePrefix("wss://")
                trimmed.startsWith("ws://") -> "http://" + trimmed.removePrefix("ws://")
                else -> trimmed
            }
        }
    }
}
