package `in`.coinslive.live.ui.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import `in`.coinslive.live.theme.CoinsLiveColors
import kotlinx.coroutines.launch

data class PendingChat(
    val id: String,
    val body: String,
    val failed: Boolean = false,
)

data class RoomChatLine(
    val id: String,
    val author: String,
    val body: String,
    val pending: Boolean = false,
    val failed: Boolean = false,
)

/**
 * Shared phone chat: history, optimistic rows, retry, and a composer that
 * stays above the keyboard. Scrolls only when the reader is already at the bottom.
 */
@Composable
fun RoomChatColumn(
    lines: List<RoomChatLine>,
    enabled: Boolean,
    placeholder: String,
    onSend: (String, (Boolean) -> Unit) -> Unit,
    onRetry: (String) -> Unit,
    modifier: Modifier = Modifier,
    disabledLabel: String = "Chat is off",
    showComposer: Boolean = true,
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var stickToBottom by remember { mutableStateOf(true) }
    var unseen by remember { mutableIntStateOf(0) }
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            lines.isEmpty() || lastVisible >= lines.lastIndex
        }
    }
    LaunchedEffect(atBottom) {
        if (atBottom) {
            stickToBottom = true
            unseen = 0
        }
    }
    LaunchedEffect(lines.size) {
        if (lines.isEmpty()) return@LaunchedEffect
        if (stickToBottom || atBottom) {
            listState.animateScrollToItem(lines.lastIndex)
            unseen = 0
        } else {
            unseen += 1
        }
    }
    Column(modifier.imePadding()) {
        LazyColumn(Modifier.weight(1f), state = listState) {
            if (lines.isEmpty()) {
                item {
                    Text(
                        if (enabled) "No messages yet." else disabledLabel,
                        color = CoinsLiveColors.OnLightMuted,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            }
            items(lines, key = { it.id }) { line ->
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text(line.author, color = CoinsLiveColors.OnLightMuted)
                    Text(line.body, color = CoinsLiveColors.OnLightPrimary)
                    if (line.pending && !line.failed) {
                        Text("Sending...", color = CoinsLiveColors.OnLightMuted)
                    }
                    if (line.failed) {
                        TextButton(onClick = { onRetry(line.id) }) { Text("Retry") }
                    }
                }
            }
        }
        if (unseen > 0) {
            TextButton(onClick = {
                stickToBottom = true
                unseen = 0
                scope.launch {
                    if (lines.isNotEmpty()) listState.animateScrollToItem(lines.lastIndex)
                }
            }) { Text("New messages") }
        }
        if (!enabled) {
            Text(disabledLabel, modifier = Modifier.padding(8.dp))
        } else if (showComposer) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 500) draft = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(placeholder) },
                    singleLine = true,
                )
                Button(
                    onClick = {
                        val text = draft
                        sending = true
                        onSend(text) { ok ->
                            sending = false
                            if (ok) draft = ""
                        }
                    },
                    enabled = draft.isNotBlank() && !sending,
                ) { Text("Send") }
            }
        }
    }
}
