package com.heytap.device.ui.weight.scale.boohee;

import com.boohee.scale_sdk.data.BHScaleModel;
import com.boohee.scale_sdk.device.BHDeviceModel;

public class g0 {
    public static final g0 INSTANCE = new g0();
    public static BHScaleModel received;

    public static void a(boolean binding, BHDeviceModel device, BHScaleModel model) {
        if (binding || z.skip) {
            throw new IllegalStateException("history suppressed");
        }
        received = model;
    }
}
