package io.github.homoland.ohealthconnect.hook.oppo

/**
 * Host symbols for OPPO Health.
 * - Un-obfuscated / R8-kept symbols are `const val`.
 * - Obfuscated classes & methods delegate dynamically to [current], resolved at runtime by
 *   [HostContractResolver] (verified multi-version profiles -> DEX fallback -> structural reflection).
 */
internal object OppoHostContract {
    @Volatile
    var current: HostContractSnapshot = HostProfiles.DEFAULT
        private set

    fun update(snapshot: HostContractSnapshot) {
        current = snapshot
    }

    fun resetToDefault() {
        current = HostProfiles.DEFAULT
    }

    // Dynamic (obfuscated) class names
    val BH_DEVICE_MANAGER: String get() = current.bhDeviceManager
    val BOOHEE_SCALE_BINDER: String get() = current.booheeScaleBinder
    val BOOHEE_CAPABILITY: String get() = current.booheeCapability
    val BOOHEE_UNCLAIMED_IMPORTER: String get() = current.booheeUnclaimedImporter
    val BOOHEE_WEIGHT_MAPPER: String get() = current.booheeWeightMapper
    val BOOHEE_UNCLAIMED_IMPORT_CALLBACK: String get() = current.booheeUnclaimedImportCallback
    val BOOHEE_DEVICE_CONVERTER: String get() = current.booheeDeviceConverter
    val KEEP_ALIVE_COORDINATOR: String get() = current.keepAliveCoordinator
    val SCALE_MODEL_KEYS: String get() = current.scaleModelKeys
    val WEIGHT_DEVICE_INFO: String get() = current.weightDeviceInfo
    val BIND_CALLBACK_ADAPTER: String get() = current.bindCallbackAdapter
    val ACCOUNT_GATEWAY: String get() = current.accountGateway
    val LOGIN_LISTENER: String get() = current.loginListener
    val COUI_PREFERENCE_SECTION: String get() = current.couiPreferenceSection
    val COUI_PREFERENCE_ENTRY: String get() = current.couiPreferenceEntry
    val PERM_HELPER: String get() = current.permHelper
    val PERM_CALLBACK_INTERFACE: String get() = current.permCallbackInterface
    val WEIGHT_SELECTED_PROFILE: String get() = current.weightSelectedProfile
    val PAIR_DEVICE_INFO: String get() = current.pairDeviceInfo
    val MIX_BLUETOOTH_SCANNER: String get() = current.mixBluetoothScanner
    val BLE_SCAN_CALLBACK: String get() = current.bleScanCallback
    val TREADMILL_MANAGER: String get() = current.treadmillManager
    val PHONE_SPORT_CAST_NOTIFICATION_HELPER: String get() = current.phoneSportCastNotificationHelper
    val TREADMILL_EXT_DATA: String get() = current.treadmillExtData
    val RUN_DATA_MANAGER: String get() = current.runDataManager
    val BLE_CLIENT: String get() = current.bleClient
    val BLE_GATT_CHANNEL: String get() = current.bleGattChannel
    val BLE_ACTION_CALLBACK: String get() = current.bleActionCallback
    val BLE_ACTION_RESULT: String get() = current.bleActionResult
    val BLE_NOTIFY_LISTENER: String get() = current.bleNotifyListener

    // Dynamic (obfuscated) method names
    val ACCOUNT_GATEWAY_METHOD: String get() = current.accountGatewayMethod
    val ACCOUNT_ADD_LISTENER_METHOD: String get() = current.accountAddListenerMethod
    val BOOHEE_BINDER_BIND_METHOD: String get() = current.booheeBinderBindMethod
    val BOOHEE_BINDER_SEARCH_METHOD: String get() = current.booheeBinderSearchMethod
    val BOOHEE_BINDER_CANCEL_BIND_METHOD: String get() = current.booheeBinderCancelBindMethod
    val BOOHEE_BINDER_END_SEARCH_METHOD: String get() = current.booheeBinderEndSearchMethod
    val BIND_CALLBACK_SUCCESS_METHOD: String get() = current.bindCallbackSuccessMethod
    val BOOHEE_MEASURE_ERROR_METHOD: String get() = current.booheeMeasureErrorMethod
    val PERM_CALLBACK_DENIED_METHOD: String get() = current.permCallbackDeniedMethod
    val WEIGHT_SCALE_CLAIM_METHOD: String get() = current.weightScaleClaimMethod
    val BASIC_STATE_VM_DATA_METHOD: String get() = current.basicStateVmDataMethod
    val CAPTURE_QR_HANDLE_METHOD: String get() = current.captureQrHandleMethod
    val RUN_DATA_DETAIL_METHOD: String get() = current.runDataDetailMethod
    val RUN_DATA_ONE_TIME_SPORT_METHOD: String get() = current.runDataOneTimeSportMethod
    val BLE_ACTION_CALLBACK_METHOD: String get() = current.bleActionCallbackMethod

