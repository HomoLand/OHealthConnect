package com.heytap.sports.move.treadmill.ui.treadmill;

import android.bluetooth.BluetoothGattCallback;
import android.os.Handler;
import android.os.Message;
import androidx.lifecycle.MutableLiveData;
import java.util.UUID;

public class SportDeviceConnectViewModel {
    public TreadmillManagerStub j;

    public static class ExtDataBaseStub {
        public byte[] a;

        public Integer readInt(int offset, int format) {
            return null;
        }
    }

    public static class ExtDataSubStub extends ExtDataBaseStub {
    }

    public static class BleGattStub extends BluetoothGattCallback {
    }

    public interface NotifyListenerStub {
        void onCharacteristicChanged(byte[] data);
    }

    public static class NotifyReqStub {
        public NotifyListenerStub listener;
    }

    public static class ActionResultStub {
        public int a;
    }

    public interface ActionCallbackStub {
        void xOnResult(ActionResultStub result);

        default void ignoredDefault() {
        }
    }

    public static class ActionReqStub {
        public ActionCallbackStub c;

        public int getStatus() {
            return 0;
        }
    }

    public static class BleClientStub implements Handler.Callback {
        public BleGattStub gatt;

        public NotifyReqStub sub(UUID service, UUID characteristic) {
            return null;
        }

        public ActionReqStub act(UUID service, UUID characteristic) {
            return null;
        }

        @Override
        public boolean handleMessage(Message msg) {
            return false;
        }
    }

    public static class TreadmillManagerStub {
        public BleClientStub client;
        public ExtDataSubStub ext;

        public MutableLiveData<Object> state() {
            return null;
        }

        public MutableLiveData<Object> metric() {
            return null;
        }
    }
}
