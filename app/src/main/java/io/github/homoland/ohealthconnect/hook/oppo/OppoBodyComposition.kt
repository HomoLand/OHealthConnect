package io.github.homoland.ohealthconnect.hook.oppo

import android.os.Handler
import android.os.Looper
import io.github.homoland.ohealthconnect.BridgeConstants
import io.github.homoland.ohealthconnect.device.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class OppoBodyComposition(private val classLoader: ClassLoader, private val factory: OppoObjectFactory) {
    fun prepare(manager: Any, userTag: String?) {
        val ok = OppoReflect.callStatic(manager.javaClass, "e", manager) == true
        check(ok) { "Boohee SDK initialization failed" }
        OppoReflect.callStatic(manager.javaClass, "n", userTag)
        checkNotNull(findUserModel(manager)) { "Boohee user profile unavailable" }
    }

    fun prepareIfNeeded(manager: Any, userTag: String?, forceRefreshProfile: Boolean = true) {
        if (!forceRefreshProfile && hasHydratedUserProfile(manager)) return
        prepare(manager, userTag)
    }

    internal fun prepareAsync(
        manager: Any,
        userTag: String?,
        forceRefreshProfile: Boolean = true,
        timeoutMs: Long = DEFAULT_PREPARE_TIMEOUT_MS,
        onResult: (Result<Unit>) -> Unit,
    ) {
        val dispatch: (() -> Unit) -> Unit = mainDispatcherOverride ?: { action ->
            mainHandler.post(action)
        }
        val alreadyHydrated = !forceRefreshProfile &&
            runCatching { hasHydratedUserProfile(manager) }.getOrDefault(false)
        if (alreadyHydrated) {
            dispatch { onResult(Result.success(Unit)) }
            return
        }
        val delivered = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val executor = prepareExecutorOverride ?: prepareExecutor
        val taskRef = AtomicReference<Future<*>?>(null)
        val timeoutFutureRef = AtomicReference<ScheduledFuture<*>?>(null)
        fun deliver(result: Result<Unit>): Boolean {
            timeoutFutureRef.getAndSet(null)?.cancel(false)
            val won = delivered.compareAndSet(false, true)
            if (won) {
                dispatch { onResult(result) }
            }
            return won
        }
        try {
            val future = executor.submit {
                try {
                    prepareIfNeeded(manager, userTag, forceRefreshProfile)
                    deliver(Result.success(Unit))
                } catch (err: VirtualMachineError) {
                    deliver(Result.failure(err))
                    throw err
                } catch (err: Throwable) {
                    deliver(Result.failure(err))
                }
            }
            taskRef.set(future)
            if (timedOut.get()) {
                future.cancel(true)
                return
            }
            if (delivered.get()) {
                future.cancel(false)
                return
            }
            val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
            val timeoutFuture = prepareWatchdog.schedule(
                {
                    timedOut.set(true)
                    if (deliver(Result.failure(TimeoutException("Boohee SDK preparation timed out after ${effectiveTimeoutMs}ms")))) {
                        taskRef.get()?.cancel(true)
                    }
                },
                effectiveTimeoutMs,
                TimeUnit.MILLISECONDS,
            )
            timeoutFutureRef.set(timeoutFuture)
            if (delivered.get()) {
                timeoutFutureRef.getAndSet(null)?.cancel(false)
            }
        } catch (err: RejectedExecutionException) {
            deliver(Result.failure(err))
        }
    }

    fun hasHydratedUserProfile(manager: Any): Boolean {
        val user = findUserModel(manager) ?: return false
        val sex = OppoReflect.read(user, "getSex", "sex") as? Enum<*> ?: return false
        if (sex.name != "BHUserGenderMale" && sex.name != "BHUserGenderFemale") return false
        val age = (OppoReflect.read(user, "getAge", "age") as? Number)?.toInt() ?: return false
        if (age !in 5..120) return false
        val heightCm = runCatching {
            (OppoReflect.read(user, "getUserHeight", "userHeight", "getHeight", "height") as? Number)?.toDouble()
        }.getOrNull() ?: return false
        return heightCm in 50.0..250.0
    }

    fun currentUserProfile(manager: Any): UserProfile {
        val user = checkNotNull(findUserModel(manager)) { "Boohee user profile unavailable" }
        val sex = OppoReflect.read(user, "getSex", "sex") as? Enum<*> ?: error("Unknown Boohee gender type")
        val male = when (sex.name) {
            "BHUserGenderMale" -> true
            "BHUserGenderFemale" -> false
            else -> error("Unknown Boohee gender")
        }
        val rawAge = (OppoReflect.read(user, "getAge", "age") as Number).toInt()
        val rawTarget = (OppoReflect.read(user, "getWeight", "weight") as Number).toDouble()
        require(rawAge in 0..120 && rawTarget >= 0.0) { "Invalid Boohee user profile (age=$rawAge, weight=$rawTarget)" }
        val age = rawAge.takeIf { it in 5..120 } ?: 28
        val target = rawTarget.takeIf { it > 0.0 } ?: 65.0
        val heightCm = runCatching {
            (OppoReflect.read(user, "getUserHeight", "userHeight", "getHeight", "height") as? Number)?.toDouble()
        }.getOrNull()?.takeIf { it in 50.0..250.0 } ?: 170.0
        return UserProfile(age, male, target, heightCm = heightCm)
    }

    fun buildScaleModel(
        manager: Any,
        mac: String,
        record: MeasurementRecord,
        history: Boolean = false,
        deviceModel: String = BridgeConstants.AFU_MODEL,
    ): Any {
        val clazz = classLoader.loadClass(OppoObjectFactory.BH_SCALE_MODEL)
        val model = clazz.getConstructor().newInstance()
        OppoReflect.call(model, "setWeight", record.weightKg.toFloat())
        OppoReflect.call(model, "setBodyResistance", (record.resistanceOhm ?: 0).toFloat())
        OppoReflect.call(model, "setSecond", record.timestampEpochSeconds)
        OppoReflect.call(model, "setHistory", history)
        OppoReflect.call(model, "setLockData", true)
        OppoReflect.call(model, "setDeviceModel", factory.createBhDevice(mac, deviceModel))
        record.heartRateBpm?.let { OppoReflect.call(model, "setHeartRate", it) }

        record.eightElectrode?.let { eight ->
            applyPrecomputedEightElectrode(model, eight, deviceModel)
            return model
        }

        record.eightImpedance?.let { imp ->
            val electrodeClass = classLoader.loadClass(OppoHostContract.BH_EIGHT_ELECTRODE_DATA)
            val data = electrodeClass.getConstructor(
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
                Double::class.javaPrimitiveType,
            ).newInstance(
                imp.body20k, imp.handL20k, imp.handR20k, imp.footL20k, imp.footR20k,
                imp.body100k, imp.handL100k, imp.handR100k, imp.footL100k, imp.footR100k,
            )
            OppoReflect.call(model, "setElectrodeData", data)
            return recalculateViaSdk(manager, clazz, model, record.heartRateBpm, deviceModel)
        }

        if (record.resistanceOhm == null || record.resistanceOhm <= 0) {
            setWeightSourceName(model, deviceModel)
            return model
        }
        return recalculateViaSdk(manager, clazz, model, record.heartRateBpm, deviceModel)
    }

    private fun recalculateViaSdk(
        manager: Any,
        modelClass: Class<*>,
        model: Any,
        heartRateBpm: Int?,
        deviceModel: String,
    ): Any {
        val scaleManager = checkNotNull(findScaleManager(manager)) { "Boohee SDK unavailable" }
        val calculated = OppoReflect.call(scaleManager, "handleTheHistoryScaleModelDetailByScaleModel", model)
        check(modelClass.isInstance(calculated)) { "ICOMON returned no result" }
        val target = requireNotNull(calculated)
        heartRateBpm?.let { OppoReflect.call(target, "setHeartRate", it) }
        setWeightSourceName(target, deviceModel)
        return target
    }

    private fun setWeightSourceName(model: Any, deviceModel: String) {
        val displayName = io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels.spec(deviceModel)?.displayName
            ?: io.github.homoland.ohealthconnect.device.xiaomi.XiaomiModels.names[deviceModel]
            ?: BridgeConstants.AFU_DISPLAY_NAME
        runCatching { OppoReflect.call(model, "setWeight_source_name", displayName) }
    }

    private fun applyPrecomputedEightElectrode(
        model: Any,
        eight: EightElectrodeMetrics,
        deviceModel: String,
    ) {
        eight.bmi?.let { OppoReflect.call(model, "setBmi", it.toFloat()) }
        eight.bodyFatPercent?.let { OppoReflect.call(model, "setBodyfat", it.toFloat()) }
        eight.fatMassKg?.let { OppoReflect.call(model, "setFat_mass", it.toFloat()) }
        eight.muscleMassKg?.let { OppoReflect.call(model, "setMuscle", it) }
        eight.muscleRate?.let { OppoReflect.call(model, "setMuscle_rate", it) }
        eight.skeletalMuscleMassKg?.let { OppoReflect.call(model, "setSkeletal_muscle_mass", it) }
        eight.waterPercent?.let { OppoReflect.call(model, "setWater", it) }
        eight.waterMassKg?.let { OppoReflect.call(model, "setWater_content", it) }
        eight.proteinPercent?.let { OppoReflect.call(model, "setProtein", it) }
        eight.boneMassKg?.let { OppoReflect.call(model, "setBone", it) }
        eight.boneRate?.let { OppoReflect.call(model, "setBone_rate", it) }
        eight.visceralFat?.let { OppoReflect.call(model, "setVisfat", it) }
        eight.bmr?.let { OppoReflect.call(model, "setBmr", it) }
        eight.metabolicAge?.let { OppoReflect.call(model, "setBodyage", it) }
        eight.bodyScore?.let { OppoReflect.call(model, "setHealth_score", it) }
        eight.waistHipRatio?.let { OppoReflect.call(model, "setWaist_hip_ratio", it) }
        eight.fatFreeMassKg?.let { OppoReflect.call(model, "setFat_free_weight", it) }
        eight.bodyType?.let { OppoReflect.call(model, "setStature", it) }
        runCatching { OppoReflect.call(model, "setWeight_source", "eight_electrode") }
        setWeightSourceName(model, deviceModel)

        val extInfo = classLoader.loadClass(OppoHostContract.BH_WEIGHT_EXT_INFO).getConstructor().newInstance()
        eight.smi?.let { OppoReflect.call(extInfo, "setSmi", it) }
        applySegment(extInfo, "left_arm", eight.leftArm)
        applySegment(extInfo, "right_arm", eight.rightArm)
        applySegment(extInfo, "trunk", eight.trunk)
        applySegment(extInfo, "left_leg", eight.leftLeg)
        applySegment(extInfo, "right_leg", eight.rightLeg)
        OppoReflect.call(model, "setExt_info", extInfo)
    }

    private fun applySegment(extInfo: Any, prefix: String, segment: SegmentMetrics) {
        val cap = prefix.replaceFirstChar { it.uppercase(java.util.Locale.ROOT) }
        segment.muscleMassKg?.let { OppoReflect.call(extInfo, "set${cap}_muscle_mass", it) }
        segment.muscleRate?.let { OppoReflect.call(extInfo, "set${cap}_muscle", it) }
        segment.fatMassKg?.let { OppoReflect.call(extInfo, "set${cap}_bodyfat_mass", it) }
        segment.fatRate?.let { OppoReflect.call(extInfo, "set${cap}_bodyfat_percentage", it) }
    }

    fun importHistory(manager: Any, mac: String, record: MeasurementRecord, deviceModel: String = BridgeConstants.AFU_MODEL) {
        val model = buildScaleModel(manager, mac, record, true, deviceModel)
        val bhDevice = OppoReflect.read(model, "getDeviceModel", "deviceModel")
        val capability = classLoader.loadClass(CAPABILITY).getField("INSTANCE").get(null)!!
        runCatching { OppoReflect.call(capability, "c", mac) }
        OppoReflect.call(capability, "a", mac)
        val importer = classLoader.loadClass(OppoHostContract.BOOHEE_UNCLAIMED_IMPORTER)
            .getField("INSTANCE").get(null)!!
        OppoReflect.call(importer, "a", false, bhDevice, model)
    }

    private fun findScaleManager(manager: Any) = OppoReflect.fieldByType(manager, OppoObjectFactory.BH_SCALE_MANAGER)
    private fun findUserModel(manager: Any): Any? {
        val scale = findScaleManager(manager) ?: return null
        val builder = OppoReflect.call(scale, "getBuilder") ?: return null
        return OppoReflect.fieldByType(builder, OppoObjectFactory.BH_USER_MODEL)
    }

    companion object {
        val CAPABILITY: String get() = OppoHostContract.BOOHEE_CAPABILITY
        const val DEFAULT_PREPARE_TIMEOUT_MS = 4_000L

        private val prepareExecutor = ThreadPoolExecutor(
            2,
            2,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(8),
        ) { r ->
            Thread(r, "OHB-Scale-Prepare").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
        private val prepareWatchdog by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "OHB-Scale-Prepare-Watchdog").apply { isDaemon = true }
            }
        }
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        @Volatile
        internal var prepareExecutorOverride: ExecutorService? = null

        @Volatile
        internal var mainDispatcherOverride: ((() -> Unit) -> Unit)? = null
    }
}
