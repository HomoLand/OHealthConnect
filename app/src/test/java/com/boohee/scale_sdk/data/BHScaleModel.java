package com.boohee.scale_sdk.data;
import com.boohee.scale_sdk.device.BHDeviceModel;
public class BHScaleModel {
    public int heartRate, bmr, bodyage, stature;
    public float weight, bodyResistance, bodyfat, bmi, fat_mass;
    public double muscle, muscle_rate, skeletal_muscle_mass, water, water_content, protein, bone, bone_rate, visfat, health_score, waist_hip_ratio, fat_free_weight;
    public long second;
    public boolean isHistory, isLockData;
    public String weight_source, weight_source_name;
    public BHDeviceModel deviceModel;
    public BHScaleEightElectrodeData electrodeData;
    public BHWeightExtInfo ext_info;

    public void setHeartRate(int v) { heartRate = v; }
    public void setWeight(float v) { weight = v; }
    public void setBodyResistance(float v) { bodyResistance = v; }
    public void setSecond(long v) { second = v; }
    public void setHistory(boolean v) { isHistory = v; }
    public void setLockData(boolean v) { isLockData = v; }
    public void setDeviceModel(BHDeviceModel v) { deviceModel = v; }
    public void setBmi(float v) { bmi = v; }
    public void setBodyfat(float v) { bodyfat = v; }
    public void setFat_mass(float v) { fat_mass = v; }
    public void setMuscle(double v) { muscle = v; }
    public void setMuscle_rate(double v) { muscle_rate = v; }
    public void setSkeletal_muscle_mass(double v) { skeletal_muscle_mass = v; }
    public void setWater(double v) { water = v; }
    public void setWater_content(double v) { water_content = v; }
    public void setProtein(double v) { protein = v; }
    public void setBone(double v) { bone = v; }
    public void setBone_rate(double v) { bone_rate = v; }
    public void setVisfat(double v) { visfat = v; }
    public void setBmr(int v) { bmr = v; }
    public void setBodyage(int v) { bodyage = v; }
    public void setHealth_score(double v) { health_score = v; }
    public void setWaist_hip_ratio(double v) { waist_hip_ratio = v; }
    public void setFat_free_weight(double v) { fat_free_weight = v; }
    public void setStature(int v) { stature = v; }
    public void setWeight_source(String v) { weight_source = v; }
    public void setWeight_source_name(String v) { weight_source_name = v; }
    public void setElectrodeData(BHScaleEightElectrodeData v) { electrodeData = v; }
    public void setExt_info(BHWeightExtInfo v) { ext_info = v; }
}
