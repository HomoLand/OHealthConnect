#!/usr/bin/env python3
"""Verify actual DEX declarations used by multi-version (6.13.2-6.13.4) bridge profiles, without executing the APK."""
import argparse
import struct
import zipfile


def declarations(data):
    def u32(offset):
        return struct.unpack_from('<I', data, offset)[0]

    def uleb(offset):
        result = shift = 0
        while True:
            byte = data[offset]
            offset += 1
            result |= (byte & 127) << shift
            if byte < 128:
                return result, offset
            shift += 7

    strings = []
    for index in range(u32(56)):
        _, offset = uleb(u32(u32(60) + index * 4))
        strings.append(data[offset:data.index(0, offset)].decode('utf-8', errors='replace'))
    types = [strings[u32(u32(68) + index * 4)] for index in range(u32(64))]
    fields = []
    for index in range(u32(80)):
        owner, ftype, name = struct.unpack_from('<HHI', data, u32(84) + index * 8)
        fields.append((types[owner][1:-1].replace('/', '.'), strings[name] + ':' + types[ftype]))
    methods = []
    for index in range(u32(88)):
        owner, proto, name = struct.unpack_from('<HHI', data, u32(92) + index * 8)
        offset = u32(76) + proto * 12
        params = u32(offset + 8)
        args = '' if params == 0 else ''.join(
            types[struct.unpack_from('<H', data, params + 4 + index * 2)[0]] for index in range(u32(params)))
        methods.append((types[owner][1:-1].replace('/', '.'), strings[name] + '(' + args + ')' + types[u32(offset + 4)]))
    classes = {}
    class_fields = {}
    superclasses = {}
    for index in range(u32(96)):
        offset = u32(100) + index * 32
        name = types[u32(offset)][1:-1].replace('/', '.')
        super_idx = u32(offset + 8)
        if super_idx != 0xFFFFFFFF:
            superclasses[name] = types[super_idx][1:-1].replace('/', '.')
        members = classes.setdefault(name, set())
        fmembers = class_fields.setdefault(name, set())
        offset = u32(offset + 24)
        if offset == 0:
            continue
        counts = []
        for _ in range(4):
            count, offset = uleb(offset)
            counts.append(count)
        for count in counts[:2]:
            field_id = 0
            for _ in range(count):
                delta, offset = uleb(offset)
                field_id += delta
                _, offset = uleb(offset)
                fmembers.add(fields[field_id][1])
        for count in counts[2:]:
            method_id = 0
            for _ in range(count):
                delta, offset = uleb(offset)
                method_id += delta
                _, offset = uleb(offset)
                _, offset = uleb(offset)
                members.add(methods[method_id][1])
    return classes, class_fields, superclasses


