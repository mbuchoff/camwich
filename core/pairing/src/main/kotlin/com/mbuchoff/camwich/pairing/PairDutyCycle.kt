package com.mbuchoff.camwich.pairing

import java.util.concurrent.atomic.AtomicBoolean

/** Alternates NFC roles while the foreground activity is accepting taps. */
internal class PairDutyCycle(
    private val now: () -> Long,
    private val schedule: (Long, () -> Unit) -> Unit,
    private val phaseDuration: () -> Long,
    private val enableReader: (ReaderPhase) -> Unit,
    private val enableCard: () -> Unit
) {
    // The activity and card service share the main looper. Only reader exchanges run on a binder thread.
    private var phase: Phase? = null
    private val reading = AtomicBoolean()

    fun start() = poll()

    fun stop() {
        (phase as? ReaderPhase)?.close()
        phase = null
    }

    fun cardSelected() {
        (phase as? CardPhase)?.selected(now())
    }

    fun cardDeactivated() {
        (phase as? CardPhase)?.deactivated()
    }

    private fun poll() {
        val reader = ReaderPhase(reading)
        phase = reader
        enableReader(reader)
        switchAfter(reader, ::listen)
    }

    private fun listen() {
        val card = CardPhase()
        phase = card
        enableCard()
        switchAfter(card, ::poll)
    }

    private fun switchAfter(current: Phase, next: () -> Unit, delay: Long = phaseDuration()) {
        schedule(delay) {
            if (phase !== current) return@schedule
            if (current.tryEnd(now())) next() else switchAfter(current, next, EXCHANGE_CHECK_MS)
        }
    }

    sealed interface Phase {
        fun tryEnd(now: Long): Boolean
    }

    class ReaderPhase(private val reading: AtomicBoolean) : Phase {
        private var closed = false

        fun exchange(block: () -> Unit) {
            if (!begin()) return
            try {
                block()
            } finally {
                reading.set(false)
            }
        }

        @Synchronized
        private fun begin() = !closed && reading.compareAndSet(false, true)

        @Synchronized
        fun close() {
            closed = true
        }

        @Synchronized
        override fun tryEnd(now: Long): Boolean {
            if (reading.get()) return false
            closed = true
            return true
        }
    }

    private class CardPhase : Phase {
        private var holdUntil: Long? = null

        fun selected(now: Long) {
            if (holdUntil == null) holdUntil = now + TRANSCEIVE_TIMEOUT_MS + 250L
        }

        fun deactivated() {
            holdUntil = null
        }

        // After SELECT, give the reader time for its remaining command even if deactivation is missed.
        override fun tryEnd(now: Long) = holdUntil?.let { now >= it } ?: true
    }

    companion object {
        const val TRANSCEIVE_TIMEOUT_MS = 2_000
        private const val EXCHANGE_CHECK_MS = 50L
    }
}
