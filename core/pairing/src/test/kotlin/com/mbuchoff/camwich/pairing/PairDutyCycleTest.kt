package com.mbuchoff.camwich.pairing

import java.util.TreeMap
import kotlin.test.Test
import kotlin.test.assertEquals

class PairDutyCycleTest {
    @Test
    fun `NFC stays in reader mode while reading the other phone`() {
        val phone = PhoneNfc()
        phone.clock.advanceTo(390)

        phone.reader.exchange {
            phone.clock.advanceTo(510)
            assertEquals(listOf("reader"), phone.modes)
        }

        phone.clock.advanceTo(650)
        assertEquals(listOf("reader", "card"), phone.modes)
    }

    @Test
    fun `NFC stays in card mode while answering the other phone`() {
        val phone = PhoneNfc()
        phone.clock.advanceTo(790)
        phone.cycle.cardSelected()

        phone.clock.advanceTo(910)
        assertEquals(listOf("reader", "card"), phone.modes)

        phone.cycle.cardDeactivated()
        phone.clock.advanceTo(1_050)
        assertEquals(listOf("reader", "card", "reader"), phone.modes)
    }

    @Test
    fun `NFC starts scanning again after a stalled exchange times out`() {
        val phone = PhoneNfc()
        phone.clock.advanceTo(790)
        phone.cycle.cardSelected()

        phone.clock.advanceTo(1_100)
        assertEquals(listOf("reader", "card"), phone.modes)

        phone.clock.advanceTo(3_200)
        assertEquals(listOf("reader", "card", "reader"), phone.modes)
    }

    @Test
    fun `taking Camwich off screen stops the NFC scan and ignores later tag detections`() {
        val phone = PhoneNfc()
        phone.clock.advanceTo(390)
        val pendingReader = phone.reader
        pendingReader.exchange { phone.cycle.stop() }
        var exchanges = 0
        pendingReader.exchange { exchanges++ }

        phone.clock.advanceTo(1_100)
        assertEquals(0, exchanges)
        assertEquals(listOf("reader"), phone.modes)
    }

    @Test
    fun `returning to Camwich can read a new tag once the previous read finishes`() {
        val phone = PhoneNfc()
        var newReads = 0
        phone.reader.exchange {
            phone.cycle.stop()
            phone.cycle.start()
            phone.reader.exchange { newReads++ }
            assertEquals(0, newReads)
        }

        phone.reader.exchange { newReads++ }
        assertEquals(1, newReads)
    }

    private class PhoneNfc {
        val clock = FakeClock()
        val modes = mutableListOf<String>()
        lateinit var reader: PairDutyCycle.ReaderPhase
        val cycle = PairDutyCycle(
            now = { clock.now },
            schedule = clock::schedule,
            phaseDuration = { 400L },
            enableReader = {
                reader = it
                modes += "reader"
            },
            enableCard = { modes += "card" }
        ).apply { start() }
    }

    private class FakeClock {
        var now = 0L
            private set
        private val pending = TreeMap<Long, MutableList<() -> Unit>>()

        fun schedule(delay: Long, task: () -> Unit) {
            pending.getOrPut(now + delay) { mutableListOf() }.add(task)
        }

        fun advanceTo(time: Long) {
            while (pending.isNotEmpty() && pending.firstKey() <= time) {
                val (deadline, tasks) = checkNotNull(pending.pollFirstEntry())
                now = deadline
                tasks.forEach { it() }
            }
            now = time
        }
    }
}