BASE = 'com.heytap.device.ui.weight.scale.boohee.'
REQUIRED = {
    BASE + 'h': {
        'e(Lcom/heytap/device/ui/weight/scale/boohee/h;)Z',
        'n(Ljava/lang/String;)V',
        'q()V',
        'g(Z)V',
        'f(Ljava/lang/String;)V',
        'p(Ljava/lang/String;Lkotlin/jvm/functions/Function1;)V',
        'c()V',
        'h(Ljava/lang/String;)Z',
        'i(Ljava/lang/String;)Z',
        'j(Ljava/lang/String;)V',
        'm(DLcom/boohee/scale_sdk/data/BHScaleModel;Ljava/lang/String;)Lcom/boohee/scale_sdk/data/BHScaleModel;',
    },
    BASE + 'c': {'a()Lcom/heytap/device/ui/weight/scale/boohee/h;'},
    BASE + 'y': {
        'c(Lcom/heytap/device/ui/weight/scale/e;Lkotlin/jvm/functions/Function0;Lcom/heytap/device/ui/weight/scale/e;)V',
        'd(Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;Lcom/heytap/device/ui/weight/scale/e;Lal/a;)V',
        'a()V', 'b()V', 'stopSearch()V', 'release()V',
    },
    BASE + 'w': {'a()V', 'b(Lcom/boohee/scale_sdk/device/BHDeviceModel;)Z', 'c(Ljava/lang/String;)V'},
    BASE + 'z': {'a(Ljava/lang/String;)V', 'c(Ljava/lang/String;)V'},
    BASE + 'g0': {'a(ZLcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V'},
    BASE + 'i0': {
        'c(Lcom/boohee/scale_sdk/data/BHScaleModel;)Lorg/json/JSONObject;',
        'd(Lcom/boohee/scale_sdk/data/BHScaleModel;DLjava/lang/String;Ljava/lang/String;Ljava/lang/Long;)Lcom/heytap/databaseengine/model/weight/WeightBodyFat;',
    },
    BASE + 'k': {'apply(Ljava/lang/Object;)Ljava/lang/Object;'},
    'com.heytap.device.ui.weight.scale.w': {'o()V', 'q(Ljava/lang/String;)V'},
    'com.heytap.device.manager.WeightScaleServiceImpl': {
        'u0(Lcom/heytap/databaseengine/model/weight/WeightBodyFat;Ljava/lang/String;)Lcom/heytap/databaseengine/model/weight/WeightBodyFat;',
    },
    'com.heytap.databaseengineservice.store.business.BodyFatStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.sporthealth.blib.compose.composable.l': {
        'c(Ljava/lang/String;Ljava/util/List;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;I)V',
    },
    'com.heytap.sporthealth.blib.compose.composable.i': {
        '<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;ZZLkotlin/jvm/functions/Function0;)V',
    },
    'com.heytap.health.bodyfat.viewmodel.BodyFatUnclaimedViewModel': {
        't(IJ)V',
        'q(Lcom/heytap/databaseengine/model/weight/WeightBodyFat;Ljava/lang/String;Ljava/lang/String;)V',
    },
    'com.heytap.device.ui.weight.scale.boohee.f0': {
        'accept(Ljava/lang/Object;)V',
    },
    'com.heytap.databaseengine.model.weight.WeightBodyFat': {
        'getSsoid()Ljava/lang/String;',
        'getDeviceName()Ljava/lang/String;',
        'setDeviceName(Ljava/lang/String;)V',
        'getDeviceUniqueId()Ljava/lang/String;',
        'getBodyCompositionDetail()Ljava/lang/String;',
        'getUserTagId()Ljava/lang/String;',
        'setUserTagId(Ljava/lang/String;)V',
        'getMeasurementTime()J',
        'getWeight()Ljava/lang/String;',
        'getHeight()Ljava/lang/String;',
        'setBmi(Ljava/lang/String;)V',
        'getBodyFatRate()Ljava/lang/Integer;',
        'getHeartRate()Ljava/lang/String;',
    },
    'com.heytap.health.dataShare.healthconnect.HealthConnectDataManager': {
        'insertAllData(Lkotlin/coroutines/Continuation;)Ljava/lang/Object;',
        'insertData(IJJ)V',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCHrvStore': {
        'insert(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCWeightDataStore': {
        'insert(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCHeartRateStore': {
        'insert(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCSpo2DataStore': {
        'insert(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCDailyActivityStore': {
        'insert(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCSleepDataStore': {
        'insert(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCWorkoutStore': {
        'insert(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.SyncWorkoutDataToHC$Companion': {
        'getExerciseType(I)I',
        'syncWorkoutToHc(Landroidx/health/connect/client/HealthConnectClient;Ljava/util/List;JLkotlin/coroutines/Continuation;)Ljava/lang/Object;',
    },
    'com.heytap.databaseengineservice.store.business.OneTimeSportStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.databaseengineservice.store.business.SleepStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.databaseengineservice.store.business.SportDataDetailStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.databaseengine.model.Sleep': {
        'getSsoid()Ljava/lang/String;',
        'getDeviceUniqueId()Ljava/lang/String;',
        'getStartTimestamp()J',
        'getEndTimestamp()J',
        'getSleepType()I',
        'getSleepState()I',
        'getDisplay()I',
    },
    'com.heytap.databaseengine.api.SportHealthDataAPI': {
        'getInstance()Lcom/heytap/databaseengine/api/ISportHealthDataAPI;',
        'readSportHealthData(Lcom/heytap/databaseengine/option/DataReadOption;)Lio/reactivex/rxjava3/core/Observable;',
    },
    'com.heytap.databaseengine.option.DataReadOption': {
        '<init>()V',
        'setSsoid(Ljava/lang/String;)V',
        'setStartTime(J)V',
        'setEndTime(J)V',
        'setDataTable(I)V',
        'setSortOrder(I)V',
        'setCount(I)V',
        'setReadHealthDataType(I)V',
        'setDataReadType(Ljava/lang/String;)V',
        'setWeightUserTagId(Ljava/lang/String;)V',
    },
    'io.reactivex.rxjava3.core.Observable': {
        'blockingFirst()Ljava/lang/Object;',
    },
    'com.heytap.databaseengine.model.CommonBackBean': {
        'getObj()Ljava/lang/Object;',
        'getErrorCode()I',
    },
    'com.heytap.databaseengine.model.physicalMental.PhysicalMentalStatus': {
        'getSsoid()Ljava/lang/String;',
        'getDataCreatedTimestamp()J',
        'getValue()I',
        'getDisplay()I',
        'getClientModel()Ljava/lang/String;',
    },
    'com.heytap.databaseengine.model.wristtemperature.WristTemperature': {
        'getSsoid()Ljava/lang/String;',
        'getStartTimestamp()J',
        'getValue()I',
        'getBaseLine()I',
        'getConfidence()I',
        'getClientModel()Ljava/lang/String;',
    },
    'com.heytap.databaseengine.model.wristtemperature.WristTemperatureStat': {
        'getSsoid()Ljava/lang/String;',
        'getDate()I',
        'getWristTemperature()I',
        'getDayBaseLineWristTemperature()I',
        'getConfidence()I',
        'getClientModel()Ljava/lang/String;',
    },
    'com.heytap.databaseengineservice.store.business.physicalmental.PhysicalMentalStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.databaseengineservice.store.business.wristtemperature.WristTemperatureStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.databaseengineservice.store.business.wristtemperature.WristTemperatureStatStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.databaseengine.model.HeartRate': {
        'getDataCreatedTimestamp()J',
        'getHeartRateValue()I',
        'getHeartRateType()I',
        'getDisplay()I',
        'getDeviceUniqueId()Ljava/lang/String;',
    },
    'com.heytap.databaseengine.model.bloodoxygensaturation.BloodOxygenSaturation': {
        'getDataCreatedTimestamp()J',
        'getBloodOxygenSaturationValue()I',
        'getDisplay()I',
        'getDeviceUniqueId()Ljava/lang/String;',
    },
    'com.heytap.databaseengine.model.SportDataDetail': {
        'getSsoid()Ljava/lang/String;',
        'getStartTimestamp()J',
        'getEndTimestamp()J',
        'getSteps()I',
        'getCalories()J',
        'getDistance()I',
        'getDisplay()I',
        'getWorkout()I',
        'getDeviceType()Ljava/lang/String;',
        'getDeviceUniqueId()Ljava/lang/String;',
        'getTimezone()Ljava/lang/String;',
        'setSportMode(I)V',
        'setAltitudeOffset(I)V',
    },
    'com.heytap.device.download.c': {
        'c(Landroidx/fragment/app/FragmentActivity;Ljava/lang/String;Landroid/widget/ImageView;ZI)V',
    },
    'com.heytap.device.download.WeightScaleDownloadManager$setIdImg$1': {
        'invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;',
    },
    'com.bumptech.glide.Glide': {
        'with(Landroid/view/View;)Lcom/bumptech/glide/RequestManager;',
    },
    'com.bumptech.glide.RequestManager': {
        'clear(Landroid/view/View;)V',
    },
    'com.heytap.device.ui.weight.t': {
        'a(Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;)V',
    },
    'com.heytap.device.ui.weight.about.BodyFatScaleDeviceInfoActivity': {
        'onCreate(Landroid/os/Bundle;)V',
    },
    'com.heytap.device.ui.weight.BodyFatScaleBindActivity': {
        'onCreate(Landroid/os/Bundle;)V',
        'A6(Lcom/heytap/device/ui/weight/BodyFatScaleBindActivity$UiState;)V',
    },
    'com.heytap.device.ui.weight.BodyFatScalePairGuideActivity': {
        'onCreate(Landroid/os/Bundle;)V',
    },
    'com.heytap.health.bodyfat.ui.BodyFatFaqActivity': {
        'onCreate(Landroid/os/Bundle;)V',
    },
    'com.heytap.device.ui.weight.scale.ScaleVendor': {
        'fromModel(Ljava/lang/String;)Lcom/heytap/device/ui/weight/scale/ScaleVendor;',
        'isBooheeModel(Ljava/lang/String;)Z',
        'isBooheeConnectModel(Ljava/lang/String;)Z',
        'isBooheeBroadcastModel(Ljava/lang/String;)Z',
    },
    'gq.a': {'a(Ljava/lang/String;[Ljava/lang/String;)Z', 'b(Ljava/lang/String;)Ljava/lang/String;'},
    'com.heytap.health.devicemanager.util.g': {
        'a()V',
        'b(Landroidx/appcompat/app/AppCompatActivity;[Ljava/lang/String;Z)Lcom/heytap/health/devicemanager/util/a;',
        'g()V',
    },
    'com.heytap.health.devicemanager.util.f': {
        'C0()V', 'N()V', 'Q()V',
    },
    'fh1.a': {
        'monitorProcessData(Lcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V',
        'monitorLockData(Lcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V',
        'monitorHistoryData(Lcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V',
    },
    'bg1.b': {'u(Ljava/lang/String;)V'},
    'n11.c': {
        '<init>(Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;)V',
        'G0(Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;)V',
        'F0(Ljava/lang/String;)V',
    },
    'com.heytap.device.ui.weight.scale.BindableScaleDevice': {
        '<init>(Lcom/heytap/device/ui/weight/scale/ScaleVendor;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/Object;)V',
        'getModel()Ljava/lang/String;',
        'getMac()Ljava/lang/String;',
        'getDisplayName()Ljava/lang/String;',
    },
    'com.boohee.scale_sdk.device.BHDeviceModel': {
        '<init>(Ljava/lang/String;Ljava/lang/String;)V', 'setDeviceId(Ljava/lang/String;)V',
        'setDeviceMac(Ljava/lang/String;)V', 'setDeviceModel(Ljava/lang/String;)V',
        'setDeviceName(Ljava/lang/String;)V', 'setDeviceType(Lcom/boohee/scale_sdk/device/BHScaleType;)V',
        'getDeviceModel()Ljava/lang/String;', 'getDeviceId()Ljava/lang/String;', 'getDeviceMac()Ljava/lang/String;',
    },
    'com.boohee.scale_sdk.device.BHScaleType': {'values()[Lcom/boohee/scale_sdk/device/BHScaleType;'},
    'com.boohee.scale_sdk.data.BHScaleEightElectrodeData': {'<init>(DDDDDDDDDD)V'},
    'com.boohee.scale_sdk.data.BHWeightExtInfo': {
        '<init>()V', 'setSmi(Ljava/lang/Double;)V',
        'setLeft_arm_muscle_mass(Ljava/lang/Double;)V', 'setLeft_arm_muscle(Ljava/lang/Double;)V',
        'setLeft_arm_bodyfat_mass(Ljava/lang/Double;)V', 'setLeft_arm_bodyfat_percentage(Ljava/lang/Double;)V',
        'setRight_arm_muscle_mass(Ljava/lang/Double;)V', 'setRight_arm_muscle(Ljava/lang/Double;)V',
        'setRight_arm_bodyfat_mass(Ljava/lang/Double;)V', 'setRight_arm_bodyfat_percentage(Ljava/lang/Double;)V',
        'setTrunk_muscle_mass(Ljava/lang/Double;)V', 'setTrunk_muscle(Ljava/lang/Double;)V',
        'setTrunk_bodyfat_mass(Ljava/lang/Double;)V', 'setTrunk_bodyfat_percentage(Ljava/lang/Double;)V',
        'setLeft_leg_muscle_mass(Ljava/lang/Double;)V', 'setLeft_leg_muscle(Ljava/lang/Double;)V',
        'setLeft_leg_bodyfat_mass(Ljava/lang/Double;)V', 'setLeft_leg_bodyfat_percentage(Ljava/lang/Double;)V',
        'setRight_leg_muscle_mass(Ljava/lang/Double;)V', 'setRight_leg_muscle(Ljava/lang/Double;)V',
        'setRight_leg_bodyfat_mass(Ljava/lang/Double;)V', 'setRight_leg_bodyfat_percentage(Ljava/lang/Double;)V',
    },
    'com.boohee.scale_sdk.data.BHScaleModel': {
        '<init>()V', 'getDeviceModel()Lcom/boohee/scale_sdk/device/BHDeviceModel;',
        'setWeight(F)V', 'setBodyResistance(F)V', 'setHeartRate(I)V', 'setSecond(J)V',
        'setHistory(Z)V', 'setLockData(Z)V', 'setDeviceModel(Lcom/boohee/scale_sdk/device/BHDeviceModel;)V',
        'setElectrodeData(Lcom/boohee/scale_sdk/data/BHScaleEightElectrodeData;)V',
        'setExt_info(Lcom/boohee/scale_sdk/data/BHWeightExtInfo;)V',
        'setBmi(F)V', 'setBodyfat(F)V', 'setFat_mass(F)V', 'setMuscle(D)V', 'setMuscle_rate(D)V',
        'setSkeletal_muscle_mass(D)V', 'setWater(D)V', 'setWater_content(D)V', 'setProtein(D)V',
        'setBone(D)V', 'setBone_rate(D)V', 'setVisfat(D)V', 'setBmr(I)V', 'setBodyage(I)V',
        'setHealth_score(D)V', 'setWaist_hip_ratio(D)V', 'setFat_free_weight(D)V', 'setStature(I)V',
        'setWeight_source(Ljava/lang/String;)V', 'setWeight_source_name(Ljava/lang/String;)V',
    },
    'com.boohee.scale_sdk.BHScaleManager': {
        'getBuilder()Lcom/boohee/scale_sdk/BHScaleManager$Builder;',
        'handleTheHistoryScaleModelDetailByScaleModel(Lcom/boohee/scale_sdk/data/BHScaleModel;)Lcom/boohee/scale_sdk/data/BHScaleModel;',
    },
    'qg.a': {'h()Lcom/heytap/health/account/IAccount;'},
    'com.heytap.health.account.IAccount': {'getSsoid()Ljava/lang/String;', 'f(Lje/b;)V'},
    'je.b': {'onLoginSuccess()V', 'onLogout()V'},
    'hq.a': {
        '<init>()V', 'd()Ljava/lang/String;', 'f()Ljava/lang/String;',
        'i(Z)V', 'k(Ljava/lang/String;)V', 'l(I)V', 'm(Ljava/lang/String;)V',
        'n(Ljava/lang/String;)V', 'o(Ljava/lang/String;)V', 'p(Ljava/lang/String;)V', 'q(Ljava/lang/String;)V',
    },
    'com.heytap.health.watchpair.watchconnect.pair.producttype.ProductCategorFragment': {
        'b0(Landroidx/preference/PreferenceScreen;)V',
    },
    'com.heytap.health.device.tab.controller.DeviceTabAdapterController': {
        'K(Ljava/lang/String;Ljava/util/List;Ljava/util/List;)V',
    },
    'com.heytap.health.devicemanager.processor.bean.UserDeviceInfo': {
        '<init>()V',
        'getModel()Ljava/lang/String;',
        'getMac()Ljava/lang/String;',
        'getDeviceUniqueId()Ljava/lang/String;',
        'setDeviceType(I)V',
        'setModel(Ljava/lang/String;)V',
        'setMac(Ljava/lang/String;)V',
        'setDeviceUniqueId(Ljava/lang/String;)V',
        'setDeviceName(Ljava/lang/String;)V',
        'setDeviceMarketName(Ljava/lang/String;)V',
        'setManufacturer(Ljava/lang/String;)V',
    },
    'com.heytap.health.devicemanager.devicetype.constants.b': {
        '<clinit>()V',
    },
    'com.heytap.health.devicemanager.processor.bean.TreadmillBleLimitBean': {
        '<init>(Ljava/lang/String;Ljava/lang/String;)V',
        'getModel()Ljava/lang/String;',
        'getDeviceType()Ljava/lang/String;',
    },
    'com.heytap.health.devicemanager.bluetooth.b': {
        '<init>(Ljava/lang/String;Ljava/lang/String;)V',
    },
    'com.heytap.health.devicemanager.bluetooth.d': {
        '<init>(Lcom/heytap/health/devicemanager/bluetooth/l;)V',
        'onScanFailed(I)V',
        'onScanResult(ILandroid/bluetooth/le/ScanResult;)V',
    },
    'com.heytap.health.devicemanager.bluetooth.l': {
        'g()Z',
        'j()V',
        'k()V',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListViewModel': {
        'o()Lcom/heytap/health/devicemanager/bluetooth/l;',
        'p()V',
        'O(Lcom/heytap/health/devicemanager/bluetooth/b;)V',
        'run()V',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListActivity': {
        'onCreateOptionsMenu(Landroid/view/Menu;)Z',
        'onOptionsItemSelected(Landroid/view/MenuItem;)Z',
        'onResume()V',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListAdapter': {
        'onBindViewHolder(Landroidx/recyclerview/widget/RecyclerView$ViewHolder;I)V',
    },
    'com.heytap.health.zxinglite.CaptureActivity': {
        'd2(Lkk0/f;)Z',
        'v6()V',
    },
    'com.heytap.health.base.base.BaseActivity': {
        'onCreateOptionsMenu(Landroid/view/Menu;)Z',
        'onOptionsItemSelected(Landroid/view/MenuItem;)Z',
    },
    'com.coui.appcompat.toolbar.COUIToolbar': {
        'getTitle()Ljava/lang/CharSequence;',
        'setTitle(Ljava/lang/CharSequence;)V',
    },
    'com.airbnb.lottie.LottieAnimationView': {
        'pauseAnimation()V',
        'playAnimation()V',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillGuideActivity': {
        'onCreate(Landroid/os/Bundle;)V',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectionActivity': {
        'j6(Lcom/heytap/sports/move/treadmill/ui/treadmill/SportDeviceConnectionActivity;)V',
        'm6()V',
        'onCreate(Landroid/os/Bundle;)V',
        'onNewIntent(Landroid/content/Intent;)V',
    },
    'com.heytap.sports.move.treadmill.manager.k': {
        'b(Ljava/lang/String;Z)V',
        'd()Landroidx/lifecycle/MutableLiveData;',
        'e()Landroidx/lifecycle/MutableLiveData;',
        'f()Landroidx/lifecycle/MutableLiveData;',
        'h()V',
        'i()V',
    },
    'com.heytap.sports.move.treadmill.manager.e': {
        'a()V',
        'b(Lcom/heytap/sports/move/treadmill/manager/RunData;)V',
    },
    'com.heytap.sports.move.treadmill.manager.RunData': {
        '<init>(IIIIIIZJ)V',
    },
    'com.heytap.sports.move.treadmill.manager.d': {
        'a(Lcom/heytap/sports/move/treadmill/manager/f;Ljava/lang/Long;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/String;)Lcom/heytap/databaseengine/model/SportDataDetail;',
        'b(Lcom/heytap/sports/move/treadmill/manager/f;)Lcom/heytap/databaseengine/model/OneTimeSport;',
    },
    'com.heytap.databaseengine.model.OneTimeSport': {
        'getSsoid()Ljava/lang/String;',
        'getStartTimestamp()J',
        'getEndTimestamp()J',
        'getDisplay()I',
        'getTimezone()Ljava/lang/String;',
        'getData()Ljava/lang/String;',
        'setData(Ljava/lang/String;)V',
        'getMetaData()Ljava/lang/String;',
        'setMetaData(Ljava/lang/String;)V',
        'setSportMode(I)V',
    },
    'vi.b': {
        'a(Lyi/a;)V',
        'b()V',
        'c(Ljava/util/UUID;Ljava/util/UUID;)Lwi/f;',
        'e()Ls9/e1;',
        'j(Lyi/a;)V',
        'k(Ljava/util/UUID;Ljava/util/UUID;)Lyi/a;',
    },
    'vi.d': {
        'onCharacteristicChanged(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;)V',
        'onCharacteristicRead(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;I)V',
        'onCharacteristicWrite(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;I)V',
        'onDescriptorWrite(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattDescriptor;I)V',
        'onMtuChanged(Landroid/bluetooth/BluetoothGatt;II)V',
        'onConnectionStateChange(Landroid/bluetooth/BluetoothGatt;II)V',
    },
    'wi.a': {
        'b(Lwi/b;)V',
    },
    'wi.d': {
        'onCharacteristicChanged([B)V',
    },
    'com.heytap.sports.cast.watch.protocol.c': {
        'q(Lcom/heytap/sportwatch/proto/ScreenMirrorSportProto$ExerciseSampleData;)Ljava/util/Map;',
    },
    'com.heytap.databaseengineservice.store.business.HeartRateStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.device.ui.weight.utils.i0': {
        'f()Lcom/heytap/device/ui/weight/utils/h0;',
    },
    'com.heytap.sporthealth.blib.basic.ui.BasicPreferenceFragment': {
        'U()Lcom/heytap/sporthealth/blib/basic/BasicStateViewModel;',
    },
    'com.heytap.sporthealth.blib.basic.BasicStateViewModel': {
        'y()Ljava/lang/Object;',
    },
    'com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp': {
        '<init>()V',
    },
    'com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp$ProductCategory': {
        '<init>()V',
    },
    'com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp$Product': {
        '<init>()V',
    },
    'com.heytap.health.devicemanager.lock.LocKDMHashSet': {
        'writeLock()V',
        'writeUnLock()V',
    },
    'yi.a': {
        'b()I',
    },
    'pr.d': set(),
    'xi.e': {
        '<init>([B)V',
        'b(II)Ljava/lang/Integer;',
    },
    'androidx.preference.Preference': {
        'getTitle()Ljava/lang/CharSequence;',
        'setIcon(I)V',
        'setIcon(Landroid/graphics/drawable/Drawable;)V',
        'setOnPreferenceClickListener(Landroidx/preference/Preference$OnPreferenceClickListener;)V',
    },
    'androidx.preference.PreferenceGroup': {
        'getPreferenceCount()I',
        'getPreference(I)Landroidx/preference/Preference;',
    },
    'androidx.preference.Preference$OnPreferenceClickListener': {
        'onPreferenceClick(Landroidx/preference/Preference;)Z',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningActivity': {
        'onCreate(Landroid/os/Bundle;)V',
        'l6()V',
        'r6(Lcom/heytap/sports/move/treadmill/manager/RunData;)V',
        'onDestroy()V',
    },
    'com.heytap.sports.move.service.LockScreenService': {
        'd()V',
    },
    'com.heytap.sports.move.service.b': {
        'a(Z)Landroid/content/Intent;',
    },
    'com.heytap.sports.cast.phone.p0': {
        'b(Landroid/content/Context;)Landroid/app/PendingIntent;',
    },
    'com.heytap.health.base.app.d': {
        'e()V',
    },
    'com.heytap.health.sport.moving.d': {
        'e()Z',
    },
    'androidx.lifecycle.LiveData': {
        'removeObserver(Landroidx/lifecycle/Observer;)V',
    },
}

REQUIRED_FIELDS = {
    BASE + 'y': {
        'd:Lcom/heytap/device/ui/weight/scale/boohee/h;',
        'g:Ljava/lang/String;',
    },
    BASE + 'h': {
        'Companion:Lcom/heytap/device/ui/weight/scale/boohee/c;',
        'e:Landroid/os/Handler;',
        'j:Lab1/a;',
        'v:Lcom/heytap/device/ui/weight/scale/boohee/w;',
        'x:Lfh1/a;',
        'n:Z',
    },
    BASE + 'z': {
        'INSTANCE:Lcom/heytap/device/ui/weight/scale/boohee/z;',
    },
    BASE + 'g0': {
        'INSTANCE:Lcom/heytap/device/ui/weight/scale/boohee/g0;',
    },
    BASE + 'f0': {
        'i:I',
        'j:Ljava/lang/String;',
        'k:J',
        'm:Ljava/lang/String;',
    },
    'com.heytap.device.ui.weight.scale.w': {
        'INSTANCE:Lcom/heytap/device/ui/weight/scale/w;',
    },
    'com.heytap.device.ui.weight.scale.ScaleVendor': {
        'BOOHEE:Lcom/heytap/device/ui/weight/scale/ScaleVendor;',
    },
    'com.boohee.scale_sdk.device.BHScaleType': {
        'BHScaleType_eight_bodyFat:Lcom/boohee/scale_sdk/device/BHScaleType;',
    },
    'com.boohee.scale_sdk.device.BHDeviceModel': {
        'isConnectScale:Z',
    },
    BASE + 'w': {
        'b:Z',
        'e:Lbg1/b;',
    },
    'com.heytap.health.devicemanager.util.g': {
        'a:Landroidx/appcompat/app/AppCompatActivity;',
        'c:Lcom/heytap/health/devicemanager/util/f;',
    },
    'com.heytap.device.ui.weight.BodyFatMeasureActivity': {
        'l:Lcom/heytap/device/ui/weight/BodyFatMeasureViewModel;',
    },
    'com.heytap.device.ui.weight.BodyFatMeasureViewModel': {
        'l:Landroidx/lifecycle/MutableLiveData;',
        'm:Landroidx/lifecycle/MutableLiveData;',
        'n:Lio/reactivex/rxjava3/disposables/Disposable;',
        'o:Lio/reactivex/rxjava3/disposables/Disposable;',
        'q:Z',
        'r:Z',
        's:Z',
        'u:Ljava/lang/String;',
        'v:Ljava/lang/String;',
        'w:Lcom/boohee/scale_sdk/data/BHScaleModel;',
        'x:D',
        'z:Lcom/heytap/databaseengine/model/weight/WeightBodyFat;',
    },
    'com.heytap.device.ui.weight.t': {
        'a:Lcom/heytap/device/ui/weight/BodyFatScaleBindActivity;',
    },
    'com.heytap.device.download.WeightScaleDownloadManager$setIdImg$1': {
        '$image:Landroid/widget/ImageView;',
        'label:I',
    },
    'hq.a': {
        'd:I',
        'f:Ljava/lang/String;',
        'm:Z',
    },
    'com.heytap.health.devicemanager.devicetype.constants.b': {
        'TREADMILL_BLE_LIMIT_BEANS:Ljava/util/List;',
        'TREADMILL_TYPES:Ljava/util/List;',
        'TREADMILL_MODELIDS:Ljava/util/List;',
    },
    'com.heytap.health.devicemanager.bluetooth.b': {
        'a:Ljava/lang/String;',
        'b:Ljava/lang/String;',
        'c:Landroid/bluetooth/le/ScanRecord;',
        'e:I',
    },
    'com.heytap.health.devicemanager.bluetooth.d': {
        'a:Lcom/heytap/health/devicemanager/bluetooth/l;',
    },
    'com.heytap.health.devicemanager.bluetooth.l': {
        'r:Landroid/bluetooth/le/BluetoothLeScanner;',
        's:Lcom/heytap/health/devicemanager/bluetooth/d;',
    },
    'com.heytap.health.devicemanager.bluetooth.a': {
        'j:Ljava/lang/Object;',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListViewModel': {
        'k:Ljava/util/List;',
        'l:Ljava/lang/String;',
        'n:Lcom/heytap/health/devicemanager/lock/LocKDMHashSet;',
        'o:Ljava/util/LinkedHashSet;',
        'q:Landroidx/lifecycle/MutableLiveData;',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectionActivity': {
        'k:Ljava/lang/String;',
        'm:Lcom/heytap/sports/move/treadmill/ui/treadmill/SportDeviceConnectViewModel;',
        'o:Z',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel': {
        'j:Lcom/heytap/sports/move/treadmill/manager/k;',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListActivity': {
        'o:Lcom/airbnb/lottie/LottieAnimationView;',
        's:Landroid/os/Handler;',
        'w:I',
        'z:Lcom/heytap/health/watchpair/watchconnect/pair/pair/DeviceListViewModel;',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListAdapter': {
        'i:Ljava/util/LinkedList;',
    },
    'bk0.e': {
        'a:Ljava/lang/String;',
        'b:Ljava/lang/String;',
        'c:I',
    },
    'kk0.f': {
        'a:Ljava/lang/String;',
    },
    'com.heytap.health.base.base.BaseActivity': {
        'mToolbar:Lcom/coui/appcompat/toolbar/COUIToolbar;',
    },
    'com.heytap.sports.move.treadmill.manager.k': {
        'a:Lvi/b;',
        'c:I',
        'd:I',
        'e:Ljava/lang/String;',
        'g:Landroidx/lifecycle/MutableLiveData;',
        'i:Lcom/heytap/sports/move/treadmill/manager/e;',
        'j:Lpr/d;',
        'k:Lcom/heytap/sports/move/treadmill/manager/RunData;',
    },
    'com.heytap.sports.move.treadmill.manager.f': {
        'c:Ljava/lang/String;',
    },
    'wi.b': {
        'a:I',
    },
    'vi.b': {
        'i:Ljava/lang/String;',
        'j:Landroid/os/Handler;',
        'l:Lvi/d;',
        'm:Ljava/util/LinkedList;',
        'o:Ljava/util/concurrent/atomic/AtomicReference;',
    },
    's9.e1': {
        'j:Ljava/lang/Object;',
        'l:Ljava/lang/Object;',
    },
    'n11.c': {
        'i:I',
        'j:Ljava/lang/Object;',
        'k:Ljava/lang/Object;',
        'l:Ljava/lang/Object;',
    },
    'vi.d': {
        'b:Landroid/bluetooth/BluetoothGatt;',
    },
    'wi.f': {
        'a:Ljx0/j0;',
        'b:Lsp/a;',
        'c:Lwi/d;',
        'd:I',
    },
    'yi.a': {
        'a:I',
        'c:Lwi/a;',
    },
    'com.heytap.sporthealth.blib.helper.HCOUIJumpPreference': {
        'j:Ljava/lang/String;',
        'k:I',
    },
    'com.heytap.sporthealth.blib.compose.composable.i': {
        'a:Ljava/lang/String;',
        'e:Ljava/lang/Integer;',
        'f:Z',
    },
    'com.heytap.device.ui.weight.utils.h0': {
        'd:Ljava/lang/Boolean;',
        'e:I',
        'f:F',
        'g:F',
    },
    'com.heytap.health.zxinglite.CaptureActivity': {
        's:Z',
    },
    'com.boohee.scale_sdk.BHScaleManager$Builder': {
        'userModel:Lcom/boohee/scale_sdk/user/BHUserModel;',
    },
    'com.boohee.scale_sdk.user.BHUserModel': {
        'age:I',
        'weight:F',
        'userHeight:F',
        'sex:Lcom/boohee/scale_sdk/user/BHUserGender;',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningActivity': {
        'B:Landroid/widget/TextView;',
        'C:Z',
        'E:Lcom/heytap/sports/move/treadmill/manager/RunData;',
        'F:Ljava/lang/String;',
        'H:Landroidx/appcompat/app/AlertDialog;',
        'I:Ljava/lang/String;',
        'L:Z',
        'M:Lcom/heytap/health/base/app/d;',
        'Q:Lwt0/i;',
        'R:Lwt0/i;',
        'S:Lwt0/i;',
        'u:Lcom/heytap/sports/move/treadmill/ui/treadmill/TreadmillRunningViewModel;',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningViewModel': {
        'j:Lcom/heytap/sports/move/treadmill/manager/k;',
        'k:Lcom/heytap/sports/move/treadmill/manager/g;',
    },
    'com.heytap.sports.move.service.b': {
        'a:Lcom/heytap/sports/move/service/LockScreenService;',
    },
    'com.heytap.sports.move.service.LockScreenService': {
        'p:Z',
    },
    'com.heytap.health.sport.moving.d': {
        'INSTANCE:Lcom/heytap/health/sport/moving/d;',
    },
    'com.heytap.device.ui.weight.BodyFatScaleBindActivity': {
        'F:Ljava/lang/String;',
        'H:Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;',
        'I:Ljava/lang/String;',
    },
    'com.heytap.device.ui.weight.BodyFatScalePairGuideActivity': {
        'p:Ljava/lang/String;',
    },
    'gq.a': {
        'BODY_FAT_DEVICE_TYPE:Ljava/lang/String;',
        'BODY_FAT_DEVICE_NAME:Ljava/lang/String;',
        'BODY_FAT_DEVICE_MAC:Ljava/lang/String;',
        'BODY_FAT_SCALE_VENDOR:Ljava/lang/String;',
        'BODY_FAT_VENDOR_BOOHEE:Ljava/lang/String;',
        'BODY_FAT_MODELS_BOOHEE:[Ljava/lang/String;',
        'BODY_FAT_MODELS_BOOHEE_BROADCAST:[Ljava/lang/String;',
        'BODY_FAT_MODELS_BOOHEE_CONNECT:[Ljava/lang/String;',
    },
    'xi.e': {
        'a:[B',
    },
    'com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp': {
        'modelsList:Ljava/util/List;',
    },
    'com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp$ProductCategory': {
        'deviceTypeName:Ljava/lang/String;',
        'modelList:Ljava/util/List;',
    },
    'com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp$Product': {
        'deviceName:Ljava/lang/String;',
        'deviceType:I',
        'imageList:Ljava/util/List;',
        'imageUrl:Ljava/lang/String;',
        'model:Ljava/lang/String;',
        'slogan:Ljava/lang/String;',
        'thirdPartyModel:Ljava/lang/String;',
    },
}


REQUIRED_SUPERCLASSES = {
    'pr.d': 'xi.e',
    'com.heytap.health.devicemanager.bluetooth.l': 'com.heytap.health.devicemanager.bluetooth.a',
}


def build_profile_6132():
    req = {k: set(v) for k, v in REQUIRED.items()}
    flds = {k: set(v) for k, v in REQUIRED_FIELDS.items()}
    supers = dict(REQUIRED_SUPERCLASSES)

    def rename_cls(m, old, new):
        if old in m:
            m[new] = m.pop(old)

    rename_cls(req, 'com.heytap.sporthealth.blib.compose.composable.l', 'com.heytap.sporthealth.blib.compose.composable.k')
    rename_cls(req, 'com.heytap.sporthealth.blib.compose.composable.i', 'com.heytap.sporthealth.blib.compose.composable.h')
    rename_cls(flds, 'com.heytap.sporthealth.blib.compose.composable.i', 'com.heytap.sporthealth.blib.compose.composable.h')
    req[BASE + 'y'] = {
        'd(Lcom/heytap/device/ui/weight/scale/f;Lkotlin/jvm/functions/Function0;Lcom/heytap/device/ui/weight/scale/f;)V',
        'a(Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;Lcom/heytap/device/ui/weight/scale/f;Laa/d;)V',
        'b()V', 'c()V', 'stopSearch()V', 'release()V',
    }
    req['com.heytap.device.manager.WeightScaleServiceImpl'] = {
        'q0(Lcom/heytap/databaseengine/model/weight/WeightBodyFat;Ljava/lang/String;)Lcom/heytap/databaseengine/model/weight/WeightBodyFat;',
    }
    req['com.heytap.health.devicemanager.util.f'] = {'M()V', 'b0()V', 'h()V'}
    rename_cls(req, 'gq.a', 'nq.a')
    rename_cls(flds, 'gq.a', 'nq.a')
    rename_cls(req, 'fh1.a', 'c31.a')
    rename_cls(req, 'bg1.b', 's81.a')
    req['s81.a'] = {'z(Ljava/lang/String;)V'}
    rename_cls(req, 'n11.c', 'com.platform.account.third.api.b')
    req['com.platform.account.third.api.b'] = {
        '<init>(Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;)V',
        'N0(Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;)V',
        'M0(Ljava/lang/String;)V',
    }
    rename_cls(req, 'qg.a', 'u0.b')
    req['u0.b'] = {'p()Lcom/heytap/health/account/IAccount;'}
    req['com.heytap.health.account.IAccount'] = {'getSsoid()Ljava/lang/String;', 'e(Lqe/b;)V'}
    rename_cls(req, 'je.b', 'qe.b')
    rename_cls(req, 'hq.a', 'oq.a')
    rename_cls(flds, 'hq.a', 'oq.a')
    rename_cls(req, 'com.heytap.health.devicemanager.bluetooth.b', 'com.heytap.health.devicemanager.bluetooth.a')
    flds.pop('com.heytap.health.devicemanager.bluetooth.a', None)
    rename_cls(flds, 'com.heytap.health.devicemanager.bluetooth.b', 'com.heytap.health.devicemanager.bluetooth.a')
    req['com.heytap.health.devicemanager.bluetooth.c'] = {
        '<init>(Lcom/heytap/health/devicemanager/bluetooth/k;)V',
        'onScanFailed(I)V',
        'onScanResult(ILandroid/bluetooth/le/ScanResult;)V',
    }
    req.pop('com.heytap.health.devicemanager.bluetooth.d', None)
    rename_cls(req, 'com.heytap.health.devicemanager.bluetooth.l', 'com.heytap.health.devicemanager.bluetooth.k')
    flds['com.heytap.health.devicemanager.bluetooth.c'] = {'a:Lcom/heytap/health/devicemanager/bluetooth/k;'}
    flds.pop('com.heytap.health.devicemanager.bluetooth.d', None)
    flds['com.heytap.health.devicemanager.bluetooth.k'] = {
        'r:Landroid/bluetooth/le/BluetoothLeScanner;',
        's:Lcom/heytap/health/devicemanager/bluetooth/c;',
    }
    flds.pop('com.heytap.health.devicemanager.bluetooth.l', None)
    flds['am1.a'] = {'j:Ljava/lang/Object;'}
    req['com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListViewModel'] = {
        'o()Lcom/heytap/health/devicemanager/bluetooth/k;',
        'p()V',
        'u(Lcom/heytap/health/devicemanager/bluetooth/a;)V',
        'run()V',
    }
    req['com.heytap.health.zxinglite.CaptureActivity'] = {'o4(Lrk0/g;)Z', 'v6()V'}
    rename_cls(flds, 'bk0.e', 'ik0.e')
    rename_cls(flds, 'kk0.f', 'rk0.g')
    rename_cls(req, 'com.heytap.sports.move.treadmill.manager.k', 'com.heytap.sports.move.treadmill.manager.l')
    req['com.heytap.sports.move.treadmill.manager.e'] = {
        'a(Lcom/heytap/sports/move/treadmill/manager/g;Ljava/lang/Long;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/String;)Lcom/heytap/databaseengine/model/SportDataDetail;',
        'b(Lcom/heytap/sports/move/treadmill/manager/g;)Lcom/heytap/databaseengine/model/OneTimeSport;',
    }
    req['com.heytap.sports.move.treadmill.manager.f'] = {'a()V', 'b(Lcom/heytap/sports/move/treadmill/manager/RunData;)V'}
    req.pop('com.heytap.sports.move.treadmill.manager.d', None)
    flds['com.heytap.sports.move.treadmill.manager.l'] = {
        'a:Lcj/b;', 'c:I', 'd:I', 'e:Ljava/lang/String;',
        'g:Landroidx/lifecycle/MutableLiveData;',
        'i:Lcom/heytap/sports/move/treadmill/manager/f;',
        'j:Lwr/d;', 'k:Lcom/heytap/sports/move/treadmill/manager/RunData;',
    }
    flds.pop('com.heytap.sports.move.treadmill.manager.k', None)
    flds['com.heytap.sports.move.treadmill.manager.g'] = {'c:Ljava/lang/String;'}
    flds.pop('com.heytap.sports.move.treadmill.manager.f', None)
    flds['com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectViewModel'] = {
        'j:Lcom/heytap/sports/move/treadmill/manager/l;',
    }
    flds['com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningViewModel'] = {
        'j:Lcom/heytap/sports/move/treadmill/manager/l;',
        'k:Lcom/heytap/sports/move/treadmill/manager/h;',
    }
    flds['com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningActivity'] = {
        (x.replace('Lwt0/i;', 'Lhu0/j;') if 'Lwt0/i;' in x else x)
        for x in flds['com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningActivity']
    }
    req['cj.b'] = {
        'a(Lfj/a;)V', 'b()V', 'c(Ljava/util/UUID;Ljava/util/UUID;)Ldj/f;',
        'e()Lcom/platform/account/third/api/b;', 'j(Lfj/a;)V', 'k(Ljava/util/UUID;Ljava/util/UUID;)Lfj/a;',
    }
    req.pop('vi.b', None)
    rename_cls(req, 'vi.d', 'cj.d')
    rename_cls(flds, 'vi.d', 'cj.d')
    flds['cj.b'] = {
        'i:Ljava/lang/String;', 'j:Landroid/os/Handler;', 'l:Lcj/d;',
        'm:Ljava/util/LinkedList;', 'o:Ljava/util/concurrent/atomic/AtomicReference;',
    }
    flds.pop('vi.b', None)
    flds.pop('n11.c', None)
    flds['com.platform.account.third.api.b'] = {
        'i:I',
        'j:Ljava/lang/Object;',
        'k:Ljava/lang/Object;',
        'l:Ljava/lang/Object;',
    }
    flds.pop('s9.e1', None)
    req['dj.a'] = {'b(Ldj/b;)V'}
    req.pop('wi.a', None)
    rename_cls(req, 'wi.d', 'dj.d')
    rename_cls(flds, 'wi.b', 'dj.b')
    flds['dj.f'] = {'a:Lux0/a;', 'b:Lk31/b;', 'c:Ldj/d;', 'd:I'}
    flds.pop('wi.f', None)
    rename_cls(req, 'yi.a', 'fj.a')
    flds['fj.a'] = {'a:I', 'c:Ldj/a;'}
    flds.pop('yi.a', None)
    req['com.heytap.device.ui.weight.utils.h0'] = {'f()Lcom/heytap/device/ui/weight/utils/g0;'}
    req.pop('com.heytap.device.ui.weight.utils.i0', None)
    rename_cls(flds, 'com.heytap.device.ui.weight.utils.h0', 'com.heytap.device.ui.weight.utils.g0')
    req['com.heytap.sporthealth.blib.basic.BasicStateViewModel'] = {'z()Ljava/lang/Object;'}
    rename_cls(req, 'pr.d', 'wr.d')
    rename_cls(req, 'xi.e', 'ej.e')
    rename_cls(flds, 'xi.e', 'ej.e')
    rename_cls(req, 'com.heytap.sports.cast.phone.p0', 'com.heytap.sports.cast.phone.r0')
    flds[BASE + 'h'] = {
        'Companion:Lcom/heytap/device/ui/weight/scale/boohee/c;',
        'e:Landroid/os/Handler;', 'j:La10/c;',
        'v:Lcom/heytap/device/ui/weight/scale/boohee/w;',
        'x:Lc31/a;', 'n:Z',
    }
    flds[BASE + 'w'] = {'b:Z', 'e:Ls81/a;'}
    supers.clear()
    supers['wr.d'] = 'ej.e'
    supers['com.heytap.health.devicemanager.bluetooth.k'] = 'am1.a'
    return req, flds, supers


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk')
    parser.add_argument('--profile', choices=['auto', '6.13.4', '6.13.3', '6.13.2'], default='auto')
    args = parser.parse_args()
    classes = {}
    all_fields = {}
    all_superclasses = {}
    with zipfile.ZipFile(args.apk) as apk:
        manifest_bytes = apk.read('AndroidManifest.xml') if 'AndroidManifest.xml' in apk.namelist() else b''
        for name in apk.namelist():
            if name.endswith('.dex'):
                methods_map, fields_map, super_map = declarations(apk.read(name))
                for owner, methods in methods_map.items():
                    classes.setdefault(owner, set()).update(methods)
                for owner, flds in fields_map.items():
                    all_fields.setdefault(owner, set()).update(flds)
                all_superclasses.update(super_map)
    profile = args.profile
    if profile == 'auto':
        if 'BODY_FAT_MODELS_BOOHEE:[Ljava/lang/String;' in all_fields.get('gq.a', set()):
            if '6.13.4'.encode('utf-16le') in manifest_bytes or b'6.13.4' in manifest_bytes:
                profile = '6.13.4'
            elif '6.13.3'.encode('utf-16le') in manifest_bytes or b'6.13.3' in manifest_bytes:
                profile = '6.13.3'
            else:
                profile = '6.13.4'
        elif 'BODY_FAT_MODELS_BOOHEE:[Ljava/lang/String;' in all_fields.get('nq.a', set()):
            profile = '6.13.2'
        else:
            raise SystemExit('Could not auto-detect profile; specify --profile explicitly')
    if profile == '6.13.2':
        req, req_fields, req_supers = build_profile_6132()
    else:
        req, req_fields, req_supers = REQUIRED, REQUIRED_FIELDS, REQUIRED_SUPERCLASSES
    for owner, methods in req.items():
        if owner not in classes:
            raise SystemExit('Missing class: ' + owner)
        if not (methods <= classes[owner]):
            raise SystemExit('Missing methods: ' + owner + ' ' + repr(methods - classes[owner]))
    for owner, flds in req_fields.items():
        if owner not in all_fields:
            raise SystemExit('Missing field owner: ' + owner)
        if not (flds <= all_fields[owner]):
            raise SystemExit('Missing fields: ' + owner + ' ' + repr(flds - all_fields[owner]))
    for cls, expected_super in req_supers.items():
        actual_super = all_superclasses.get(cls)
        if actual_super != expected_super:
            raise SystemExit('Unexpected superclass: %s expected %s got %r' % (cls, expected_super, actual_super))
    print('PASS: %d host classes, %d method signatures, %d exact fields, and %d superclasses verified for OPPO Health %s' %
          (len(req), sum(map(len, req.values())), sum(map(len, req_fields.values())), len(req_supers), profile))


if __name__ == '__main__':
    main()
