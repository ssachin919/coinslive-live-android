package `in`.coinslive.live.ui.call

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import `in`.coinslive.live.CoinsLiveApp
import `in`.coinslive.live.api.CoinsLiveApiException
import `in`.coinslive.live.api.LiveJoinRequest
import `in`.coinslive.live.api.LiveRoomKind
import `in`.coinslive.live.realtime.EngagementRealtime
import `in`.coinslive.live.theme.CoinsLiveColors
import `in`.coinslive.live.ui.navigation.Routes
import `in`.coinslive.live.ui.room.LiveKitRoomFactory
import `in`.coinslive.live.ui.room.MediaControlBar
import `in`.coinslive.live.ui.room.ParticipantGrid
import `in`.coinslive.live.ui.room.PendingChat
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
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.decodeFromString
import `in`.coinslive.live.api.AblyTokenResponse

class CallRoomViewModel(
    application: android.app.Application,
    savedStateHandle: SavedStateHandle,
) : AndroidViewModel(application) {
    private val app = CoinsLiveApp.instance
    val slug: String = savedStateHandle.get<String>(Routes.ARG_SLUG).orEmpty()
    private val _state = MutableStateFlow(CallRoomState())
    val state = _state.asStateFlow()
    private var started = false
    private var owned: Room? = null
    private var realtime: EngagementRealtime? = null

    fun start(enableMic: Boolean, enableCamera: Boolean) {
        if (started) return
        started = true
        viewModelScope.launch {
            try {
                val bearer = app.auth.bearerToken()
                runCatching {
                    app.api.postJson(
                        "/api/call-meetings/${android.net.Uri.encode(slug)}/start",
                        app.api.jsonObject { },
                        bearer,
                    )
                }
                val token = app.api.fetchLiveToken(LiveJoinRequest(LiveRoomKind.CALL, slug), bearer)
                if (token.token.isNullOrBlank() || token.url.isNullOrBlank()) {
                    throw CoinsLiveApiException(token.error ?: "Profile calls are not available.")
                }
                val room = LiveKitRoomFactory.create(getApplication())
                owned = room
                room.connect(token.url, token.token)
                _state.update {
                    it.copy(
                        room = room,
                        role = token.role,
                        isConnected = true,
                        connectionState = "Connected",
                    )
                }
                if (enableMic) runCatching { room.localParticipant.setMicrophoneEnabled(true) }
                if (enableCamera) runCatching { room.localParticipant.setCameraEnabled(true) }
                _state.update { it.copy(isMicEnabled = enableMic, isCameraEnabled = enableCamera) }
                listenScribble(room)
                startAbly()
                refresh()
            } catch (e: Exception) {
                val disabled = e is CoinsLiveApiException && (e.statusCode == 404 || e.statusCode == 410)
                _state.update {
                    it.copy(
                        connectionState = "Failed",
                        errorMessage = if (disabled) "Profile calls are turned off." else e.message,
                    )
                }
            }
        }
    }

    private fun startAbly() {
        realtime = EngagementRealtime(
            fetchToken = {
                val body = app.api.getJson(
                    "/api/call-meetings/${android.net.Uri.encode(slug)}/ably-token",
                    app.auth.bearerToken(),
                )
                Json { ignoreUnknownKeys = true }
                    .decodeFromString(AblyTokenResponse.serializer(), body.toString())
                    .tokenRequest
            },
            channelName = "call-meeting:$slug:engagement",
            onUpdate = { viewModelScope.launch { refresh() } },
        ).also { runCatching { it.start() } }
    }

    private fun listenScribble(room: Room) {
        viewModelScope.launch {
            room.events.collect { event ->
                if (event is RoomEvent.DataReceived && event.topic == "profile-call-scribble") {
                    val points = Regex("""\{"x":([0-9.]+),"y":([0-9.]+)\}""")
                        .findAll(event.data.decodeToString())
                        .map { it.groupValues[1].toFloat() to it.groupValues[2].toFloat() }
                        .toList()
                    if (points.isNotEmpty()) {
                        _state.update { it.copy(strokes = it.strokes + listOf(points)) }
                    }
                }
            }
        }
    }

    fun publishStroke(points: List<Pair<Float, Float>>) {
        val room = owned ?: return
        _state.update { it.copy(strokes = it.strokes + listOf(points)) }
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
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
                    "profile-call-scribble",
                )
            }
        }
    }

    private var chatOpen = false

    fun markChat(open: Boolean) {
        chatOpen = open
        if (open) _state.update { it.copy(chatUnread = 0) }
    }

    fun sendChat(body: String, onDone: (Boolean) -> Unit = {}) {
        val text = body.trim().take(500)
        if (text.isEmpty()) {
            onDone(false)
            return
        }
        val id = "pending-" + java.util.UUID.randomUUID()
        _state.update { it.copy(pending = it.pending + PendingChat(id, text)) }
        viewModelScope.launch {
            try {
                app.api.postJson(
                    "/api/call-meetings/${android.net.Uri.encode(slug)}/messages",
                    app.api.jsonObject { put("body", text) },
                    app.auth.bearerToken(),
                )
                _state.update { it.copy(pending = it.pending.filter { item -> item.id != id }) }
                refresh()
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

    fun saveNotes(body: String) {
        viewModelScope.launch {
            runCatching {
                app.api.postJson(
                    "/api/call-meetings/${android.net.Uri.encode(slug)}/notes",
                    app.api.jsonObject { put("body", body) },
                    app.auth.bearerToken(),
                )
            }
        }
    }

    fun setShare(enabled: Boolean) {
        _state.update { it.copy(isScreenShareEnabled = enabled) }
    }

    suspend fun toggleMic(room: Room) {
        val next = !_state.value.isMicEnabled
        room.localParticipant.setMicrophoneEnabled(next)
        _state.update { it.copy(isMicEnabled = next) }
    }

    suspend fun toggleCamera(room: Room) {
        val next = !_state.value.isCameraEnabled
        room.localParticipant.setCameraEnabled(next)
        _state.update { it.copy(isCameraEnabled = next) }
    }

    suspend fun end() {
        app.api.postJson(
            "/api/call-meetings/${android.net.Uri.encode(slug)}/end",
            app.api.jsonObject { },
            app.auth.bearerToken(),
        )
    }

    private suspend fun refresh() {
        val bearer = app.auth.bearerToken()
        val encoded = android.net.Uri.encode(slug)
        val messages = runCatching { app.api.getJson("/api/call-meetings/$encoded/messages", bearer) }.getOrNull()
        val notes = runCatching { app.api.getJson("/api/call-meetings/$encoded/notes", bearer) }.getOrNull()
        val people = runCatching { app.api.getJson("/api/call-meetings/$encoded/participants", bearer) }.getOrNull()
        val nextMessages = messages?.get("messages")?.jsonArray?.map { it.jsonObject }
        _state.update { current ->
            val incoming = nextMessages ?: current.messages
            val added = (incoming.size - current.messages.size).coerceAtLeast(0)
            current.copy(
                messages = incoming,
                notes = notes?.get("notes")?.jsonObject?.get("body")?.jsonPrimitive?.contentOrNull ?: current.notes,
                participants = people?.get("participants")?.jsonArray?.map { it.jsonObject } ?: current.participants,
                chatUnread = if (chatOpen || current.messages.isEmpty()) 0 else current.chatUnread + added,
            )
        }
    }

    override fun onCleared() {
        realtime?.close()
        owned?.let { runCatching { it.disconnect(); it.release() } }
        super.onCleared()
    }
}

data class CallRoomState(
    val connectionState: String = "Idle",
    val errorMessage: String? = null,
    val role: String = "guest",
    val isMicEnabled: Boolean = false,
    val isCameraEnabled: Boolean = false,
    val isScreenShareEnabled: Boolean = false,
    val isConnected: Boolean = false,
    val messages: List<JsonObject> = emptyList(),
    val pending: List<PendingChat> = emptyList(),
    val participants: List<JsonObject> = emptyList(),
    val notes: String = "",
    val strokes: List<List<Pair<Float, Float>>> = emptyList(),
    val chatUnread: Int = 0,
    val room: Room? = null,
) {
    val isHost: Boolean get() = role == "host"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallRoomScreen(onExit: () -> Unit, viewModel: CallRoomViewModel = viewModel()) {
    val state by viewModel.state.collectAsState()
    val permissions = rememberMediaPermissionState()
    val scope = rememberCoroutineScope()
    val enterPip = rememberEnterPip()
    var showTools by remember { mutableStateOf(false) }
    LaunchedEffect(permissions.resolved) {
        if (permissions.resolved) viewModel.start(permissions.micGranted, permissions.cameraGranted)
    }
    RememberPipMeeting(active = state.isConnected, title = viewModel.slug)
    val room = state.room
    BackHandler {
        if (room != null && enterPip()) return@BackHandler
        onExit()
    }
    if (room == null) {
        Column(Modifier.padding(24.dp)) {
            Text(state.errorMessage ?: state.connectionState)
            TextButton(onClick = onExit) { Text("Leave") }
        }
        return
    }
    val toggleShare = rememberScreenShareToggle(room, viewModel::setShare) {}
    RoomScope(passedRoom = room, connect = false, disconnectOnDispose = false, audio = false, video = false) {
        val tracks by rememberTracks(sources = listOf(Track.Source.CAMERA, Track.Source.SCREEN_SHARE))
        Scaffold(
            containerColor = Color.Black,
            topBar = {
                TopAppBar(
                    title = { Text("Call", color = Color.White) },
                    actions = {
                        TextButton(onClick = {
                            viewModel.markChat(true)
                            showTools = true
                        }) {
                            val badge = if (state.chatUnread > 0) " (${state.chatUnread})" else ""
                            Text("Room$badge", color = Color.White)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = CoinsLiveColors.Navy),
                )
            },
            bottomBar = {
                MediaControlBar(
                    isMicEnabled = state.isMicEnabled,
                    isCameraEnabled = state.isCameraEnabled,
                    isScreenShareEnabled = state.isScreenShareEnabled,
                    canScreenShare = true,
                    showEnd = state.isHost,
                    showMinimise = true,
                    onToggleMic = { scope.launch { viewModel.toggleMic(room) } },
                    onToggleCamera = { scope.launch { viewModel.toggleCamera(room) } },
                    onToggleScreenShare = toggleShare,
                    onMinimise = { enterPip() },
                    onEnd = { scope.launch { viewModel.end(); onExit() } },
                    onLeave = onExit,
                )
            },
        ) { padding ->
            ParticipantGrid(
                cameraTracks = tracks.filter { it.source == Track.Source.CAMERA },
                modifier = Modifier.fillMaxSize().padding(padding),
            )
        }
    }
    if (showTools) {
        ModalBottomSheet(onDismissRequest = {
            showTools = false
            viewModel.markChat(false)
        }) {
            CallTools(state, viewModel)
        }
    }
}

@Composable
private fun CallTools(state: CallRoomState, viewModel: CallRoomViewModel) {
    var tab by remember { mutableStateOf("Chat") }
    var notes by remember(state.notes) { mutableStateOf(state.notes) }
    Column(Modifier.fillMaxWidth().height(480.dp).padding(12.dp)) {
        Row {
            listOf("Chat", "People", "Notes", "Scribble").forEach { name ->
                FilterChip(selected = tab == name, onClick = { tab = name }, label = { Text(name) })
            }
        }
        when (tab) {
            "Chat" -> {
                val lines = state.messages.map { message ->
                    RoomChatLine(
                        id = message.str("id") ?: message.hashCode().toString(),
                        author = message.str("authorName") ?: "Member",
                        body = message.str("body").orEmpty(),
                    )
                } + state.pending.map { pending ->
                    RoomChatLine(pending.id, "You", pending.body, pending = true, failed = pending.failed)
                }
                RoomChatColumn(
                    lines = lines,
                    enabled = true,
                    placeholder = "Message",
                    onSend = viewModel::sendChat,
                    onRetry = viewModel::retryChat,
                    modifier = Modifier.weight(1f),
                )
            }
            "People" -> LazyColumn(Modifier.weight(1f)) {
                items(state.participants, key = { it.str("userId") ?: it.hashCode().toString() }) { person ->
                    Text(person.str("displayName") ?: person.str("name") ?: "Person")
                }
            }
            "Notes" -> {
                OutlinedTextField(notes, { notes = it }, Modifier.fillMaxWidth().weight(1f))
                Button(onClick = { viewModel.saveNotes(notes) }) { Text("Save") }
            }
            else -> CallScribble(state, viewModel, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CallScribble(state: CallRoomState, viewModel: CallRoomViewModel, modifier: Modifier) {
    val current = remember { mutableStateListOf<Offset>() }
    var width by remember { mutableStateOf(1f) }
    var height by remember { mutableStateOf(1f) }
    Canvas(
        modifier.fillMaxSize().pointerInput(Unit) {
            detectDragGestures(
                onDragStart = { current.clear(); current.add(it) },
                onDragEnd = {
                    viewModel.publishStroke(current.map { it.x / width to it.y / height })
                    current.clear()
                },
                onDrag = { change, _ -> current.add(change.position) },
            )
        },
    ) {
        width = size.width.coerceAtLeast(1f)
        height = size.height.coerceAtLeast(1f)
        (state.strokes + listOf(current.map { it.x / width to it.y / height })).forEach { stroke ->
            stroke.zipWithNext { a, b ->
                drawLine(
                    Color(0xFF1E88E5),
                    Offset(a.first * size.width, a.second * size.height),
                    Offset(b.first * size.width, b.second * size.height),
                    4f,
                    StrokeCap.Round,
                )
            }
        }
    }
}

private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
