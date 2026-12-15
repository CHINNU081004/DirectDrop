package com.directdrop.app

enum class ConnectionState(val label: String) {
    IDLE("Idle"),
    DISCOVERING("Discovering nearby devices"),
    DEVICE_FOUND("Device found"),
    CONNECTION_REQUESTED("Connection requested"),
    AWAITING_PERMISSION("Awaiting permission"),
    CONNECTING("Connecting"),
    AUTHENTICATING("Authenticating"),
    CONNECTED("Connected"),
    TRANSFERRING("Transferring"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    DISCONNECTED("Disconnected")
}

enum class TransportMode(val label: String) {
    WIFI_DIRECT("Wi-Fi Direct"),
    LOCAL_HOTSPOT("Local Hotspot"),
    LAN("LAN"),
    USB_CABLE("USB Cable")
}

enum class UsbState(val label: String) {
    CABLE_NOT_DETECTED("Cable not detected"),
    CHECKING_COMPATIBILITY("Checking USB compatibility"),
    PERMISSION_REQUIRED("USB permission required"),
    ROLE_UNAVAILABLE("USB host/device role unavailable"),
    UNSUPPORTED_COMBINATION("Unsupported phone or protocol combination"),
    WAITING_FOR_PEER("Waiting for other DirectDrop device"),
    ESTABLISHING_CHANNEL("Establishing USB data channel"),
    AUTHENTICATING("Authenticating USB session"),
    READY("Ready to transfer over USB"),
    TRANSFERRING("Transferring over USB"),
    COMPLETED("USB transfer completed"),
    FAILED("USB transfer failed"),
    DISCONNECTED("Cable disconnected")
}
