from pydantic import BaseModel, ConfigDict
from typing import Optional
from datetime import datetime


class DeviceRegisterRequest(BaseModel):
    imei: str
    android_id: Optional[str] = None
    serial_number: Optional[str] = None
    model: Optional[str] = "Smartphone Android"
    app_version: Optional[str] = "1.0.0"
    device_token: Optional[str] = None
    re_enroll: Optional[bool] = False
    driver_name: Optional[str] = None
    driver_phone: Optional[str] = None
    vehicle_plate: Optional[str] = None
    device_mode: Optional[str] = None
    permissions_granted: Optional[bool] = None
    latitude: Optional[float] = None
    longitude: Optional[float] = None
    ip_address: Optional[str] = None
    mac_address: Optional[str] = None
    network_operator: Optional[str] = None
    wifi_ssid: Optional[str] = None
    battery_level: Optional[int] = None
    phone_number: Optional[str] = None
    offline_code_counter: Optional[int] = None


class DeviceHeartbeatRequest(BaseModel):
    imei: str
    android_id: Optional[str] = None
    serial_number: Optional[str] = None
    device_token: Optional[str] = None
    app_version: Optional[str] = None
    device_mode: Optional[str] = None
    permissions_granted: Optional[bool] = None
    battery_level: Optional[int] = None
    is_network_connected: Optional[bool] = True
    latitude: Optional[float] = None
    longitude: Optional[float] = None
    ip_address: Optional[str] = None
    network_operator: Optional[str] = None
    wifi_ssid: Optional[str] = None
    phone_number: Optional[str] = None
    offline_code_counter: Optional[int] = None


class DeviceOut(BaseModel):
    id: int
    driver_id: Optional[int] = None
    imei: str
    serial_number: Optional[str] = None
    model: str
    is_locked: bool
    lock_reason: Optional[str] = None
    latitude: Optional[float] = None
    longitude: Optional[float] = None
    ip_address: Optional[str] = None
    mac_address: Optional[str] = None
    network_operator: Optional[str] = None
    wifi_ssid: Optional[str] = None
    battery_level: Optional[int] = None
    app_version: Optional[str] = None
    device_mode: Optional[str] = "STANDARD"
    permissions_granted: Optional[bool] = False
    rights_revoked: Optional[bool] = False
    uninstall_requested: Optional[bool] = False
    sim_phone_number: Optional[str] = None
    offline_counter: Optional[int] = 0
    ws_online: Optional[bool] = False
    last_heartbeat: Optional[datetime] = None
    lease_expires_at: Optional[datetime] = None
    created_at: Optional[datetime] = None
    auth_token: Optional[str] = None

    model_config = ConfigDict(from_attributes=True)
