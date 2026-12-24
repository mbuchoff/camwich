package com.mbuchoff.camwich.link

import com.mbuchoff.camwich.pairing.Tap
import kotlinx.coroutines.delay

internal data class DirectGroupReply<T>(val value: T?)
internal data class DirectGroupName(val network: String, val host: Boolean)

internal class DirectDeparture<T>(
    private val name: (T) -> DirectGroupName?,
    private val exhausted: () -> Unit = {}
) {
    suspend fun clearLeftovers(
        keep: DirectGroupName?,
        observe: suspend () -> DirectGroupReply<T>?,
        remove: suspend () -> Unit
    ): DirectGroupReply<T>? = leave(observe, remove) { it != keep && Tap.isCamwichNetworkName(it.network) }

    suspend fun recycle(
        group: DirectGroupName,
        observe: suspend () -> DirectGroupReply<T>?,
        remove: suspend () -> Unit
    ) {
        leave(observe, remove) { it == group }
    }

    private suspend fun leave(
        observe: suspend () -> DirectGroupReply<T>?,
        remove: suspend () -> Unit,
        matches: (DirectGroupName) -> Boolean
    ): DirectGroupReply<T>? {
        repeat(3) {
            val reply = observe()
            if (reply != null) {
                val group = reply.value ?: return reply
                if (name(group)?.let(matches) != true) return reply
                remove()
            }
            delay(150)
        }
        val reply = observe()
        if (reply != null && reply.value?.let(name)?.let(matches) != true) return reply
        exhausted()
        return null
    }
}
