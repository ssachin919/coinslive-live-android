package `in`.coinslive.live.deeplink

import android.content.Intent
import android.net.Uri
import `in`.coinslive.live.api.LiveJoinRequest
import `in`.coinslive.live.api.LiveRoomKind
import `in`.coinslive.live.config.AppConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Only a live join URL opens the app.
 *
 * - `https://www.coinslive.in/workshop/{slug}/live`
 * - `https://www.coinslive.in/adhyayan/{slug}/live`
 * - `https://www.coinslive.in/sessions/{slug}/live`
 * - `https://www.coinslive.in/calls/{slug}` (not `/calls/bookings`)
 *
 * The same paths work on the `coinslive://` scheme. Home, registration,
 * setup, and results stay in the browser.
 */
object DeepLink {
    private val httpsHosts = setOf("www.coinslive.in")

    fun resolve(uri: Uri?): DeepLinkOutcome {
        uri ?: return DeepLinkOutcome.Ignore
        return resolve(
            scheme = uri.scheme,
            host = uri.host,
            pathSegments = buildList {
                if (uri.scheme.equals(AppConfig.DEEP_LINK_SCHEME, ignoreCase = true)) {
                    uri.host?.takeIf { it.isNotEmpty() }?.let(::add)
                }
                addAll(uri.pathSegments.filter { it.isNotEmpty() })
            },
            query = uri.queryParameterNames.associateWith { name -> uri.getQueryParameter(name).orEmpty() },
            browserUri = uri,
        )
    }

    fun resolve(intent: Intent?): DeepLinkOutcome = resolve(intent?.data)

    /**
     * Pure matcher so tests do not need Android [Uri].
     * [browserUri] is returned when the link must be handed back to a browser.
     */
    fun resolve(
        scheme: String?,
        host: String?,
        pathSegments: List<String>,
        query: Map<String, String>,
        browserUri: Uri? = null,
    ): DeepLinkOutcome {
        val normalizedScheme = scheme?.lowercase() ?: return DeepLinkOutcome.Ignore
        val segments = pathSegments.filter { it.isNotEmpty() }
        return when (normalizedScheme) {
            AppConfig.DEEP_LINK_SCHEME -> fromSegments(segments, query, browserUri)
            "https", "http" -> {
                val normalizedHost = host?.lowercase() ?: return DeepLinkOutcome.Ignore
                if (normalizedHost !in httpsHosts) return DeepLinkOutcome.Ignore
                fromSegments(segments, query, browserUri)
            }
            else -> DeepLinkOutcome.Ignore
        }
    }

    private fun fromSegments(
        segments: List<String>,
        query: Map<String, String>,
        browserUri: Uri?,
    ): DeepLinkOutcome {
        if (segments.isEmpty()) return DeepLinkOutcome.Ignore
        val head = segments[0].lowercase()
        if (head == "calls") {
            if (segments.size != 2) return browser(browserUri)
            val slug = segments[1]
            if (slug.equals("bookings", ignoreCase = true)) return browser(browserUri)
            return DeepLinkOutcome.Join(
                LiveJoinRequest(LiveRoomKind.CALL, slug, asHost = false),
            )
        }

        val kind = when (head) {
            "workshop", "webinars" -> LiveRoomKind.WEBINAR
            "adhyayan" -> LiveRoomKind.ADHYAYAN
            "sessions" -> LiveRoomKind.MENTOR
            else -> return DeepLinkOutcome.Ignore
        }
        // Exactly /{kind}/{slug}/live. Extra path segments (setup, results) stay out.
        if (segments.size != 3 || !segments[2].equals("live", ignoreCase = true)) {
            return if (browserUri != null && (head == "workshop" || head == "webinars" || head == "adhyayan" || head == "sessions")) {
                browser(browserUri)
            } else {
                DeepLinkOutcome.Ignore
            }
        }
        val slug = segments[1]
        if (slug.isBlank()) return DeepLinkOutcome.Ignore
        val asHost = kind == LiveRoomKind.WEBINAR && query["host"] == "1"
        val accessToken = query["t"]?.takeIf { it.isNotBlank() }
            ?: query["accessToken"]?.takeIf { it.isNotBlank() }
        return DeepLinkOutcome.Join(
            LiveJoinRequest(
                kind = kind,
                slug = slug,
                asHost = asHost && kind == LiveRoomKind.WEBINAR,
                accessToken = if (asHost) null else accessToken,
            ),
        )
    }

    private fun browser(uri: Uri?): DeepLinkOutcome =
        if (uri != null) DeepLinkOutcome.Browser(uri) else DeepLinkOutcome.Ignore
}

sealed class DeepLinkOutcome {
    data class Join(val request: LiveJoinRequest) : DeepLinkOutcome()
    data class Browser(val uri: Uri) : DeepLinkOutcome()
    data object Ignore : DeepLinkOutcome()
}

/** Holds a deep link until the user is signed in and navigation is ready. */
object DeepLinkInbox {
    private val _pending = MutableStateFlow<LiveJoinRequest?>(null)
    val pending: StateFlow<LiveJoinRequest?> = _pending

    fun offer(request: LiveJoinRequest?) {
        if (request != null) _pending.value = request
    }

    fun consume(request: LiveJoinRequest) {
        if (_pending.value == request) _pending.value = null
    }
}
