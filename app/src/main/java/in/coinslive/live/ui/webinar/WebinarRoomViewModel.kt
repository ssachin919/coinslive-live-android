package `in`.coinslive.live.ui.webinar

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import `in`.coinslive.live.CoinsLiveApp
import `in`.coinslive.live.api.CoinsLiveApiException
import `in`.coinslive.live.api.HostInboxMessage
import `in`.coinslive.live.api.HostQuestion
import `in`.coinslive.live.api.LiveJoinRequest
import `in`.coinslive.live.api.LiveRoomKind
import `in`.coinslive.live.api.WebinarBroadcast
import `in`.coinslive.live.api.WebinarClientRole
import `in`.coinslive.live.api.WebinarParticipant
import `in`.coinslive.live.config.AppConfig
import `in`.coinslive.live.realtime.EngagementRealtime
import `in`.coinslive.live.ui.navigation.Routes
import `in`.coinslive.live.ui.room.LiveKitRoomFactory
import `in`.coinslive.live.ui.room.PendingChat
import `in`.coinslive.live.util.CrashLog
import io.livekit.android.room.Room
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class WebinarRoomState(
    val connectionState: String = "Idle",
    val errorMessage: String? = null,
    val title: String? = null,
    val status: String = "scheduled",
    val attendeeCount: Int = 0,
    val participants: List<WebinarParticipant> = emptyList(),
    val isMicEnabled: Boolean = false,
    val isCameraEnabled: Boolean = false,
    val isScreenShareEnabled: Boolean = false,
    val role: WebinarClientRole = WebinarClientRole.HOST,
    val questions: List<HostQuestion> = emptyList(),
    val messages: List<HostInboxMessage> = emptyList(),
    val pendingMessages: List<PendingChat> = emptyList(),
    val broadcasts: List<WebinarBroadcast> = emptyList(),
    val chatEvents: List<JsonObject> = emptyList(),
    val activePrompt: JsonObject? = null,
    val hostPrompts: List<JsonObject> = emptyList(),
    val activeOffer: JsonObject? = null,
    val reactionLabel: String? = null,
    val chatUnread: Int = 0,
    val playlistUrl: String? = null,
    /** Non-null once LiveKit Room is created and connect has been attempted. */
    val room: Room? = null,
    val isConnected: Boolean = false,
) {
    val isHost: Boolean get() = role == WebinarClientRole.HOST
    val isLive: Boolean get() = status == "live"
    val isEnded: Boolean get() = status == "ended"
    val canGoLive: Boolean get() = isHost && !isLive && !isEnded && isConnected
    val canPublishMedia: Boolean get() = isHost
    val isWatchingHls: Boolean get() = !playlistUrl.isNullOrBlank()
}

/**
 * Drives the workshop room: token, LiveKit connect, status polling, Q&A / messages.
 */
