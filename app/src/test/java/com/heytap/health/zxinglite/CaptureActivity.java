package com.heytap.health.zxinglite;

public class CaptureActivity {
    public static class QrPayloadStub {
        public String a;
        public int b;
    }

    public boolean xHandleQr(QrPayloadStub payload) {
        return false;
    }

    public static boolean staticQrIgnored(QrPayloadStub payload) {
        return false;
    }
}
