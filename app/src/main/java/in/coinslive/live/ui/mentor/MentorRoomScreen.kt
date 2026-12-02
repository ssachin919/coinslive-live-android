package `in`.coinslive.live.ui.mentor

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import `in`.coinslive.live.CoinsLiveApp
import `in`.coinslive.live.api.LiveJoinRequest
import `in`.coinslive.live.api.LiveRoomKind
import `in`.coinslive.live.theme.CoinsLiveColors
import `in`.coinslive.live.ui.navigation.Routes
import `in`.coinslive.live.ui.room.LiveKitRoomFactory
import `in`.coinslive.live.ui.room.MediaControlBar
import `in`.coinslive.live.ui.room.ParticipantGrid
import `in`.coinslive.live.ui.room.PipController
import `in`.coinslive.live.ui.room.RememberPipMeeting
import `in`.coinslive.live.ui.room.RoomChatColumn
import `in`.coinslive.live.ui.room.RoomChatLine
import `in`.coinslive.live.ui.room.rememberEnterPip
import `in`.coinslive.live.ui.room.rememberScreenShareToggle
import `in`.coinslive.live.util.rememberMediaPermissionState
import io.livekit.android.compose.local.RoomScope
import io.livekit.android.compose.state.rememberTracks
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.room.track.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject

data class MentorChatLine(
    val id: String,
    val sender: String,
    val body: String,
    val pending: Boolean = false,
    val failed: Boolean = false,
)

data class MentorRoomState(
    val connectionState: String = "Idle",
    val errorMessage: String? = null,
    val role: String = "learner",
    val isMicEnabled: Boolean = false,
    val isCameraEnabled: Boolean = false,
    val isScreenShareEnabled: Boolean = false,
    val chatDisabled: Boolean = false,
    val allowCamera: Boolean = false,
    val allowMicrophone: Boolean = false,
    val allowScreenShare: Boolean = false,
    val messages: List<MentorChatLine> = emptyList(),
    val participants: List<JsonObject> = emptyList(),
    val unread: Int = 0,
    val room: Room? = null,
    val isConnected: Boolean = false,
) {
    val isMentor: Boolean get() = role == "mentor"
    val canPublish: Boolean get() = isMentor || allowMicrophone || allowCamera
}

