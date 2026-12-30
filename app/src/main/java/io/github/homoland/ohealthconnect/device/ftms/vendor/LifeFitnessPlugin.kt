package io.github.homoland.ohealthconnect.device.ftms.vendor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.os.Handler
import io.github.homoland.ohealthconnect.BridgeFormat
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import java.security.MessageDigest
import java.util.EnumSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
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

    fun toHex(bytes: ByteArray): String = BridgeFormat.toHex(bytes)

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
    fun findControlNotifyUuids(): List<UUID>
    fun enableNotificationCccd(serviceUuid: UUID, charUuid: UUID): Int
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
 * MTU 512 -> serialized 0x2902 CCCDs -> `CLIENT_MESSAGE(0x01)` -> console confirm `0x07` ->
 * `fb694b91` user data + `PRESET_SUMMARY("[]")` -> `CLIENT_MESSAGE(0x02)` -> console complete `0x04 0x01`.
 */
class LifeFitnessLoginStateMachine(
    private val transport: LifeFitnessGattTransport,
    private val profile: UserProfile,
    private val locale: Locale = Locale.getDefault(),
    private val initialMtu: Int = 23,
) {
    enum class State {
        IDLE,
        REQUESTING_MTU,
        ENABLING_NOTIFICATIONS,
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

    @Volatile
    var state: State = State.IDLE
        private set

    var gotConfirm: Boolean = false
        private set

    var gotComplete: Boolean = false
        private set

    var negotiatedMtu: Int = initialMtu.coerceAtLeast(23)
        private set

    enum class InFlightOp {
        MTU,
        DESCRIPTOR_WRITE,
        CHAR_WRITE,
    }

    private var hasControl: Boolean = false
    private var consoleNotifyCccdOk: Boolean = false
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var pendingTimer: Any? = null

    private val inFlightOps: EnumSet<InFlightOp> = EnumSet.noneOf(InFlightOp::class.java)
    private val notifyQueue: ArrayDeque<UUID> = ArrayDeque()
    private var expectedDescriptorUuid: UUID? = null
    private var userDataQueue: ArrayDeque<WriteOp> = ArrayDeque()
    private var expectedWriteUuid: UUID? = null
    private var currentUserOp: WriteOp? = null

    fun isFinished(): Boolean = cancelled.get() || state == State.COMPLETED || state == State.CANCELLED

    fun hasInFlightGattOp(): Boolean = synchronized(inFlightOps) { inFlightOps.isNotEmpty() }

    fun onSettlingGattCallback(
        isMtu: Boolean = false,
        isWrite: Boolean = false,
        isDescriptorWrite: Boolean = false,
    ) {
        synchronized(inFlightOps) {
            if (isMtu) inFlightOps.remove(InFlightOp.MTU)
            if (isWrite) inFlightOps.remove(InFlightOp.CHAR_WRITE)
            if (isDescriptorWrite) inFlightOps.remove(InFlightOp.DESCRIPTOR_WRITE)
        }
    }

    fun requestCancel() {
        cancelled.set(true)
    }

    fun start() {
        if (cancelled.get() || state != State.IDLE) return
        consoleNotifyCccdOk = false
        hasControl = transport.hasControlService()
        userDataQueue = buildUserDataQueue(profile, includePresetSummary = hasControl)
        val afterMtu = {
            if (!cancelled.get()) {
                if (hasControl) {
                    beginEnablingNotifications()
                } else {
                    beginUserDataStage()
                }
            }
        }
        if (negotiatedMtu > 23) {
            transport.log("ftms life-fitness reusing cached mtu=$negotiatedMtu")
            afterMtu()
            return
        }
        beginMtuRequest(attempt = 0, afterMtu = afterMtu)
    }

    private fun beginMtuRequest(attempt: Int, afterMtu: () -> Unit) {
        if (isFinished()) return
        state = State.REQUESTING_MTU
        armTimeout(MTU_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.REQUESTING_MTU) {
                afterMtu()
            }
        }
        if (transport.requestMtu(TARGET_MTU)) {
            synchronized(inFlightOps) { inFlightOps.add(InFlightOp.MTU) }
        } else {
            cancelTimer()
            if (attempt < MAX_MTU_RETRIES) {
                transport.log("ftms life-fitness requestMtu=false attempt=$attempt; retrying")
                armTimeout(MTU_RETRY_DELAY_MS) {
                    if (!cancelled.get() && state == State.REQUESTING_MTU) {
                        beginMtuRequest(attempt + 1, afterMtu)
                    }
                }
            } else {
                armTimeout(SHORT_STEP_MS) {
                    if (!cancelled.get() && state == State.REQUESTING_MTU) {
                        afterMtu()
                    }
                }
            }
        }
    }

    fun onMtuChanged(mtu: Int, status: Int) {
        synchronized(inFlightOps) { inFlightOps.remove(InFlightOp.MTU) }
        if (mtu > 23 && status == 0) {
            negotiatedMtu = mtu
        }
        if (cancelled.get() || state != State.REQUESTING_MTU) return
        cancelTimer()
        transport.log("ftms life-fitness mtu=$mtu status=$status")
        if (hasControl) {
            beginEnablingNotifications()
        } else {
            beginUserDataStage()
        }
    }

    fun onDescriptorWrite(charUuid: UUID?, status: Int) {
        synchronized(inFlightOps) { inFlightOps.remove(InFlightOp.DESCRIPTOR_WRITE) }
        if (cancelled.get() || state != State.ENABLING_NOTIFICATIONS) return
        if (expectedDescriptorUuid != null && charUuid != null && charUuid != expectedDescriptorUuid) return
        cancelTimer()
        if (status != 0) {
            transport.log("ftms life-fitness cccd write uuid=${expectedDescriptorUuid?.toString()?.take(8)} status=$status")
        } else if (charUuid == FtmsUuids.LF_CONSOLE_NOTIFICATION) {
            consoleNotifyCccdOk = true
        }
        expectedDescriptorUuid = null
        sendNextNotificationCccd()
    }

    fun onCharacteristicWrite(charUuid: UUID?, status: Int) {
        synchronized(inFlightOps) { inFlightOps.remove(InFlightOp.CHAR_WRITE) }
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
                if (status != 0) {
                    transport.log("ftms life-fitness user-data write uuid=${expectedWriteUuid?.toString()?.take(8)} status=$status")
                }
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
                transport.log("ftms life-fitness login rejected by console (0400) at state=$state")
                if (state == State.SENDING_LOGIN_START ||
                    state == State.WAITING_LOGIN_CONFIRM ||
                    state == State.SENDING_USER_DATA ||
                    state == State.SENDING_DATA_COMPLETE ||
                    state == State.WAITING_LOGIN_COMPLETE
                ) {
                    cancelTimer()
                    finish()
                }
            }
        }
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

    private fun retryLimitForCode(rc: Int): Int =
        if (rc == BUSY_STATUS_CODE) MAX_BUSY_RETRIES else MAX_WRITE_RETRIES

    private fun retryDelayForCode(rc: Int): Long =
        if (rc == BUSY_STATUS_CODE) BUSY_RETRY_DELAY_MS else RETRY_FALLBACK_MS

    private fun isRequiredControlCccd(charUuid: UUID): Boolean =
        charUuid == FtmsUuids.LF_CONSOLE_NOTIFICATION || charUuid == FtmsUuids.LF_CURRENT_STATE

    private fun beginEnablingNotifications() {
        if (isFinished()) return
        notifyQueue.clear()
        expectedDescriptorUuid = null
        notifyQueue.addAll(transport.findControlNotifyUuids())
        if (notifyQueue.isEmpty()) {
            beginLoginStart()
            return
        }
        state = State.ENABLING_NOTIFICATIONS
        sendNextNotificationCccd()
    }

    private fun sendNextNotificationCccd() {
        if (isFinished() || state != State.ENABLING_NOTIFICATIONS) return
        if (notifyQueue.isEmpty()) {
            expectedDescriptorUuid = null
            beginLoginStart()
            return
        }
        val uuid = notifyQueue.removeFirst()
        dispatchNotificationCccd(uuid, attempt = 0)
    }

    private fun dispatchNotificationCccd(charUuid: UUID, attempt: Int) {
        if (isFinished() || state != State.ENABLING_NOTIFICATIONS) return
        expectedDescriptorUuid = charUuid
        armTimeout(CCCD_WRITE_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.ENABLING_NOTIFICATIONS && expectedDescriptorUuid == charUuid) {
                transport.log("ftms life-fitness cccd timeout uuid=${charUuid.toString().take(8)}")
                expectedDescriptorUuid = null
                sendNextNotificationCccd()
            }
        }
        val rc = transport.enableNotificationCccd(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE, charUuid)
        if (rc == 0) {
            synchronized(inFlightOps) { inFlightOps.add(InFlightOp.DESCRIPTOR_WRITE) }
        } else {
            transport.log("ftms life-fitness cccd dispatch uuid=${charUuid.toString().take(8)} rc=$rc attempt=$attempt")
            cancelTimer()
            val maxRetries = retryLimitForCode(rc)
            val delayMs = retryDelayForCode(rc)
            armTimeout(delayMs) {
                if (!cancelled.get() && state == State.ENABLING_NOTIFICATIONS && expectedDescriptorUuid == charUuid) {
                    if (attempt < maxRetries) {
                        dispatchNotificationCccd(charUuid, attempt + 1)
                    } else {
                        if (isRequiredControlCccd(charUuid)) {
                            transport.log("ftms life-fitness required control cccd exhausted uuid=${charUuid.toString().take(8)} rc=$rc")
                        }
                        expectedDescriptorUuid = null
                        sendNextNotificationCccd()
                    }
                }
            }
        }
    }

    private fun beginLoginStart(attempt: Int = 0) {
        if (isFinished()) return
        state = State.SENDING_LOGIN_START
        if (!transport.hasControlService() ||
            !transport.hasCharacteristic(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE, FtmsUuids.LF_CLIENT_MESSAGE)
        ) {
            beginUserDataStage()
            return
        }
        val payload = LifeFitnessUserDataCodec.encodeClientMessage(LifeFitnessUserDataCodec.CLIENT_MSG_START_LOGIN)
        armTimeout(CONTROL_WRITE_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.SENDING_LOGIN_START) {
                enterWaitingConfirm()
            }
        }
        val rc = transport.writeCharacteristic(
            FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE,
            FtmsUuids.LF_CLIENT_MESSAGE,
            payload,
            WRITE_TYPE_DEFAULT,
        )
        if (rc == 0) {
            synchronized(inFlightOps) { inFlightOps.add(InFlightOp.CHAR_WRITE) }
        } else {
            transport.log("ftms life-fitness login-start dispatch rc=$rc attempt=$attempt")
            cancelTimer()
            val maxRetries = retryLimitForCode(rc)
            val delayMs = retryDelayForCode(rc)
            armTimeout(delayMs) {
                if (!cancelled.get() && state == State.SENDING_LOGIN_START) {
                    if (attempt < maxRetries) {
                        beginLoginStart(attempt + 1)
                    } else {
                        enterWaitingConfirm()
                    }
                }
            }
        }
    }

    private fun enterWaitingConfirm() {
        if (isFinished()) return
        if (gotConfirm) {
            beginUserDataStage()
            return
        }
        state = State.WAITING_LOGIN_CONFIRM
        armTimeout(NOTIFY_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.WAITING_LOGIN_CONFIRM) {
                transport.log("ftms life-fitness login-confirm timeout (notifyCccdOk=$consoleNotifyCccdOk); skipping user-data writes")
                finish()
            }
        }
    }

    private fun beginUserDataStage() {
        if (isFinished()) return
        state = State.SENDING_USER_DATA
        sendNextUserData()
    }

    private fun sendNextUserData() {
        if (isFinished() || state != State.SENDING_USER_DATA) return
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
        if (isFinished() || state != State.SENDING_USER_DATA) return
        currentUserOp = op
        expectedWriteUuid = op.charUuid
        val maxAttrPayload = (negotiatedMtu - 3).coerceAtLeast(20)
        val safeWriteType = if (op.writeType == WRITE_TYPE_NO_RESPONSE && op.payload.size > maxAttrPayload) {
            WRITE_TYPE_DEFAULT
        } else {
            op.writeType
        }
        armTimeout(USER_DATA_WRITE_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.SENDING_USER_DATA && currentUserOp === op) {
                expectedWriteUuid = null
                currentUserOp = null
                sendNextUserData()
            }
        }
        val rc = transport.writeCharacteristic(op.serviceUuid, op.charUuid, op.payload, safeWriteType)
        if (rc == 0) {
            synchronized(inFlightOps) { inFlightOps.add(InFlightOp.CHAR_WRITE) }
        } else {
            transport.log("ftms life-fitness user-data dispatch uuid=${op.charUuid.toString().take(8)} rc=$rc attempt=$attempt")
            cancelTimer()
            val maxRetries = retryLimitForCode(rc)
            val delayMs = retryDelayForCode(rc)
            armTimeout(delayMs) {
                if (!cancelled.get() && state == State.SENDING_USER_DATA && currentUserOp === op) {
                    if (attempt < maxRetries) {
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
        if (isFinished()) return
        state = State.SENDING_DATA_COMPLETE
        if (!transport.hasCharacteristic(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE, FtmsUuids.LF_CLIENT_MESSAGE)) {
            finish()
            return
        }
        val payload = LifeFitnessUserDataCodec.encodeClientMessage(LifeFitnessUserDataCodec.CLIENT_MSG_DATA_COMPLETE)
        armTimeout(CONTROL_WRITE_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.SENDING_DATA_COMPLETE) {
                enterWaitingComplete()
            }
        }
        val rc = transport.writeCharacteristic(
            FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE,
            FtmsUuids.LF_CLIENT_MESSAGE,
            payload,
            WRITE_TYPE_DEFAULT,
        )
        if (rc == 0) {
            synchronized(inFlightOps) { inFlightOps.add(InFlightOp.CHAR_WRITE) }
        } else {
            transport.log("ftms life-fitness data-complete dispatch rc=$rc attempt=$attempt")
            cancelTimer()
            val maxRetries = retryLimitForCode(rc)
            val delayMs = retryDelayForCode(rc)
            armTimeout(delayMs) {
                if (!cancelled.get() && state == State.SENDING_DATA_COMPLETE) {
                    if (attempt < maxRetries) {
                        beginDataComplete(attempt + 1)
                    } else {
                        enterWaitingComplete()
                    }
                }
            }
        }
    }

    private fun enterWaitingComplete() {
        if (isFinished()) return
        if (gotComplete) {
            finish()
            return
        }
        state = State.WAITING_LOGIN_COMPLETE
        armTimeout(NOTIFY_TIMEOUT_MS) {
            if (!cancelled.get() && state == State.WAITING_LOGIN_COMPLETE) {
                transport.log("ftms life-fitness login-complete timeout; subscribing FTMS")
                finish()
            }
        }
    }

    private fun finish() {
        if (isFinished()) return
        cancelTimer()
        state = State.COMPLETED
        if (cancelled.get()) return
        transport.log("ftms life-fitness handshake finished (confirm=$gotConfirm complete=$gotComplete)")
        transport.notifyComplete()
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

    private fun buildUserDataQueue(profile: UserProfile, includePresetSummary: Boolean): ArrayDeque<WriteOp> {
        val queue = ArrayDeque<WriteOp>()
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_FIRST_NAME,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_FIRST_NAME),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_LAST_NAME,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_LAST_NAME),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_EMAIL,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_EMAIL),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_AGE,
            LifeFitnessUserDataCodec.encodeAge(profile.age),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_GENDER,
            LifeFitnessUserDataCodec.encodeGender(profile.male),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_LANGUAGE,
            LifeFitnessUserDataCodec.encodeLanguage(locale),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_HMAC,
            LifeFitnessUserDataCodec.encodeText(LifeFitnessUserDataCodec.DEFAULT_HMAC_TOKEN),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_MEASUREMENT_UNIT,
            LifeFitnessUserDataCodec.encodeUnitMetric(),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_WEIGHT,
            LifeFitnessUserDataCodec.encodeWeight(profile.targetKg),
            WRITE_TYPE_DEFAULT,
        )
        queue += WriteOp(
            FtmsUuids.LIFE_FITNESS_SERVICE,
            FtmsUuids.USER_HEIGHT,
            LifeFitnessUserDataCodec.encodeHeight(profile.heightCm),
            WRITE_TYPE_DEFAULT,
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
        const val BUSY_STATUS_CODE = 201
        const val TARGET_MTU = 512
        const val MTU_TIMEOUT_MS = 2000L
        const val CCCD_WRITE_TIMEOUT_MS = 1000L
        const val CONTROL_WRITE_TIMEOUT_MS = 1500L
        const val USER_DATA_WRITE_TIMEOUT_MS = 1200L
        const val NOTIFY_TIMEOUT_MS = 3000L
        const val SHORT_STEP_MS = 50L
        const val MTU_RETRY_DELAY_MS = 150L
        const val MAX_MTU_RETRIES = 2
        const val RETRY_FALLBACK_MS = 100L
        const val MAX_WRITE_RETRIES = 2
        const val BUSY_RETRY_DELAY_MS = 150L
        const val MAX_BUSY_RETRIES = 12
    }
}

