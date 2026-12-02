package `in`.coinslive.live

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import `in`.coinslive.live.deeplink.DeepLink
import `in`.coinslive.live.deeplink.DeepLinkInbox
import `in`.coinslive.live.deeplink.DeepLinkOutcome
import `in`.coinslive.live.theme.CoinsLiveTheme
import `in`.coinslive.live.ui.navigation.AppNav
import `in`.coinslive.live.ui.room.PipController
import `in`.coinslive.live.ui.update.ForceUpdateGate

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Room screens re-check permissions before publishing local media.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (savedInstanceState == null) {
            ingestDeepLink(intent, finishIfHandedToBrowser = true)
        }
        requestMediaPermissions()

        val auth = CoinsLiveApp.instance.auth
        setContent {
            CoinsLiveTheme {
                ForceUpdateGate {
                    AppNav(auth)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        ingestDeepLink(intent, finishIfHandedToBrowser = false)
    }

    private fun ingestDeepLink(intent: Intent?, finishIfHandedToBrowser: Boolean) {
        when (val outcome = DeepLink.resolve(intent)) {
            is DeepLinkOutcome.Join -> {
                outcome.request.accessToken?.let { token ->
                    CoinsLiveApp.instance.accessStore.save(token, outcome.request.slug)
                }
                DeepLinkInbox.offer(outcome.request)
            }
            is DeepLinkOutcome.Browser -> {
                openInBrowser(outcome.uri)
                if (finishIfHandedToBrowser && isTaskRoot) finish()
            }
            DeepLinkOutcome.Ignore -> Unit
        }
    }

    private fun openInBrowser(uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        val handlers = packageManager.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY)
        val external = handlers.firstOrNull { it.activityInfo.packageName != packageName } ?: return
        view.setPackage(external.activityInfo.packageName)
        startActivity(view)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Pre-Android 12: enter PiP when the user presses Home during a live meeting.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            PipController.enterPip(this)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        onPipModeChanged(isInPictureInPictureMode, resyncAutoEnter = true)
    }

    @Deprecated("Deprecated in Java")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        // Still called on some OEM builds alongside the Configuration overload.
        onPipModeChanged(isInPictureInPictureMode)
    }

    private fun onPipModeChanged(inPip: Boolean, resyncAutoEnter: Boolean = false) {
        PipController.setInPip(inPip)
        if (resyncAutoEnter && !inPip) {
            PipController.syncAutoEnter(this)
        }
    }

    private fun requestMediaPermissions() {
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
            ),
        )
    }
}
