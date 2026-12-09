package com.heytap.device.ui.weight.scale.boohee;
import com.boohee.scale_sdk.device.BHDeviceModel;
import com.boohee.scale_sdk.data.BHScaleModel;
public class h0 {
    public static final h0 INSTANCE = new h0();
    public static BHScaleModel received;
    public static void a(boolean binding, BHDeviceModel device, BHScaleModel model) {
        if (binding || a0.skip) throw new IllegalStateException("history suppressed");
        received = model;
    }
}
