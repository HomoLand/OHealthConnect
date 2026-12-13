package io.github.homoland.ohealthconnect.device.ftms

import io.github.homoland.ohealthconnect.device.ftms.vendor.FtmsGattHandshakeSession
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FtmsHandshakeCoordinatorTest {
    private class FakeSession(
        override val handlesMtu: Boolean = true,
        override val handlesRead: Boolean = true,
        override val handlesWrite: Boolean = true,
        override val handlesDescriptorWrite: Boolean = false,
        private val ownedReadUuids: Set<UUID>? = null,
        private val ownedWriteUuids: Set<UUID>? = null,
        private val ownedDescriptorUuids: Set<UUID>? = null,
        private val consumesMtu: Boolean = true,
        private val consumesRead: Boolean = true,
        private val consumesWrite: Boolean = true,
    ) : FtmsGattHandshakeSession {
        var started = 0
        var requestCancelled = 0
        var cancelled = 0
        var finished = false
        var inFlightOp = false
        val mtuEvents = mutableListOf<Pair<Int, Int>>()
        val readEvents = mutableListOf<Triple<UUID?, ByteArray?, Int>>()
        val writeEvents = mutableListOf<Pair<UUID?, Int>>()
        val descriptorEvents = mutableListOf<Pair<UUID?, Int>>()
        val changedEvents = mutableListOf<Pair<UUID, ByteArray>>()
        val settlingCallbacks = mutableListOf<String>()

        override fun ownsReadUuid(charUuid: UUID?): Boolean =
            ownedReadUuids?.let { charUuid in it } ?: handlesRead

        override fun ownsWriteUuid(charUuid: UUID?): Boolean =
            ownedWriteUuids?.let { charUuid in it } ?: handlesWrite

        override fun ownsDescriptorWriteUuid(charUuid: UUID?): Boolean =
            ownedDescriptorUuids?.let { charUuid in it } ?: handlesDescriptorWrite

        override fun start() {
            started++
        }

        override fun onMtuChanged(mtu: Int, status: Int): Boolean {
            mtuEvents += mtu to status
            return consumesMtu
        }

        override fun onCharacteristicRead(charUuid: UUID?, value: ByteArray?, status: Int): Boolean {
            readEvents += Triple(charUuid, value, status)
            return consumesRead
        }

        override fun onCharacteristicWrite(charUuid: UUID?, status: Int): Boolean {
            writeEvents += charUuid to status
            return consumesWrite
        }

        override fun onDescriptorWrite(charUuid: UUID?, status: Int): Boolean {
            descriptorEvents += charUuid to status
            return handlesDescriptorWrite
        }

        override fun onCharacteristicChanged(charUuid: UUID, value: ByteArray) {
            changedEvents += charUuid to value
        }

        override fun requestCancel() {
            requestCancelled++
        }

        override fun hasInFlightGattOp(): Boolean = inFlightOp

        override fun onSettlingGattCallback(
            isMtu: Boolean,
            isRead: Boolean,
            isWrite: Boolean,
            isDescriptorWrite: Boolean,
        ) {
            settlingCallbacks += "mtu=$isMtu,read=$isRead,write=$isWrite,desc=$isDescriptorWrite"
            if (isMtu || isRead || isWrite || isDescriptorWrite) {
                inFlightOp = false
            }
        }

        override fun cancel() {
            cancelled++
            finished = true
        }

        override fun isFinished(): Boolean = finished
    }

    @Test
    fun isolatesByGattIdentityAndConsumesCallbacksSynchronously() {
        val gattA = "gatt-A"
        val gattB = "gatt-B"
        val sessionA = FakeSession()
        val core = FtmsCoordinatorCore<String> { it() }

        core.start(gattA, sessionA)
        assertEquals(1, sessionA.started)

        // Matching GATT consumes callbacks and forwards to sessionA
        assertTrue(core.onMtuChanged(gattA, 247, 0))
        assertTrue(core.onCharacteristicRead(gattA, FtmsUuids.FITNESS_MACHINE_FEATURE, byteArrayOf(1), 0))
        assertTrue(core.onCharacteristicWrite(gattA, FtmsUuids.LF_CLIENT_MESSAGE, 0))
        core.onCharacteristicChanged(gattA, FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x07))
        assertEquals(1, sessionA.mtuEvents.size)
        assertEquals(1, sessionA.readEvents.size)
        assertEquals(1, sessionA.writeEvents.size)
        assertEquals(1, sessionA.changedEvents.size)

        // Unrelated GATT does not consume or deliver
        assertFalse(core.onMtuChanged(gattB, 247, 0))
        assertFalse(core.onCharacteristicRead(gattB, FtmsUuids.FITNESS_MACHINE_FEATURE, byteArrayOf(1), 0))
        assertFalse(core.onCharacteristicWrite(gattB, FtmsUuids.LF_CLIENT_MESSAGE, 0))
        core.onCharacteristicChanged(gattB, FtmsUuids.LF_CONSOLE_NOTIFICATION, byteArrayOf(0x07))
        assertEquals(1, sessionA.mtuEvents.size)

        // Cancel other GATT leaves sessionA intact; cancel gattA suppresses further callbacks
        core.cancel(gattB)
        assertEquals(0, sessionA.cancelled)
        core.cancel(gattA)
        assertEquals(1, sessionA.cancelled)
        assertFalse(core.onMtuChanged(gattA, 512, 0))
        assertNull(core.activeGatt)
    }

    @Test
    fun restartingCancelsPreviousSessionAndClearIfActiveChecksIdentity() {
        val gatt = "gatt-1"
        val s1 = FakeSession()
        val s2 = FakeSession()
        val core = FtmsCoordinatorCore<String> { it() }

        core.start(gatt, s1)
        core.start(gatt, s2)
        assertEquals(1, s1.cancelled)
        assertEquals(1, s2.started)

        // Clearing stale s1 must not clear s2
        core.clearIfActive(gatt, s1)
        assertTrue(core.onMtuChanged(gatt, 247, 0))
        assertEquals(1, s2.mtuEvents.size)

        core.clearIfActive(gatt, s2)
        assertNull(core.activeSession)
    }

    @Test
    fun doesNotDispatchOrConsumeCallbacksSessionDoesNotHandle() {
        val gatt = "gatt-selective"
        val core = FtmsCoordinatorCore<String> { it() }
        val session = FakeSession(handlesMtu = false, handlesRead = false, handlesWrite = false)

        core.start(gatt, session)
        assertFalse(core.onMtuChanged(gatt, 512, 0))
        assertFalse(core.onCharacteristicRead(gatt, UUID.randomUUID(), byteArrayOf(0x01), 0))
        assertFalse(core.onCharacteristicWrite(gatt, UUID.randomUUID(), 0))
        assertTrue(session.mtuEvents.isEmpty())
        assertTrue(session.readEvents.isEmpty())
        assertTrue(session.writeEvents.isEmpty())
    }

    @Test
    fun permanentAbsorption_consumesHandshakeCallbacksWithoutThreeSecondExpiry_onlyForHandshakeUuids() {
        var nowMs = 1_000_000L
        val core = FtmsCoordinatorCore<Any>({ it() }, clockMs = { nowMs })
        val gatt = Any()
        val session = FakeSession(handlesMtu = true, handlesRead = true, handlesWrite = true)

        core.start(gatt, session)
        core.clearIfActive(gatt, session)

        // Late MTU and handshake char callbacks are absorbed permanently (even far past 3s)
        nowMs += 120_000L
        assertTrue(core.onMtuChanged(gatt, 247, 0))
        assertTrue(core.onCharacteristicRead(gatt, FtmsUuids.FITNESS_MACHINE_FEATURE, byteArrayOf(1), 0))
        assertTrue(core.onCharacteristicWrite(gatt, FtmsUuids.LF_CLIENT_MESSAGE, 0))

        // Non-handshake characteristic callbacks are never absorbed (false)
        assertFalse(core.onCharacteristicWrite(gatt, FtmsUuids.FITNESS_MACHINE_CONTROL_POINT, 0))
        assertFalse(core.onCharacteristicRead(gatt, FtmsUuids.TRAINING_STATUS, byteArrayOf(0x0D), 0))

        // Explicit cancel clears absorption on that GATT immediately
        core.cancel(gatt)
        assertFalse(core.onMtuChanged(gatt, 247, 0))
        assertFalse(core.onCharacteristicWrite(gatt, FtmsUuids.LF_CLIENT_MESSAGE, 0))
    }

    @Test
    fun cancelPending_isolatesByGattIdentity_andDoesNotAbortConcurrentNewStart() {
        val gattOld = Any()
        val gattNew = Any()
        val core = FtmsCoordinatorCore<Any> { it() }

        val genOld = core.beginPending(gattOld)
        val genNew = core.beginPending(gattNew)
        assertFalse(core.isCurrentGeneration(genOld))
        assertTrue(core.isCurrentGeneration(genNew))

        // Late disconnect on old GATT must not invalidate pending new GATT
        core.cancelPending(gattOld)
        assertTrue(core.isCurrentGeneration(genNew))

        // Cancelling the matching GATT (or null) invalidates pending generation
        core.cancelPending(gattNew)
        assertFalse(core.isCurrentGeneration(genNew))

        val genNext = core.beginPending(gattNew)
        core.cancelPending(null)
        assertFalse(core.isCurrentGeneration(genNext))
    }

    @Test
    fun uuidOwnershipFiltering_andActiveGattDisconnectDoesNotAbortConcurrentPendingGatt() {
        val gattOld = Any()
        val gattNew = Any()
        var nowMs = 5_000L
        val core = FtmsCoordinatorCore<Any>({ it() }, clockMs = { nowMs })
        val session = FakeSession(
            handlesRead = true,
            handlesWrite = true,
            handlesDescriptorWrite = true,
            ownedReadUuids = setOf(FtmsUuids.FITNESS_MACHINE_FEATURE),
            ownedWriteUuids = setOf(FtmsUuids.LF_CLIENT_MESSAGE),
            ownedDescriptorUuids = setOf(FtmsUuids.LF_CONSOLE_NOTIFICATION),
        )

        core.start(gattOld, session)
        // Host 0x2AD3 read must pass through while 0x2ACC session is active
        assertFalse(core.onCharacteristicRead(gattOld, FtmsUuids.TRAINING_STATUS, byteArrayOf(0x0D), 0))
        assertTrue(core.onCharacteristicRead(gattOld, FtmsUuids.FITNESS_MACHINE_FEATURE, byteArrayOf(0x01), 0))
        // Unowned write/descriptor pass through
        assertFalse(core.onCharacteristicWrite(gattOld, FtmsUuids.TRAINING_STATUS, 0))
        assertTrue(core.onCharacteristicWrite(gattOld, FtmsUuids.LF_CLIENT_MESSAGE, 0))
        assertFalse(core.onDescriptorWrite(gattOld, FtmsUuids.TREADMILL_DATA, 0))
        assertTrue(core.onDescriptorWrite(gattOld, FtmsUuids.LF_CONSOLE_NOTIFICATION, 0))
        assertEquals(1, session.readEvents.size)
        assertEquals(1, session.writeEvents.size)
        assertEquals(1, session.descriptorEvents.size)

        // Concurrent pending gattNew while gattOld is still activeGatt: cancelPending(gattOld) must NOT abort gattNew
        val genNew = core.beginPending(gattNew)
        core.cancelPending(gattOld)
        assertTrue(core.isCurrentGeneration(genNew))

        // Post-timeout absorption also absorbs late descriptor write on handshake UUID
        core.clearIfActive(gattOld, session)
        assertTrue(core.onDescriptorWrite(gattOld, FtmsUuids.LF_CONSOLE_NOTIFICATION, 0))
    }

    @Test
    fun settlingAndHostQueueSerialization_defersHostOpsUntilInFlightCallbackOrSettleTimeout() {
        val mainQueue = ArrayDeque<() -> Unit>()
        val scheduledTimers = linkedMapOf<Any, () -> Unit>()
        val core = FtmsCoordinatorCore<Any>(
            dispatchMain = { mainQueue.addLast(it) },
            clockMs = { 10_000L },
            scheduleDelayMain = { _, action ->
                val token = Any()
                scheduledTimers[token] = action
                token
            },
            cancelDelayMain = { scheduledTimers.remove(it) },
        )
        val gatt = Any()
        val session = FakeSession().apply { inFlightOp = true }
        var settledCount = 0
        var deferredHostResumed = 0

        core.start(gatt, session)
        assertTrue(core.shouldDeferHostGattOp(gatt))
        assertTrue(core.onHostGattOpDeferred(gatt) { deferredHostResumed++ })

        // Session times out with in-flight op -> enters settling without invoking onSettled or host resume yet
        core.finishOrSettle(gatt, session) { settledCount++ }
        assertEquals(0, settledCount)
        assertEquals(0, deferredHostResumed)
        assertTrue(core.shouldDeferHostGattOp(gatt))
        assertEquals(1, scheduledTimers.size)

        // Late MTU callback settles in-flight op -> cancels settle timer, completes onSettled & resumes host queue
        assertTrue(core.onMtuChanged(gatt, 247, 0))
        while (mainQueue.isNotEmpty()) mainQueue.removeFirst().invoke()
        assertEquals(1, settledCount)
        assertEquals(1, deferredHostResumed)
        assertFalse(core.shouldDeferHostGattOp(gatt))
        assertTrue(scheduledTimers.isEmpty())

        // Cancel from off-Main thread calls requestCancel() immediately and runs cancel() on Main
        val s2 = FakeSession()
        core.start(gatt, s2)
        core.cancel(gatt)
        assertEquals(1, s2.requestCancelled)
        assertEquals(0, s2.cancelled)
        while (mainQueue.isNotEmpty()) mainQueue.removeFirst().invoke()
        assertEquals(1, s2.cancelled)
    }

    @Test
    fun sameGattSupersession_preservesNewerPendingGenerationAndHostDeferral() {
        val core = FtmsCoordinatorCore<Any>({ it() })
        val gatt = Any()
        var hostResumed = 0

        val gen1 = core.beginPending(gatt)
        val gen2 = core.beginPending(gatt)
        assertFalse(core.isCurrentGeneration(gen1))
        assertTrue(core.isCurrentGeneration(gen2))
        assertTrue(core.shouldDeferHostGattOp(gatt))
        assertTrue(core.onHostGattOpDeferred(gatt) { hostResumed++ })

        // Stale gen1 clearing pending must NOT clear gen2's pendingGatt or drain deferred host callbacks
        core.clearPendingIf(gatt, gen1)
        core.drainDeferred(gatt)
        assertTrue(core.shouldDeferHostGattOp(gatt))
        assertEquals(0, hostResumed)

        // Matching gen2 clears pendingGatt and allows deferred host callbacks to drain
        core.clearPendingIf(gatt, gen2)
        core.drainDeferred(gatt)
        assertFalse(core.shouldDeferHostGattOp(gatt))
        assertEquals(1, hostResumed)
    }
}
