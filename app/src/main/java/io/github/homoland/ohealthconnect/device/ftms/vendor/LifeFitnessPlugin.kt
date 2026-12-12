package io.github.homoland.ohealthconnect.device.ftms.vendor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/** Pure byte encoder for Bluetooth SIG User Data & LFOpen2 characteristics used by Life Fitness consoles. */
object LifeFitnessUserDataCodec {
    const val CLIENT_MSG_START_LOGIN: Byte = 0x01
    const val CLIENT_MSG_DATA_COMPLETE: Byte = 0x02
    const val DEFAULT_FIRST_NAME = "OHealth"
    const val DEFAULT_LAST_NAME = "Runner"
    const val DEFAULT_EMAIL = "ohealth.runner@guest.advagym.com"
    val DEFAULT_HMAC_TOKEN: String = md5Hex("ohealth-connect-ftms-guest")

    private fun md5Hex(input: String): String =
        MessageDigest.getInstance("MD5")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** Life Fitness `LoginFlow.sendAgeChar` encodes age (`0x2A80`) as uint16 little-endian. */
    fun encodeAge(ageYears: Int): ByteArray {
        val raw = ageYears.coerceIn(10, 120)
        return byteArrayOf((raw and 0xFF).toByte(), ((raw ushr 8) and 0xFF).toByte())
    }

    fun encodeGender(male: Boolean): ByteArray =
        byteArrayOf(if (male) 0x00 else 0x01)

    /** Standard GATT Weight (`0x2A98`): uint16 little-endian in 0.005 kg increments. */
    fun encodeWeight(weightKg: Double): ByteArray {
        val raw = (weightKg.coerceIn(20.0, 250.0) * 200.0).roundToInt().coerceIn(0, 0xFFFF)
        return byteArrayOf((raw and 0xFF).toByte(), ((raw ushr 8) and 0xFF).toByte())
    }

    /** Standard GATT Height (`0x2A8E`): uint16 little-endian in 1 cm increments. */
    fun encodeHeight(heightCm: Double): ByteArray {
        val raw = heightCm.coerceIn(80.0, 240.0).roundToInt().coerceIn(0, 0xFFFF)
        return byteArrayOf((raw and 0xFF).toByte(), ((raw ushr 8) and 0xFF).toByte())
    }

    fun encodeText(text: String): ByteArray {
        val effective = text.ifBlank { " " }
        return effective.toByteArray(Charsets.UTF_8)
    }

    /** LFOpen2 measurement unit (`ce78e85e`): `0x01` = Metric, `0x00` = Imperial. */
    fun encodeUnitMetric(): ByteArray = byteArrayOf(0x01)

    /** Matches `LfOpenDataSource.onConnected` console locale mapping (`zh-CN`, `zh-TW`, `en-GB`, `en`, etc.). */
    fun encodeLanguage(locale: Locale = Locale.getDefault()): ByteArray {
        val code = when (locale.language) {
            "zh" -> if (
                locale.toString().contains("Hant", ignoreCase = true) ||
                locale.country in setOf("TW", "HK", "MO")
            ) {
                "zh-TW"
            } else {
                "zh-CN"
            }
            "en" -> if (locale.country == "GB") "en-GB" else "en"
            else -> locale.language.ifBlank { "en" }
        }
        return code.toByteArray(Charsets.UTF_8)
    }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun encodeClientMessage(code: Byte): ByteArray = byteArrayOf(code)

    /** Matches `com.lf.api.utils.ByteArrayHelper.getChecksum`: 8-bit modular byte sum. */
    fun checksum(data: ByteArray): Byte {
        var sum = 0
        for (b in data) {
            sum += b.toInt()
        }
        return sum.toByte()
    }

    /** Matches `LoginFlow.chunkPresetSummary`: `[0, chunkIdx, 0, totalChunks, checksum, ...payload]`. */
    fun encodePresetSummaryChunk(json: String = "[]"): ByteArray {
        val payload = json.toByteArray(Charsets.UTF_8)
        val out = ByteArray(5 + payload.size)
        out[0] = 0x00
        out[1] = 0x00
        out[2] = 0x00
        out[3] = 0x01
        out[4] = checksum(payload)
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }
}

