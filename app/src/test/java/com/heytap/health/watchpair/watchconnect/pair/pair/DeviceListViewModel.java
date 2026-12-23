package com.heytap.health.watchpair.watchconnect.pair.pair;

import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;

public class DeviceListViewModel {
    public static class ScanCbStub extends ScanCallback {
    }

    public static class ScannerStub {
        public BluetoothLeScanner scanner;
        public ScanCbStub cb;
    }

    public ScannerStub getScanner() {
        return null;
    }
}
