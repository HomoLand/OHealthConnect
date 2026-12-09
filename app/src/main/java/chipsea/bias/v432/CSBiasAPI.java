package chipsea.bias.v432;

/**
 * JNI bridge signature matching the on-device libchipsea_bias_v432.so from Mi Fitness.
 * Intentionally omits System.loadLibrary so the library is loaded dynamically by path only.
 */
public class CSBiasAPI {
    public static class CSBiasDataV432 {
        public float out_bfm;
        public float out_bfp;
        public float out_bmc;
        public float out_bmi;
        public int out_bmr;
        public int out_bs;
        public int out_bt;
        public float out_bwm;
        public float out_bwp;
        public int out_cin;
        public int out_eofa;
        public int out_eofb;
        public int out_eofl;
        public int out_eoma;
        public int out_eomb;
        public int out_eoml;
        public float out_fc;
        public float out_lafm;
        public float out_lafm_p;
        public int out_lafm_s;
        public float out_lam;
        public float out_lam_p;
        public int out_lam_s;
        public float out_limbmi;
        public float out_llfm;
        public float out_llfm_p;
        public int out_llfm_s;
        public float out_llm;
        public float out_llm_p;
        public int out_llm_s;
        public int out_ma;
        public float out_mc;
        public float out_pm;
        public float out_rafm;
        public float out_rafm_p;
        public int out_rafm_s;
        public float out_ram;
        public float out_ram_p;
        public int out_ram_s;
        public float out_rlfm;
        public float out_rlfm_p;
        public int out_rlfm_s;
        public float out_rlm;
        public float out_rlm_p;
        public int out_rlm_s;
        public int out_sbc;
        public float out_sbw;
        public float out_slm;
        public float out_tfm;
        public float out_tfm_p;
        public int out_tfm_s;
        public float out_tm;
        public float out_tm_p;
        public int out_tm_s;
        public int out_vfr;
        public float out_wc;
        public float out_whr;
    }

    public static class CSBiasPersonalInfoV432 {
        public int age;
        public int[] current_measuring_impedance;
        public int height;
        public int sex;
        public int weight;
    }

    public static class CSBiasV432Resp {
        public CSBiasDataV432 data;
        public int result;
    }

    public static native CSBiasV432Resp cs_bias_v432(CSBiasPersonalInfoV432 info);
}
