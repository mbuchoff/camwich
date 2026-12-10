package com.mbuchoff.camwich

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import com.mbuchoff.camwich.pairing.Tap

class PairCard : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray =
        CamwichSession.active?.card(commandApdu) ?: Tap.CONDITIONS_NOT_SATISFIED

    override fun onDeactivated(reason: Int) = Unit
}
