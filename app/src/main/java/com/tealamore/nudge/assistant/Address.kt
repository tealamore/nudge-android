package com.tealamore.nudge.assistant

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Checks the assistant's address before the key is ever sent to it. */
sealed interface Address {
    data class Good(val url: HttpUrl) : Address
    data object NotAnAddress : Address

    /**
     * Plain http would show the key to anyone on the same network. That goes for Tailscale names
     * too: with Tailscale off, another network could answer to the same name.
     */
    data object NotPrivate : Address

    companion object {
        /** [plainHttpAllowed] asks Android's own network rules, so there is one list to keep. */
        fun parse(text: String, plainHttpAllowed: (host: String) -> Boolean): Address {
            val url = text.trim().toHttpUrlOrNull() ?: return NotAnAddress
            val extras = url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null
            if (extras) return NotAnAddress
            if (!url.isHttps && !plainHttpAllowed(url.host)) return NotPrivate
            // Paths are added after the last "/", so an address without one would lose its end.
            return Good(if (url.encodedPath.endsWith("/")) url else url.newBuilder().addPathSegment("").build())
        }
    }
}
