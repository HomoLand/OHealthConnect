package io.github.homoland.ohealthconnect.device.ftms

import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StandardFtmsPreInitTest {
    private class FakeTransport(
        private val mtuAccepted: Boolean = true,
        private val hasFeature: Boolean = true,
        private val featureReadAccepted: Boolean = true,
    ) : StandardFtmsPreInitTransport {
        val scheduled = linkedMapOf<Any, () -> Unit>()
        val logs = mutableListOf<String>()
        var requestedMtu = 0
        var requestMtuCalls = 0
        var featureReadStarted = false
        var completedFeatures: FtmsFeatureSet? = null
        var completedCount = 0

        override fun requestMtu(mtu: Int): Boolean {
            requestedMtu = mtu
            requestMtuCalls++
            return mtuAccepted
        }

        override fun hasFeatureCharacteristic(): Boolean = hasFeature

        override fun readFeatureCharacteristic(): Boolean {
            featureReadStarted = true
            return featureReadAccepted
        }

        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): Any {
            val token = Any()
            scheduled[token] = action
            return token
        }

        override fun cancelTimeout(token: Any) {
            scheduled.remove(token)
        }

        override fun log(message: String) {
            logs += message
        }

        override fun notifyComplete(features: FtmsFeatureSet?) {
            completedCount++
            completedFeatures = features
        }

        fun triggerNextTimeout() {
            val first = scheduled.entries.firstOrNull() ?: return
            scheduled.remove(first.key)
            first.value.invoke()
        }
    }

    @Test
    fun happyPath_mtu247ThenFeatureRead_completesWithDecodedFeatures() {
        val transport = FakeTransport()
        val machine = StandardFtmsPreInitMachine(transport)

        machine.start()
        assertEquals(StandardFtmsPreInitMachine.TARGET_MTU, transport.requestedMtu)
        assertEquals(StandardFtmsPreInitMachine.State.REQUESTING_MTU, machine.state)

        machine.onMtuChanged(247, 0)
        assertTrue(transport.featureReadStarted)
        assertEquals(StandardFtmsPreInitMachine.State.READING_FEATURE, machine.state)

        val payload = byteArrayOf(0x8F.toByte(), 0x56, 0x00, 0x00, 0x03, 0x00, 0x00, 0x00)
        machine.onCharacteristicRead(FtmsUuids.FITNESS_MACHINE_FEATURE, payload, 0)

        assertEquals(StandardFtmsPreInitMachine.State.COMPLETED, machine.state)
        assertEquals(1, transport.completedCount)
        assertNotNull(transport.completedFeatures)
        assertEquals(0x0000568FL, transport.completedFeatures!!.machineFeatures)
        assertTrue(transport.scheduled.isEmpty())
    }

    @Test
    fun mtuRejected_retriesTwiceThenMissingFeatureCharacteristic_completesCleanly() {
        val transport = FakeTransport(mtuAccepted = false, hasFeature = false)
        val machine = StandardFtmsPreInitMachine(transport)

        machine.start()
        assertEquals(StandardFtmsPreInitMachine.State.REQUESTING_MTU, machine.state)
        assertEquals(1, transport.requestMtuCalls)

        // Two 150ms retries on requestMtu == false, then completes cleanly
        transport.triggerNextTimeout()
        assertEquals(2, transport.requestMtuCalls)
        transport.triggerNextTimeout()
        assertEquals(3, transport.requestMtuCalls)

        assertEquals(StandardFtmsPreInitMachine.State.COMPLETED, machine.state)
        assertEquals(1, transport.completedCount)
        assertNull(transport.completedFeatures)
    }

    @Test
    fun mtuAndFeatureTimeouts_stillCompleteGracefully() {
        val transport = FakeTransport(mtuAccepted = true, hasFeature = true, featureReadAccepted = true)
        val machine = StandardFtmsPreInitMachine(transport)

        machine.start()
        assertEquals(StandardFtmsPreInitMachine.State.REQUESTING_MTU, machine.state)

        transport.triggerNextTimeout()
        assertEquals(StandardFtmsPreInitMachine.State.READING_FEATURE, machine.state)
        assertTrue(transport.featureReadStarted)

        transport.triggerNextTimeout()
        assertEquals(StandardFtmsPreInitMachine.State.COMPLETED, machine.state)
        assertEquals(1, transport.completedCount)
        assertNull(transport.completedFeatures)
    }

    @Test
    fun cancelDuringPreInit_stopsWithoutNotifyingCompletion() {
        val transport = FakeTransport()
        val machine = StandardFtmsPreInitMachine(transport)

        machine.start()
        machine.onMtuChanged(247, 0)
        machine.cancel()

        // Late callback after disconnect must be ignored
        machine.onCharacteristicRead(
            UUID.fromString(FtmsUuids.FITNESS_MACHINE_FEATURE.toString()),
            byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            0,
        )
        assertEquals(StandardFtmsPreInitMachine.State.CANCELLED, machine.state)
        assertEquals(0, transport.completedCount)
        assertTrue(transport.scheduled.isEmpty())
    }

    @Test
    fun cachedMtu_skipsRequestMtuAndReadsFeatureDirectly() {
        val transport = FakeTransport()
        val machine = StandardFtmsPreInitMachine(transport, initialMtu = 247)

        machine.start()
        assertEquals(0, transport.requestedMtu)
        assertTrue(transport.featureReadStarted)
        assertEquals(StandardFtmsPreInitMachine.State.READING_FEATURE, machine.state)
    }

    @Test
    fun requestCancel_preventsCompletionAndTracksInFlightGattOps() {
        val transport = FakeTransport()
        val machine = StandardFtmsPreInitMachine(transport)

        machine.start()
        assertTrue(machine.hasInFlightGattOp())
        machine.onMtuChanged(247, 0)
        // Still reading 0x2ACC feature
        assertTrue(machine.hasInFlightGattOp())

        // Atomic requestCancel prevents completion even before Main-thread cancel() runs
        machine.requestCancel()
        machine.onCharacteristicRead(
            FtmsUuids.FITNESS_MACHINE_FEATURE,
            byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00),
            0,
        )
        assertEquals(0, transport.completedCount)
        assertTrue(machine.isFinished())

        // Settling callback clears remaining in-flight op
        machine.onSettlingGattCallback(isRead = true)
        org.junit.Assert.assertFalse(machine.hasInFlightGattOp())
    }
}