    // Kept / stable class names
    const val WEIGHT_SCALE_DOWNLOAD_MANAGER = "com.heytap.device.download.c"
    const val WEIGHT_SCALE_DOWNLOAD_SET_ID_IMG = "com.heytap.device.download.WeightScaleDownloadManager\$setIdImg\$1"
    const val BODY_FAT_SCALE_DEVICE_INFO_ACTIVITY = "com.heytap.device.ui.weight.about.BodyFatScaleDeviceInfoActivity"
    const val BODY_FAT_SCALE_BIND_ACTIVITY = "com.heytap.device.ui.weight.BodyFatScaleBindActivity"
    const val SCALE_BIND_ITEM_CLICK = "com.heytap.device.ui.weight.t"
    const val BODY_FAT_SCALE_PAIR_GUIDE_ACTIVITY = "com.heytap.device.ui.weight.BodyFatScalePairGuideActivity"
    const val BODY_FAT_FAQ_ACTIVITY = "com.heytap.health.bodyfat.ui.BodyFatFaqActivity"
    const val WEIGHT_SCALE_SERVICE_IMPL = "com.heytap.device.manager.WeightScaleServiceImpl"
    const val BODY_FAT_STORE = "com.heytap.databaseengineservice.store.business.BodyFatStore"
    const val BODY_FAT_UNCLAIMED_VM = "com.heytap.health.bodyfat.viewmodel.BodyFatUnclaimedViewModel"
    const val WEIGHT_BODY_FAT = "com.heytap.databaseengine.model.weight.WeightBodyFat"
    const val SCALE_VENDOR = "com.heytap.device.ui.weight.scale.ScaleVendor"
    const val DEVICE_TAB_CONTROLLER = "com.heytap.health.device.tab.controller.DeviceTabAdapterController"
    const val USER_DEVICE_INFO = "com.heytap.health.devicemanager.processor.bean.UserDeviceInfo"
    const val BODY_FAT_MEASURE_ACTIVITY = "com.heytap.device.ui.weight.BodyFatMeasureActivity"
    const val BODY_FAT_MEASURE_VM = "com.heytap.device.ui.weight.BodyFatMeasureViewModel"
    const val PRODUCT_CATEGORY_FRAGMENT = "com.heytap.health.watchpair.watchconnect.pair.producttype.ProductCategorFragment"
    const val PRODUCT_CATEGORY = "com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp\$ProductCategory"
    const val PRODUCT = "com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp\$Product"

    const val BH_DEVICE_MODEL = "com.boohee.scale_sdk.device.BHDeviceModel"
    const val BH_SCALE_TYPE = "com.boohee.scale_sdk.device.BHScaleType"
    const val BH_SCALE_MODEL = "com.boohee.scale_sdk.data.BHScaleModel"
    const val BH_EIGHT_ELECTRODE_DATA = "com.boohee.scale_sdk.data.BHScaleEightElectrodeData"
    const val BH_WEIGHT_EXT_INFO = "com.boohee.scale_sdk.data.BHWeightExtInfo"
    const val BH_USER_MODEL = "com.boohee.scale_sdk.user.BHUserModel"
    const val BH_SCALE_MANAGER = "com.boohee.scale_sdk.BHScaleManager"
    const val BINDABLE_SCALE_DEVICE = "com.heytap.device.ui.weight.scale.BindableScaleDevice"

