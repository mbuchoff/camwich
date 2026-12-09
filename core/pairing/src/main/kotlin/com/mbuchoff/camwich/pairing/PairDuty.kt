package com.mbuchoff.camwich.pairing

import android.app.Activity
import android.content.ComponentName
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.nfc.tech.IsoDep
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

class PairDuty(
    private val activity: Activity,
    private val adapter: NfcAdapter,
    private val card: ComponentName,
    private val exchange: ((ByteArray) -> ByteArray) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val reading = AtomicBoolean()
    private var generation = 0
    private var mode = Mode.INACTIVE

    fun setMode(next: Mode) {
        if (next == mode) return
        val current = ++generation
        mode = next
        handler.removeCallbacksAndMessages(null)
        runCatching { adapter.disableReaderMode(activity) }
        runCatching { adapter.resetDiscoveryTechnology(activity) }
        runCatching { CardEmulation.getInstance(adapter).unsetPreferredService(activity) }
        when (next) {
            Mode.INACTIVE -> Unit
            Mode.PAIR -> {
                runCatching { CardEmulation.getInstance(adapter).setPreferredService(activity, card) }
                cycle(current)
            }
            Mode.LINKED -> runCatching {
                adapter.setDiscoveryTechnology(activity, NfcAdapter.FLAG_READER_DISABLE, NfcAdapter.FLAG_LISTEN_DISABLE)
            }
        }
    }

    private fun cycle(current: Int) {
        if (current != generation) return
        runCatching { adapter.resetDiscoveryTechnology(activity) }
        runCatching {
            adapter.enableReaderMode(
                activity,
                { tag ->
                    val iso = IsoDep.get(tag)
                    if (iso != null && reading.compareAndSet(false, true)) {
                        try {
                            iso.use {
                                it.connect()
                                it.timeout = 2_000
                                exchange(it::transceive)
                            }
                        } catch (_: java.io.IOException) {
                            // The phones may be pulled apart at any point in a tap.
                        } finally {
                            reading.set(false)
                        }
                    }
                },
                NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
                    NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS,
                null
            )
        }
        handler.postDelayed({
            if (current != generation) return@postDelayed
            runCatching { adapter.disableReaderMode(activity) }
            runCatching {
                adapter.setDiscoveryTechnology(activity, NfcAdapter.FLAG_READER_DISABLE, NfcAdapter.FLAG_LISTEN_KEEP)
            }
            handler.postDelayed({ cycle(current) }, phaseDuration())
        }, phaseDuration())
    }

    enum class Mode { INACTIVE, PAIR, LINKED }

    internal companion object {
        fun phaseDuration() = (200L..600L).random()
    }
}
