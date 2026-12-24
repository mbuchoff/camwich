package com.mbuchoff.camwich.link

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal data class DirectActionReply(val failure: Int? = null)
internal typealias DirectAction = ((DirectActionReply) -> Unit) -> Unit

internal suspend fun awaitDirectAction(dispatch: DirectAction): DirectActionReply? =
    awaitDirectReply(1_500, dispatch)

private suspend fun <T> awaitDirectReply(timeoutMs: Long, dispatch: ((T) -> Unit) -> Unit): T? =
    withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { continuation -> dispatch { continuation.resume(it) } }
    }

internal class DirectJoinCallbacks {
    var outstanding = false
        private set

    suspend fun connect(dispatch: DirectAction): DirectActionReply? {
        if (outstanding) return null
        val outcome = awaitDirectAction { reply ->
            outstanding = true
            dispatch(reply)
        }
        if (outcome?.failure != null) resolved()
        return outcome
    }

    suspend fun cancel(dispatch: DirectAction): DirectActionReply? {
        if (!outstanding) return null
        return awaitDirectAction(dispatch).also {
            if (it != null && it.failure == null) resolved()
        }
    }

    suspend fun reconcileAbsentGroup(requestIdle: ((Boolean) -> Unit) -> Unit) {
        if (outstanding && awaitDirectReply(1_000, requestIdle) == true) resolved()
    }

    fun resolved() {
        outstanding = false
    }
}
