package com.mbuchoff.camwich.link

import kotlinx.coroutines.delay

internal data class DirectGroupReply<T>(val value: T?)
internal data class DirectGroupName(val network: String, val host: Boolean)

internal class DirectDeparture(private val exhausted: () -> Unit = {}) {
    private var leaving: DirectGroupName? = null
    private var tries = 0

    suspend fun advance(observe: suspend () -> DirectGroupReply<DirectGroupName>?, remove: suspend () -> Unit): Boolean {
        val target = leaving ?: return true
        val reply = observe()
        if (reply != null && reply.value != target) {
            leaving = null
            return true
        }
        if (tries == 3) {
            leaving = null
            exhausted()
            return true
        }
        tries++
        if (reply != null) remove()
        return false
    }

    suspend fun leave(
        group: DirectGroupName?,
        preserve: DirectGroupName?,
        drain: Boolean,
        observe: suspend () -> DirectGroupReply<DirectGroupName>?,
        remove: suspend () -> Unit
    ) {
        if (leaving == preserve) leaving = null
        if (group != null && group != preserve && group != leaving) {
            leaving = group
            tries = 0
        }
        do {
            if (advance(observe, remove) || !drain) return
            delay(150)
        } while (true)
    }
}