/** Provides LFOpen2 console login & User Data sync for Life Fitness consoles (`fb694b90` / `fb694b91`). */
@SuppressLint("MissingPermission")
object LifeFitnessPlugin : FtmsGattHandshakeProvider {
    private val DEFAULT_PROFILE = UserProfile(age = 30, male = true, targetKg = 70.0, heightCm = 175.0)

    override val name: String = "life-fitness"

    override fun matches(gatt: BluetoothGatt): Boolean =
        gatt.getService(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE) != null ||
            gatt.getService(FtmsUuids.LIFE_FITNESS_SERVICE) != null

    override fun needsUserProfile(): Boolean = true

    private val CONTROL_NOTIFY_ORDER = listOf(
        FtmsUuids.LF_CONSOLE_NOTIFICATION,
        FtmsUuids.LF_CURRENT_STATE,
        FtmsUuids.LF_WORKOUT_SUMMARY,
        FtmsUuids.LF_CLIENT_MESSAGE,
    )

    private val OWNED_WRITE_UUIDS = setOf(
        FtmsUuids.LF_CLIENT_MESSAGE,
        FtmsUuids.LF_PRESET_SUMMARY,
        FtmsUuids.USER_FIRST_NAME,
        FtmsUuids.USER_LAST_NAME,
        FtmsUuids.USER_EMAIL,
        FtmsUuids.USER_AGE,
        FtmsUuids.USER_GENDER,
        FtmsUuids.USER_LANGUAGE,
        FtmsUuids.USER_HMAC,
        FtmsUuids.USER_MEASUREMENT_UNIT,
        FtmsUuids.USER_WEIGHT,
        FtmsUuids.USER_HEIGHT,
    )

