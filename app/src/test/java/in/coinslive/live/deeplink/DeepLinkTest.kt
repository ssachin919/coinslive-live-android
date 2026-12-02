package `in`.coinslive.live.deeplink

import `in`.coinslive.live.api.LiveRoomKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeepLinkTest {
    @Test
    fun workshopLiveLinkIsAttendeeWithAccessToken() {
        val outcome = DeepLink.resolve(
            scheme = "https",
            host = "www.coinslive.in",
            pathSegments = listOf("workshop", "moneywise", "live"),
            query = mapOf("t" to "tok"),
        )
        val join = outcome as DeepLinkOutcome.Join
        assertEquals(LiveRoomKind.WEBINAR, join.request.kind)
        assertEquals("moneywise", join.request.slug)
        assertFalse(join.request.asHost)
        assertEquals("tok", join.request.accessToken)
    }

    @Test
    fun hostQueryIsTheOnlyHostEntry() {
        val outcome = DeepLink.resolve(
            scheme = "https",
            host = "www.coinslive.in",
            pathSegments = listOf("workshop", "moneywise", "live"),
            query = mapOf("host" to "1"),
        )
        val join = outcome as DeepLinkOutcome.Join
        assertTrue(join.request.asHost)
        assertNull(join.request.accessToken)
    }

    @Test
    fun registrationAndHomeDoNotJoin() {
        assertEquals(
            DeepLinkOutcome.Ignore,
            DeepLink.resolve(
                scheme = "https",
                host = "www.coinslive.in",
                pathSegments = emptyList(),
                query = emptyMap(),
            ),
        )
        assertEquals(
            DeepLinkOutcome.Ignore,
            DeepLink.resolve(
                scheme = "https",
                host = "www.coinslive.in",
                pathSegments = listOf("workshop", "moneywise"),
                query = emptyMap(),
            ),
        )
        assertEquals(
            DeepLinkOutcome.Ignore,
            DeepLink.resolve(
                scheme = "https",
                host = "www.coinslive.in",
                pathSegments = listOf("adhyayan"),
                query = emptyMap(),
            ),
        )
    }

    @Test
    fun adhyayanLiveAndCallBooking() {
        val adhyayan = DeepLink.resolve(
            scheme = "coinslive",
            host = "adhyayan",
            pathSegments = listOf("adhyayan", "study-night", "live"),
            query = emptyMap(),
        ) as DeepLinkOutcome.Join
        assertEquals(LiveRoomKind.ADHYAYAN, adhyayan.request.kind)
        assertFalse(adhyayan.request.asHost)

        assertEquals(
            DeepLinkOutcome.Ignore,
            DeepLink.resolve(
                scheme = "https",
                host = "www.coinslive.in",
                pathSegments = listOf("calls", "bookings", "abc"),
                query = emptyMap(),
            ),
        )
        val call = DeepLink.resolve(
            scheme = "https",
            host = "www.coinslive.in",
            pathSegments = listOf("calls", "room-1"),
            query = emptyMap(),
        ) as DeepLinkOutcome.Join
        assertEquals(LiveRoomKind.CALL, call.request.kind)
    }

    @Test
    fun mentorRequiresLiveSegment() {
        assertEquals(
            DeepLinkOutcome.Ignore,
            DeepLink.resolve(
                scheme = "https",
                host = "www.coinslive.in",
                pathSegments = listOf("sessions", "intro"),
                query = emptyMap(),
            ),
        )
        val live = DeepLink.resolve(
            scheme = "https",
            host = "www.coinslive.in",
            pathSegments = listOf("sessions", "intro", "live"),
            query = emptyMap(),
        ) as DeepLinkOutcome.Join
        assertEquals(LiveRoomKind.MENTOR, live.request.kind)
    }
}
