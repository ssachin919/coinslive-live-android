package `in`.coinslive.live.ui.adhyayan

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import `in`.coinslive.live.CoinsLiveApp
import `in`.coinslive.live.ui.navigation.Routes
import `in`.coinslive.live.ui.room.LiveKitRoomFactory
import `in`.coinslive.live.ui.room.PendingChat
import `in`.coinslive.live.util.CrashLog
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.DataPublishReliability
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import `in`.coinslive.live.api.AblyTokenResponse

data class AdhyayanRoomState(
    val connectionState: String = "Idle",
    val errorMessage: String? = null,
    val title: String? = null,
    val status: String = "live",
    val role: String = "learner",
    val isMicEnabled: Boolean = false,
    val isCameraEnabled: Boolean = false,
    val isScreenShareEnabled: Boolean = false,
    val chatEnabled: Boolean = true,
    val reactionsEnabled: Boolean = true,
    val allowSpeak: Boolean = true,
    val handRaised: Boolean = false,
    val messages: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    val pending: List<PendingChat> = emptyList(),
    val polls: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    val members: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    val notes: String = "",
    val chatUnread: Int = 0,
    val reactionLabel: String? = null,
    val strokes: List<List<Pair<Float, Float>>> = emptyList(),
    /** Non-null once LiveKit Room is created and connect has been attempted. */
    val room: Room? = null,
) {
    val isHost: Boolean get() = role == "host" || role == "co_host"
    val canPublishMedia: Boolean get() = isHost || allowSpeak
}