/** Injectable GATT transport abstraction so [LifeFitnessLoginStateMachine] runs deterministically in JVM tests. */
interface LifeFitnessGattTransport {
    fun hasControlService(): Boolean
    fun enableControlNotifications()
    fun requestMtu(mtu: Int): Boolean
    fun hasCharacteristic(serviceUuid: UUID, charUuid: UUID): Boolean
    fun writeCharacteristic(serviceUuid: UUID, charUuid: UUID, payload: ByteArray, writeType: Int): Int
    fun scheduleTimeout(delayMs: Long, action: () -> Unit): Any
    fun cancelTimeout(token: Any)
    fun log(message: String)
    fun notifyComplete()
}

/**
 * Pure LFOpen2 login & user-data handshake state machine matching `com.lf.ble.lfopen2.workflows.LoginFlow`:
 * MTU 512 -> `CLIENT_MESSAGE(0x01)` -> console confirm `0x07` -> `fb694b91` user data + `PRESET_SUMMARY("[]")`
 * -> `CLIENT_MESSAGE(0x02)` -> console complete `0x04 0x01`.
 */
class LifeFitnessLoginStateMachine(
    private val transport: LifeFitnessGattTransport,
    private val profile: UserProfile,
    private val locale: Locale = Locale.getDefault(),
) {
    enum class State {
        IDLE,
        REQUESTING_MTU,
        SENDING_LOGIN_START,
        WAITING_LOGIN_CONFIRM,
        SENDING_USER_DATA,
        SENDING_DATA_COMPLETE,
        WAITING_LOGIN_COMPLETE,
        COMPLETED,
        CANCELLED,
    }

    private data class WriteOp(
        val serviceUuid: UUID,
        val charUuid: UUID,
        val payload: ByteArray,
        val writeType: Int,
    )

    var state: State = State.IDLE
        private set

    var gotConfirm: Boolean = false
        private set

    var gotComplete: Boolean = false
        private set

    private var hasControl: Boolean = false
    private var pendingTimer: Any? = null
    private var userDataQueue: ArrayDeque<WriteOp> = ArrayDeque()
    private var expectedWriteUuid: UUID? = null
    private var currentUserOp: WriteOp? = null

    fun isFinished(): Boolean = state == State.COMPLETED || state == State.CANCELLED

    fun start() {
        if (state != State.IDLE) return
        hasControl = transport.hasControlService()
        userDataQueue = buildUserDataQueue(profile, includePresetSummary = hasControl)
        if (!hasControl) {
            beginUserDataStage()
            return
        }
        transport.enableControlNotifications()
        state = State.REQUESTING_MTU
        armTimeout(MTU_TIMEOUT_MS) {
            if (state == State.REQUESTING_MTU) {
                beginLoginStart()
            }
        }
        if (!transport.requestMtu(TARGET_MTU)) {
            cancelTimer()
            armTimeout(SHORT_STEP_MS) {
                if (state == State.REQUESTING_MTU) {
                    beginLoginStart()
                }
            }
        }
    }

    fun onMtuChanged(mtu: Int, status: Int) {
        if (state != State.REQUESTING_MTU) return
        cancelTimer()
        transport.log("ftms life-fitness mtu=$mtu status=$status")
        beginLoginStart()
    }

    fun onCharacteristicWrite(charUuid: UUID?, status: Int) {
        if (isFinished()) return
        when (state) {
            State.SENDING_LOGIN_START -> {
                if (charUuid != null && charUuid != FtmsUuids.LF_CLIENT_MESSAGE) return
                cancelTimer()
                if (status != 0) {
                    transport.log("ftms life-fitness login-start write status=$status")
                }
                enterWaitingConfirm()
            }

            State.SENDING_USER_DATA -> {
                if (expectedWriteUuid != null && charUuid != null && charUuid != expectedWriteUuid) return
                cancelTimer()
                expectedWriteUuid = null
                currentUserOp = null
                sendNextUserData()
            }

            State.SENDING_DATA_COMPLETE -> {
                if (charUuid != null && charUuid != FtmsUuids.LF_CLIENT_MESSAGE) return
                cancelTimer()
                if (status != 0) {
                    transport.log("ftms life-fitness data-complete write status=$status")
                }
                enterWaitingComplete()
            }

            else -> Unit
        }
    }

    fun onCharacteristicChanged(charUuid: UUID, value: ByteArray) {
        if (isFinished()) return
        if (charUuid != FtmsUuids.LF_CONSOLE_NOTIFICATION && charUuid != FtmsUuids.LF_CURRENT_STATE) {
            return
        }
        transport.log(
            "ftms life-fitness notify uuid=${charUuid.toString().take(8)} " +
                "state=$state hex=${LifeFitnessUserDataCodec.toHex(value)}",
        )
        if (value.isNotEmpty() && value[0] == 0x07.toByte()) {
            gotConfirm = true
            if (state == State.WAITING_LOGIN_CONFIRM) {
                cancelTimer()
                beginUserDataStage()
            }
        } else if (value.size >= 2 && value[0] == 0x04.toByte()) {
            if (value[1] == 0x01.toByte()) {
                gotComplete = true
                if (state == State.WAITING_LOGIN_COMPLETE) {
                    cancelTimer()
                    finish()
                }
            } else if (value[1] == 0x00.toByte()) {
                transport.log("ftms life-fitness login rejected by console (0400)")
            }
        }
    }

    fun cancel() {
        if (isFinished()) return
        cancelTimer()
        state = State.CANCELLED
    }

    private fun beginLoginStart(attempt: Int = 0) {
        state = State.SENDING_LOGIN_START
        if (!transport.hasControlService() ||
            !transport.hasCharacteristic(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE, FtmsUuids.LF_CLIENT_MESSAGE)
        ) {
            beginUserDataStage()
            return
        }
        val payload = LifeFitnessUserDataCodec.encodeClientMessage(LifeFitnessUserDataCodec.CLIENT_MSG_START_LOGIN)
        armTimeout(CONTROL_WRITE_TIMEOUT_MS) {
            if (state == State.SENDING_LOGIN_START) {
                enterWaitingConfirm()
            }
        }
        val rc = transport.writeCharacteristic(
            FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE,
            FtmsUuids.LF_CLIENT_MESSAGE,
            payload,
            WRITE_TYPE_DEFAULT,
        )
        if (rc != 0) {
            transport.log("ftms life-fitness login-start dispatch rc=$rc attempt=$attempt")
            cancelTimer()
            armTimeout(RETRY_FALLBACK_MS) {
                if (state == State.SENDING_LOGIN_START) {
                    if (attempt < MAX_WRITE_RETRIES) {
                        beginLoginStart(attempt + 1)
                    } else {
                        enterWaitingConfirm()
                    }
                }
            }
        }
    }

    private fun enterWaitingConfirm() {
        if (gotConfirm) {
            beginUserDataStage()
            return
        }
        state = State.WAITING_LOGIN_CONFIRM
        armTimeout(NOTIFY_TIMEOUT_MS) {
            if (state == State.WAITING_LOGIN_CONFIRM) {
                transport.log("ftms life-fitness login-confirm timeout; continuing")
                beginUserDataStage()
            }
        }
    }

    private fun beginUserDataStage() {
        state = State.SENDING_USER_DATA
        sendNextUserData()
    }

    private fun sendNextUserData() {
        while (userDataQueue.isNotEmpty()) {
            val op = userDataQueue.removeFirst()
            if (!transport.hasCharacteristic(op.serviceUuid, op.charUuid)) continue
            dispatchUserDataOp(op, attempt = 0)
            return
        }
        if (hasControl) {
            beginDataComplete()
        } else {
            finish()
        }
    }

    private fun dispatchUserDataOp(op: WriteOp, attempt: Int) {
        currentUserOp = op
        expectedWriteUuid = op.charUuid
        armTimeout(USER_DATA_WRITE_TIMEOUT_MS) {
            if (state == State.SENDING_USER_DATA && currentUserOp === op) {
                expectedWriteUuid = null
                currentUserOp = null
                sendNextUserData()
            }
        }
        val rc = transport.writeCharacteristic(op.serviceUuid, op.charUuid, op.payload, op.writeType)
        if (rc != 0) {
            transport.log("ftms life-fitness user-data dispatch uuid=${op.charUuid.toString().take(8)} rc=$rc attempt=$attempt")
            cancelTimer()
            armTimeout(RETRY_FALLBACK_MS) {
                if (state == State.SENDING_USER_DATA && currentUserOp === op) {
                    if (attempt < MAX_WRITE_RETRIES) {
                        dispatchUserDataOp(op, attempt + 1)
                    } else {
                        expectedWriteUuid = null
                        currentUserOp = null
                        sendNextUserData()
                    }
                }
            }
        }
    }

    private fun beginDataComplete(attempt: Int = 0) {
        state = State.SENDING_DATA_COMPLETE
        if (!transport.hasCharacteristic(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE, FtmsUuids.LF_CLIENT_MESSAGE)) {
            finish()
            return
        }
        val payload = LifeFitnessUserDataCodec.encodeClientMessage(LifeFitnessUserDataCodec.CLIENT_MSG_DATA_COMPLETE)
        armTimeout(CONTROL_WRITE_TIMEOUT_MS) {
            if (state == State.SENDING_DATA_COMPLETE) {
                enterWaitingComplete()
            }
        }
        val rc = transport.writeCharacteristic(
            FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE,
            FtmsUuids.LF_CLIENT_MESSAGE,
            payload,
            WRITE_TYPE_DEFAULT,
        )
        if (rc != 0) {
            transport.log("ftms life-fitness data-complete dispatch rc=$rc attempt=$attempt")
            cancelTimer()
            armTimeout(RETRY_FALLBACK_MS) {
                if (state == State.SENDING_DATA_COMPLETE) {
                    if (attempt < MAX_WRITE_RETRIES) {
                        beginDataComplete(attempt + 1)
                    } else {
                        enterWaitingComplete()
                    }
                }
            }
        }
    }

    private fun enterWaitingComplete() {
        if (gotComplete) {
            finish()
            return
        }
        state = State.WAITING_LOGIN_COMPLETE
        armTimeout(NOTIFY_TIMEOUT_MS) {
            if (state == State.WAITING_LOGIN_COMPLETE) {
                transport.log("ftms life-fitness login-complete timeout; subscribing FTMS")
                finish()
            }
        }
    }

    private fun finish() {
        if (isFinished()) return
        cancelTimer()
        state = State.COMPLETED
        transport.log("ftms life-fitness handshake finished (confirm=$gotConfirm complete=$gotComplete)")
        transport.notifyComplete()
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

    private fun buildUserDataQueue(profile: UserProfile, includePresetSummary: Boolean): ArrayDeque<WriteOp> {
        val queue = ArrayDeque<WriteOp>()
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_FIRST_NAME,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_FIRST_NAME),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_LAST_NAME,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_LAST_NAME),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_EMAIL,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_EMAIL),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_AGE,
            LifeFitnessUserDataCodec.encodeAge(profile.age),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_GENDER,
            LifeFitnessUserDataCodec.encodeGender(profile.male),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_LANGUAGE,
            LifeFitnessUserDataCodec.encodeLanguage(locale),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_HMAC,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_HMAC_TOKEN),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_MEASUREMENT_UNIT,
            LifeFitnessUserDataCodec.encodeUnitMetric(),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_WEIGHT,
            LifeFitnessUserDataCodec.encodeWeight(profile.targetKg),
            WRITE_TYPE_NO_RESPONSE,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_HEIGHT,
            LifeFitnessUserDataCodec.encodeHeight(profile.heightCm),
            WRITE_TYPE_NO_RESPONSE,
        )
        if (includePresetSummary) {
            queue += WriteOp(
                FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE,
                FtmsUuids.LF_PRESET_SUMMARY,
                LifeFitnessUserDataCodec.encodePresetSummaryChunk("[]"),
                WRITE_TYPE_DEFAULT,
            )
        }
        return queue
    }

    companion object {
        const val WRITE_TYPE_NO_RESPONSE = 1
        const val WRITE_TYPE_DEFAULT = 2
        const val TARGET_MTU = 512
        const val MTU_TIMEOUT_MS = 800L
        const val CONTROL_WRITE_TIMEOUT_MS = 600L
        const val USER_DATA_WRITE_TIMEOUT_MS = 400L
        const val NOTIFY_TIMEOUT_MS = 2500L
        const val SHORT_STEP_MS = 50L
        const val RETRY_FALLBACK_MS = 100L
        const val MAX_WRITE_RETRIES = 2
    }
}

