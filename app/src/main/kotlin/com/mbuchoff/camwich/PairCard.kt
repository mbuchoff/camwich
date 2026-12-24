package com.mbuchoff.camwich

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import com.mbuchoff.camwich.pairing.PairDuty
import com.mbuchoff.camwich.pairing.Tap

class PairCard : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray {
        val response = CamwichSession.active?.card(commandApdu) ?: Tap.CONDITIONS_NOT_SATISFIED
        if (Tap.isSelect(commandApdu) && response.size > 2) duty?.cardSelected()
        return response
    }

    override fun onDeactivated(reason: Int) {
        duty?.cardDeactivated()
    }

    internal companion object {
        var duty: PairDuty? = null
    }
}
