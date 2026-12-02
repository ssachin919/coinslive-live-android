package `in`.coinslive.live.ui.room

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import io.livekit.android.room.Room
import io.livekit.android.room.track.screencapture.ScreenCaptureParams
import kotlinx.coroutines.launch

/**
 * Asks for MediaProjection consent, then publishes a SCREEN_SHARE track
 * into the LiveKit room the website is already in.
 */
@Composable
fun rememberScreenShareToggle(
    room: Room?,
    onSharingChanged: (Boolean) -> Unit,
    onError: (String) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val current = room ?: return@rememberLauncherForActivityResult
        scope.launch {
            try {
                if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                    current.localParticipant.setScreenShareEnabled(
                        true,
                        ScreenCaptureParams(result.data!!),
                    )
                    onSharingChanged(true)
                }
            } catch (error: Exception) {
                onSharingChanged(false)
                onError(error.message ?: "Screen share failed")
            }
        }
    }
    return toggle@{
        val current = room ?: return@toggle
        scope.launch {
            val sharing = current.localParticipant.isScreenShareEnabled
            if (sharing) {
                runCatching { current.localParticipant.setScreenShareEnabled(false) }
                onSharingChanged(false)
            } else {
                val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                launcher.launch(manager.createScreenCaptureIntent())
            }
        }
    }
}
