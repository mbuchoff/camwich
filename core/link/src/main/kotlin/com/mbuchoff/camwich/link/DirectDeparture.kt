package com.mbuchoff.camwich.link

import kotlinx.coroutines.delay

internal data class DirectGroupReply<T>(val value: T?)

internal class DirectJoinOwnership<K> {
    private var admittedPair: String? = null
    private var observed: Pair<String, K>? = null
    private var owned: Pair<String, K>? = null

    suspend fun connect(pair: String, callbacks: DirectJoinCallbacks, dispatch: DirectAction): DirectActionReply? =
        callbacks.connect(dispatch).also { reply ->
            if (reply != null && reply.failure == null) admittedPair = pair
        }

    fun negotiationEnded() { admittedPair = null }
    fun awaitsGroup(pair: String) = admittedPair == pair

    fun wifiDisabled() {
        negotiationEnded()
        observed = null
        owned = null
    }

    fun observe(pair: String, present: Boolean, matchingJoiner: Boolean, key: K?, formed: Boolean) {
        val candidate = key?.takeIf { matchingJoiner }?.let { pair to it }
        observed = candidate.takeIf { formed }
        if (owned != candidate) owned = null
        if (admittedPair == pair && observed != null) {
            owned = observed
            negotiationEnded()
        } else if (present && !matchingJoiner) {
            negotiationEnded()
        }
    }

    fun authenticated(pair: String) {
        observed?.takeIf { it.first == pair }?.let { owned = it }
    }

    fun owns(pair: String, key: K?) = key != null && owned == (pair to key)
}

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

    suspend fun leave(
        matches: ((T) -> Boolean)?,
        drain: Boolean,
        observe: suspend () -> DirectGroupReply<T>?,
        remove: suspend () -> Unit
    ) {
        if (matches != null) begin(matches)
        do {
            if (advance(observe, remove) || !drain) return
            delay(150)
        } while (true)
    }
}
