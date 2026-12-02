package `in`.coinslive.live.ui.update

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import `in`.coinslive.live.BuildConfig
import `in`.coinslive.live.CoinsLiveApp
import `in`.coinslive.live.theme.CoinsLiveColors
import `in`.coinslive.live.theme.CoinsLiveFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val PLAY_PACKAGE = "in.coinslive.live"

private sealed class UpdateCheck {
    data object Checking : UpdateCheck()
    data object Current : UpdateCheck()
    data class Required(val minVersion: String) : UpdateCheck()
}

/**
 * Blocks the whole app when the installed build is older than
 * `GET /api/mobile/config` → `minAppVersion`. No dismiss, no back out.
 * Internal and Closed testers use the same Play listing, so Update opens Store.
 */
@Composable
fun ForceUpdateGate(content: @Composable () -> Unit) {
    var check by remember { mutableStateOf<UpdateCheck>(UpdateCheck.Checking) }
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            check = withContext(Dispatchers.IO) { readUpdateCheck() }
        }
    }

    when (val state = check) {
        UpdateCheck.Checking -> {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(CoinsLiveColors.Canvas),
                contentAlignment = Alignment.Center,
            ) {
                Text("Checking for updates…", color = CoinsLiveColors.OnLightMuted)
            }
        }

        UpdateCheck.Current -> content()

        is UpdateCheck.Required -> {
            BackHandler(enabled = true) { /* stay on this screen */ }
            ForceUpdateScreen(minVersion = state.minVersion)
        }
    }
}

@Composable
private fun ForceUpdateScreen(minVersion: String) {
    val context = LocalContext.current
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = true,
            ),
            title = {
                Text(
                    "Update required",
                    fontWeight = FontWeight.SemiBold,
                    color = CoinsLiveColors.OnLightPrimary,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "This CoinsLive build is out of date. Install the latest version to keep hosting and joining live rooms.",
                        color = CoinsLiveColors.OnLightPrimary,
                        fontSize = 15.sp,
                    )
                    Text(
                        "Installed ${BuildConfig.VERSION_NAME}. Required $minVersion or newer.",
                        color = CoinsLiveColors.OnLightMuted,
                        fontSize = 13.sp,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { openPlayStore(context) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CoinsLiveColors.Brand,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("Update now", fontWeight = FontWeight.SemiBold)
                }
            },
            containerColor = Color.White,
        )
    }
}

private suspend fun readUpdateCheck(): UpdateCheck = try {
    val min = CoinsLiveApp.instance.api.fetchMobileConfig().minAppVersion
    if (min != null && CoinsLiveFormat.isVersionOlder(BuildConfig.VERSION_NAME, min)) {
        UpdateCheck.Required(min)
    } else {
        UpdateCheck.Current
    }
} catch (_: Exception) {
    // Do not lock people out when config is unreachable.
    UpdateCheck.Current
}

private fun openPlayStore(context: android.content.Context) {
    val market = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("market://details?id=$PLAY_PACKAGE"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val web = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("https://play.google.com/store/apps/details?id=$PLAY_PACKAGE"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(market) }
        .recoverCatching { context.startActivity(web) }
}
