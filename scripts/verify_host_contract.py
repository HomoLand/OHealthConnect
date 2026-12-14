#!/usr/bin/env python3
"""Verify actual DEX declarations used by the 6.11.11 bridge, without executing the APK."""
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
    for index in range(u32(96)):
        offset = u32(100) + index * 32
        name = types[u32(offset)][1:-1].replace('/', '.')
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
    return classes, class_fields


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
    BASE + 'z': {
        'c(Lcom/heytap/device/ui/weight/scale/f;Lkotlin/jvm/functions/Function0;Lcom/heytap/device/ui/weight/scale/f;)V',
        'd(Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;Lcom/heytap/device/ui/weight/scale/f;Lce/h;)V',
        'a()V', 'b()V', 'stopSearch()V', 'release()V',
    },
    BASE + 'w': {'a()V', 'b(Lcom/boohee/scale_sdk/device/BHDeviceModel;)Z', 'c(Ljava/lang/String;)V'},
    BASE + 'a0': {'a(Ljava/lang/String;)V', 'c(Ljava/lang/String;)V'},
    BASE + 'h0': {'a(ZLcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V'},
    BASE + 'j0': {
        'c(Lcom/boohee/scale_sdk/data/BHScaleModel;)Lorg/json/JSONObject;',
        'd(Lcom/boohee/scale_sdk/data/BHScaleModel;DLjava/lang/String;Ljava/lang/String;Ljava/lang/Long;)Lcom/heytap/databaseengine/model/weight/WeightBodyFat;',
    },
    BASE + 'k': {'apply(Ljava/lang/Object;)Ljava/lang/Object;'},
    'com.heytap.device.ui.weight.scale.z': {'o()V', 'q(Ljava/lang/String;)V'},
    'com.heytap.device.manager.WeightScaleServiceImpl': {
        'r0(Lcom/heytap/databaseengine/model/weight/WeightBodyFat;Ljava/lang/String;)Lcom/heytap/databaseengine/model/weight/WeightBodyFat;',
    },
    'com.heytap.databaseengineservice.store.business.BodyFatStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.sporthealth.blib.compose.composable.e': {
        'c(Ljava/lang/String;Ljava/util/ArrayList;Landroidx/compose/ui/Modifier$Companion;Landroidx/compose/runtime/Composer;I)V',
    },
    'com.heytap.sporthealth.blib.compose.composable.c': {
        '<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;ZZLkotlin/jvm/functions/Function0;)V',
    },
    'com.heytap.health.bodyfat.viewmodel.BodyFatUnclaimedViewModel': {
        'v(IJ)V',
        's(Lcom/heytap/databaseengine/model/weight/WeightBodyFat;Ljava/lang/String;Ljava/lang/String;)V',
    },
    'com.heytap.device.ui.weight.scale.boohee.g0': {
        'accept(Ljava/lang/Object;)V',
    },
    'com.heytap.databaseengine.model.weight.WeightBodyFat': {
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
        'C4(Lkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
        'h(IJJ)V',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCHrvStore': {
        'a(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCWeightDataStore': {
        'a(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCHeartRateStore': {
        'a(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCSpo2DataStore': {
        'a(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCDailyActivityStore': {
        'a(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCSleepDataStore': {
        'a(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.HCWorkoutStore': {
        'a(Landroidx/health/connect/client/HealthConnectClient;JJLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
    },
    'com.heytap.health.dataShare.healthconnect.data.t': {
        'c(I)I',
        'e(Landroidx/health/connect/client/HealthConnectClient;Ljava/util/List;JLkotlin/coroutines/jvm/internal/ContinuationImpl;)Ljava/lang/Object;',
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
        's6(Lcom/heytap/device/ui/weight/BodyFatScaleBindActivity$UiState;)V',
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
    'yt.a': {'a(Ljava/lang/String;[Ljava/lang/String;)Z', 'b(Ljava/lang/String;)Ljava/lang/String;'},
    'e51.a': {'N()V'},
    'org.greenrobot.eventbus.m': {
        'monitorProcessData(Lcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V',
        'monitorLockData(Lcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V',
        'monitorHistoryData(Lcom/boohee/scale_sdk/device/BHDeviceModel;Lcom/boohee/scale_sdk/data/BHScaleModel;)V',
    },
    'ez.k': {'v(Ljava/lang/String;)V'},
    'com.platform.account.third.api.b': {
        '<init>(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;ZI)V',
        'J0(Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;)V',
        'I0(Ljava/lang/String;)V',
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
    'com.heytap.health.wallet.utils.j': {'o()Lpg/a;'},
    'pg.a': {'getSsoid()Ljava/lang/String;', 'c(Lah/b;)V'},
    'ah.b': {'onLoginSuccess()V', 'onLogout()V'},
    'zt.a': {
        '<init>()V', 'd()Ljava/lang/String;', 'f()Ljava/lang/String;',
        'i(Z)V', 'k(Ljava/lang/String;)V', 'l(I)V', 'm(Ljava/lang/String;)V',
        'n(Ljava/lang/String;)V', 'o(Ljava/lang/String;)V', 'p(Ljava/lang/String;)V', 'q(Ljava/lang/String;)V',
    },
    'com.heytap.health.watchface.business.mine.sharecode.redeem.s0': {'invoke(Ljava/lang/Object;)Ljava/lang/Object;'},
    'com.heytap.health.watchpair.watchconnect.pair.producttype.ProductCategorFragment': {
        'f0(Landroidx/preference/PreferenceScreen;)V',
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
        'p()Lcom/heytap/health/devicemanager/bluetooth/l;',
        'q()V',
        'r(Lcom/heytap/health/devicemanager/bluetooth/b;)V',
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
    'lx.c': {
        '<init>(Ljava/lang/Object;I)V',
        'onClick(Landroid/view/View;)V',
    },
    'com.heytap.health.zxinglite.CaptureActivity': {
        'B3(Lxn0/f;)Z',
        'n6()V',
    },
    'com.heytap.health.base.base.BaseActivity': {
        'onCreateOptionsMenu(Landroid/view/Menu;)Z',
        'onOptionsItemSelected(Landroid/view/MenuItem;)Z',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillGuideActivity': {
        'onCreate(Landroid/os/Bundle;)V',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectionActivity': {
        'b6(Lcom/heytap/sports/move/treadmill/ui/treadmill/SportDeviceConnectionActivity;)V',
        'e6()V',
        'onCreate(Landroid/os/Bundle;)V',
        'onNewIntent(Landroid/content/Intent;)V',
    },
    'com.heytap.sports.move.treadmill.manager.l': {
        'b(Ljava/lang/String;Z)V',
        'e()Landroidx/lifecycle/MutableLiveData;',
        'f()Landroidx/lifecycle/MutableLiveData;',
        'h()V',
        'i()V',
    },
    'com.heytap.sports.move.treadmill.manager.i': {
        'b(Lll/b;)V',
        'onCharacteristicChanged([B)V',
    },
    'com.heytap.sports.move.treadmill.manager.f': {
        'a()V',
        'b(Lcom/heytap/sports/move/treadmill/manager/RunData;)V',
    },
    'bw0.g': {
        'b(Lll/b;)V',
    },
    'com.heytap.sports.move.treadmill.manager.RunData': {
        '<init>(IIIIIIZJ)V',
    },
    'com.heytap.sports.move.treadmill.manager.e': {
        'a(Lcom/heytap/sports/move/treadmill/manager/g;Ljava/lang/Long;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/String;)Lcom/heytap/databaseengine/model/SportDataDetail;',
        'b(Lcom/heytap/sports/move/treadmill/manager/g;)Lcom/heytap/databaseengine/model/OneTimeSport;',
    },
    'com.heytap.databaseengine.model.OneTimeSport': {
        'getSsoid()Ljava/lang/String;',
        'getStartTimestamp()J',
        'getEndTimestamp()J',
        'getDisplay()I',
        'getData()Ljava/lang/String;',
        'setData(Ljava/lang/String;)V',
        'getMetaData()Ljava/lang/String;',
        'setMetaData(Ljava/lang/String;)V',
        'setSportMode(I)V',
    },
    'kl.b': {
        'a(Lnl/a;)V',
        'b()V',
        'c(Ljava/util/UUID;Ljava/util/UUID;)Lll/f;',
        'e()Lbj1/b;',
        'j(Lnl/a;)V',
        'k(Ljava/util/UUID;Ljava/util/UUID;)Lnl/a;',
    },
    'kl.d': {
        'onCharacteristicChanged(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;)V',
        'onCharacteristicRead(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;I)V',
        'onCharacteristicWrite(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;I)V',
        'onDescriptorWrite(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattDescriptor;I)V',
        'onMtuChanged(Landroid/bluetooth/BluetoothGatt;II)V',
        'onConnectionStateChange(Landroid/bluetooth/BluetoothGatt;II)V',
    },
    'll.a': {
        'b(Lll/b;)V',
    },
    'll.d': {
        'onCharacteristicChanged([B)V',
    },
    'com.heytap.sports.cast.watch.protocol.c': {
        'q(Lcom/heytap/sportwatch/proto/ScreenMirrorSportProto$ExerciseSampleData;)Ljava/util/Map;',
    },
    'com.heytap.databaseengineservice.store.business.HeartRateStore': {
        'b(Ljava/util/List;)I',
    },
    'com.heytap.device.ui.weight.utils.j0': {
        'f()Lcom/heytap/device/ui/weight/utils/i0;',
    },
    'com.heytap.sporthealth.blib.basic.ui.BasicPreferenceFragment': {
        'Y()Lcom/heytap/sporthealth/blib/basic/BasicStateViewModel;',
    },
    'com.heytap.sporthealth.blib.basic.BasicStateViewModel': {
        'B()Ljava/lang/Object;',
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
    'nl.a': {
        'b()I',
    },
    'gv.d': set(),
    'ml.e': {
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
        'e6()V',
        'j6(Lcom/heytap/sports/move/treadmill/manager/RunData;)V',
        'onDestroy()V',
    },
}

REQUIRED_FIELDS = {
    'com.heytap.health.watchface.business.mine.sharecode.redeem.s0': {
        'i:I',
        'j:Ljava/lang/Object;',
        'k:Ljava/lang/Object;',
    },
    BASE + 'z': {
        'd:Lcom/heytap/device/ui/weight/scale/boohee/h;',
        'g:Ljava/lang/String;',
    },
    BASE + 'h': {
        'Companion:Lcom/heytap/device/ui/weight/scale/boohee/c;',
        'e:Landroid/os/Handler;',
        'j:Landroidx/camera/core/processing/c;',
        'v:Lcom/heytap/device/ui/weight/scale/boohee/w;',
        'x:Lorg/greenrobot/eventbus/m;',
        'n:Z',
    },
    BASE + 'a0': {
        'INSTANCE:Lcom/heytap/device/ui/weight/scale/boohee/a0;',
    },
    BASE + 'h0': {
        'INSTANCE:Lcom/heytap/device/ui/weight/scale/boohee/h0;',
    },
    BASE + 'g0': {
        'i:I',
        'j:Ljava/lang/String;',
        'k:J',
        'm:Ljava/lang/String;',
    },
    'com.heytap.device.ui.weight.scale.z': {
        'INSTANCE:Lcom/heytap/device/ui/weight/scale/z;',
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
        'e:Lez/k;',
    },
    'e51.a': {
        'i:I',
        'j:Ljava/lang/Object;',
    },
    'com.heytap.device.ui.weight.BodyFatMeasureActivity': {
        'k:Lcom/heytap/device/ui/weight/BodyFatMeasureViewModel;',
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
    'zt.a': {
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
        'q:Landroid/bluetooth/le/BluetoothLeScanner;',
        'r:Lcom/heytap/health/devicemanager/bluetooth/d;',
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
        'j:Lcom/heytap/sports/move/treadmill/manager/l;',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListActivity': {
        'n:Lcom/airbnb/lottie/LottieAnimationView;',
        'r:Landroid/os/Handler;',
        'v:I',
        'y:Lcom/heytap/health/watchpair/watchconnect/pair/pair/DeviceListViewModel;',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListAdapter': {
        'i:Ljava/util/LinkedList;',
    },
    'on0.f': {
        'a:Ljava/lang/String;',
        'b:Ljava/lang/String;',
        'c:I',
    },
    'xn0.f': {
        'a:Ljava/lang/String;',
    },
    'com.heytap.health.base.base.BaseActivity': {
        'mToolbar:Lcom/coui/appcompat/toolbar/COUIToolbar;',
    },
    'com.heytap.sports.move.treadmill.manager.l': {
        'a:Lkl/b;',
        'c:I',
        'd:I',
        'e:Ljava/lang/String;',
        'g:Landroidx/lifecycle/MutableLiveData;',
        'i:Lcom/heytap/sports/move/treadmill/manager/f;',
        'j:Lgv/d;',
        'k:Lcom/heytap/sports/move/treadmill/manager/RunData;',
    },
    'com.heytap.sports.move.treadmill.manager.i': {
        'i:I',
        'j:Lcom/heytap/sports/move/treadmill/manager/l;',
    },
    'com.heytap.sports.move.treadmill.manager.g': {
        'c:Ljava/lang/String;',
    },
    'bw0.g': {
        'j:Ljava/lang/Object;',
    },
    'll.b': {
        'a:I',
    },
    'kl.b': {
        'i:Ljava/lang/String;',
        'j:Landroid/os/Handler;',
        'l:Lkl/d;',
        'm:Ljava/util/LinkedList;',
        'o:Ljava/util/concurrent/atomic/AtomicReference;',
    },
    'bj1.b': {
        'k:Ljava/lang/Object;',
    },
    'kl.d': {
        'b:Landroid/bluetooth/BluetoothGatt;',
    },
    'll.f': {
        'a:Lcom/amap/api/col/3sl/g1;',
        'b:Lld0/b;',
        'c:Lll/d;',
        'd:I',
    },
    'nl.a': {
        'a:I',
        'c:Lll/a;',
    },
    'com.heytap.sporthealth.blib.helper.HCOUIJumpPreference': {
        'j:Ljava/lang/String;',
        'k:I',
    },
    'com.heytap.sporthealth.blib.compose.composable.c': {
        'a:Ljava/lang/String;',
        'e:Ljava/lang/Integer;',
        'f:Z',
    },
    'com.heytap.device.ui.weight.utils.i0': {
        'd:Ljava/lang/Boolean;',
        'e:I',
        'f:F',
        'g:F',
    },
    'com.heytap.health.zxinglite.CaptureActivity': {
        's:Z',
    },
    'com.boohee.scale_sdk.user.BHUserModel': {
        'age:I',
        'weight:F',
        'userHeight:F',
        'sex:Lcom/boohee/scale_sdk/user/BHUserGender;',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningActivity': {
        'B:Landroid/widget/TextView;',
    },
    'com.heytap.device.ui.weight.BodyFatScaleBindActivity': {
        'E:Ljava/lang/String;',
        'G:Lcom/heytap/device/ui/weight/scale/BindableScaleDevice;',
        'H:Ljava/lang/String;',
    },
    'com.heytap.device.ui.weight.BodyFatScalePairGuideActivity': {
        'o:Ljava/lang/String;',
    },
    'yt.a': {
        'BODY_FAT_DEVICE_TYPE:Ljava/lang/String;',
        'BODY_FAT_DEVICE_NAME:Ljava/lang/String;',
        'BODY_FAT_DEVICE_MAC:Ljava/lang/String;',
        'BODY_FAT_SCALE_VENDOR:Ljava/lang/String;',
        'BODY_FAT_VENDOR_BOOHEE:Ljava/lang/String;',
        'BODY_FAT_MODELS_BOOHEE:[Ljava/lang/String;',
        'BODY_FAT_MODELS_BOOHEE_BROADCAST:[Ljava/lang/String;',
        'BODY_FAT_MODELS_BOOHEE_CONNECT:[Ljava/lang/String;',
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk')
    args = parser.parse_args()
    classes = {}
    all_fields = {}
    with zipfile.ZipFile(args.apk) as apk:
        for name in apk.namelist():
            if name.endswith('.dex'):
                methods_map, fields_map = declarations(apk.read(name))
                for owner, methods in methods_map.items():
                    classes.setdefault(owner, set()).update(methods)
                for owner, flds in fields_map.items():
                    all_fields.setdefault(owner, set()).update(flds)
    for owner, methods in REQUIRED.items():
        if owner not in classes:
            raise SystemExit('Missing class: ' + owner)
        if not (methods <= classes[owner]):
            raise SystemExit('Missing methods: ' + owner + ' ' + repr(methods - classes[owner]))
    for owner, flds in REQUIRED_FIELDS.items():
        if owner not in all_fields:
            raise SystemExit('Missing field owner: ' + owner)
        if not (flds <= all_fields[owner]):
            raise SystemExit('Missing fields: ' + owner + ' ' + repr(flds - all_fields[owner]))
    print('PASS: %d host classes, %d method signatures, and %d exact fields verified for OPPO Health 6.11.11' %
          (len(REQUIRED), sum(map(len, REQUIRED.values())), sum(map(len, REQUIRED_FIELDS.values()))))


if __name__ == '__main__':
    main()
