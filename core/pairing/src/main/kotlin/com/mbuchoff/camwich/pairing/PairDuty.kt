package com.mbuchoff.camwich.pairing

import android.app.Activity
import android.content.ComponentName
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.nfc.tech.IsoDep
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

class PairDuty(
    private val activity: Activity,
    private val adapter: NfcAdapter,
    private val card: ComponentName,
    private val exchange: ((ByteArray) -> ByteArray) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val cycle = PairDutyCycle(
        now = SystemClock::uptimeMillis,
        schedule = { delay, task -> handler.postDelayed(task, delay) },
        phaseDuration = { (200L..600L).random() },
        enableReader = ::enableReader,
        enableCard = ::enableCard
    )
    private var mode = Mode.INACTIVE

    fun setMode(next: Mode) {
        if (next == mode) return
        mode = next
        cycle.stop()
        handler.removeCallbacksAndMessages(null)
        runCatching { adapter.disableReaderMode(activity) }
        runCatching { adapter.resetDiscoveryTechnology(activity) }
        runCatching { CardEmulation.getInstance(adapter).unsetPreferredService(activity) }
        when (next) {
            Mode.INACTIVE -> Unit
            Mode.PAIR -> {
                runCatching { CardEmulation.getInstance(adapter).setPreferredService(activity, card) }
                cycle.start()
            }
            Mode.LINKED -> runCatching {
                adapter.setDiscoveryTechnology(activity, NfcAdapter.FLAG_READER_DISABLE, NfcAdapter.FLAG_LISTEN_DISABLE)
            }
        }
    }

    fun cardSelected() = cycle.cardSelected()

    fun cardDeactivated() = cycle.cardDeactivated()

    private fun enableReader(reader: PairDutyCycle.ReaderPhase) {
        runCatching { adapter.resetDiscoveryTechnology(activity) }
        runCatching {
            adapter.enableReaderMode(
                activity,
                { tag ->
                    reader.exchange {
                        val iso = IsoDep.get(tag) ?: return@exchange
                        try {
                            iso.use {
                                it.connect()
                                it.timeout = PairDutyCycle.TRANSCEIVE_TIMEOUT_MS
                                exchange(it::transceive)
                            }
                        } catch (_: java.io.IOException) {
                            // The phones may be pulled apart at any point in a tap.
                        }
                    }
                },
                NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                null
            )
        }
    }

    private fun enableCard() {
        runCatching { adapter.disableReaderMode(activity) }
        runCatching {
            adapter.setDiscoveryTechnology(activity, NfcAdapter.FLAG_READER_DISABLE, NfcAdapter.FLAG_LISTEN_KEEP)
        }
    }

    enum class Mode { INACTIVE, PAIR, LINKED }
}
