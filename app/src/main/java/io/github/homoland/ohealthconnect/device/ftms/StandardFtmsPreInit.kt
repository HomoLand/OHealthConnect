package io.github.homoland.ohealthconnect.device.ftms

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.vendor.FtmsGattHandshakeProvider
import io.github.homoland.ohealthconnect.device.ftms.vendor.FtmsGattHandshakeSession
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Injectable GATT transport for [StandardFtmsPreInitMachine] so MTU and 0x2ACC pre-init run deterministically in JVM tests. */
interface StandardFtmsPreInitTransport {
    fun requestMtu(mtu: Int): Boolean
    fun hasFeatureCharacteristic(): Boolean
    fun readFeatureCharacteristic(): Boolean
    fun scheduleTimeout(delayMs: Long, action: () -> Unit): Any
    fun cancelTimeout(token: Any)
    fun log(message: String)
    fun notifyComplete(features: FtmsFeatureSet?)
}

/**
 * Guarded pre-subscription state machine for standard FTMS 1.0 devices:
 * 1) Negotiate ATT MTU 247 (so long 0x2ACD/0x2ACE/0x2AD2 frames are not truncated at 20 bytes),
 * 2) Read mandatory Fitness Machine Feature (`0x2ACC`) if readable,
 * then hand back to OPPO Health's `manager.h()` CCCD subscription queue so `vi.b` is never disturbed.
 */
class StandardFtmsPreInitMachine(
    private val transport: StandardFtmsPreInitTransport,
    private val initialMtu: Int = 23,
) {
    enum class State {
        IDLE,
        REQUESTING_MTU,
        READING_FEATURE,
        COMPLETED,
        CANCELLED,
    }

    enum class InFlightOp {
        MTU,
        READ_FEATURE,
    }

    @Volatile
    var state: State = State.IDLE
        private set

    var decodedFeatures: FtmsFeatureSet? = null
        private set

    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var pendingTimer: Any? = null

    private val inFlightOps: EnumSet<InFlightOp> = EnumSet.noneOf(InFlightOp::class.java)

    fun isFinished(): Boolean = cancelled.get() || state == State.COMPLETED || state == State.CANCELLED

    fun hasInFlightGattOp(): Boolean = synchronized(inFlightOps) { inFlightOps.isNotEmpty() }

    fun onSettlingGattCallback(isMtu: Boolean = false, isRead: Boolean = false) {
        synchronized(inFlightOps) {
            if (isMtu) inFlightOps.remove(InFlightOp.MTU)
            if (isRead) inFlightOps.remove(InFlightOp.READ_FEATURE)
        }
    }

    fun requestCancel() {
        cancelled.set(true)
    }

    fun start() {
        if (cancelled.get() || state != State.IDLE) return
        if (initialMtu > 23) {
            transport.log("ftms standard reusing cached mtu=$initialMtu")
            beginFeatureRead()
            return
        }
        beginMtuRequest(attempt = 0)
    }

    private fun beginMtuRequest(attempt: Int) {
        if (isFinished()) return
        state = State.REQUESTING_MTU
        armTimeout(MTU_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.REQUESTING_MTU) {
                transport.log("ftms standard mtu timeout; reading feature")
                beginFeatureRead()
            }
        }
        synchronized(inFlightOps) { inFlightOps.add(InFlightOp.MTU) }
        val dispatched = transport.requestMtu(TARGET_MTU)
        if (!dispatched) {
            synchronized(inFlightOps) { inFlightOps.remove(InFlightOp.MTU) }
            cancelTimer()
            if (attempt < MAX_MTU_RETRIES) {
                transport.log("ftms standard requestMtu=false attempt=$attempt; retrying")
                armTimeout(MTU_RETRY_DELAY_MS) {
                    if (!cancelled.get() && state == State.REQUESTING_MTU) {
                        beginMtuRequest(attempt + 1)
                    }
                }
            } else {
                beginFeatureRead()
            }
        }
    }

    fun onMtuChanged(mtu: Int, status: Int) {
        synchronized(inFlightOps) { inFlightOps.remove(InFlightOp.MTU) }
        if (cancelled.get() || state != State.REQUESTING_MTU) return
        cancelTimer()
        transport.log("ftms standard mtu=$mtu status=$status")
        beginFeatureRead()
    }

    fun onCharacteristicRead(charUuid: UUID?, value: ByteArray?, status: Int) {
        if (charUuid == null || charUuid == FtmsUuids.FITNESS_MACHINE_FEATURE) {
            synchronized(inFlightOps) { inFlightOps.remove(InFlightOp.READ_FEATURE) }
        }
        if (cancelled.get() || state != State.READING_FEATURE) return
        if (charUuid != null && charUuid != FtmsUuids.FITNESS_MACHINE_FEATURE) return
        cancelTimer()
        if (status == 0 && value != null) {
            val features = FtmsPayloadDecoder.decodeFitnessMachineFeature(value)
            decodedFeatures = features
            if (features != null) {
                transport.log(
                    "ftms feature 0x2ACC machine=0x${features.machineFeatures.toString(16)} " +
                        "target=0x${features.targetSettingFeatures.toString(16)}",
                )
            }
        } else {
            transport.log("ftms feature 0x2ACC read status=$status")
        }
        finish()
    }

    fun cancel() {
        cancelled.set(true)
        if (state == State.COMPLETED || state == State.CANCELLED) {
            cancelTimer()
            return
        }
        cancelTimer()
        state = State.CANCELLED
    }

    private fun beginFeatureRead(attempt: Int = 0) {
        if (isFinished()) return
        if (!transport.hasFeatureCharacteristic()) {
            finish()
            return
        }
        state = State.READING_FEATURE
        armTimeout(FEATURE_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.READING_FEATURE) {
                transport.log("ftms feature 0x2ACC read timeout; continuing")
                finish()
            }
        }
        synchronized(inFlightOps) { inFlightOps.add(InFlightOp.READ_FEATURE) }
        val dispatched = transport.readFeatureCharacteristic()
        if (!dispatched) {
            synchronized(inFlightOps) { inFlightOps.remove(InFlightOp.READ_FEATURE) }
            cancelTimer()
            if (attempt < MAX_READ_RETRIES) {
                armTimeout(READ_RETRY_DELAY_MS) {
                    if (!cancelled.get() && state == State.READING_FEATURE) {
                        beginFeatureRead(attempt + 1)
                    }
                }
            } else {
                finish()
            }
        }
    }

    private fun finish() {
        if (isFinished()) return
        cancelTimer()
        state = State.COMPLETED
        if (cancelled.get()) return
        transport.notifyComplete(decodedFeatures)
    }

    private fun armTimeout(delayMs: Long, action: () -> Unit) {
        cancelTimer()
        if (isFinished()) return
        lateinit var token: Any
        token = transport.scheduleTimeout(delayMs) {
            if (pendingTimer === token) {
                pendingTimer = null
            }
            if (!cancelled.get()) {
                action()
            }
        }
        pendingTimer = token
        if (cancelled.get()) {
            cancelTimer()
        }
    }

    private fun cancelTimer() {
        val current = pendingTimer ?: return
        pendingTimer = null
        transport.cancelTimeout(current)
    }

    companion object {
        const val TARGET_MTU = 247
        const val MTU_TIMEOUT_MS = 1200L
        const val FEATURE_TIMEOUT_MS = 1200L
        const val MTU_RETRY_DELAY_MS = 150L
        const val MAX_MTU_RETRIES = 2
        const val READ_RETRY_DELAY_MS = 200L
        const val MAX_READ_RETRIES = 1
    }
}

