package io.github.homoland.ohealthconnect.device.ftms

import android.bluetooth.BluetoothGatt
import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeLog
import io.github.homoland.ohealthconnect.device.UserProfile
import io.github.homoland.ohealthconnect.device.ftms.vendor.FtmsGattHandshakeProvider
import io.github.homoland.ohealthconnect.device.ftms.vendor.FtmsGattHandshakeSession
import io.github.homoland.ohealthconnect.device.ftms.vendor.LifeFitnessPlugin
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Pure JVM-testable coordinator core owning at most one active GATT handshake session. */
internal class FtmsCoordinatorCore<G : Any>(
    private val dispatchMain: (() -> Unit) -> Unit,
    private val clockMs: () -> Long,
    private val scheduleDelayMain: (Long, () -> Unit) -> Any = { _, _ -> Any() },
    private val cancelDelayMain: (Any) -> Unit = {},
) {
    constructor(dispatchMain: (() -> Unit) -> Unit) : this(dispatchMain, { System.currentTimeMillis() })
    constructor(dispatchMain: (() -> Unit) -> Unit, clockMs: () -> Long) : this(
        dispatchMain,
        clockMs,
        { _, _ -> Any() },
        {},
    )

    private class SettlingEntry(
        val session: FtmsGattHandshakeSession,
        val timerToken: Any,
        val onSettled: () -> Unit,
    )

    @Volatile
    var activeGatt: G? = null
        private set

    @Volatile
    var activeSession: FtmsGattHandshakeSession? = null
        private set

    private val absorbedGatts: MutableSet<G> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private val settlingSessions: MutableMap<G, SettlingEntry> =
        Collections.synchronizedMap(WeakHashMap())
    private val deferredHostCallbacks: MutableMap<G, MutableList<() -> Unit>> =
        Collections.synchronizedMap(WeakHashMap())

    private val generationLock = Any()
    private var pendingGatt: G? = null
    private var pendingGeneration: Long = 0L
    private var startGeneration: Long = 0L

    fun markAbsorbed(gatt: G) {
        absorbedGatts.add(gatt)
    }

    fun beginPending(gatt: G): Long = synchronized(generationLock) {
        absorbedGatts.add(gatt)
        pendingGatt = gatt
        pendingGeneration = ++startGeneration
        pendingGeneration
    }

    fun isCurrentGeneration(generation: Long): Boolean = synchronized(generationLock) {
        generation == startGeneration
    }

    fun clearPendingIf(gatt: G, generation: Long? = null) = synchronized(generationLock) {
        if (pendingGatt === gatt && (generation == null || pendingGeneration == generation)) {
            pendingGatt = null
        }
    }

    fun cancelPending(gatt: G?) = synchronized(generationLock) {
        if (gatt == null || gatt === pendingGatt || (pendingGatt == null && gatt === activeGatt)) {
            startGeneration++
        }
        if (gatt == null || gatt === pendingGatt) {
            pendingGatt = null
        }
    }

    fun start(gatt: G, session: FtmsGattHandshakeSession) {
        activeSession?.let { prev ->
            prev.requestCancel()
            prev.cancel()
        }
        cancelSettlingLocked(gatt)
        absorbedGatts.add(gatt)
        activeGatt = gatt
        activeSession = session
        clearPendingIf(gatt)
        session.start()
    }

    fun clearIfActive(gatt: G, session: FtmsGattHandshakeSession) {
        if (activeGatt === gatt && activeSession === session) {
            activeSession = null
            activeGatt = null
        }
    }

    fun finishOrSettle(
        gatt: G,
        session: FtmsGattHandshakeSession,
        generation: Long? = null,
        onSettled: () -> Unit,
    ) {
        clearIfActive(gatt, session)
        clearPendingIf(gatt, generation)
        if (!session.hasInFlightGattOp()) {
            onSettled()
            drainDeferred(gatt)
            return
        }
        lateinit var entry: SettlingEntry
        val token = scheduleDelayMain(GATT_SETTLE_TIMEOUT_MS) {
            val removed = synchronized(settlingSessions) {
                if (settlingSessions[gatt] === entry) settlingSessions.remove(gatt) else null
            }
            if (removed != null) {
                removed.onSettled()
                drainDeferred(gatt)
            }
        }
        entry = SettlingEntry(session, token, onSettled)
        synchronized(settlingSessions) {
            settlingSessions.put(gatt, entry)?.let { prev ->
                cancelDelayMain(prev.timerToken)
            }
        }
    }

    fun hasActiveSession(gatt: G?): Boolean {
        if (gatt == null) return false
        val session = activeSession ?: return false
        return gatt === activeGatt && !session.isFinished()
    }

    fun shouldDeferHostGattOp(gatt: G?): Boolean {
        if (gatt == null) return false
        return synchronized(generationLock) {
            pendingGatt === gatt || hasActiveSession(gatt) || synchronized(settlingSessions) {
                settlingSessions.containsKey(gatt)
            }
        }
    }

    fun onHostGattOpDeferred(gatt: G, resumeAction: () -> Unit): Boolean {
        val deferred = synchronized(generationLock) {
            if (!shouldDeferHostGattOp(gatt)) {
                false
            } else {
                synchronized(deferredHostCallbacks) {
                    deferredHostCallbacks.getOrPut(gatt) { mutableListOf() }.add(resumeAction)
                }
                true
            }
        }
        return deferred
    }

    fun drainDeferred(gatt: G) {
        if (shouldDeferHostGattOp(gatt)) return
        val actions = synchronized(deferredHostCallbacks) {
            deferredHostCallbacks.remove(gatt)?.toList().orEmpty()
        }
        for (action in actions) {
            runCatching { action() }
        }
    }

    private fun cancelSettlingLocked(gatt: G?) {
        synchronized(settlingSessions) {
            if (gatt == null) {
                settlingSessions.values.forEach { cancelDelayMain(it.timerToken) }
                settlingSessions.clear()
            } else {
                settlingSessions.remove(gatt)?.let { cancelDelayMain(it.timerToken) }
            }
        }
    }

    private fun handleSettlingCallback(
        gatt: G?,
        isMtu: Boolean = false,
        isRead: Boolean = false,
        isWrite: Boolean = false,
        isDescriptorWrite: Boolean = false,
    ) {
        if (gatt == null) return
        val completed = synchronized(settlingSessions) {
            val entry = settlingSessions[gatt] ?: return@synchronized null
            entry.session.onSettlingGattCallback(
                isMtu = isMtu,
                isRead = isRead,
                isWrite = isWrite,
                isDescriptorWrite = isDescriptorWrite,
            )
            if (!entry.session.hasInFlightGattOp()) {
                settlingSessions.remove(gatt)
                cancelDelayMain(entry.timerToken)
                entry
            } else {
                null
            }
        }
        if (completed != null) {
            dispatchMain {
                completed.onSettled()
                drainDeferred(gatt)
            }
        }
    }

    private fun shouldAbsorbPermanently(gatt: G?, charUuid: UUID? = null, isMtu: Boolean = false): Boolean {
        if (gatt == null || gatt !in absorbedGatts) return false
        return isMtu || (charUuid != null && charUuid in ABSORBABLE_HANDSHAKE_UUIDS)
    }

    fun onMtuChanged(gatt: G?, mtu: Int, status: Int): Boolean {
        handleSettlingCallback(gatt, isMtu = true)
        val session = activeSession
        if (session == null) {
            return shouldAbsorbPermanently(gatt, isMtu = true)
        }
        if (gatt == null || gatt !== activeGatt || session.isFinished()) {
            return shouldAbsorbPermanently(gatt, isMtu = true)
        }
        if (!session.handlesMtu) {
            return false
        }
        dispatchMain {
            if (activeGatt === gatt && activeSession === session && !session.isFinished()) {
                session.onMtuChanged(mtu, status)
            }
        }
        return true
    }

    fun onCharacteristicRead(gatt: G?, charUuid: UUID?, value: ByteArray?, status: Int): Boolean {
        if (charUuid == null || charUuid == FtmsUuids.FITNESS_MACHINE_FEATURE) {
            handleSettlingCallback(gatt, isRead = true)
        }
        val session = activeSession
        if (session == null) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        if (gatt == null || gatt !== activeGatt || session.isFinished() || !session.handlesRead) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        if (!session.ownsReadUuid(charUuid)) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        val copy = value?.clone()
        dispatchMain {
            if (activeGatt === gatt && activeSession === session && !session.isFinished()) {
                session.onCharacteristicRead(charUuid, copy, status)
            }
        }
        return true
    }

    fun onCharacteristicWrite(gatt: G?, charUuid: UUID?, status: Int): Boolean {
        if (charUuid == null || charUuid in ABSORBABLE_HANDSHAKE_UUIDS) {
            handleSettlingCallback(gatt, isWrite = true)
        }
        val session = activeSession
        if (session == null) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        if (gatt == null || gatt !== activeGatt || session.isFinished() || !session.handlesWrite) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        if (!session.ownsWriteUuid(charUuid)) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        dispatchMain {
            if (activeGatt === gatt && activeSession === session && !session.isFinished()) {
                session.onCharacteristicWrite(charUuid, status)
            }
        }
        return true
    }

    fun onDescriptorWrite(gatt: G?, charUuid: UUID?, status: Int): Boolean {
        if (charUuid == null || charUuid in ABSORBABLE_HANDSHAKE_UUIDS) {
            handleSettlingCallback(gatt, isDescriptorWrite = true)
        }
        val session = activeSession
        if (session == null) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        if (gatt == null || gatt !== activeGatt || session.isFinished() || !session.handlesDescriptorWrite) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        if (!session.ownsDescriptorWriteUuid(charUuid)) {
            return shouldAbsorbPermanently(gatt, charUuid = charUuid)
        }
        dispatchMain {
            if (activeGatt === gatt && activeSession === session && !session.isFinished()) {
                session.onDescriptorWrite(charUuid, status)
            }
        }
        return true
    }

    fun onCharacteristicChanged(gatt: G?, charUuid: UUID?, value: ByteArray?) {
        val session = activeSession ?: return
        if (gatt == null || charUuid == null || value == null || gatt !== activeGatt || session.isFinished()) return
        val copy = value.clone()
        dispatchMain {
            if (activeGatt === gatt && activeSession === session && !session.isFinished()) {
                session.onCharacteristicChanged(charUuid, copy)
            }
        }
    }

    fun cancel(gatt: G? = null) {
        val current = activeSession
        if ((gatt == null || gatt === activeGatt) && current != null) {
            current.requestCancel()
        }
        if (gatt == null) {
            absorbedGatts.clear()
            cancelSettlingLocked(null)
            val allDeferred = synchronized(deferredHostCallbacks) {
                val list = deferredHostCallbacks.values.flatten()
                deferredHostCallbacks.clear()
                list
            }
            allDeferred.forEach { runCatching { it() } }
        } else {
            absorbedGatts.remove(gatt)
            cancelSettlingLocked(gatt)
            drainDeferred(gatt)
        }
        dispatchMain {
            if (gatt == null || gatt === activeGatt) {
                activeSession?.takeIf { !it.isFinished() }?.cancel()
                activeSession = null
                activeGatt = null
            }
        }
    }

    companion object {
        const val GATT_SETTLE_TIMEOUT_MS = 1_500L
        private val ABSORBABLE_HANDSHAKE_UUIDS = setOf(
            FtmsUuids.FITNESS_MACHINE_FEATURE,
            FtmsUuids.LF_CURRENT_STATE,
            FtmsUuids.LF_CLIENT_MESSAGE,
            FtmsUuids.LF_WORKOUT_SUMMARY,
            FtmsUuids.LF_CONSOLE_NOTIFICATION,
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
    }
}

/** Coordinates pre-subscription vendor handshakes (Life Fitness) and standard FTMS init before OPPO Health CCCD setup. */
object FtmsHandshakeCoordinator {
    private val bgExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OHB-FTMS-Profile").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val mtuByGatt: MutableMap<BluetoothGatt, Int> = Collections.synchronizedMap(WeakHashMap())
    private val providers: List<FtmsGattHandshakeProvider> = listOf(
        LifeFitnessPlugin,
        StandardFtmsPreInit,
    )
    private val core = FtmsCoordinatorCore<BluetoothGatt>(
        dispatchMain = { block ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post(block)
            }
        },
        clockMs = { System.currentTimeMillis() },
        scheduleDelayMain = { delayMs, action ->
            val r = Runnable { action() }
            mainHandler.postDelayed(r, delayMs)
            r
        },
        cancelDelayMain = { token ->
            (token as? Runnable)?.let { mainHandler.removeCallbacks(it) }
        },
    )

    fun hasActiveSession(gatt: BluetoothGatt?): Boolean = core.hasActiveSession(gatt)

    fun shouldDeferHostGattOp(gatt: BluetoothGatt?): Boolean = core.shouldDeferHostGattOp(gatt)

    fun onHostGattOpDeferred(gatt: BluetoothGatt, resumeAction: () -> Unit): Boolean =
        core.onHostGattOpDeferred(gatt, resumeAction)

    fun start(
        gatt: BluetoothGatt,
        profileLoader: () -> UserProfile?,
        isGattAlive: () -> Boolean,
        skipVendorLogin: Boolean = false,
        onComplete: () -> Unit,
    ) {
        val generation = core.beginPending(gatt)
        val cachedMtu = mtuByGatt[gatt] ?: 23
        if (skipVendorLogin && cachedMtu > 23) {
            core.clearPendingIf(gatt, generation)
            mainHandler.post {
                if (!core.isCurrentGeneration(generation)) return@post
                if (!isGattAlive()) return@post
                onComplete()
                core.drainDeferred(gatt)
            }
            return
        }
        val provider = if (skipVendorLogin) {
            StandardFtmsPreInit
        } else {
            providers.firstOrNull { it.matches(gatt) }
        } ?: run {
            core.clearPendingIf(gatt, generation)
            onComplete()
            core.drainDeferred(gatt)
            return
        }
        val launchOnMain = { profile: UserProfile? ->
            mainHandler.post {
                if (!core.isCurrentGeneration(generation)) {
                    core.clearPendingIf(gatt, generation)
                    core.drainDeferred(gatt)
                    BridgeLog.i("ftms ${provider.name} superseded before handshake start")
                    return@post
                }
                if (!isGattAlive()) {
                    core.clearPendingIf(gatt, generation)
                    core.drainDeferred(gatt)
                    BridgeLog.i("ftms ${provider.name} gatt closed before handshake")
                    return@post
                }
                val initialMtu = mtuByGatt[gatt] ?: 23
                lateinit var session: FtmsGattHandshakeSession
                session = provider.createSession(gatt, mainHandler, profile, isGattAlive, initialMtu) {
                    core.finishOrSettle(gatt, session, generation) {
                        if (!core.isCurrentGeneration(generation)) {
                            BridgeLog.i("ftms ${provider.name} superseded before handshake completion")
                            return@finishOrSettle
                        }
                        if (!isGattAlive()) {
                            BridgeLog.i("ftms ${provider.name} gatt disconnected during handshake")
                            return@finishOrSettle
                        }
                        onComplete()
                    }
                }
                core.start(gatt, session)
            }
            Unit
        }

        if (provider.needsUserProfile()) {
            bgExecutor.execute {
                val profile = runCatching(profileLoader).getOrNull()
                launchOnMain(profile)
            }
        } else {
            launchOnMain(null)
        }
    }

    fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int): Boolean {
        if (gatt != null && status == 0 && mtu > 23) {
            mtuByGatt[gatt] = mtu
        }
        return core.onMtuChanged(gatt, mtu, status)
    }

    fun onCharacteristicRead(gatt: BluetoothGatt?, charUuid: UUID?, value: ByteArray?, status: Int): Boolean =
        core.onCharacteristicRead(gatt, charUuid, value, status)

    fun onCharacteristicWrite(gatt: BluetoothGatt?, charUuid: UUID?, status: Int): Boolean =
        core.onCharacteristicWrite(gatt, charUuid, status)

    fun onDescriptorWrite(gatt: BluetoothGatt?, charUuid: UUID?, status: Int): Boolean =
        core.onDescriptorWrite(gatt, charUuid, status)

    fun onCharacteristicChanged(gatt: BluetoothGatt?, charUuid: UUID?, value: ByteArray?) =
        core.onCharacteristicChanged(gatt, charUuid, value)

    fun cancel(gatt: BluetoothGatt? = null) {
        if (gatt == null) {
            mtuByGatt.clear()
        } else {
            mtuByGatt.remove(gatt)
        }
        core.cancelPending(gatt)
        core.cancel(gatt)
    }
}
