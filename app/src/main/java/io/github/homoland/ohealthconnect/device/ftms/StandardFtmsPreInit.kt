package io.github.homoland.ohealthconnect.device.ftms

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeLog
import java.util.UUID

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
 * then hand back to OPPO Health's `manager.h()` CCCD subscription queue so `kl.b` is never disturbed.
 */
class StandardFtmsPreInitMachine(
    private val transport: StandardFtmsPreInitTransport,
) {
    enum class State {
        IDLE,
        REQUESTING_MTU,
        READING_FEATURE,
        COMPLETED,
        CANCELLED,
    }

    var state: State = State.IDLE
        private set

    var decodedFeatures: FtmsFeatureSet? = null
        private set

    private var pendingTimer: Any? = null

    fun isFinished(): Boolean = state == State.COMPLETED || state == State.CANCELLED

    fun start() {
        if (state != State.IDLE) return
        state = State.REQUESTING_MTU
        armTimeout(MTU_TIMEOUT_MS) {
            if (state == State.REQUESTING_MTU) {
                transport.log("ftms standard mtu timeout; reading feature")
                beginFeatureRead()
            }
        }
        if (!transport.requestMtu(TARGET_MTU)) {
            cancelTimer()
            beginFeatureRead()
        }
    }

    fun onMtuChanged(mtu: Int, status: Int) {
        if (state != State.REQUESTING_MTU) return
        cancelTimer()
        transport.log("ftms standard mtu=$mtu status=$status")
        beginFeatureRead()
    }

    fun onCharacteristicRead(charUuid: UUID?, value: ByteArray?, status: Int) {
        if (state != State.READING_FEATURE) return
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
        if (isFinished()) return
        cancelTimer()
        state = State.CANCELLED
    }

    private fun beginFeatureRead() {
        if (isFinished()) return
        if (!transport.hasFeatureCharacteristic()) {
            finish()
            return
        }
        state = State.READING_FEATURE
        armTimeout(FEATURE_TIMEOUT_MS) {
            if (state == State.READING_FEATURE) {
                transport.log("ftms feature 0x2ACC read timeout; continuing")
                finish()
            }
        }
        if (!transport.readFeatureCharacteristic()) {
            cancelTimer()
            finish()
        }
    }

    private fun finish() {
        if (isFinished()) return
        cancelTimer()
        state = State.COMPLETED
        transport.notifyComplete(decodedFeatures)
    }

    private fun armTimeout(delayMs: Long, action: () -> Unit) {
        cancelTimer()
        lateinit var token: Any
        token = transport.scheduleTimeout(delayMs) {
            if (pendingTimer === token) {
                pendingTimer = null
            }
            action()
        }
        pendingTimer = token
    }

    private fun cancelTimer() {
        val current = pendingTimer ?: return
        pendingTimer = null
        transport.cancelTimeout(current)
    }

    companion object {
        const val TARGET_MTU = 247
        const val MTU_TIMEOUT_MS = 500L
        const val FEATURE_TIMEOUT_MS = 400L
    }
}

/** Coordinates guarded pre-subscription MTU negotiation and 0x2ACC Feature read for standard FTMS consoles. */
@SuppressLint("MissingPermission")
object StandardFtmsPreInit {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var activeGatt: BluetoothGatt? = null

    @Volatile
    private var activeMachine: StandardFtmsPreInitMachine? = null

    fun start(
        gatt: BluetoothGatt,
        onComplete: (FtmsFeatureSet?) -> Unit,
    ) {
        runOnMain {
            activeMachine?.cancel()
            activeGatt = gatt
            val transport = AndroidGattTransport(gatt, mainHandler) { features ->
                if (activeGatt === gatt) {
                    activeMachine = null
                    activeGatt = null
                }
                onComplete(features)
            }
            val machine = StandardFtmsPreInitMachine(transport)
            activeMachine = machine
            machine.start()
        }
    }

    fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int): Boolean {
        val machine = activeMachine ?: return false
        if (gatt == null || gatt !== activeGatt || machine.isFinished()) return false
        runOnMain {
            if (activeGatt === gatt && activeMachine === machine) {
                machine.onMtuChanged(mtu, status)
            }
        }
        return true
    }

    fun onCharacteristicRead(
        gatt: BluetoothGatt?,
        charUuid: UUID?,
        value: ByteArray?,
        status: Int,
    ): Boolean {
        val machine = activeMachine ?: return false
        if (gatt == null || gatt !== activeGatt || machine.isFinished()) return false
        val copy = value?.clone()
        runOnMain {
            if (activeGatt === gatt && activeMachine === machine) {
                machine.onCharacteristicRead(charUuid, copy, status)
            }
        }
        return true
    }

    fun cancel(gatt: BluetoothGatt? = null) {
        runOnMain {
            if (gatt == null || gatt === activeGatt) {
                activeMachine?.cancel()
                activeMachine = null
                activeGatt = null
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class AndroidGattTransport(
        private val gatt: BluetoothGatt,
        private val handler: Handler,
        private val onDone: (FtmsFeatureSet?) -> Unit,
    ) : StandardFtmsPreInitTransport {
        private fun findReadableFeatureChar(): BluetoothGattCharacteristic? {
            val ch = gatt.getService(FtmsUuids.FTMS_SERVICE)
                ?.getCharacteristic(FtmsUuids.FITNESS_MACHINE_FEATURE) ?: return null
            return ch.takeIf { (it.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0 }
        }

        override fun requestMtu(mtu: Int): Boolean =
            runCatching { gatt.requestMtu(mtu) }.getOrDefault(false)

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
