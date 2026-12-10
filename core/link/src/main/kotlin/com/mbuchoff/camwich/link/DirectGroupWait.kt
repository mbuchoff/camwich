package com.mbuchoff.camwich.link

import java.net.InetAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class DirectGroupProgress(val address: InetAddress?, val matchingJoiner: Boolean)

internal suspend fun awaitDirectGroupAddress(
    onSettling: () -> Unit = {},
    observe: suspend () -> DirectGroupProgress
): InetAddress? {
    var latest: DirectGroupProgress? = null

    suspend fun poll(requireMatchingGroup: Boolean): InetAddress? {
        while (true) {
            val state = observe()
            latest = state
            state.address?.let { return it }
            if (requireMatchingGroup && !state.matchingJoiner) return null
            delay(150)
        }
    }

    val address = withTimeoutOrNull(7_000) { poll(requireMatchingGroup = false) }
    if (address != null || latest?.matchingJoiner != true) return address

    // Leave the same Android join running while its matching group acquires an owner address.
    onSettling()
    return withTimeoutOrNull(2_000) { poll(requireMatchingGroup = true) }
}