/** Adhyayan room: video plus the same live tools as the website. */
class AdhyayanRoomViewModel(
    application: Application,
    savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    private val app = CoinsLiveApp.instance
    private val api = app.api
    private val auth = app.auth
    private val appContext = application.applicationContext

    val slug: String = savedStateHandle.get<String>(Routes.ARG_SLUG).orEmpty()

    private val _state = MutableStateFlow(
        AdhyayanRoomState(title = savedStateHandle.get<String>(Routes.ARG_TITLE)),
    )
    val state: StateFlow<AdhyayanRoomState> = _state.asStateFlow()

    private var started = false
    private var ownedRoom: Room? = null

    fun start(enableMic: Boolean, enableCamera: Boolean) {
        if (started) return
        started = true
        viewModelScope.launch {
            _state.update { it.copy(connectionState = "Getting ready…", errorMessage = null) }
            try {
                CrashLog.breadcrumb(appContext, "adhyayan:fetch_token")
                val response = api.fetchAdhyayanToken(slug, auth.bearerToken())
                _state.update {
                    it.copy(
                        connectionState = "Connecting…",
                        role = response.role,
                        status = response.status ?: it.status,
                        title = it.title ?: slug,
                    )
                }

                CrashLog.breadcrumb(appContext, "adhyayan:livekit_create")
                val room = LiveKitRoomFactory.create(appContext)
                ownedRoom = room
                _state.update { it.copy(room = room) }

                CrashLog.breadcrumb(appContext, "adhyayan:livekit_connect")
                room.connect(response.url, response.token)
                CrashLog.breadcrumb(appContext, "adhyayan:connected")
                _state.update { it.copy(connectionState = "Connected", errorMessage = null) }
                CrashLog.clearBreadcrumb(appContext)
                startEngagement(room)
                refreshTools()

                enableLocalMedia(room, enableMic, enableCamera)
            } catch (e: Exception) {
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

    fun onMediaPermissionDenied() {
        _state.update {
            it.copy(
                isMicEnabled = false,
                isCameraEnabled = false,
                errorMessage = "Camera and microphone permission is required to join Adhyayan.",
            )
        }
    }

    suspend fun enableLocalMedia(
        room: Room,
        enableMic: Boolean,
        enableCamera: Boolean,
    ) {
        var micOn = false
        var camOn = false
        var error: String? = null
        if (enableMic) {
            try {
                CrashLog.breadcrumb(appContext, "adhyayan:enable_mic")
                room.localParticipant.setMicrophoneEnabled(true)
                micOn = true
            } catch (e: Exception) {
                error = e.message ?: "Microphone could not be enabled."
            }
        }
        if (enableCamera) {
            try {
                CrashLog.breadcrumb(appContext, "adhyayan:enable_camera")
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

    suspend fun toggleMic(room: Room) {
        val next = !_state.value.isMicEnabled
        try {
            room.localParticipant.setMicrophoneEnabled(next)
            _state.update { it.copy(isMicEnabled = next, errorMessage = null) }
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message) }
        }
    }

    suspend fun toggleCamera(room: Room) {
        val next = !_state.value.isCameraEnabled
        try {
            room.localParticipant.setCameraEnabled(next)
            _state.update { it.copy(isCameraEnabled = next, errorMessage = null) }
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = e.message) }
        }
    }

    /** Host-only. Returns true when the session ended. */
    suspend fun endSession(): Boolean = try {
        api.postAdhyayanStatus(slug, "end", auth.bearerToken())
        _state.update { it.copy(status = "ended") }
        true
    } catch (e: Exception) {
        _state.update { it.copy(errorMessage = e.message) }
        false
    }

    private var chatOpen = false

    fun markChatVisible(visible: Boolean) {
        chatOpen = visible
        if (visible) _state.update { it.copy(chatUnread = 0) }
    }

    fun sendChat(body: String, onDone: (Boolean) -> Unit = {}) {
        val text = body.trim().take(500)
        if (text.isEmpty() || !_state.value.chatEnabled) {
            onDone(false)
            return
        }
        val id = "pending-" + java.util.UUID.randomUUID()
        _state.update { it.copy(pending = it.pending + PendingChat(id, text)) }
        viewModelScope.launch {
            try {
                api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/messages",
                    api.jsonObject { put("body", text) },
                    auth.bearerToken(),
                )
                _state.update { it.copy(pending = it.pending.filter { item -> item.id != id }) }
                refreshTools()
                onDone(true)
            } catch (e: Exception) {
                _state.update { state ->
                    state.copy(
                        pending = state.pending.map { item ->
                            if (item.id == id) item.copy(failed = true) else item
                        },
                        errorMessage = e.message,
                    )
                }
                onDone(false)
            }
        }
    }

    fun retryChat(id: String) {
        val item = _state.value.pending.find { it.id == id } ?: return
        _state.update { it.copy(pending = it.pending.filter { row -> row.id != id }) }
        sendChat(item.body)
    }

    fun toggleHand() {
        _state.update { it.copy(handRaised = !it.handRaised) }
        val action = if (_state.value.handRaised) "raise_hand" else "lower_hand"
        memberAction("me", action)
    }

    fun admit(memberId: String) = memberAction(memberId, "admit")

    fun memberAction(memberId: String, action: String) {
        viewModelScope.launch {
            try {
                api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/members/${android.net.Uri.encode(memberId)}",
                    api.jsonObject { put("action", action) },
                    auth.bearerToken(),
                )
                refreshTools()
            } catch (e: Exception) {
                _state.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun sendReaction(name: String) {
        viewModelScope.launch {
            runCatching {
                api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/reactions",
                    api.jsonObject { put("reaction", name) },
                    auth.bearerToken(),
                )
            }
        }
    }

    fun vote(pollId: String, choiceId: String) {
        viewModelScope.launch {
            try {
                api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/polls/${android.net.Uri.encode(pollId)}/responses",
                    api.jsonObject { put("choiceId", choiceId) },
                    auth.bearerToken(),
                )
                refreshTools()
            } catch (e: Exception) {
                _state.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun activatePoll(pollId: String) {
        viewModelScope.launch {
            runCatching {
                api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/polls/${android.net.Uri.encode(pollId)}/activate",
                    api.jsonObject { put("action", "activate") },
                    auth.bearerToken(),
                )
                refreshTools()
            }
        }
    }

    fun createYesNoPoll(question: String) {
        viewModelScope.launch {
            try {
                val created = api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/polls",
                    api.jsonObject {
                        put("kind", "poll")
                        put("question", question)
                        put(
                            "choices",
                            kotlinx.serialization.json.buildJsonArray {
                                add(kotlinx.serialization.json.buildJsonObject { put("label", "Yes") })
                                add(kotlinx.serialization.json.buildJsonObject { put("label", "No") })
                            },
                        )
                    },
                    auth.bearerToken(),
                )
                created["id"]?.let { id ->
                    activatePoll(id.toString().trim('"'))
                }
                refreshTools()
            } catch (e: Exception) {
                _state.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun saveNotes(body: String) {
        viewModelScope.launch {
            runCatching {
                api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/notes",
                    api.jsonObject { put("body", body) },
                    auth.bearerToken(),
                )
            }
        }
    }

    fun patchSetting(key: String, value: Boolean) {
        viewModelScope.launch {
            try {
                api.patchJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}",
                    api.jsonObject { put(key, value) },
                    auth.bearerToken(),
                )
                refreshTools()
            } catch (e: Exception) {
                _state.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun startCloudRecording() {
        viewModelScope.launch {
            try {
                api.postJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/cloud-recording/start",
                    api.jsonObject { put("estimatedMinutes", 15) },
                    auth.bearerToken(),
                )
            } catch (e: Exception) {
                _state.update { it.copy(errorMessage = e.message) }
            }
        }
    }

    fun publishStroke(points: List<Pair<Float, Float>>) {
        val room = ownedRoom ?: return
        if (points.size < 2) return
        _state.update { it.copy(strokes = it.strokes + listOf(points)) }
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val payload = buildString {
            append("""{"type":"stroke","stroke":{"id":"$id","color":"#1e88e5","width":0.008,"points":[""")
            append(points.joinToString(",") { (x, y) -> """{"x":$x,"y":$y}""" })
            append("]}}")
        }
        viewModelScope.launch {
            runCatching {
                room.localParticipant.publishData(
                    payload.toByteArray(),
                    DataPublishReliability.RELIABLE,
                    "adhyayan-scribble",
                )
            }
        }
    }

    fun setScreenShareEnabled(enabled: Boolean) {
        _state.update { it.copy(isScreenShareEnabled = enabled) }
    }

    private var realtime: `in`.coinslive.live.realtime.EngagementRealtime? = null

    private fun startEngagement(room: Room) {
        val deviceId = deviceId()
        realtime = `in`.coinslive.live.realtime.EngagementRealtime(
            fetchToken = {
                api.getJson(
                    "/api/adhyayan/${android.net.Uri.encode(slug)}/ably-token",
                    auth.bearerToken(),
                    query = mapOf("deviceId" to deviceId),
                ).let { body ->
                    Json { ignoreUnknownKeys = true }.decodeFromString(
                        AblyTokenResponse.serializer(),
                        body.toString(),
                    ).tokenRequest
                }
            },
            channelName = "adhyayan:$slug:engagement",
            onUpdate = { viewModelScope.launch { refreshTools() } },
            onReaction = { name -> _state.update { it.copy(reactionLabel = name) } },
        ).also { runCatching { it.start() } }
        viewModelScope.launch {
            room.events.collect { event ->
                if (event is RoomEvent.DataReceived &&
                    event.topic == "adhyayan-scribble"
                ) {
                    rememberStroke(event.data.decodeToString())
                }
            }
        }
    }

    private fun rememberStroke(raw: String) {
        val points = Regex("""\{"x":([0-9.]+),"y":([0-9.]+)\}""")
            .findAll(raw)
            .map { it.groupValues[1].toFloat() to it.groupValues[2].toFloat() }
            .toList()
        if (points.isNotEmpty()) {
            _state.update { it.copy(strokes = it.strokes + listOf(points)) }
        }
    }

    private suspend fun refreshTools() {
        val bearer = auth.bearerToken()
        val encoded = android.net.Uri.encode(slug)
        val messages = runCatching {
            api.getJson("/api/adhyayan/$encoded/messages", bearer)
        }.getOrNull()
        val polls = runCatching { api.getJson("/api/adhyayan/$encoded/polls", bearer) }.getOrNull()
        val members = runCatching { api.getJson("/api/adhyayan/$encoded/members", bearer) }.getOrNull()
        val notes = runCatching { api.getJson("/api/adhyayan/$encoded/notes", bearer) }.getOrNull()
        val detail = runCatching {
            api.getJson("/api/adhyayan/$encoded", bearer)["session"]?.jsonObject
        }.getOrNull()
        val nextMessages = messages?.get("messages")?.let { node ->
            runCatching { node.jsonArray.map { it.jsonObject } }.getOrDefault(emptyList())
        }
        _state.update { current ->
            val incoming = nextMessages ?: current.messages
            val added = (incoming.size - current.messages.size).coerceAtLeast(0)
            current.copy(
                messages = incoming,
                chatEnabled = messages?.get("chatEnabled")?.jsonPrimitive?.contentOrNull?.toBoolean()
                    ?: detail?.get("chatEnabled")?.jsonPrimitive?.contentOrNull?.toBoolean()
                    ?: current.chatEnabled,
                reactionsEnabled = detail?.get("reactionsEnabled")?.jsonPrimitive?.contentOrNull?.toBoolean()
                    ?: current.reactionsEnabled,
                allowSpeak = detail?.get("allowSpeak")?.jsonPrimitive?.contentOrNull?.toBoolean()
                    ?: current.allowSpeak,
                polls = polls?.get("polls")?.let { node ->
                    runCatching { node.jsonArray.map { it.jsonObject } }.getOrDefault(emptyList())
                } ?: current.polls,
                members = members?.get("members")?.let { node ->
                    runCatching { node.jsonArray.map { it.jsonObject } }.getOrDefault(emptyList())
                } ?: current.members,
                notes = notes?.get("notes")?.jsonObject?.get("body")?.jsonPrimitive?.contentOrNull ?: current.notes,
                chatUnread = if (chatOpen || current.messages.isEmpty()) 0 else current.chatUnread + added,
            )
        }
    }

    private fun deviceId(): String {
        val prefs = getApplication<Application>().getSharedPreferences("coinslive", android.content.Context.MODE_PRIVATE)
        val existing = prefs.getString("ablyDeviceId", null)
        if (!existing.isNullOrBlank()) return existing
        val created = java.util.UUID.randomUUID().toString()
        prefs.edit().putString("ablyDeviceId", created).apply()
        return created
    }

    override fun onCleared() {
        realtime?.close()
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
