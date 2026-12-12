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
    'com.heytap.health.bodyfat.viewmodel.BodyFatUnclaimedViewModel': {
        'v(IJ)V',
    },
    'com.heytap.databaseengine.model.weight.WeightBodyFat': {
        'getDeviceName()Ljava/lang/String;',
        'setDeviceName(Ljava/lang/String;)V',
        'getDeviceUniqueId()Ljava/lang/String;',
        'getBodyCompositionDetail()Ljava/lang/String;',
        'setUserTagId(Ljava/lang/String;)V',
        'getMeasurementTime()J',
        'getWeight()Ljava/lang/String;',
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
        'getStartTimestamp()J',
        'getDistance()I',
        'getDisplay()I',
        'getWorkout()I',
        'getDeviceUniqueId()Ljava/lang/String;',
    },
    'com.heytap.device.download.c': {
        'c(Landroidx/fragment/app/FragmentActivity;Ljava/lang/String;Landroid/widget/ImageView;ZI)V',
    },
    'com.heytap.device.ui.weight.about.BodyFatScaleDeviceInfoActivity': {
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
    },
    'com.boohee.scale_sdk.device.BHDeviceModel': {
        '<init>(Ljava/lang/String;Ljava/lang/String;)V', 'setDeviceId(Ljava/lang/String;)V',
        'setDeviceMac(Ljava/lang/String;)V', 'setDeviceModel(Ljava/lang/String;)V',
        'setDeviceName(Ljava/lang/String;)V', 'setDeviceType(Lcom/boohee/scale_sdk/device/BHScaleType;)V',
    },
    'com.boohee.scale_sdk.device.BHScaleType': {'values()[Lcom/boohee/scale_sdk/device/BHScaleType;'},
    'com.boohee.scale_sdk.data.BHScaleEightElectrodeData': {'<init>(DDDDDDDDDD)V'},
    'com.boohee.scale_sdk.data.BHWeightExtInfo': {
        '<init>()V', 'setSmi(Ljava/lang/Double;)V',
        'setLeft_arm_muscle_mass(Ljava/lang/Double;)V', 'setLeft_arm_bodyfat_mass(Ljava/lang/Double;)V',
        'setRight_arm_muscle_mass(Ljava/lang/Double;)V', 'setRight_arm_bodyfat_mass(Ljava/lang/Double;)V',
        'setTrunk_muscle_mass(Ljava/lang/Double;)V', 'setTrunk_bodyfat_mass(Ljava/lang/Double;)V',
        'setLeft_leg_muscle_mass(Ljava/lang/Double;)V', 'setLeft_leg_bodyfat_mass(Ljava/lang/Double;)V',
        'setRight_leg_muscle_mass(Ljava/lang/Double;)V', 'setRight_leg_bodyfat_mass(Ljava/lang/Double;)V',
    },
    'com.boohee.scale_sdk.data.BHScaleModel': {
        '<init>()V', 'setWeight(F)V', 'setBodyResistance(F)V', 'setHeartRate(I)V', 'setSecond(J)V',
        'setHistory(Z)V', 'setLockData(Z)V', 'setDeviceModel(Lcom/boohee/scale_sdk/device/BHDeviceModel;)V',
        'setElectrodeData(Lcom/boohee/scale_sdk/data/BHScaleEightElectrodeData;)V',
        'setExt_info(Lcom/boohee/scale_sdk/data/BHWeightExtInfo;)V',
    },
    'com.boohee.scale_sdk.BHScaleManager': {
        'getBuilder()Lcom/boohee/scale_sdk/BHScaleManager$Builder;',
        'handleTheHistoryScaleModelDetailByScaleModel(Lcom/boohee/scale_sdk/data/BHScaleModel;)Lcom/boohee/scale_sdk/data/BHScaleModel;',
    },
    'com.heytap.health.wallet.utils.j': {'o()Lpg/a;'},
    'pg.a': {'getSsoid()Ljava/lang/String;', 'c(Lah/b;)V'},
    'ah.b': {'onLoginSuccess()V', 'onLogout()V'},
    'zt.a': {'<init>()V', 'i(Z)V', 'k(Ljava/lang/String;)V', 'l(I)V', 'm(Ljava/lang/String;)V', 'n(Ljava/lang/String;)V', 'o(Ljava/lang/String;)V', 'p(Ljava/lang/String;)V', 'q(Ljava/lang/String;)V'},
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
        'onScanResult(ILandroid/bluetooth/le/ScanResult;)V',
    },
    'com.heytap.health.devicemanager.bluetooth.l': {
        'j()V',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListViewModel': {
        'p()Lcom/heytap/health/devicemanager/bluetooth/l;',
        'q()V',
        'r(Lcom/heytap/health/devicemanager/bluetooth/b;)V',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListActivity': {
        'onCreateOptionsMenu(Landroid/view/Menu;)Z',
        'onOptionsItemSelected(Landroid/view/MenuItem;)Z',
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
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillGuideActivity': {
        'onCreate(Landroid/os/Bundle;)V',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.SportDeviceConnectionActivity': {
        'onCreate(Landroid/os/Bundle;)V',
    },
    'com.heytap.sports.move.treadmill.manager.l': {
        'e()Landroidx/lifecycle/MutableLiveData;',
        'f()Landroidx/lifecycle/MutableLiveData;',
        'h()V',
        'i()V',
    },
    'com.heytap.sports.move.treadmill.manager.i': {
        'onCharacteristicChanged([B)V',
    },
    'com.heytap.sports.move.treadmill.manager.f': {
        'b(Lcom/heytap/sports/move/treadmill/manager/RunData;)V',
    },
    'com.heytap.sports.move.treadmill.manager.RunData': {
        '<init>(IIIIIIZJ)V',
    },
    'com.heytap.sports.move.treadmill.manager.e': {
        'a(Lcom/heytap/sports/move/treadmill/manager/g;Ljava/lang/Long;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/Integer;Ljava/lang/String;)Lcom/heytap/databaseengine/model/SportDataDetail;',
        'b(Lcom/heytap/sports/move/treadmill/manager/g;)Lcom/heytap/databaseengine/model/OneTimeSport;',
    },
    'com.heytap.databaseengine.model.OneTimeSport': {
        'getData()Ljava/lang/String;',
        'setData(Ljava/lang/String;)V',
        'getMetaData()Ljava/lang/String;',
        'setMetaData(Ljava/lang/String;)V',
        'setSportMode(I)V',
    },
    'kl.b': {
        'a(Lnl/a;)V',
        'c(Ljava/util/UUID;Ljava/util/UUID;)Lll/f;',
        'k(Ljava/util/UUID;Ljava/util/UUID;)Lnl/a;',
    },
    'kl.d': {
        'onCharacteristicChanged(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;)V',
        'onCharacteristicRead(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;I)V',
        'onCharacteristicWrite(Landroid/bluetooth/BluetoothGatt;Landroid/bluetooth/BluetoothGattCharacteristic;I)V',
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
    'com.heytap.health.devicemanager.processor.cloudaccess.response.ProductCategoryRsp$ProductCategory': {
        '<init>()V',
    },
    'androidx.preference.Preference': {
        'getTitle()Ljava/lang/CharSequence;',
        'setIcon(I)V',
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
        'j6(Lcom/heytap/sports/move/treadmill/manager/RunData;)V',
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
        'v:Lcom/heytap/device/ui/weight/scale/boohee/w;',
        'x:Lorg/greenrobot/eventbus/m;',
        'n:Z',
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
        'u:Ljava/lang/String;',
        'v:Ljava/lang/String;',
    },
    'zt.a': {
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
        'o:Z',
    },
    'com.heytap.health.watchpair.watchconnect.pair.pair.DeviceListActivity': {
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
        'd:I',
        'e:Ljava/lang/String;',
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
    'kl.b': {
        'l:Lkl/d;',
    },
    'kl.d': {
        'b:Landroid/bluetooth/BluetoothGatt;',
    },
    'll.f': {
        'c:Lll/d;',
    },
    'nl.a': {
        'c:Lll/a;',
    },
    'com.heytap.device.ui.weight.utils.i0': {
        'd:Ljava/lang/Boolean;',
        'e:I',
        'f:F',
        'g:F',
    },
    'com.heytap.sports.move.treadmill.ui.treadmill.TreadmillRunningActivity': {
        'B:Landroid/widget/TextView;',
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
        assert owner in classes, 'Missing class: ' + owner
        assert methods <= classes[owner], 'Missing methods: ' + owner + ' ' + repr(methods - classes[owner])
    for owner, flds in REQUIRED_FIELDS.items():
        assert owner in all_fields, 'Missing field owner: ' + owner
        assert flds <= all_fields[owner], 'Missing fields: ' + owner + ' ' + repr(flds - all_fields[owner])
    print('PASS: %d host classes, %d method signatures, and %d exact fields verified for OPPO Health 6.11.11' %
          (len(REQUIRED), sum(map(len, REQUIRED.values())), sum(map(len, REQUIRED_FIELDS.values()))))


if __name__ == '__main__':
    main()