/** Provides guarded pre-subscription MTU negotiation and 0x2ACC Feature read for standard FTMS consoles. */
@SuppressLint("MissingPermission")
object StandardFtmsPreInit : FtmsGattHandshakeProvider {
    override val name: String = "standard"

    override fun matches(gatt: BluetoothGatt): Boolean = true

    override fun createSession(
        gatt: BluetoothGatt,
        handler: Handler,
        profile: UserProfile?,
        isGattAlive: () -> Boolean,
        initialMtu: Int,
        onComplete: () -> Unit,
    ): FtmsGattHandshakeSession {
        val transport = AndroidGattTransport(gatt, handler, isGattAlive) { onComplete() }
        val machine = StandardFtmsPreInitMachine(transport, initialMtu = initialMtu)
        return object : FtmsGattHandshakeSession {
            override val handlesRead: Boolean = true

            override fun ownsReadUuid(charUuid: UUID?): Boolean =
                charUuid == FtmsUuids.FITNESS_MACHINE_FEATURE

            override fun start() = machine.start()

            override fun onMtuChanged(mtu: Int, status: Int): Boolean {
                machine.onMtuChanged(mtu, status)
                return true
            }

            override fun onCharacteristicRead(charUuid: UUID?, value: ByteArray?, status: Int): Boolean {
                machine.onCharacteristicRead(charUuid, value, status)
                return true
            }

            override fun requestCancel() {
                transport.markCancelled()
                machine.requestCancel()
            }

            override fun hasInFlightGattOp(): Boolean = machine.hasInFlightGattOp()

            override fun onSettlingGattCallback(
                isMtu: Boolean,
                isRead: Boolean,
                isWrite: Boolean,
                isDescriptorWrite: Boolean,
            ) {
                machine.onSettlingGattCallback(isMtu = isMtu, isRead = isRead)
            }

            override fun cancel() {
                transport.markCancelled()
                machine.cancel()
            }

            override fun isFinished(): Boolean = machine.isFinished()
        }
    }

    private class AndroidGattTransport(
        private val gatt: BluetoothGatt,
        private val handler: Handler,
        private val isGattAlive: () -> Boolean,
        private val onDone: (FtmsFeatureSet?) -> Unit,
    ) : StandardFtmsPreInitTransport {
        @Volatile
        private var cancelled = false

        fun markCancelled() {
            cancelled = true
        }

        private fun findReadableFeatureChar(): BluetoothGattCharacteristic? {
            if (cancelled || !isGattAlive()) return null
            val ch = gatt.getService(FtmsUuids.FTMS_SERVICE)
                ?.getCharacteristic(FtmsUuids.FITNESS_MACHINE_FEATURE) ?: return null
            return ch.takeIf { (it.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0 }
        }

        override fun requestMtu(mtu: Int): Boolean {
            if (cancelled || !isGattAlive()) return false
            return runCatching { gatt.requestMtu(mtu) }.getOrDefault(false)
        }

        override fun hasFeatureCharacteristic(): Boolean = findReadableFeatureChar() != null

        override fun readFeatureCharacteristic(): Boolean {
            val ch = findReadableFeatureChar() ?: return false
            return runCatching { gatt.readCharacteristic(ch) }.getOrDefault(false)
        }

        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): Any {
            val r = Runnable { action() }
            handler.postDelayed(r, delayMs)
            return r
        }

        override fun cancelTimeout(token: Any) {
            val r = token as? Runnable ?: return
            handler.removeCallbacks(r)
        }

        override fun log(message: String) {
            BridgeLog.i(message)
        }

        override fun notifyComplete(features: FtmsFeatureSet?) {
            onDone(features)
        }
    }
}