    const val HC_DATA_MANAGER = "com.heytap.health.dataShare.healthconnect.HealthConnectDataManager"
    const val HC_HRV_STORE = "com.heytap.health.dataShare.healthconnect.data.HCHrvStore"
    const val HC_WEIGHT_STORE = "com.heytap.health.dataShare.healthconnect.data.HCWeightDataStore"
    const val HC_HEART_RATE_STORE = "com.heytap.health.dataShare.healthconnect.data.HCHeartRateStore"
    const val HC_SPO2_STORE = "com.heytap.health.dataShare.healthconnect.data.HCSpo2DataStore"
    const val HC_DAILY_ACTIVITY_STORE = "com.heytap.health.dataShare.healthconnect.data.HCDailyActivityStore"
    const val HC_SLEEP_STORE = "com.heytap.health.dataShare.healthconnect.data.HCSleepDataStore"
    const val HC_WORKOUT_STORE = "com.heytap.health.dataShare.healthconnect.data.HCWorkoutStore"
    const val HC_WORKOUT_SYNC_HELPER = "com.heytap.health.dataShare.healthconnect.data.SyncWorkoutDataToHC\$Companion"
    const val SPORT_HEALTH_DATA_API = "com.heytap.databaseengine.api.SportHealthDataAPI"
    const val DATA_READ_OPTION = "com.heytap.databaseengine.option.DataReadOption"
    const val ONE_TIME_SPORT_STORE = "com.heytap.databaseengineservice.store.business.OneTimeSportStore"
    const val SLEEP_STORE = "com.heytap.databaseengineservice.store.business.SleepStore"
    const val SPORT_DATA_DETAIL_STORE = "com.heytap.databaseengineservice.store.business.SportDataDetailStore"
    const val PHYSICAL_MENTAL_STORE = "com.heytap.databaseengineservice.store.business.physicalmental.PhysicalMentalStore"
    const val WRIST_TEMPERATURE_STORE = "com.heytap.databaseengineservice.store.business.wristtemperature.WristTemperatureStore"
    const val WRIST_TEMPERATURE_STAT_STORE = "com.heytap.databaseengineservice.store.business.wristtemperature.WristTemperatureStatStore"

    // FTMS cardio bridge & Watch live HR
    const val DEVICE_TYPE_CONSTANTS = "com.heytap.health.devicemanager.devicetype.constants.b"
    const val TREADMILL_BLE_LIMIT_BEAN = "com.heytap.health.devicemanager.processor.bean.TreadmillBleLimitBean"
    const val DEVICE_LIST_VIEW_MODEL = "com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListViewModel"
    const val DEVICE_LIST_ACTIVITY = "com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListActivity"
    const val DEVICE_LIST_ADAPTER = "com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListAdapter"
    const val CAPTURE_ACTIVITY = "com.heytap.health.zxinglite.CaptureActivity"
    const val TREADMILL_GUIDE_ACTIVITY = "com.heytap.sports.move.treadmill.ui.treadmill.TreadmillGuideActivity"
    const val SPORT_DEVICE_CONNECTION_ACTIVITY = "com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectionActivity"
    const val TREADMILL_RUNNING_ACTIVITY = "com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningActivity"
    const val LOCK_SCREEN_SERVICE = "com.heytap.sports.move.service.LockScreenService"
    const val LOCK_NOTIFICATION_HELPER = "com.heytap.sports.move.service.b"
    const val MOVE_LIFECYCLE_MANAGER = "com.heytap.health.sport.moving.d"
    const val RUN_DATA = "com.heytap.sports.move.treadmill.manager.RunData"
    const val BASE_ACTIVITY = "com.heytap.health.base.base.BaseActivity"
    const val SCREEN_MIRROR_PROTO_HELPER = "com.heytap.sports.cast.watch.protocol.c"
    const val HEART_RATE_STORE = "com.heytap.databaseengineservice.store.business.HeartRateStore"
    const val PRODUCT_CATEGORY_RSP = "com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp"
    const val PREFERENCE_GROUP = "androidx.preference.PreferenceGroup"
    const val PREFERENCE_CLICK_LISTENER = "androidx.preference.Preference\$OnPreferenceClickListener"
}