    private val OWNED_DESCRIPTOR_WRITE_UUIDS = CONTROL_NOTIFY_ORDER.toSet()

    override fun createSession(
        gatt: BluetoothGatt,
        handler: Handler,
        profile: UserProfile?,
        isGattAlive: () -> Boolean,
        initialMtu: Int,
        onComplete: () -> Unit,
    ): FtmsGattHandshakeSession {
        val effectiveProfile = profile ?: DEFAULT_PROFILE
        val transport = AndroidGattTransport(gatt, handler, isGattAlive, onComplete)
        val machine = LifeFitnessLoginStateMachine(transport, effectiveProfile, initialMtu = initialMtu)
        return object : FtmsGattHandshakeSession {
            override val handlesWrite: Boolean = true
            override val handlesDescriptorWrite: Boolean = true

            override fun ownsWriteUuid(charUuid: UUID?): Boolean = charUuid in OWNED_WRITE_UUIDS
            override fun ownsDescriptorWriteUuid(charUuid: UUID?): Boolean = charUuid in OWNED_DESCRIPTOR_WRITE_UUIDS

            override fun start() {
                BridgeLog.i("ftms life-fitness handshake started")
                machine.start()
            }

            override fun onMtuChanged(mtu: Int, status: Int): Boolean {
                machine.onMtuChanged(mtu, status)
                return true
            }

            override fun onCharacteristicWrite(charUuid: UUID?, status: Int): Boolean {
                machine.onCharacteristicWrite(charUuid, status)
                return true
            }

            override fun onDescriptorWrite(charUuid: UUID?, status: Int): Boolean {
                machine.onDescriptorWrite(charUuid, status)
                return true
            }

            override fun onCharacteristicChanged(charUuid: UUID, value: ByteArray) {
                machine.onCharacteristicChanged(charUuid, value)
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
                machine.onSettlingGattCallback(
                    isMtu = isMtu,
                    isWrite = isWrite,
                    isDescriptorWrite = isDescriptorWrite,
                )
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
        private val onDone: () -> Unit,
    ) : LifeFitnessGattTransport {
        @Volatile
        private var cancelled = false

        fun markCancelled() {
            cancelled = true
        }

        override fun hasControlService(): Boolean =
            !cancelled && gatt.getService(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE) != null

        override fun findControlNotifyUuids(): List<UUID> {
            val service = gatt.getService(FtmsUuids.LIFE_FITNESS_CONTROL_SERVICE) ?: return emptyList()
            return CONTROL_NOTIFY_ORDER.filter { uuid ->
                val char = service.getCharacteristic(uuid) ?: return@filter false
                val supportsNotify = (char.properties and
                    (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                supportsNotify && char.getDescriptor(FtmsUuids.CCCD) != null
            }
        }

        override fun enableNotificationCccd(serviceUuid: UUID, charUuid: UUID): Int {
            if (cancelled || !isGattAlive()) return -2
            val char = gatt.getService(serviceUuid)?.getCharacteristic(charUuid) ?: return -1
            val cccd = char.getDescriptor(FtmsUuids.CCCD) ?: return -1
            val value = if ((char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
            return runCatching {
                if (!gatt.setCharacteristicNotification(char, true)) return@runCatching -1
                gatt.writeDescriptor(cccd, value)
            }.onFailure { err ->
                BridgeLog.i("ftms life-fitness cccd write failed: ${err.javaClass.simpleName}")
            }.getOrDefault(-1)
        }

        override fun requestMtu(mtu: Int): Boolean {
            if (cancelled || !isGattAlive()) return false
            return runCatching { gatt.requestMtu(mtu) }.getOrDefault(false)
        }

        override fun hasCharacteristic(serviceUuid: UUID, charUuid: UUID): Boolean =
            !cancelled && gatt.getService(serviceUuid)?.getCharacteristic(charUuid) != null

        override fun writeCharacteristic(
            serviceUuid: UUID,
            charUuid: UUID,
            payload: ByteArray,
            writeType: Int,
        ): Int {
            if (cancelled || !isGattAlive()) return -2
            val char = gatt.getService(serviceUuid)?.getCharacteristic(charUuid) ?: return -1
            val effectiveType = when {
                writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT &&
                    (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE &&
                    (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 ->
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                else -> writeType
            }
            return runCatching {
                gatt.writeCharacteristic(char, payload, effectiveType)
            }.onFailure { err ->
                BridgeLog.i("ftms life-fitness char write failed: ${err.javaClass.simpleName}")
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
