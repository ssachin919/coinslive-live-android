package `in`.coinslive.live.realtime

import `in`.coinslive.live.api.AblyTokenRequest
import io.ably.lib.realtime.AblyRealtime
import io.ably.lib.rest.Auth
import io.ably.lib.types.ClientOptions
import io.ably.lib.types.Message

/**
 * Subscribes to the same Ably invalidate channel the website uses.
 * Messages themselves stay on the REST APIs. A dropped socket is not fatal:
 * callers keep a slow poll as backup.
 */
class EngagementRealtime(
    private val fetchToken: suspend () -> AblyTokenRequest,
    private val channelName: String,
    private val onUpdate: () -> Unit,
    private val onReaction: (String) -> Unit = {},
) {
    private var realtime: AblyRealtime? = null

    fun start() {
        if (realtime != null) return
        val options = ClientOptions().apply {
            authCallback = Auth.TokenCallback {
                kotlinx.coroutines.runBlocking { toAbly(fetchToken()) }
            }
        }
        val client = AblyRealtime(options)
        realtime = client
        val channel = client.channels.get(channelName)
        channel.subscribe("engagement-updated") { onUpdate() }
        channel.subscribe("reaction") { message ->
            reactionName(message)?.let(onReaction)
        }
    }

    fun close() {
        val client = realtime ?: return
        realtime = null
        runCatching { client.close() }
    }

    private fun toAbly(request: AblyTokenRequest): Auth.TokenRequest {
        val token = Auth.TokenRequest()
        token.keyName = request.keyName
        token.clientId = request.clientId
        token.timestamp = request.timestamp?.toLong() ?: 0L
        token.nonce = request.nonce
        token.mac = request.mac
        token.capability = request.capability
        if (request.ttl != null) token.ttl = request.ttl.toLong()
        return token
    }

    private fun reactionName(message: Message): String? {
        val data = message.data?.toString() ?: return null
        val match = Regex("\"reaction\"\\s*:\\s*\"([^\"]+)\"").find(data) ?: return null
        return match.groupValues.getOrNull(1)
    }
}
