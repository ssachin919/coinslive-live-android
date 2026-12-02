package `in`.coinslive.live.ui.adhyayan

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import `in`.coinslive.live.ui.room.RoomChatColumn
import `in`.coinslive.live.ui.room.RoomChatLine
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private enum class AdhyayanTool { Chat, Polls, People, Notes, Scribble, Settings }

@Composable
fun AdhyayanToolsSheet(state: AdhyayanRoomState, viewModel: AdhyayanRoomViewModel) {
    var tab by remember { mutableStateOf(AdhyayanTool.Chat) }
    Column(Modifier.fillMaxWidth().height(520.dp).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AdhyayanTool.entries.forEach { item ->
                FilterChip(selected = tab == item, onClick = { tab = item }, label = { Text(item.name) })
            }
        }
        when (tab) {
            AdhyayanTool.Chat -> ChatTab(state, viewModel, Modifier.weight(1f))
            AdhyayanTool.Polls -> PollTab(state, viewModel, Modifier.weight(1f))
            AdhyayanTool.People -> PeopleTab(state, viewModel, Modifier.weight(1f))
            AdhyayanTool.Notes -> NotesTab(state, viewModel, Modifier.weight(1f))
            AdhyayanTool.Scribble -> ScribbleTab(state, viewModel, Modifier.weight(1f))
            AdhyayanTool.Settings -> SettingsTab(state, viewModel)
        }
    }
}

@Composable
private fun ChatTab(state: AdhyayanRoomState, viewModel: AdhyayanRoomViewModel, modifier: Modifier) {
    val lines = state.messages.map { message ->
        RoomChatLine(
            id = message.str("id") ?: message.hashCode().toString(),
            author = message.str("authorName") ?: "Member",
            body = message.str("body").orEmpty(),
        )
    } + state.pending.map { pending ->
        RoomChatLine(
            id = pending.id,
            author = "You",
            body = pending.body,
            pending = true,
            failed = pending.failed,
        )
    }
    RoomChatColumn(
        lines = lines,
        enabled = state.chatEnabled,
        placeholder = "Message everyone",
        onSend = viewModel::sendChat,
        onRetry = viewModel::retryChat,
        modifier = modifier,
    )
}

@Composable
private fun PollTab(state: AdhyayanRoomState, viewModel: AdhyayanRoomViewModel, modifier: Modifier) {
    var question by remember { mutableStateOf("") }
    LazyColumn(modifier) {
        items(state.polls, key = { it.str("id") ?: it.hashCode().toString() }) { poll ->
            Text(poll.str("question") ?: "Poll")
            poll["choices"]?.jsonArray?.forEach { node ->
                val choice = node.jsonObject
                TextButton(onClick = {
                    val pollId = poll.str("id") ?: return@TextButton
                    val choiceId = choice.str("id") ?: return@TextButton
                    viewModel.vote(pollId, choiceId)
                }) { Text(choice.str("label") ?: "Choice") }
            }
            if (state.isHost) {
                TextButton(onClick = { poll.str("id")?.let(viewModel::activatePoll) }) { Text("Open voting") }
            }
        }
        if (state.isHost) {
            item {
                OutlinedTextField(question, { question = it }, placeholder = { Text("Yes or no question") })
                Button(onClick = {
                    viewModel.createYesNoPoll(question)
                    question = ""
                }, enabled = question.isNotBlank()) { Text("Ask") }
            }
        }
    }
}

@Composable
private fun PeopleTab(state: AdhyayanRoomState, viewModel: AdhyayanRoomViewModel, modifier: Modifier) {
    LazyColumn(modifier) {
        items(state.members, key = { it.str("id") ?: it.hashCode().toString() }) { member ->
            val name = member.str("displayName") ?: "Member"
            val status = member.str("joinStatus") ?: ""
            Text("$name ($status)")
            if (state.isHost && status == "pending") {
                TextButton(onClick = { member.str("id")?.let(viewModel::admit) }) { Text("Admit") }
            }
        }
        item {
            TextButton(onClick = viewModel::toggleHand) {
                Text(if (state.handRaised) "Lower hand" else "Raise hand")
            }
        }
    }
}

@Composable
private fun NotesTab(state: AdhyayanRoomState, viewModel: AdhyayanRoomViewModel, modifier: Modifier) {
    var body by remember(state.notes) { mutableStateOf(state.notes) }
    Column(modifier) {
        OutlinedTextField(body, { body = it }, modifier = Modifier.fillMaxWidth().weight(1f))
        Button(onClick = { viewModel.saveNotes(body) }) { Text("Save notes") }
    }
}

@Composable
private fun ScribbleTab(state: AdhyayanRoomState, viewModel: AdhyayanRoomViewModel, modifier: Modifier) {
    var width by remember { mutableStateOf(1f) }
    var height by remember { mutableStateOf(1f) }
    val current = remember { mutableStateListOf<Offset>() }
    Canvas(
        modifier
            .fillMaxSize()
            .onSizeChanged {
                width = it.width.toFloat().coerceAtLeast(1f)
                height = it.height.toFloat().coerceAtLeast(1f)
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { current.clear(); current.add(it) },
                    onDrag = { change, _ -> current.add(change.position) },
                    onDragEnd = {
                        viewModel.publishStroke(current.map { it.x / width to it.y / height })
                        current.clear()
                    },
                )
            },
    ) {
        val all = state.strokes + listOf(current.map { it.x / width to it.y / height })
        all.forEach { stroke ->
            stroke.zipWithNext { a, b ->
                drawLine(
                    Color(0xFF1E88E5),
                    Offset(a.first * size.width, a.second * size.height),
                    Offset(b.first * size.width, b.second * size.height),
                    strokeWidth = 4f,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

@Composable
private fun SettingsTab(state: AdhyayanRoomState, viewModel: AdhyayanRoomViewModel) {
    if (!state.isHost) {
        Text("Only the host can change room settings.")
        return
    }
    SettingRow("Chat on", state.chatEnabled) { viewModel.patchSetting("chatEnabled", it) }
    SettingRow("Reactions", state.reactionsEnabled) { viewModel.patchSetting("reactionsEnabled", it) }
    SettingRow("Learners can use mic", state.allowSpeak) { viewModel.patchSetting("allowSpeak", it) }
    Button(onClick = viewModel::startCloudRecording) { Text("Cloud record 15 min") }
}

@Composable
private fun SettingRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
