package `in`.coinslive.live.ui.room

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat

/** Opens a non-join page in Chrome. Those URLs are not App Links, so they stay in the browser. */
fun openOnWeb(context: Context, url: String) {
    val uri = Uri.parse(url)
    val tabs = CustomTabsIntent.Builder().setShowTitle(true).build()
    tabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { tabs.launchUrl(context, uri) }.onFailure {
        ContextCompat.startActivity(
            context,
            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            null,
        )
    }
}
