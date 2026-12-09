package com.heytap.health.devicemanager.processor.bean;

public class UserDeviceInfo {
    private int deviceType;
    private String model;
    private String mac;
    private String deviceUniqueId;
    private String deviceName;
    private String deviceMarketName;
    private String manufacturer;

    public int getDeviceType() {
        return deviceType;
    }

    public void setDeviceType(int deviceType) {
        this.deviceType = deviceType;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getMac() {
        return mac;
    }

    public void setMac(String mac) {
        this.mac = mac;
    }

    public String getDeviceUniqueId() {
        return deviceUniqueId;
    }

    public void setDeviceUniqueId(String deviceUniqueId) {
        this.deviceUniqueId = deviceUniqueId;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public void setDeviceName(String deviceName) {
        this.deviceName = deviceName;
    }

    public String getDeviceMarketName() {
        return deviceMarketName;
    }

    public void setDeviceMarketName(String deviceMarketName) {
        this.deviceMarketName = deviceMarketName;
    }

    public String getManufacturer() {
        return manufacturer;
    }

    public void setManufacturer(String manufacturer) {
        this.manufacturer = manufacturer;
    }

    public String getName() {
        return (deviceMarketName != null && !deviceMarketName.isEmpty()) ? deviceMarketName : deviceName;
    }
}
