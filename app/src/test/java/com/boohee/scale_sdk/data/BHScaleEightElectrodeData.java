package com.boohee.scale_sdk.data;
public class BHScaleEightElectrodeData {
    private final double impedanceBody20k, impedanceHandL20k, impedanceHandR20k, impedanceFootL20k, impedanceFootR20k;
    private final double impedanceBody100k, impedanceHandL100k, impedanceHandR100k, impedanceFootL100k, impedanceFootR100k;
    public BHScaleEightElectrodeData(double b20, double hl20, double hr20, double fl20, double fr20,
                                     double b100, double hl100, double hr100, double fl100, double fr100) {
        impedanceBody20k = b20; impedanceHandL20k = hl20; impedanceHandR20k = hr20; impedanceFootL20k = fl20; impedanceFootR20k = fr20;
        impedanceBody100k = b100; impedanceHandL100k = hl100; impedanceHandR100k = hr100; impedanceFootL100k = fl100; impedanceFootR100k = fr100;
    }
    public double getImpedanceBody20k() { return impedanceBody20k; }
    public double getImpedanceHandL20k() { return impedanceHandL20k; }
    public double getImpedanceHandR20k() { return impedanceHandR20k; }
    public double getImpedanceFootL20k() { return impedanceFootL20k; }
    public double getImpedanceFootR20k() { return impedanceFootR20k; }
    public double getImpedanceBody100k() { return impedanceBody100k; }
    public double getImpedanceHandL100k() { return impedanceHandL100k; }
    public double getImpedanceHandR100k() { return impedanceHandR100k; }
    public double getImpedanceFootL100k() { return impedanceFootL100k; }
    public double getImpedanceFootR100k() { return impedanceFootR100k; }
}
