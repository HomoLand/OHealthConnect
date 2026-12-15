package io.github.homoland.ohealthconnect.hook.ftms

import android.bluetooth.BluetoothGatt
import android.bluetooth.le.AdvertiseCallback
import io.github.homoland.ohealthconnect.device.ftms.FtmsMachineType
import io.github.homoland.ohealthconnect.device.ftms.FtmsUuids
import io.github.homoland.ohealthconnect.hook.ftms.watch.BleHrsGattServer
import io.github.homoland.ohealthconnect.hook.ftms.watch.WatchHrBridge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WatchHrBridgeTest {
    @Before
    fun setUp() {
        WatchHrBridge.resetForTest()
    }

    @Test
    fun sportCastTakesPrecedenceOverPassiveStoreUntilExpired() {
        val baseMs = 1_000_000L
        WatchHrBridge.onRemoteWatchHr(118, baseMs, WatchHrBridge.SOURCE_PASSIVE_STORE)
        assertEquals(118, WatchHrBridge.latestHrBpm(baseMs + 200_000L))

        WatchHrBridge.onRemoteWatchHr(142, baseMs + 201_000L, WatchHrBridge.SOURCE_SPORT_CAST)
        assertEquals(142, WatchHrBridge.latestHrBpm(baseMs + 205_000L))

        // After 15s Sport Cast TTL expires, falls back to passive store within 5-minute TTL
        assertEquals(118, WatchHrBridge.latestHrBpm(baseMs + 220_000L))

        // After 5-minute passive store TTL expires, returns null
        assertNull(WatchHrBridge.latestHrBpm(baseMs + 305_000L))
    }

    @Test
    fun invalidHeartRateReadingsAreIgnored() {
        val now = 2_000_000L
        WatchHrBridge.onRemoteWatchHr(20, now, WatchHrBridge.SOURCE_SPORT_CAST)
        WatchHrBridge.onRemoteWatchHr(250, now, WatchHrBridge.SOURCE_PASSIVE_STORE)
        assertNull(WatchHrBridge.latestHrBpm(now))
    }

    @Test
    fun latestHrSample_distinguishesLiveSportCastFromPassiveStore() {
        WatchHrBridge.resetForTest()
        val now = 1_700_000_000_000L
        WatchHrBridge.onPassiveStoreHr(108, now - 30_000L, relay = false)
        val passive = WatchHrBridge.latestHrSample(now)!!
        assertEquals(108, passive.bpm)
        org.junit.Assert.assertFalse(passive.isLive)

        WatchHrBridge.onSportCastHr(152, now, relay = false)
        val live = WatchHrBridge.latestHrSample(now + 2_000L)!!
        assertEquals(152, live.bpm)
        org.junit.Assert.assertTrue(live.isLive)
    }

    @Test
    fun bleHrsPacketCodecAndCccdValidation_enforceLiveContactAndStrictCccdChecks() {
        assertArrayEquals(
            byteArrayOf(0x06, 148.toByte()),
            BleHrsGattServer.buildHrMeasurementPayload(148, contactDetected = true),
        )
        assertArrayEquals(
            byteArrayOf(0x04, 0x00),
            BleHrsGattServer.buildHrMeasurementPayload(null, contactDetected = false),
        )
        assertArrayEquals(
            byteArrayOf(0x04, 0x00),
            BleHrsGattServer.buildHrMeasurementPayload(148, contactDetected = false),
        )

        val enable = byteArrayOf(0x01, 0x00)
        assertTrue(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 0,
                preparedWrite = false,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.BODY_SENSOR_LOCATION,
                offset = 0,
                preparedWrite = false,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 1,
                preparedWrite = false,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 0,
                preparedWrite = true,
                value = enable,
            ),
        )
        assertFalse(
            BleHrsGattServer.isValidCccdWriteRequest(
                descriptorUuid = FtmsUuids.CCCD,
                characteristicUuid = FtmsUuids.HR_MEASUREMENT,
                offset = 0,
                preparedWrite = false,
                value = null,
            ),
        )
    }

    @Test
    fun bleHrsScanResponseAllowsShortNamesAndSkipsOversizedUtf8Names() {
        assertFalse(BleHrsGattServer.shouldRequestLocalNameInScanResponse(null))
        assertFalse(BleHrsGattServer.shouldRequestLocalNameInScanResponse(""))
        assertTrue(BleHrsGattServer.shouldRequestLocalNameInScanResponse("OPPO Find X9 Ultra"))
        assertTrue(BleHrsGattServer.shouldRequestLocalNameInScanResponse("A".repeat(26)))
        assertFalse(BleHrsGattServer.shouldRequestLocalNameInScanResponse("A".repeat(27)))
        // 34-byte UTF-8 name would be truncated mid-character by the BT stack at 26 bytes
        assertFalse(BleHrsGattServer.shouldRequestLocalNameInScanResponse("OPPO Find X9 Ultra 卫星通信版"))
    }

    @Test
    fun bleHrsGattServerStateHelpers_guardRetryServiceAddedAndDisconnectRestart() {
        assertTrue(
            BleHrsGattServer.shouldRetryAdvertiseWithoutName(
                errorCode = AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE,
                retriedWithoutName = false,
                active = true,
                hasAdvertiser = true,
            ),
        )
        assertFalse(
            BleHrsGattServer.shouldRetryAdvertiseWithoutName(
                errorCode = AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE,
                retriedWithoutName = true,
                active = true,
                hasAdvertiser = true,
            ),
        )
        assertFalse(
            BleHrsGattServer.shouldRetryAdvertiseWithoutName(
                errorCode = AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE,
                retriedWithoutName = false,
                active = false,
                hasAdvertiser = true,
            ),
        )
        assertFalse(
            BleHrsGattServer.shouldRetryAdvertiseWithoutName(
                errorCode = AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR,
                retriedWithoutName = false,
                active = true,
                hasAdvertiser = true,
            ),
        )

        assertTrue(
            BleHrsGattServer.shouldHandleServiceAdded(
                active = true,
                status = BluetoothGatt.GATT_SUCCESS,
                isExpectedServiceInstance = true,
                serviceUuid = FtmsUuids.HRS_SERVICE,
                shouldAdvertiseOnServiceAdded = true,
            ),
        )
        assertFalse(
            BleHrsGattServer.shouldHandleServiceAdded(
                active = true,
                status = BluetoothGatt.GATT_SUCCESS,
                isExpectedServiceInstance = false,
                serviceUuid = FtmsUuids.HRS_SERVICE,
                shouldAdvertiseOnServiceAdded = true,
            ),
        )
        assertFalse(
            BleHrsGattServer.shouldHandleServiceAdded(
                active = true,
                status = BluetoothGatt.GATT_SUCCESS,
                isExpectedServiceInstance = true,
                serviceUuid = FtmsUuids.FTMS_SERVICE,
                shouldAdvertiseOnServiceAdded = true,
            ),
        )
        assertFalse(
            BleHrsGattServer.shouldHandleServiceAdded(
                active = true,
                status = BluetoothGatt.GATT_SUCCESS,
                isExpectedServiceInstance = true,
                serviceUuid = FtmsUuids.HRS_SERVICE,
                shouldAdvertiseOnServiceAdded = false,
            ),
        )

        assertFalse(
            BleHrsGattServer.shouldRestartAdvertisingOnDisconnect(
                active = true,
                shouldAdvertiseOnServiceAdded = true,
                hasAdvertiser = true,
            ),
        )
        assertTrue(
            BleHrsGattServer.shouldRestartAdvertisingOnDisconnect(
                active = true,
                shouldAdvertiseOnServiceAdded = false,
                hasAdvertiser = true,
            ),
        )
        assertFalse(
            BleHrsGattServer.shouldRestartAdvertisingOnDisconnect(
                active = false,
                shouldAdvertiseOnServiceAdded = false,
                hasAdvertiser = true,
            ),
        )
    }

    @Test
    fun bleHrsPrefResolutionAndModeSelector_handleIpcNullVsFalseAndMacMatching() {
        val ipcFalse = FtmsTreadmillBridgeHook.resolveBleHrsBroadcastPref(ipcValue = false, cachedRaw = "1")
        assertFalse(ipcFalse.enabled)
        assertTrue(ipcFalse.fromIpc)

        val ipcNullCachedOn = FtmsTreadmillBridgeHook.resolveBleHrsBroadcastPref(ipcValue = null, cachedRaw = "1\n")
        assertTrue(ipcNullCachedOn.enabled)
        assertFalse(ipcNullCachedOn.fromIpc)
        assertTrue(ipcNullCachedOn.hasCachedValue)

        val ipcNullCachedOff = FtmsTreadmillBridgeHook.resolveBleHrsBroadcastPref(ipcValue = null, cachedRaw = "0")
        assertFalse(ipcNullCachedOff.enabled)
        assertFalse(ipcNullCachedOff.fromIpc)
        assertTrue(ipcNullCachedOff.hasCachedValue)

        val ipcNullNoCache = FtmsTreadmillBridgeHook.resolveBleHrsBroadcastPref(ipcValue = null, cachedRaw = null)
        assertFalse(ipcNullNoCache.enabled)
        assertFalse(ipcNullNoCache.fromIpc)
        assertFalse(ipcNullNoCache.hasCachedValue)

        // Blank/null MAC never shows mode selector even if an active treadmill session exists
        assertFalse(
            FtmsTreadmillBridgeHook.shouldShowTreadmillModeSelector(
                mac = null,
                activeAggMac = "AA:BB:CC:DD:EE:FF",
                activeAggType = FtmsMachineType.TREADMILL,
                isKnownOrActiveFtms = true,
                hint = FtmsMachineType.TREADMILL,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldShowTreadmillModeSelector(
                mac = "  ",
                activeAggMac = "AA:BB:CC:DD:EE:FF",
                activeAggType = FtmsMachineType.TREADMILL,
                isKnownOrActiveFtms = true,
                hint = FtmsMachineType.TREADMILL,
            ),
        )
        // Stale aggregator with a different MAC must not misclassify an incoming device
        assertFalse(
            FtmsTreadmillBridgeHook.shouldShowTreadmillModeSelector(
                mac = "11:22:33:44:55:66",
                activeAggMac = "AA:BB:CC:DD:EE:FF",
                activeAggType = FtmsMachineType.TREADMILL,
                isKnownOrActiveFtms = true,
                hint = FtmsMachineType.INDOOR_BIKE,
            ),
        )
        // Matching MAC uses active aggregator's resolved type
        assertTrue(
            FtmsTreadmillBridgeHook.shouldShowTreadmillModeSelector(
                mac = "aa-bb-cc-dd-ee-ff",
                activeAggMac = "AA:BB:CC:DD:EE:FF",
                activeAggType = FtmsMachineType.TREADMILL,
                isKnownOrActiveFtms = true,
                hint = FtmsMachineType.UNKNOWN,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldShowTreadmillModeSelector(
                mac = "AA:BB:CC:DD:EE:FF",
                activeAggMac = "AA:BB:CC:DD:EE:FF",
                activeAggType = FtmsMachineType.ROWER,
                isKnownOrActiveFtms = true,
                hint = null,
            ),
        )
        assertFalse(
            FtmsTreadmillBridgeHook.shouldShowTreadmillModeSelector(
                mac = "11:22:33:44:55:66",
                activeAggMac = null,
                activeAggType = null,
                isKnownOrActiveFtms = false,
                hint = null,
            ),
        )
    }
}
