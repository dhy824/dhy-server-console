package cn.zzmllk.amadeus.web

import cn.zzmllk.amadeus.DISTILLATION_ROUTE
import cn.zzmllk.amadeus.REVIEW_ROUTE
import cn.zzmllk.amadeus.data.CPA_MANAGEMENT_PATH
import cn.zzmllk.amadeus.data.ProfileConsolePage
import cn.zzmllk.amadeus.service.ConsoleRoute
import cn.zzmllk.amadeus.service.TunnelState
import java.net.URI

/** Restored activities must not load an old port now occupied by another tunnel. */
internal fun isCurrentConsoleRequest(
    route: ConsoleRoute, url: String, serverId: String?, state: TunnelState
): Boolean {
    if (state.connecting || serverId != state.activeServerId || !isAllowedConsoleUrl(url)) return false
    val base = "http://${state.activeServerLocalHost}:"
    return when (route) {
        ConsoleRoute.API -> state.apiActive && url == base + state.apiLocalPort + CPA_MANAGEMENT_PATH
        ConsoleRoute.ASTRBOT -> state.astrBotActive &&
            listOf("", REVIEW_ROUTE, DISTILLATION_ROUTE).any { url == base + state.astrBotLocalPort + it }
        ConsoleRoute.CPA, ConsoleRoute.SEARXNG, ConsoleRoute.SEARXNG_CONFIG -> {
            val host = state.cpaLocalHost ?: return false
            val port = state.cpaLocalPort ?: return false
            state.cpaActive && serverId != null && state.cpaProfileId == serverId &&
                route.console == state.profileConsole && ProfileConsolePage.entries.any {
                    it.console == route.console && it.localUrl(host, port) == url
                }
        }
    }
}

fun isAllowedConsoleUrl(value: String): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme == "http" && uri.userInfo == null &&
        (uri.host == "127.0.0.1" || uri.host in CPA_LOOPBACK_HOSTS || uri.host == "localhost") &&
        uri.port in 1..65535
}.getOrDefault(false)

fun isSameConsoleOrigin(initialUrl: String, destinationUrl: String): Boolean = runCatching {
    if (!isAllowedConsoleUrl(initialUrl) || !isAllowedConsoleUrl(destinationUrl)) return false
    val initial = URI(initialUrl)
    val destination = URI(destinationUrl)
    initial.scheme.equals(destination.scheme, ignoreCase = true) &&
        initial.host.equals(destination.host, ignoreCase = true) && initial.port == destination.port
}.getOrDefault(false)

internal fun isExternalSearchResultUrl(value: String): Boolean = runCatching {
    val uri = URI(value)
    val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
    val suffix = host.substringAfterLast('.', "")
    (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
        uri.userInfo == null && host.contains('.') && suffix.firstOrNull()?.isLetter() == true &&
        suffix !in setOf("localhost", "local", "internal")
}.getOrDefault(false)

private val CPA_LOOPBACK_HOSTS = (2..17).map { "127.0.0.$it" }.toSet()
