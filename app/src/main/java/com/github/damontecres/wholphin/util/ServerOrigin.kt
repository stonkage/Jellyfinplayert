package com.github.damontecres.wholphin.util

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Returns true if [requestUrl] points at the same origin (scheme, host and port) as [serverUrl].
 *
 * Used to make sure the user's Jellyfin access token is only ever sent to the Jellyfin server
 * itself, and never to third-party hosts such as image CDNs or remote stream URLs.
 */
fun isSameOrigin(
    requestUrl: HttpUrl,
    serverUrl: String?,
): Boolean {
    val server = serverUrl?.trim()?.toHttpUrlOrNull() ?: return false
    return requestUrl.scheme == server.scheme &&
        requestUrl.host.equals(server.host, ignoreCase = true) &&
        requestUrl.port == server.port
}

/**
 * String overload of [isSameOrigin]. Returns false if [requestUrl] cannot be parsed.
 */
fun isSameOrigin(
    requestUrl: String?,
    serverUrl: String?,
): Boolean {
    val url = requestUrl?.trim()?.toHttpUrlOrNull() ?: return false
    return isSameOrigin(url, serverUrl)
}