/** Coordinates LFOpen2 console login & User Data sync for Life Fitness consoles (`fb694b90` / `fb694b91`). */
@SuppressLint("MissingPermission")
object LifeFitnessPlugin : FtmsVendorPlugin {
    private val DEFAULT_PROFILE = UserProfile(age = 30, male = true, targetKg = 70.0, heightCm = 175.0)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var activeGatt: BluetoothGatt? = null

    @Volatile
    private var activeMachine: LifeFitnessLoginStateMachine? = null

    override fun matches(gatt: BluetoothGatt): Boolean =
        gatt.getService(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE) != null ||
            gatt.getService(FtmsUuids.LIFE_FITNESS_SERVICE) != null

    override fun onConnected(gatt: BluetoothGatt, profile: UserProfile?) {
        startHandshake(gatt, profile) {}
    }

    fun startHandshake(
        gatt: BluetoothGatt,
        profile: UserProfile?,
        onComplete: () -> Unit,
    ) {
        if (!matches(gatt)) {
            onComplete()
            return
        }
        val effectiveProfile = profile ?: DEFAULT_PROFILE
        runOnMain {
            activeMachine?.cancel()
            activeGatt = gatt
            val transport = AndroidGattTransport(gatt, mainHandler) {
                if (activeGatt === gatt) {
                    activeMachine = null
                    activeGatt = null
                }
                onComplete()
            }
            val machine = LifeFitnessLoginStateMachine(transport, effectiveProfile)
            activeMachine = machine
            BridgeLog.i("ftms life-fitness handshake started")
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

    fun onCharacteristicWrite(gatt: BluetoothGatt?, charUuid: UUID?, status: Int): Boolean {
        val machine = activeMachine ?: return false
        if (gatt == null || gatt !== activeGatt || machine.isFinished()) return false
        runOnMain {
            if (activeGatt === gatt && activeMachine === machine) {
                machine.onCharacteristicWrite(charUuid, status)
            }
        }
        return true
    }

    fun onCharacteristicChanged(gatt: BluetoothGatt?, charUuid: UUID?, value: ByteArray?) {
        val machine = activeMachine ?: return
        if (gatt == null || charUuid == null || value == null || gatt !== activeGatt || machine.isFinished()) {
            return
        }
        val copy = value.clone()
        runOnMain {
            if (activeGatt === gatt && activeMachine === machine) {
                machine.onCharacteristicChanged(charUuid, copy)
            }
        }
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
        private val onDone: () -> Unit,
    ) : LifeFitnessGattTransport {
        override fun hasControlService(): Boolean =
            gatt.getService(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE) != null

        override fun enableControlNotifications() {
            val service = gatt.getService(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE) ?: return
            val notifyUuids = listOf(
                FtmsUuids.LF_CURRENT_STATE,
                FtmsUuids.LF_WORKOUT_SUMMARY,
                FtmsUuids.LF_CLIENT_MESSAGE,
                FtmsUuids.LF_CONSOLE_NOTIFICATION,
            )
            for (uuid in notifyUuids) {
                val char = service.getCharacteristic(uuid) ?: continue
                runCatching { gatt.setCharacteristicNotification(char, true) }
            }
        }

        override fun requestMtu(mtu: Int): Boolean =
            runCatching { gatt.requestMtu(mtu) }.getOrDefault(false)

        override fun hasCharacteristic(serviceUuid: UUID, charUuid: UUID): Boolean =
            gatt.getService(serviceUuid)?.getCharacteristic(charUuid) != null

        override fun writeCharacteristic(
            serviceUuid: UUID,
            charUuid: UUID,
            payload: ByteArray,
            writeType: Int,
        ): Int {
            val char = gatt.getService(serviceUuid)?.getCharacteristic(charUuid) ?: return -1
            val effectiveType = when {
                writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE &&
                    (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                else -> writeType
            }
            return runCatching {
                gatt.writeCharacteristic(char, payload, effectiveType)
            }.getOrDefault(-1)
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

        override fun notifyComplete() {
            onDone()
        }
    }
}