class WebinarRoomViewModel(
    application: Application,
    savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    private val app = CoinsLiveApp.instance
    private val api = app.api
    private val auth = app.auth
    private val appContext = application.applicationContext

    val slug: String = savedStateHandle.get<String>(Routes.ARG_SLUG).orEmpty()
    private val initialTitle: String? = savedStateHandle.get<String>(Routes.ARG_TITLE)
    private val role: WebinarClientRole =
        WebinarClientRole.fromWire(savedStateHandle.get<String>(Routes.ARG_ROLE))

    private val _state = MutableStateFlow(
        WebinarRoomState(
            title = initialTitle,
            role = role,
            isMicEnabled = false,
            isCameraEnabled = false,
        ),
    )
    val state: StateFlow<WebinarRoomState> = _state.asStateFlow()

    val shareUrl: String get() = AppConfig.webinarShareUrl(slug)

    private var started = false
    private var intentionalLeave = false
    private var accessToken: String? = null
    private var ownedRoom: Room? = null

    private var statusJob: Job? = null
    private var participantsJob: Job? = null
    private var engagementJob: Job? = null
    private var realtime: EngagementRealtime? = null
    private var chatSheetOpen = false
    private var knownMessageCount = 0

    private val isHost get() = role == WebinarClientRole.HOST

    // region Lifecycle

    fun start(enableMic: Boolean, enableCamera: Boolean) {
        if (started) return
        started = true
        viewModelScope.launch {
            intentionalLeave = false
            accessToken = if (isHost) null else app.accessStore.token(slug)

            if (!isHost && accessToken == null) {
                _state.update {
                    it.copy(
                        connectionState = "Failed",
                        errorMessage = "Register for this workshop before joining as an attendee.",
                    )
                }
                return@launch
            }

            try {
                val bearer = auth.bearerToken()

                runCatching { api.fetchWebinar(slug, bearerToken = bearer) }.getOrNull()?.let { detail ->
                    _state.update {
                        it.copy(
                            status = detail.status,
                            title = detail.title ?: it.title,
                            attendeeCount = detail.attendeeCount ?: 0,
                        )
                    }
                }

                CrashLog.breadcrumb(appContext, "webinar:fetch_token")
                _state.update { it.copy(connectionState = "Getting ready…", errorMessage = null) }
                val tokenResponse = api.fetchLiveToken(
                    LiveJoinRequest(
                        kind = LiveRoomKind.WEBINAR,
                        slug = slug,
                        asHost = isHost,
                        accessToken = accessToken,
                    ),
                    bearer,
                )
                if (tokenResponse.media == "hls" && !tokenResponse.playlistUrl.isNullOrBlank()) {
                    _state.update {
                        it.copy(
                            connectionState = "Connected",
                            isConnected = true,
                            playlistUrl = tokenResponse.playlistUrl,
                            status = tokenResponse.status ?: it.status,
                            errorMessage = null,
                        )
                    }
                    startPolling()
                    startRealtime()
                    refreshEngagementNow()
                    return@launch
                }
                val liveKitUrl = tokenResponse.url
                val liveKitToken = tokenResponse.token
                if (liveKitUrl.isNullOrBlank() || liveKitToken.isNullOrBlank()) {
                    throw CoinsLiveApiException(tokenResponse.error ?: "Workshop stream is not ready yet.")
                }
                _state.update {
                    it.copy(
                        connectionState = "Connecting…",
                        status = tokenResponse.status ?: it.status,
                    )
                }

                CrashLog.breadcrumb(appContext, "webinar:livekit_create")
                val room = LiveKitRoomFactory.create(appContext)
                ownedRoom = room
                _state.update { it.copy(room = room) }

                CrashLog.breadcrumb(appContext, "webinar:livekit_connect")
                room.connect(liveKitUrl, liveKitToken)
                CrashLog.breadcrumb(appContext, "webinar:connected")
                CrashLog.clearBreadcrumb(appContext)

                onRoomConnected()
                if (canPublishForMedia()) {
                    enableLocalMedia(room, enableMic, enableCamera)
                }
            } catch (e: Exception) {
                if (e is CoinsLiveApiException && (e.statusCode == 409 || e.statusCode == 503)) {
                    _state.update {
                        it.copy(
                            connectionState = "Waiting for the host to go live.",
                            errorMessage = null,
                            isConnected = false,
                        )
                    }
                    viewModelScope.launch {
                        delay(8_000)
                        started = false
                        start(enableMic, enableCamera)
                    }
                    return@launch
                }
                CrashLog.write(appContext, e)
                _state.update {
                    it.copy(
                        connectionState = "Failed",
                        errorMessage = e.message ?: "Could not join the room.",
                    )
                }
            }
        }
    }

    private fun canPublishForMedia(): Boolean = _state.value.canPublishMedia

    private fun onRoomConnected() {
        _state.update { it.copy(connectionState = "Connected", isConnected = true, errorMessage = null) }
        startRealtime()
        viewModelScope.launch {
            if (isHost) {
                val presence = if (_state.value.isLive) "host_rejoin" else "enter_backstage"
                runCatching { api.postWebinarStatus(slug, presence, auth.bearerToken()) }
            }
            refreshStatus()
            startPolling()
        }
    }

    suspend fun enableLocalMedia(
        room: Room,
        enableMic: Boolean,
        enableCamera: Boolean,
    ) {
        if (!_state.value.canPublishMedia) {
            _state.update { it.copy(isMicEnabled = false, isCameraEnabled = false) }
            return
        }
        var micOn = false
        var camOn = false
        var error: String? = null
        if (enableMic) {
            try {
                CrashLog.breadcrumb(appContext, "webinar:enable_mic")
                room.localParticipant.setMicrophoneEnabled(true)
                micOn = true
            } catch (e: Exception) {
                error = e.message ?: "Microphone could not be enabled."
            }
        }
        if (enableCamera) {
            try {
                CrashLog.breadcrumb(appContext, "webinar:enable_camera")
                room.localParticipant.setCameraEnabled(true)
                camOn = true
            } catch (e: Exception) {
                error = listOfNotNull(error, e.message ?: "Camera could not be enabled.")
                    .joinToString(" ")
            }
        }
        CrashLog.clearBreadcrumb(appContext)
        _state.update {
            it.copy(
                isMicEnabled = micOn,
                isCameraEnabled = camOn,
                errorMessage = error ?: it.errorMessage,
            )
        }
    }

    fun onRoomDisconnected() {
        if (!_state.value.isConnected) return
        _state.update { it.copy(connectionState = "Disconnected", isConnected = false) }
        if (isHost && !intentionalLeave && !_state.value.isEnded) {
            viewModelScope.launch {
                runCatching { api.postWebinarStatus(slug, "host_disconnect", auth.bearerToken()) }
            }
        }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun reportError(message: String) {
        _state.update { it.copy(errorMessage = message) }
    }

    // endregion

    // region Host actions

    /** Returns true when the workshop is now live. */
    suspend fun goLive(): Boolean {
        if (!isHost) return false
        return try {
            val response = api.postWebinarStatus(slug, "go_live", auth.bearerToken())
            _state.update { it.copy(status = response.webinar?.status ?: "live") }
            true
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message) }
            false
        }
    }

    suspend fun endWebinar() {
        if (!isHost) return
        intentionalLeave = true
        try {
            api.postWebinarStatus(slug, "end", auth.bearerToken())
            _state.update { it.copy(status = "ended") }
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message) }
        }
        cancelPolling()
    }

    suspend fun leave() {
        intentionalLeave = true
        cancelPolling()
        if (isHost && !_state.value.isEnded) {
            runCatching { api.postWebinarStatus(slug, "host_disconnect", auth.bearerToken()) }
        }
    }

    suspend fun toggleMic(room: Room) {
        if (!_state.value.canPublishMedia) return
        val next = !_state.value.isMicEnabled
        try {
            room.localParticipant.setMicrophoneEnabled(next)
            _state.update { it.copy(isMicEnabled = next, errorMessage = null) }
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message) }
        }
    }

    suspend fun toggleCamera(room: Room) {
        if (!_state.value.canPublishMedia) return
        val next = !_state.value.isCameraEnabled
        try {
            room.localParticipant.setCameraEnabled(next)
            _state.update { it.copy(isCameraEnabled = next, errorMessage = null) }
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message) }
        }
    }

    // endregion

    // region Engagement

    fun refreshEngagement() {
        viewModelScope.launch { refreshEngagementNow() }
    }

    private suspend fun refreshEngagementNow() {
        try {
            val bearer = auth.bearerToken()
            val token = accessToken
            val questions = if (isHost) {
                api.listQuestions(slug, bearerToken = bearer)
            } else {
                api.listQuestions(slug, bearerToken = bearer, accessToken = token)
            }
            val messages = if (isHost) {
                api.listMessages(slug, bearerToken = bearer)
            } else {
                api.listMessages(slug, bearerToken = bearer, accessToken = token)
            }
            val broadcasts = if (isHost) api.listBroadcasts(slug, bearer) else emptyList()
            val events = runCatching {
                api.getJson(
                    "/api/workshop/${android.net.Uri.encode(slug)}/chat-events",
                    bearer,
                    query = if (token.isNullOrBlank()) emptyMap() else mapOf("accessToken" to token),
                )["events"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            }.getOrDefault(emptyList())
            val prompts = runCatching {
                api.getJson(
                    "/api/workshop/${android.net.Uri.encode(slug)}/prompts",
                    bearer,
                    query = if (token.isNullOrBlank()) emptyMap() else mapOf("accessToken" to token),
                )
            }.getOrNull()
            val offer = runCatching {
                api.getJson("/api/workshop/${android.net.Uri.encode(slug)}/offers", bearer)
            }.getOrNull()
            val previousCount = knownMessageCount
            val nextCount = messages.size + events.size + broadcasts.size
            val unread = if (chatSheetOpen || previousCount == 0) 0 else {
                _state.value.chatUnread + (nextCount - previousCount).coerceAtLeast(0)
            }
            knownMessageCount = nextCount
            _state.update {
                it.copy(
                    questions = questions,
                    messages = messages,
                    broadcasts = broadcasts,
                    chatEvents = events,
                    activePrompt = prompts?.get("prompt")?.let { node ->
                        runCatching { node.jsonObject }.getOrNull()
                    },
                    hostPrompts = prompts?.get("prompts")?.let { node ->
                        runCatching { node.jsonArray.map { item -> item.jsonObject } }.getOrDefault(emptyList())
                    }.orEmpty(),
                    activeOffer = offer?.get("offer")?.let { node ->
                        runCatching { node.jsonObject }.getOrNull()
                    },
                    chatUnread = unread,
                )
            }
        } catch (_: Exception) {
            // Keep prior lists on transient poll failures.
        }
    }

    fun markChatVisible(visible: Boolean) {
        chatSheetOpen = visible
        if (visible) _state.update { it.copy(chatUnread = 0) }
    }

    fun sendReaction(name: String) = runAction {
        val token = accessToken ?: return@runAction
        api.postJson(
            "/api/workshop/${android.net.Uri.encode(slug)}/reactions",
            api.jsonObject {
                put("reaction", name)
                put("accessToken", token)
            },
            auth.bearerToken(),
        )
    }

    fun answerPrompt(promptId: String, choiceId: String?, text: String?) = runAction {
        val token = accessToken ?: return@runAction
        val body = api.jsonObject {
            put("accessToken", token)
            if (!choiceId.isNullOrBlank()) put("choiceId", choiceId)
            if (!text.isNullOrBlank()) {
                // Form prompts take field values. A single text box uses the first field when present.
            }
        }
        api.postJson(
            "/api/workshop/${android.net.Uri.encode(slug)}/prompts/${android.net.Uri.encode(promptId)}/responses",
            if (text.isNullOrBlank()) body else api.jsonObject {
                put("accessToken", token)
                if (!choiceId.isNullOrBlank()) put("choiceId", choiceId)
            },
            auth.bearerToken(),
        )
        refreshEngagementNow()
    }

    fun showPrompt(promptId: String) = runAction {
        api.postJson(
            "/api/workshop/${android.net.Uri.encode(slug)}/prompts/${android.net.Uri.encode(promptId)}",
            api.jsonObject { put("action", "show") },
            auth.bearerToken(),
        )
        refreshEngagementNow()
    }

    fun setScreenShareEnabled(enabled: Boolean) {
        _state.update { it.copy(isScreenShareEnabled = enabled) }
    }

    fun noteReaction(name: String) {
        _state.update { it.copy(reactionLabel = name) }
    }

    private fun startRealtime() {
        realtime?.close()
        val channel = "webinar:$slug:engagement"
        realtime = EngagementRealtime(
            fetchToken = {
                api.fetchAblyToken(slug, auth.bearerToken(), accessToken).tokenRequest
            },
            channelName = channel,
            onUpdate = { refreshEngagement() },
            onReaction = { name -> noteReaction(name) },
        ).also { runCatching { it.start() } }
    }

    fun sendMessageToHost(body: String, onDone: (Boolean) -> Unit = {}) {
        val text = body.trim().take(500)
        val token = accessToken
        if (text.isEmpty() || token == null) {
            onDone(false)
            return
        }
        val id = "pending-" + java.util.UUID.randomUUID()
        _state.update { it.copy(pendingMessages = it.pendingMessages + PendingChat(id, text)) }
        viewModelScope.launch {
            try {
                api.sendWebinarMessage(slug, text, token, auth.bearerToken())
                _state.update { it.copy(pendingMessages = it.pendingMessages.filter { item -> item.id != id }) }
                refreshEngagementNow()
                onDone(true)
            } catch (e: Exception) {
                _state.update { state ->
                    state.copy(
                        pendingMessages = state.pendingMessages.map { item ->
                            if (item.id == id) item.copy(failed = true) else item
                        },
                        errorMessage = e.message ?: "Request failed",
                    )
                }
                onDone(false)
            }
        }
    }

    fun retryMessage(id: String) {
        val item = _state.value.pendingMessages.find { it.id == id } ?: return
        _state.update { it.copy(pendingMessages = it.pendingMessages.filter { row -> row.id != id }) }
        sendMessageToHost(item.body)
    }

    fun askQuestion(body: String) = runAction {
        val token = accessToken ?: return@runAction
        api.askQuestion(slug, body.trim(), token, auth.bearerToken())
        refreshEngagementNow()
    }

    fun publishQuestion(id: String) = questionAction(id, "publish")

    fun dismissQuestion(id: String) = questionAction(id, "dismiss")

    fun answerQuestionLive(id: String) =
        questionAction(id, "answer", answerText = "Answered live", publish = true)

    fun replyToMessage(id: String, reply: String) = messageAction(id, "reply", hostReply = reply.trim())

    fun resolveMessage(id: String) = messageAction(id, "resolve")

    fun sendBroadcast(body: String) = runAction {
        api.createBroadcast(slug, body.trim(), auth.bearerToken())
        refreshEngagementNow()
    }

    private fun questionAction(
        id: String,
        action: String,
        answerText: String? = null,
        publish: Boolean? = null,
    ) = runAction {
        api.questionAction(slug, id, action, answerText, publish, auth.bearerToken())
        refreshEngagementNow()
    }

    private fun messageAction(id: String, action: String, hostReply: String? = null) = runAction {
        api.messageAction(slug, id, action, hostReply, auth.bearerToken())
        refreshEngagementNow()
    }

    private fun runAction(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CoinsLiveApiException) {
                _state.update { it.copy(errorMessage = e.message) }
            } catch (e: Exception) {
                _state.update { it.copy(errorMessage = e.message ?: "Request failed") }
            }
        }
    }

    // endregion

    // region Polling

    private fun startPolling() {
        cancelPolling()
        statusJob = viewModelScope.launch {
            while (isActive) {
                delay(15_000)
                refreshStatus()
            }
        }
        participantsJob = viewModelScope.launch {
            while (isActive) {
                refreshParticipants()
                delay(5_000)
            }
        }
        engagementJob = viewModelScope.launch {
            while (isActive) {
                refreshEngagementNow()
                delay(20_000)
            }
        }
    }

    private fun cancelPolling() {
        statusJob?.cancel()
        participantsJob?.cancel()
        engagementJob?.cancel()
        statusJob = null
        participantsJob = null
        engagementJob = null
        realtime?.close()
        realtime = null
    }

    private suspend fun refreshStatus() {
        val detail = runCatching {
            api.fetchWebinar(slug, fields = "status", bearerToken = auth.bearerToken())
        }.getOrNull() ?: return
        _state.update { it.copy(status = detail.status) }
    }

    private suspend fun refreshParticipants() {
        if (!isHost) return
        val response = runCatching {
            api.listWebinarParticipants(slug, auth.bearerToken())
        }.getOrNull() ?: return
        _state.update {
            it.copy(
                participants = response.participants,
                attendeeCount = response.count ?: response.participants.size,
            )
        }
    }

    // endregion

    override fun onCleared() {
        cancelPolling()
        val room = ownedRoom
        ownedRoom = null
        if (room != null) {
            runCatching {
                room.disconnect()
                room.release()
            }
        }
        super.onCleared()
    }
}