class MentorRoomViewModel(
    application: android.app.Application,
    savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    private val app = CoinsLiveApp.instance
    val slug: String = savedStateHandle.get<String>(Routes.ARG_SLUG).orEmpty()
    private val _state = MutableStateFlow(MentorRoomState())
    val state: StateFlow<MentorRoomState> = _state.asStateFlow()
    private var started = false
    private var owned: Room? = null
    private var chatOpen = false

    fun start(enableMic: Boolean, enableCamera: Boolean) {
        if (started) return
        started = true
        viewModelScope.launch {
            try {
                val bearer = app.auth.bearerToken()
                runCatching {
                    app.api.postJson(
                        "/api/mentor-sessions/${android.net.Uri.encode(slug)}/start",
                        app.api.jsonObject { },
                        bearer,
                    )
                }
                val token = app.api.fetchLiveToken(
                    LiveJoinRequest(LiveRoomKind.MENTOR, slug),
                    bearer,
                )
                val url = token.url ?: error(token.error ?: "Could not join")
                val jwt = token.token ?: error(token.error ?: "Could not join")
                val flags = token.permissions
                _state.update {
                    it.copy(
                        role = token.role,
                        allowCamera = flags?.allowCamera == true || token.role == "mentor",
                        allowMicrophone = flags?.allowMicrophone == true || token.role == "mentor",
                        allowScreenShare = flags?.allowScreenShare == true || token.role == "mentor",
                        chatDisabled = flags?.chatDisabled == true,
                    )
                }
                val room = LiveKitRoomFactory.create(getApplication())
                owned = room
                room.connect(url, jwt)
                _state.update { it.copy(room = room, isConnected = true, connectionState = "Connected") }
                if (_state.value.allowMicrophone && enableMic) {
                    runCatching { room.localParticipant.setMicrophoneEnabled(true) }
                    _state.update { it.copy(isMicEnabled = true) }
                }
                if (_state.value.allowCamera && enableCamera) {
                    runCatching { room.localParticipant.setCameraEnabled(true) }
                    _state.update { it.copy(isCameraEnabled = true) }
                }
                listen(room)
                refreshPeople()
            } catch (e: Exception) {
                _state.update { it.copy(connectionState = "Failed", errorMessage = e.message) }
            }
        }
    }

    private fun listen(room: Room) {
        viewModelScope.launch {
            room.events.collect { event ->
                if (event is RoomEvent.DataReceived &&
                    (event.topic == null || event.topic == "mentor-session-chat")
                ) {
                    val raw = event.data.decodeToString()
                    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return@collect
                    if (json.optString("type") != "chat") return@collect
                    val line = MentorChatLine(
                        id = json.optLong("at").toString(),
                        sender = json.optString("sender", "Participant"),
                        body = json.optString("body"),
                    )
                    if (line.body.isBlank()) return@collect
                    _state.update {
                        it.copy(
                            messages = it.messages + line,
                            unread = if (chatOpen) 0 else it.unread + 1,
                        )
                    }
                }
            }
        }
    }

    fun sendChat(body: String, name: String, onDone: (Boolean) -> Unit = {}) {
        val room = owned ?: run {
            onDone(false)
            return
        }
        val text = body.trim().take(500)
        if (text.isEmpty() || _state.value.chatDisabled) {
            onDone(false)
            return
        }
        val at = System.currentTimeMillis()
        val id = "$at-local"
        val payload = JSONObject()
            .put("type", "chat")
            .put("body", text)
            .put("sender", name.ifBlank { "You" })
            .put("at", at)
            .toString()
        _state.update {
            it.copy(
                messages = it.messages + MentorChatLine(
                    id,
                    name.ifBlank { "You" },
                    text,
                    pending = true,
                ),
            )
        }
        viewModelScope.launch {
            try {
                room.localParticipant.publishData(
                    payload.toByteArray(),
                    DataPublishReliability.RELIABLE,
                    "mentor-session-chat",
                )
                _state.update { state ->
                    state.copy(
                        messages = state.messages.map { line ->
                            if (line.id == id) line.copy(pending = false) else line
                        },
                    )
                }
                onDone(true)
            } catch (error: Exception) {
                _state.update { state ->
                    state.copy(
                        messages = state.messages.map { line ->
                            if (line.id == id) line.copy(pending = false, failed = true) else line
                        },
                        errorMessage = error.message,
                    )
                }
                onDone(false)
            }
        }
    }

    fun retryChat(id: String) {
        val line = _state.value.messages.find { it.id == id && it.failed } ?: return
        _state.update { it.copy(messages = it.messages.filter { row -> row.id != id }) }
        sendChat(line.body, line.sender)
    }

    fun markChat(open: Boolean) {
        chatOpen = open
        if (open) _state.update { it.copy(unread = 0) }
    }

    fun setShare(enabled: Boolean) {
        _state.update { it.copy(isScreenShareEnabled = enabled) }
    }

    suspend fun toggleMic(room: Room) {
        if (!_state.value.allowMicrophone && !_state.value.isMentor) return
        val next = !_state.value.isMicEnabled
        room.localParticipant.setMicrophoneEnabled(next)
        _state.update { it.copy(isMicEnabled = next) }
    }

    suspend fun toggleCamera(room: Room) {
        if (!_state.value.allowCamera && !_state.value.isMentor) return
        val next = !_state.value.isCameraEnabled
        room.localParticipant.setCameraEnabled(next)
        _state.update { it.copy(isCameraEnabled = next) }
    }

    fun setPermission(userId: String, key: String, value: Boolean) {
        viewModelScope.launch {
            runCatching {
                app.api.postJson(
                    "/api/mentor-sessions/${android.net.Uri.encode(slug)}/permissions",
                    app.api.jsonObject {
                        put("userId", userId)
                        put(key, value)
                    },
                    app.auth.bearerToken(),
                )
                refreshPeople()
            }.onFailure { error ->
                _state.update { it.copy(errorMessage = error.message) }
            }
        }
    }

    fun remove(userId: String) {
        viewModelScope.launch {
            runCatching {
                app.api.postJson(
                    "/api/mentor-sessions/${android.net.Uri.encode(slug)}/remove",
                    app.api.jsonObject { put("userId", userId) },
                    app.auth.bearerToken(),
                )
                refreshPeople()
            }
        }
    }

    suspend fun end() {
        app.api.postJson(
            "/api/mentor-sessions/${android.net.Uri.encode(slug)}/end",
            app.api.jsonObject { },
            app.auth.bearerToken(),
        )
    }

    suspend fun leave() {
        runCatching {
            app.api.postJson(
                "/api/mentor-sessions/${android.net.Uri.encode(slug)}/leave",
                app.api.jsonObject { },
                app.auth.bearerToken(),
            )
        }
        owned?.disconnect()
    }

    private suspend fun refreshPeople() {
        if (!_state.value.isMentor) return
        val body = runCatching {
            app.api.getJson(
                "/api/mentor-sessions/${android.net.Uri.encode(slug)}/participants",
                app.auth.bearerToken(),
            )
        }.getOrNull() ?: return
        val people = body["participants"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        _state.update { it.copy(participants = people) }
    }

    override fun onCleared() {
        owned?.let { runCatching { it.disconnect(); it.release() } }
        super.onCleared()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MentorRoomScreen(onExit: () -> Unit, viewModel: MentorRoomViewModel = viewModel()) {
    val state by viewModel.state.collectAsState()
    val permissions = rememberMediaPermissionState()
    val scope = rememberCoroutineScope()
    val enterPip = rememberEnterPip()
    val inPip by PipController.inPip.collectAsState()
    var showChat by remember { mutableStateOf(false) }
    LaunchedEffect(permissions.resolved) {
        if (!permissions.resolved) return@LaunchedEffect
        viewModel.start(permissions.micGranted, permissions.cameraGranted)
    }
    RememberPipMeeting(active = state.isConnected, title = viewModel.slug)
    BackHandler {
        if (state.isConnected && enterPip()) return@BackHandler
        scope.launch { viewModel.leave(); onExit() }
    }
    val room = state.room
    if (room == null) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(state.errorMessage ?: state.connectionState)
            TextButton(onClick = onExit) { Text("Leave") }
        }
        return
    }
    val toggleShare = rememberScreenShareToggle(room, viewModel::setShare) { message ->
        scope.launch { /* surfaced via state if needed */ }
    }
    RoomScope(passedRoom = room, connect = false, disconnectOnDispose = false, audio = false, video = false) {
        val tracks by rememberTracks(sources = listOf(Track.Source.CAMERA, Track.Source.SCREEN_SHARE))
        Scaffold(
            containerColor = Color.Black,
            topBar = {
                TopAppBar(
                    title = { Text(viewModel.slug, color = Color.White) },
                    actions = {
                        TextButton(onClick = {
                            viewModel.markChat(true)
                            showChat = true
                        }) { Text("Chat${if (state.unread > 0) " (${state.unread})" else ""}", color = Color.White) }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = CoinsLiveColors.Navy),
                )
            },
            bottomBar = {
                MediaControlBar(
                    isMicEnabled = state.isMicEnabled,
                    isCameraEnabled = state.isCameraEnabled,
                    isScreenShareEnabled = state.isScreenShareEnabled,
                    canScreenShare = state.allowScreenShare || state.isMentor,
                    showMediaToggles = state.canPublish,
                    showEnd = state.isMentor,
                    showMinimise = true,
                    onToggleMic = { scope.launch { viewModel.toggleMic(room) } },
                    onToggleCamera = { scope.launch { viewModel.toggleCamera(room) } },
                    onToggleScreenShare = toggleShare,
                    onMinimise = { enterPip() },
                    onEnd = { scope.launch { viewModel.end(); onExit() } },
                    onLeave = { scope.launch { viewModel.leave(); onExit() } },
                )
            },
        ) { padding ->
            ParticipantGrid(
                cameraTracks = tracks.filter { it.source == Track.Source.CAMERA },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        }
    }
    if (showChat) {
        ModalBottomSheet(onDismissRequest = {
            showChat = false
            viewModel.markChat(false)
        }) {
            MentorChatSheet(state, viewModel)
        }
    }
}

@Composable
private fun MentorChatSheet(state: MentorRoomState, viewModel: MentorRoomViewModel) {
    Column(Modifier.fillMaxWidth().height(480.dp).padding(12.dp)) {
        RoomChatColumn(
            lines = state.messages.map { line ->
                RoomChatLine(line.id, line.sender, line.body, line.pending, line.failed)
            },
            enabled = !state.chatDisabled,
            placeholder = "Message",
            onSend = { text, done -> viewModel.sendChat(text, "You", done) },
            onRetry = viewModel::retryChat,
            modifier = Modifier.weight(1f),
        )
        if (state.isMentor) {
            LazyColumn(Modifier.height(160.dp)) {
                items(state.participants, key = { it.str("userId") ?: it.hashCode().toString() }) { person ->
                    val userId = person.str("userId") ?: return@items
                    Text(person.str("name") ?: userId)
                    Row {
                        Text("Mic")
                        Switch(
                            checked = person.bool("allowMicrophone"),
                            onCheckedChange = { viewModel.setPermission(userId, "allowMicrophone", it) },
                        )
                        Text("Cam")
                        Switch(
                            checked = person.bool("allowCamera"),
                            onCheckedChange = { viewModel.setPermission(userId, "allowCamera", it) },
                        )
                    }
                    TextButton(onClick = { viewModel.remove(userId) }) { Text("Remove") }
                }
            }
        }
    }
}

private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
private fun JsonObject.bool(key: String): Boolean = this[key]?.jsonPrimitive?.contentOrNull == "true"
