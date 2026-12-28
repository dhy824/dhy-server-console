package cn.zzmllk.amadeus.web

import cn.zzmllk.amadeus.DISTILLATION_ROUTE
import cn.zzmllk.amadeus.REVIEW_ROUTE
import cn.zzmllk.amadeus.data.ProfileConsole
import cn.zzmllk.amadeus.data.ProfileConsolePage
import cn.zzmllk.amadeus.service.ConsoleRoute
import cn.zzmllk.amadeus.service.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsoleOriginTest {
    @Test
    fun previousPageDoesNotReuseAnEndpointWhileTheTunnelIsChanging() {
        val state = TunnelState(apiActive = true, apiLocalPort = 18317)
        val url = "http://127.0.0.1:18317/management.html"
        assertTrue(isCurrentConsoleRequest(ConsoleRoute.API, url, null, state))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.API, url, null, state.copy(connecting = true)))
    }

    @Test
    fun rejectionAnswersOnlyTheWaitingRequestAndDoesNotAuthorizeTheOtherProfile() {
        val state = TunnelState(requestId = "old", cpaActive = true, cpaProfileId = "B",
            profileConsole = ProfileConsole.CPA, activeServerId = "B", error = "changed")
        assertTrue(state.finishedProfileRequest("old", "A", ProfileConsole.CPA))
        assertFalse(state.finishedProfileRequest("new", "A", ProfileConsole.CPA))
        assertFalse(state.copy(connecting = true).finishedProfileRequest("old", "A", ProfileConsole.CPA))
        val ready = state.copy(error = null)
        assertFalse(ready.finishedProfileRequest("old", "A", ProfileConsole.CPA))
        assertFalse(ready.finishedProfileRequest("old", "B", ProfileConsole.SEARXNG))
        assertFalse(ready.copy(cpaActive = false).finishedProfileRequest("old", "B", ProfileConsole.CPA))
        assertTrue(ready.finishedProfileRequest("old", "B", ProfileConsole.CPA))
    }

    @Test
    fun retiredMissingOrMismatchedIntentsNeverFallBackToAnActiveConsole() {
        val prefix = "cn.zzmllk.amadeus."
        assertEquals(setOf("API", "ASTRBOT", "CPA", "SEARXNG", "SEARXNG_CONFIG").map { prefix + "START_" + it }.toSet(),
            ConsoleRoute.entries.map { it.action }.toSet())
        for (action in listOf(null, "", prefix + "START_ZAKO", prefix + "START_API ", prefix + "STOP_ALL")) {
            assertNull(ConsoleRoute.resolve(action, true, null, null))
            assertNull(ConsoleRoute.resolve(action, true, "A", "A"))
        }
        for (route in ConsoleRoute.entries) {
            assertNull(ConsoleRoute.resolve(route.action, false, null, null))
            assertNull(ConsoleRoute.resolve(route.action, true, "A", "B"))
            assertNull(ConsoleRoute.resolve(route.action, true, "", null))
            if (route.console == null) {
                assertEquals(route, ConsoleRoute.resolve(route.action, true, null, null))
                assertNull(ConsoleRoute.resolve(route.action, true, "A", "A"))
            } else {
                assertNull(ConsoleRoute.resolve(route.action, true, null, null))
                assertEquals(route, ConsoleRoute.resolve(route.action, true, "A", "A"))
            }
        }
    }

    @Test
    fun restoredApiAndAstrBotUrlsMustBelongToTheLiveServiceAndServer() {
        val state = TunnelState(apiActive = true, astrBotActive = true, apiLocalPort = 18317, astrBotLocalPort = 16185)
        val api = "http://127.0.0.1:18317/management.html"
        val bot = "http://127.0.0.1:16185"
        assertTrue(isCurrentConsoleRequest(ConsoleRoute.API, api, null, state))
        for (suffix in listOf("", REVIEW_ROUTE, DISTILLATION_ROUTE)) {
            assertTrue(isCurrentConsoleRequest(ConsoleRoute.ASTRBOT, bot + suffix, null, state))
        }
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.API, api, "other", state))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.API, api, null, state.copy(apiActive = false)))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.API, api, null, state.copy(apiLocalPort = 18318)))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.API, api + "?redirect=1", null, state))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.ASTRBOT, api, null, state))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.ASTRBOT, bot + "/", null, state))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.API, "http://127.0.0.1:11990/", null, state))
        assertFalse(isCurrentConsoleRequest(ConsoleRoute.API, api, null, TunnelState()))
    }

    @Test
    fun profileLinksRequireTheCurrentKindHostPortAndProfileIncludingLoopbackFallback() {
        for (page in ProfileConsolePage.entries) for (host in listOf("127.0.0.3", "127.0.0.1")) {
            val route = ConsoleRoute.forProfile(page.console)
            val state = TunnelState(activeServerId = "A", cpaProfileId = "A", cpaActive = true,
                cpaLocalHost = host, cpaLocalPort = 39127, profileConsole = page.console)
            val url = page.localUrl(host, 39127)
            assertTrue(isCurrentConsoleRequest(route, url, "A", state))
            assertFalse(isCurrentConsoleRequest(route, url, "B", state))
            assertFalse(isCurrentConsoleRequest(route, url, "A", state.copy(cpaLocalPort = 39128)))
            assertFalse(isCurrentConsoleRequest(route, url, "A", state.copy(cpaLocalHost = "127.0.0.4")))
            assertFalse(isCurrentConsoleRequest(route, url, "A", state.copy(cpaProfileId = "B")))
            assertFalse(isCurrentConsoleRequest(route, url, "A", state.copy(cpaActive = false)))
            for (other in ProfileConsole.entries.filter { it != page.console }) {
                assertFalse(isCurrentConsoleRequest(ConsoleRoute.forProfile(other), url, "A", state))
            }
        }
    }

    @Test
    fun sameOriginNavigationStaysOnTheSelectedServerAndPort() {
        val origin = "http://127.0.0.2:39127/management.html"

        assertTrue(isSameConsoleOrigin(origin, "http://127.0.0.2:39127/#/settings"))
        assertFalse(isSameConsoleOrigin(origin, "http://127.0.0.3:39127/#/settings"))
        assertFalse(isSameConsoleOrigin(origin, "http://127.0.0.2:39128/#/settings"))
        assertFalse(isSameConsoleOrigin(origin, "http://127.0.0.1:39127/"))
        assertFalse(isSameConsoleOrigin(origin, "https://127.0.0.2:39127/"))
    }

    @Test
    fun searchResultLinksAreLimitedToHttpWebsites() {
        assertTrue(isExternalSearchResultUrl("https://www.example.org/article?q=search"))
        assertFalse(isExternalSearchResultUrl("https://name@www.example.org/"))
        assertFalse(isExternalSearchResultUrl("http://127.0.0.3:39127/"))
        assertFalse(isExternalSearchResultUrl("http://server.local/"))
        assertFalse(isExternalSearchResultUrl("https://[::1]/"))
        assertFalse(isExternalSearchResultUrl("intent://www.example.org/"))
    }

    @Test
    fun consoleUrlRejectsNonLoopbackHostsAndUserInfo() {
        assertTrue(isAllowedConsoleUrl("http://127.0.0.2:39127/"))
        assertTrue(isAllowedConsoleUrl("http://127.0.0.1:39127/"))
        assertFalse(isAllowedConsoleUrl("http://example.invalid:39127/"))
        assertFalse(isAllowedConsoleUrl("http://user@127.0.0.2:39127/"))
        assertFalse(isAllowedConsoleUrl("http://127.0.0.18:39127/"))
    }
}
