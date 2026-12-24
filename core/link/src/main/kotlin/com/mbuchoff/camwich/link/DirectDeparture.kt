package com.mbuchoff.camwich.link

internal data class DirectGroupReply<T>(val value: T?)

internal class DirectDeparture<T>(private val exhausted: () -> Unit = {}) {
    private var owns: ((T) -> Boolean)? = null
    private var tries = 0

    fun begin(matches: (T) -> Boolean) {
        if (owns != null) return
        owns = matches
        tries = 0
    }

    suspend fun advance(observe: suspend () -> DirectGroupReply<T>?, remove: suspend () -> Unit): Boolean {
        val matches = owns ?: return true
        val reply = observe()
        val group = reply?.value
        if (reply != null && (group == null || !matches(group))) {
            owns = null
            return true
        }
        if (tries == 3) {
            owns = null
            exhausted()
            return true
        }
        tries++
        if (group != null) remove()
        return false
    }
}
