import hashlib
import re
import secrets
from datetime import datetime, timezone, timedelta
from typing import List, Optional
from fastapi import APIRouter, Depends, HTTPException, Header, Request, status
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.exc import IntegrityError
from sqlalchemy import select, delete, update
from pydantic import BaseModel

from app.core.database import get_db
from app.core.auth import verify_admin_api_key, verify_enrollment_key
from app.models.device import Device
from app.models.device_command import DeviceCommand
from app.models.driver import Driver, PaymentStatusEnum
from app.models.payment import Payment
from app.models.audit_log import AuditLog
from app.models.payment_schedule import PaymentScheduleRule
from app.models.system_flag import SystemState, DeletedDeviceTombstone
from app.schemas.device import DeviceRegisterRequest, DeviceHeartbeatRequest, DeviceOut
from app.services.cloud_push_hub import CloudPushHub
from app.services.lock_service import LockService
from app.core.config import settings

router = APIRouter(prefix="/devices", tags=["Devices"])

_DUMMY_HARDWARE_IDS = {
    "unknown",
    "0123456789abcdef",
    "1234567890abcdef",
    "default",
    "none",
    "null",
    "00000000",
    "000000000000000",
    "111111111111111",
    "9774d56d682e549c",
}


def _naive_utcnow() -> datetime:
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _format_utc_iso(dt: Optional[datetime]) -> Optional[str]:
    if not dt:
        return None
    if dt.tzinfo is not None:
        return dt.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")
    return dt.replace(tzinfo=timezone.utc).isoformat().replace("+00:00", "Z")


def _is_valid_hw_candidate(val: Optional[str], allow_sn_prefix: bool = True) -> bool:
    if not val:
        return False
    clean = val.strip()
    if len(clean) < 4:
        return False
    lowered = clean.lower()
    if lowered in _DUMMY_HARDWARE_IDS:
        return False
    if not allow_sn_prefix and lowered.startswith("sn_"):
        return False
    return True


def _is_private_ip(ip: str) -> bool:
    return (
        ip.startswith("127.")
        or ip.startswith("10.")
        or ip.startswith("192.168.")
        or ip in {"::1", "localhost", "0.0.0.0"}
        or any(ip.startswith(f"172.{n}.") for n in range(16, 32))
    )


def _extract_client_ip(request: Optional[Request], provided_ip: Optional[str]) -> Optional[str]:
    clean_provided = (provided_ip or "").strip() or None
    if request is None:
        return clean_provided

    forwarded = request.headers.get("x-forwarded-for")
    candidate = None
    if forwarded:
        candidate = forwarded.split(",")[0].strip()
    elif request.client and request.client.host:
        candidate = request.client.host.strip()

    if candidate and not _is_private_ip(candidate):
        return candidate
    if clean_provided and not _is_private_ip(clean_provided):
        return clean_provided
    return clean_provided or candidate


async def _resolve_unique_serial(
    db: AsyncSession,
    candidate_serial: Optional[str],
    clean_imei: str,
    exclude_device_id: Optional[int] = None,
) -> Optional[str]:
    if not _is_valid_hw_candidate(candidate_serial, allow_sn_prefix=False):
        candidate_serial = None

    if candidate_serial:
        clean_sn = candidate_serial.strip()[:100]
        res = await db.execute(select(Device).where(Device.serial_number == clean_sn))
        existing = res.scalars().first()
        if not existing or existing.id == exclude_device_id:
            return clean_sn

    digest = hashlib.sha256(clean_imei.encode("utf-8")).hexdigest()[:6].upper()
    fallback_sn = f"SN_{clean_imei[-6:] if len(clean_imei) >= 6 else clean_imei}_{digest}"[:100]
    res = await db.execute(select(Device).where(Device.serial_number == fallback_sn))
    existing = res.scalars().first()
    if not existing or existing.id == exclude_device_id:
        return fallback_sn
    return f"SN_{secrets.token_hex(6).upper()}"


async def _create_driver_for_device(
    db: AsyncSession,
    clean_imei: str,
    driver_name: Optional[str] = None,
    driver_phone: Optional[str] = None,
    vehicle_plate: Optional[str] = None,
    initial_status: PaymentStatusEnum = PaymentStatusEnum.UP_TO_DATE,
    recovered: bool = False,
) -> Driver:
    driver_count_res = await db.execute(select(Driver.id))
    num = len(driver_count_res.scalars().all()) + 1

    # Garantir un numéro de téléphone unique même en cas de collision sur les derniers chiffres d'ID
    if driver_phone and driver_phone.strip():
        base_phone = driver_phone.strip()[:50]
    else:
        mid = clean_imei[-8:-4] if len(clean_imei) >= 8 else "9700"
        tail = clean_imei[-4:] if len(clean_imei) >= 4 else "0000"
        base_phone = f"+229 01 {mid} {tail}"

    candidate_phone = base_phone
    for attempt in range(5):
        existing_phone = await db.execute(select(Driver).where(Driver.phone_number == candidate_phone))
        if not existing_phone.scalars().first():
            break
        suffix = hashlib.sha256(f"{clean_imei}:{attempt}:{secrets.token_hex(2)}".encode()).hexdigest()[:4].upper()
        candidate_phone = f"{base_phone[:38]}-{suffix}"

    default_prefix = "Terminal récupéré" if recovered else "Conducteur"
    clean_name = (driver_name or "").strip()[:150] or f"{default_prefix} {num}"
    clean_plate = (vehicle_plate or "").strip()[:50] or f"RB-{clean_imei[-4:] if len(clean_imei) >= 4 else '0000'}-Benin"

    new_driver = Driver(
        full_name=clean_name,
        phone_number=candidate_phone,
        vehicle_plate=clean_plate,
        daily_rate_xof=settings.DAILY_PAYMENT_AMOUNT_XOF,
        current_status=initial_status,
        consecutive_overdue_days=3 if initial_status == PaymentStatusEnum.LOCKED else 0,
    )
    db.add(new_driver)
    await db.flush()
    return new_driver


def _collect_hw_candidates(*values: Optional[str]) -> List[str]:
    seen: set[str] = set()
    out: List[str] = []
    for val in values:
        if not _is_valid_hw_candidate(val):
            continue
        clean = val.strip()[:100]
        if clean not in seen:
            seen.add(clean)
            out.append(clean)
    return out


async def is_purge_block_active(db: AsyncSession) -> bool:
    res = await db.execute(select(SystemState).where(SystemState.key == "purge_all_block_heartbeat"))
    flag = res.scalars().first()
    return bool(flag and flag.value == "true")


async def is_device_tombstoned(db: AsyncSession, candidates: List[str]) -> bool:
    if not candidates:
        return False
    res = await db.execute(
        select(DeletedDeviceTombstone).where(DeletedDeviceTombstone.identifier.in_(candidates))
    )
    return res.scalars().first() is not None


async def record_deleted_device_tombstones(db: AsyncSession, *identifiers: Optional[str]) -> None:
    now = _naive_utcnow()
    for ident in _collect_hw_candidates(*identifiers):
        if ident.upper().startswith("SN_"):
            continue
        await db.merge(DeletedDeviceTombstone(identifier=ident, deleted_at=now))


async def clear_deleted_device_tombstones(db: AsyncSession, *identifiers: Optional[str]) -> None:
    candidates = _collect_hw_candidates(*identifiers)
    if not candidates:
        return
    await db.execute(
        delete(DeletedDeviceTombstone).where(DeletedDeviceTombstone.identifier.in_(candidates))
    )


class DeviceCommandRequest(BaseModel):
    action: str  # PING_GPS | RING_ALARM | SHOW_MESSAGE | SYNC_NOW
    message: Optional[str] = None
    title: Optional[str] = None


class OfflineCommandRequest(BaseModel):
    action: str  # LOCK | UNLOCK | UNLOCK_24H | UNLOCK_72H | UNLOCK_7D | UNLOCK_30D | SET_LEASE | PING_GPS | RING_ALARM | REVOKE_RIGHTS
    lease_hours: int = 72
    target_phone: Optional[str] = None
    reason: Optional[str] = None
    send_via_gateway: bool = False


class DeviceTelemetryUpdate(BaseModel):
    latitude: float
    longitude: float
    battery_level: Optional[int] = 100
    ip_address: Optional[str] = None
    mac_address: Optional[str] = None
    network_operator: Optional[str] = None
    wifi_ssid: Optional[str] = None
    device_token: Optional[str] = None


class DevicePairingSimulate(BaseModel):
    imei: str
    model: Optional[str] = "Smartphone Android"
    full_name: Optional[str] = "Conducteur"
    phone_number: Optional[str] = "+229 01 00 00 00 00"
    vehicle_plate: Optional[str] = "RB-0001-Benin"
    daily_rate_xof: Optional[int] = 5000
    latitude: Optional[float] = 6.3654
    longitude: Optional[float] = 2.4183
    ip_address: Optional[str] = "197.234.221.42"
    mac_address: Optional[str] = "38:F9:D3:5B:2A:10"
    network_operator: Optional[str] = "MTN Bénin"
    battery_level: Optional[int] = 95


async def resolve_target_device(
    db: AsyncSession,
    imei: str,
    android_id: Optional[str] = None,
    serial_number: Optional[str] = None
) -> Optional[Device]:
    """
    Résolution stricte du terminal matériel.
    JAMAIS de repli vers le premier élément de la base (élimination formelle de la faille SEC-04).
    """
    candidates = [i.strip() for i in [imei, android_id, serial_number] if _is_valid_hw_candidate(i)]
    for cand in candidates:
        # Correspondance exacte IMEI
        res = await db.execute(select(Device).where(Device.imei == cand))
        dev = res.scalars().first()
        if dev:
            return dev

    for cand in candidates:
        if not _is_valid_hw_candidate(cand, allow_sn_prefix=False):
            continue
        # Correspondance exacte numéro de série réel (hors identifiants génériques)
        res = await db.execute(select(Device).where(Device.serial_number == cand))
        dev = res.scalars().first()
        if dev:
            return dev

    return None


def _apply_device_updates(
    device: Device,
    payload: DeviceRegisterRequest,
    resolved_ip: Optional[str],
    now: datetime,
    default_lease: datetime,
    reset_revocation: bool = False,
) -> None:
    device.model = payload.model or device.model
    device.app_version = payload.app_version or device.app_version
    if payload.device_mode:
        device.device_mode = payload.device_mode
    if payload.permissions_granted is not None:
        device.permissions_granted = payload.permissions_granted
    if reset_revocation:
        device.rights_revoked = False
        device.uninstall_requested = False
    device.last_heartbeat = now
    if payload.latitude is not None:
        device.latitude = payload.latitude
    if payload.longitude is not None:
        device.longitude = payload.longitude
    if resolved_ip:
        device.ip_address = resolved_ip
    if payload.mac_address:
        device.mac_address = payload.mac_address
    if payload.network_operator:
        device.network_operator = payload.network_operator
    if payload.wifi_ssid:
        device.wifi_ssid = payload.wifi_ssid
    if payload.battery_level is not None:
        device.battery_level = payload.battery_level
    if payload.phone_number and payload.phone_number.strip():
        device.sim_phone_number = payload.phone_number.strip()[:50]
    if payload.offline_code_counter is not None:
        device.offline_counter = max(int(device.offline_counter or 0), int(payload.offline_code_counter))
    if not device.lease_expires_at:
        device.lease_expires_at = default_lease


async def _sync_device_lease_and_remaining(
    db: AsyncSession,
    device: Device,
    now: datetime,
) -> int:
    """
    Rafraîchit le bail hors-ligne selon l'état du conducteur et retourne
    la durée restante en secondes (pour protection anti-triche horloge côté Android).
    """
    if device.rights_revoked or device.is_locked:
        return 0

    driver: Optional[Driver] = None
    if device.driver_id:
        drv_res = await db.execute(select(Driver).where(Driver.id == device.driver_id))
        driver = drv_res.scalars().first()

    default_delta = timedelta(hours=settings.OFFLINE_GRACE_PERIOD_HOURS)
    if driver and driver.current_status == PaymentStatusEnum.LOCKED:
        device.lease_expires_at = now
        return 0
    if driver and driver.current_status in {PaymentStatusEnum.OVERDUE_1, PaymentStatusEnum.OVERDUE_2}:
        remaining_days = max(1, settings.OVERDUE_DAYS_BEFORE_LOCK - int(driver.consecutive_overdue_days or 0))
        cap = now + timedelta(hours=remaining_days * 24)
        if not device.lease_expires_at or device.lease_expires_at > cap:
            device.lease_expires_at = cap
    else:
        # Si le bail courant est normal (>25h restantes) ou absent/expiré alors que UP_TO_DATE,
        # entretenir la fenêtre glissante de 72h sans écraser un bail court explicite (ex: 1h ou 24h).
        if (
            device.lease_expires_at is None
            or device.lease_expires_at <= now
            or device.lease_expires_at > now + timedelta(hours=25)
        ):
            device.lease_expires_at = now + default_delta

    remaining_sec = int(max(0, (device.lease_expires_at - now).total_seconds()))
    return remaining_sec


def _serialize_device_out(device: Device) -> DeviceOut:
    out = DeviceOut.model_validate(device)
    out.ws_online = CloudPushHub.is_device_online(device.imei)
    return out


@router.post("/register", response_model=DeviceOut)
async def register_device(
    payload: DeviceRegisterRequest,
    request: Request,
    db: AsyncSession = Depends(get_db)
):
    """
    Enregistre ou met à jour un terminal Android physique.
    Génère un auth_token cryptographique pour sécuriser la liaison WebSocket et les Heartbeats.
    """
    clean_imei = payload.imei.strip()
    if not clean_imei or len(clean_imei) < 4:
        raise HTTPException(status_code=400, detail="Identifiant matériel ou IMEI invalide.")

    device = await resolve_target_device(db, clean_imei, payload.android_id, payload.serial_number)
    resolved_ip = _extract_client_ip(request, payload.ip_address)
    await clear_deleted_device_tombstones(db, clean_imei, payload.android_id, payload.serial_number)

    now = _naive_utcnow()
    default_lease = now + timedelta(hours=settings.OFFLINE_GRACE_PERIOD_HOURS)

    if device:
        # Si l'appareil a déjà un auth_token, exiger sa correspondance ou autoriser la clé d'enrôlement
        if device.auth_token and payload.device_token:
            if not secrets.compare_digest(payload.device_token, device.auth_token) and not secrets.compare_digest(payload.device_token, settings.ADMIN_SECRET_KEY):
                raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Jeton d'authentification matériel invalide.")

        if not device.auth_token:
            device.auth_token = secrets.token_hex(32)

        # Réinitialiser uniquement lors d'une mise à jour d'APK, d'un ré-enrôlement explicite ou d'un terminal réattaché
        upgraded = bool(payload.app_version and device.app_version and payload.app_version.strip() != device.app_version.strip())
        was_orphan = device.driver_id is None
        should_reset = bool(payload.re_enroll) or upgraded or was_orphan

        # Si le terminal était orphelin (driver_id supprimé auparavant), lui réattribuer un conducteur actif
        if device.driver_id is None:
            reattached_driver = await _create_driver_for_device(
                db,
                clean_imei,
                driver_name=payload.driver_name,
                driver_phone=payload.driver_phone,
                vehicle_plate=payload.vehicle_plate,
            )
            device.driver_id = reattached_driver.id

        # Si l'appareil s'est initialement enregistré avant Device Owner avec un fallback (android_id / DEV_)
        # et qu'il renvoie maintenant son véritable IMEI matériel (14-16 chiffres), mettre à jour proprement.
        if (
            clean_imei != device.imei
            and clean_imei.isdigit()
            and 14 <= len(clean_imei) <= 16
            and not device.imei.isdigit()
        ):
            existing_imei_res = await db.execute(select(Device).where(Device.imei == clean_imei))
            if not existing_imei_res.scalars().first():
                device.imei = clean_imei

        if payload.serial_number and (not device.serial_number or device.serial_number.startswith("SN_")):
            device.serial_number = await _resolve_unique_serial(
                db, payload.serial_number, device.imei, exclude_device_id=device.id
            )

        _apply_device_updates(device, payload, resolved_ip, now, default_lease, reset_revocation=should_reset)
        if should_reset:
            await LockService.clear_pending_actions(db, device.imei, ["REVOKE_RIGHTS", "UNINSTALL_APP"])
        await _sync_device_lease_and_remaining(db, device, now)
        await db.commit()
        await db.refresh(device)
        return _serialize_device_out(device)

    # Nouveau terminal enrôlé : création du conducteur et attribution d'un auth_token (tolérant aux accès concurrents)
    try:
        new_driver = await _create_driver_for_device(
            db,
            clean_imei,
            driver_name=payload.driver_name,
            driver_phone=payload.driver_phone or payload.phone_number,
            vehicle_plate=payload.vehicle_plate,
        )
        unique_sn = await _resolve_unique_serial(db, payload.serial_number or payload.android_id, clean_imei)
        device = Device(
            driver_id=new_driver.id,
            imei=clean_imei,
            serial_number=unique_sn,
            model=payload.model or "Smartphone Android",
            auth_token=secrets.token_hex(32),
            app_version=payload.app_version or "2.7.0",
            device_mode=payload.device_mode or "STANDARD",
            permissions_granted=bool(payload.permissions_granted),
            rights_revoked=False,
            is_locked=False,
            last_heartbeat=now,
            lease_expires_at=default_lease,
            sim_phone_number=payload.phone_number.strip()[:50] if payload.phone_number and payload.phone_number.strip() else None,
            offline_counter=max(0, int(payload.offline_code_counter or 0)),
            latitude=payload.latitude,
            longitude=payload.longitude,
            ip_address=resolved_ip,
            mac_address=payload.mac_address,
            network_operator=payload.network_operator,
            wifi_ssid=payload.wifi_ssid,
            battery_level=payload.battery_level if payload.battery_level is not None else 100
        )
        db.add(device)
        await db.commit()
        await db.refresh(device)
        return _serialize_device_out(device)
    except IntegrityError:
        await db.rollback()
        existing = await resolve_target_device(db, clean_imei, payload.android_id, payload.serial_number)
        if not existing:
            raise HTTPException(status_code=409, detail="Conflit d'enregistrement matériel. Veuillez réessayer.")
        _apply_device_updates(existing, payload, resolved_ip, now, default_lease)
        await _sync_device_lease_and_remaining(db, existing, now)
        await db.commit()
        await db.refresh(existing)
        return _serialize_device_out(existing)


@router.post("/heartbeat")
async def device_heartbeat(
    payload: DeviceHeartbeatRequest,
    request: Request,
    db: AsyncSession = Depends(get_db)
):
    """
    Heartbeat périodique envoyé par l'agent Android.
    Vérifie l'authenticité de l'appareil et met à jour le bail et la télémétrie.
    """
    clean_imei = payload.imei.strip()
    device = await resolve_target_device(db, clean_imei, payload.android_id, payload.serial_number)
    now = _naive_utcnow()
    resolved_ip = _extract_client_ip(request, payload.ip_address)

    if not device:
        if not _is_valid_hw_candidate(clean_imei):
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail="Identifiant matériel invalide ou non reconnu.",
            )

        candidates = _collect_hw_candidates(clean_imei, payload.android_id, payload.serial_number)
        if await is_purge_block_active(db) or await is_device_tombstoned(db, candidates):
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail="Terminal non enregistré ou supprimé. Enregistrement via /register requis.",
            )

        # Auto-récupération sûre après réinitialisation/perte de base serveur :
        # - Depuis l'écran de verrouillage (absence de télémétrie batterie/mode/version), ré-enrôler en statut LOCKED
        #   afin que l'administrateur le voie immédiatement dans le Dashboard et puisse cliquer sur Débloquer.
        # - Depuis le service d'arrière-plan actif, ré-enrôler en UP_TO_DATE avec ses dernières coordonnées GPS/réseau.
        is_lock_screen_probe = (
            payload.battery_level is None
            and payload.device_mode is None
            and payload.app_version is None
        )
        initial_status = PaymentStatusEnum.LOCKED if is_lock_screen_probe else PaymentStatusEnum.UP_TO_DATE
        initial_locked = bool(is_lock_screen_probe)
        initial_reason = (
            "Terminal récupéré après réinitialisation serveur — déblocage admin requis"
            if is_lock_screen_probe
            else None
        )
        initial_lease = now if initial_locked else (now + timedelta(hours=settings.OFFLINE_GRACE_PERIOD_HOURS))

        candidate_token = (payload.device_token or "").strip()
        chosen_token = secrets.token_hex(32)
        if (
            len(candidate_token) >= 16
            and not secrets.compare_digest(candidate_token, settings.ADMIN_SECRET_KEY)
        ):
            tok_res = await db.execute(select(Device).where(Device.auth_token == candidate_token[:128]))
            if not tok_res.scalars().first():
                chosen_token = candidate_token[:128]

        try:
            recovered_driver = await _create_driver_for_device(
                db,
                clean_imei,
                driver_phone=payload.phone_number,
                initial_status=initial_status,
                recovered=True,
            )
            unique_sn = await _resolve_unique_serial(db, payload.serial_number or payload.android_id, clean_imei)
            device = Device(
                driver_id=recovered_driver.id,
                imei=clean_imei,
                serial_number=unique_sn,
                model="Smartphone Android (Récupéré)",
                auth_token=chosen_token,
                app_version=payload.app_version or settings.LATEST_ANDROID_VERSION,
                device_mode=payload.device_mode or "STANDARD",
                permissions_granted=bool(payload.permissions_granted) if payload.permissions_granted is not None else False,
                rights_revoked=False,
                is_locked=initial_locked,
                lock_reason=initial_reason,
                locked_at=now if initial_locked else None,
                last_heartbeat=now,
                lease_expires_at=initial_lease,
                sim_phone_number=payload.phone_number.strip()[:50] if payload.phone_number and payload.phone_number.strip() else None,
                offline_counter=max(0, int(payload.offline_code_counter or 0)),
                latitude=payload.latitude,
                longitude=payload.longitude,
                ip_address=resolved_ip,
                network_operator=payload.network_operator,
                wifi_ssid=payload.wifi_ssid,
                battery_level=payload.battery_level if payload.battery_level is not None else 100,
            )
            db.add(device)
            db.add(
                AuditLog(
                    driver_id=recovered_driver.id,
                    device_imei=clean_imei,
                    action="HEARTBEAT_AUTO_RECOVERY",
                    performed_by="RECOVERY_ENGINE",
                    ip_address=resolved_ip,
                    details=(
                        f"Ré-enrôlement automatique via heartbeat "
                        f"({'écran de verrouillage -> LOCKED' if is_lock_screen_probe else 'service actif -> UP_TO_DATE'})"
                    ),
                )
            )
            await db.flush()
        except IntegrityError:
            await db.rollback()
            device = await resolve_target_device(db, clean_imei, payload.android_id, payload.serial_number)
            if not device:
                raise HTTPException(
                    status_code=status.HTTP_409_CONFLICT,
                    detail="Conflit de récupération matérielle. Veuillez réessayer.",
                )
    else:
        # Vérification d'authentification sur appareil existant
        if device.auth_token and payload.device_token:
            if not secrets.compare_digest(payload.device_token, device.auth_token) and not secrets.compare_digest(payload.device_token, settings.ADMIN_SECRET_KEY):
                raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Jeton de heartbeat matériel invalide.")

        device.last_heartbeat = now
        if payload.app_version:
            device.app_version = payload.app_version
        if payload.device_mode:
            device.device_mode = payload.device_mode
        if payload.permissions_granted is not None:
            device.permissions_granted = payload.permissions_granted
        if payload.latitude is not None:
            device.latitude = payload.latitude
        if payload.longitude is not None:
            device.longitude = payload.longitude
        if payload.battery_level is not None:
            device.battery_level = payload.battery_level
        if resolved_ip:
            device.ip_address = resolved_ip
        if payload.network_operator:
            device.network_operator = payload.network_operator
        if payload.wifi_ssid:
            device.wifi_ssid = payload.wifi_ssid
        if payload.phone_number and payload.phone_number.strip():
            device.sim_phone_number = payload.phone_number.strip()[:50]
        if payload.offline_code_counter is not None:
            device.offline_counter = max(int(device.offline_counter or 0), int(payload.offline_code_counter))

    pending_commands = await LockService.consume_pending_commands(db, device.imei)
    lease_remaining_seconds = await _sync_device_lease_and_remaining(db, device, now)
    await db.commit()
    return {
        "status": "ok",
        "is_locked": device.is_locked,
        "rights_revoked": bool(device.rights_revoked),
        "uninstall_requested": bool(device.uninstall_requested),
        "lock_reason": device.lock_reason or "Échéance journalière dépassée (≥ 3 jours)",
        "support_phone": settings.SUPPORT_PHONE_NUMBER,
        "lease_expires_at": _format_utc_iso(device.lease_expires_at) if device.lease_expires_at else None,
        "lease_remaining_seconds": lease_remaining_seconds,
        "offline_counter": int(device.offline_counter or 0),
        "latitude": device.latitude,
        "longitude": device.longitude,
        "imei": device.imei,
        "auth_token": device.auth_token,
        "latest_app_version": settings.LATEST_ANDROID_VERSION,
        "pending_commands": pending_commands,
    }


@router.post("/{imei}/telemetry")
async def update_device_telemetry(
    imei: str,
    payload: DeviceTelemetryUpdate,
    db: AsyncSession = Depends(get_db)
):
    """
    Envoi continu des coordonnées GPS et de l'état de l'appareil.
    """
    clean_imei = imei.strip()
    device = await resolve_target_device(db, clean_imei)
    if not device:
        raise HTTPException(status_code=404, detail="Appareil non trouvé.")

    if device.auth_token and payload.device_token:
        if not secrets.compare_digest(payload.device_token, device.auth_token) and not secrets.compare_digest(payload.device_token, settings.ADMIN_SECRET_KEY):
            raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Jeton télémétrie invalide.")

    device.latitude = payload.latitude
    device.longitude = payload.longitude
    device.last_heartbeat = _naive_utcnow()
    if payload.battery_level is not None:
        device.battery_level = payload.battery_level
    if payload.ip_address:
        device.ip_address = payload.ip_address
    if payload.mac_address:
        device.mac_address = payload.mac_address
    if payload.network_operator:
        device.network_operator = payload.network_operator
    if payload.wifi_ssid:
        device.wifi_ssid = payload.wifi_ssid

    await db.commit()
    return {"status": "telemetry_updated", "imei": clean_imei, "latitude": device.latitude, "longitude": device.longitude}


@router.post("/pairing/simulate")
async def simulate_device_pairing(
    payload: DevicePairingSimulate,
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Enrôlement de test pour le processus d'ajout (Wizard).
    Protégé par clé d'administration.
    """
    clean_imei = payload.imei.strip()
    res = await db.execute(select(Device).where(Device.imei == clean_imei))
    device = res.scalars().first()

    now = _naive_utcnow()
    default_lease = now + timedelta(hours=settings.OFFLINE_GRACE_PERIOD_HOURS)

    # Conducteur
    drv_res = await db.execute(select(Driver).where(Driver.phone_number == payload.phone_number))
    driver = drv_res.scalars().first()
    if not driver:
        driver = Driver(
            full_name=payload.full_name or "Conducteur",
            phone_number=payload.phone_number,
            vehicle_plate=payload.vehicle_plate or "RB-0001-Benin",
            daily_rate_xof=payload.daily_rate_xof or 5000,
            current_status=PaymentStatusEnum.UP_TO_DATE,
            consecutive_overdue_days=0
        )
        db.add(driver)
        await db.flush()

    if not device:
        device = Device(
            driver_id=driver.id,
            imei=clean_imei,
            serial_number=f"SN_{clean_imei[-6:]}",
            model=payload.model or "Smartphone Android",
            auth_token=secrets.token_hex(32),
            app_version="1.2.0",
            is_locked=False,
            last_heartbeat=now,
            lease_expires_at=default_lease,
            latitude=payload.latitude,
            longitude=payload.longitude,
            ip_address=payload.ip_address,
            mac_address=payload.mac_address,
            network_operator=payload.network_operator,
            wifi_ssid=payload.wifi_ssid,
            battery_level=payload.battery_level
        )
        db.add(device)
    else:
        device.driver_id = driver.id
        device.last_heartbeat = now
        device.latitude = payload.latitude
        device.longitude = payload.longitude
        device.ip_address = payload.ip_address
        device.mac_address = payload.mac_address
        device.network_operator = payload.network_operator
        device.battery_level = payload.battery_level

    await db.commit()
    await db.refresh(device)
    return {
        "status": "paired_successfully",
        "device": {
            "id": device.id,
            "imei": device.imei,
            "serial_number": device.serial_number,
            "model": device.model,
            "auth_token": device.auth_token,
            "ip_address": device.ip_address,
            "mac_address": device.mac_address,
            "network_operator": device.network_operator,
            "wifi_ssid": device.wifi_ssid,
            "battery_level": device.battery_level,
            "latitude": device.latitude,
            "longitude": device.longitude,
            "is_locked": device.is_locked
        },
        "driver": {
            "id": driver.id,
            "full_name": driver.full_name,
            "phone_number": driver.phone_number,
            "vehicle_plate": driver.vehicle_plate,
            "daily_rate_xof": driver.daily_rate_xof
        }
    }


@router.get("", response_model=List[DeviceOut])
async def list_devices(
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Liste de tous les terminaux de la flotte.
    Protégé par clé d'administration.
    """
    res = await db.execute(select(Device).order_by(Device.id.desc()))
    return [_serialize_device_out(dev) for dev in res.scalars().all()]


@router.delete("/purge-all")
async def purge_all_enrollments(
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Supprime tous les enregistrements préalables (journaux d'audit, paiements, terminaux et conducteurs).
    Protégé par clé d'administration.
    """
    await db.execute(update(PaymentScheduleRule).values(driver_id=None))
    deleted_commands = (await db.execute(delete(DeviceCommand))).rowcount or 0
    deleted_audits = (await db.execute(delete(AuditLog))).rowcount or 0
    deleted_payments = (await db.execute(delete(Payment))).rowcount or 0
    deleted_devices = (await db.execute(delete(Device))).rowcount or 0
    deleted_drivers = (await db.execute(delete(Driver))).rowcount or 0
    await db.merge(SystemState(key="purge_all_block_heartbeat", value="true", updated_at=_naive_utcnow()))
    await db.commit()
    return {
        "status": "purged",
        "deleted": {
            "commands": deleted_commands,
            "audit_logs": deleted_audits,
            "payments": deleted_payments,
            "devices": deleted_devices,
            "drivers": deleted_drivers,
        },
    }


@router.post("/recovery-mode")
async def enable_fleet_recovery_mode(
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Réactive l'auto-récupération via heartbeat pour tous les terminaux existants
    (lève le blocage suite à purge-all ou suppression individuelle).
    """
    await db.merge(SystemState(key="purge_all_block_heartbeat", value="false", updated_at=_naive_utcnow()))
    cleared_tombstones = (await db.execute(delete(DeletedDeviceTombstone))).rowcount or 0
    await db.commit()
    return {
        "status": "recovery_enabled",
        "cleared_tombstones": cleared_tombstones,
        "message": "Récupération automatique de la flotte activée.",
    }


@router.post("/{imei}/revoke-rights")
async def revoke_device_rights(
    imei: str,
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Bouton administrateur dédié par appareil : révoque exclusivement les droits MDM/Admin/Permissions
    de LockER sur le terminal identifié et libère tout verrouillage.
    Protégé par clé d'administration X-API-Key.
    """
    result = await LockService.revoke_device_rights(db=db, imei=imei, performed_by="ADMIN")
    if not result:
        raise HTTPException(status_code=404, detail="Appareil introuvable.")
    return result


@router.post("/{imei}/uninstall")
async def uninstall_device_app(
    imei: str,
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Ordonne la révocation des privilèges et la désinstallation à distance de LockER
    sur le terminal identifié. Protégé par clé d'administration X-API-Key.
    """
    result = await LockService.uninstall_device_app(db=db, imei=imei, performed_by="ADMIN")
    if not result:
        raise HTTPException(status_code=404, detail="Appareil introuvable.")
    return result


@router.post("/{imei}/command")
async def send_device_command(
    imei: str,
    payload: DeviceCommandRequest,
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Envoie une commande temps réel à un appareil enregistré :
    PING_GPS (localisation forcée), RING_ALARM (sonnerie), SHOW_MESSAGE (alerte écran), SYNC_NOW.
    """
    allowed = {"PING_GPS", "RING_ALARM", "SHOW_MESSAGE", "SYNC_NOW"}
    action = (payload.action or "").strip().upper()
    if action not in allowed:
        raise HTTPException(status_code=400, detail=f"Action non supportée ({', '.join(sorted(allowed))}).")

    extra = {}
    if payload.message:
        extra["message"] = payload.message.strip()
    if payload.title:
        extra["title"] = payload.title.strip()

    result = await LockService.send_device_command(
        db=db,
        imei=imei,
        action=action,
        payload_data=extra,
        performed_by="ADMIN",
    )
    if not result:
        raise HTTPException(status_code=404, detail="Appareil introuvable.")
    return result


@router.post("/{imei}/offline-command")
async def create_offline_device_command(
    imei: str,
    payload: OfflineCommandRequest,
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Génère les ordres hors-ligne pour contrôler un téléphone sans Internet :
    - SMS signé HMAC-SHA256 (réseau GSM sans données mobiles)
    - Code cryptographique à 9 chiffres (zéro Internet & zéro SMS)
    """
    try:
        result = await LockService.generate_offline_command(
            db=db,
            imei=imei,
            action=payload.action,
            lease_hours=payload.lease_hours,
            target_phone=payload.target_phone,
            reason=payload.reason,
            send_via_gateway=payload.send_via_gateway,
            update_state=True,
            performed_by="ADMIN",
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    if not result:
        raise HTTPException(status_code=404, detail="Appareil introuvable.")
    return result


@router.get("/{imei}", response_model=DeviceOut)
async def get_device_by_imei(
    imei: str,
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Détail d'un terminal par IMEI.
    Protégé par clé d'administration.
    """
    res = await db.execute(select(Device).where(Device.imei == imei.strip()))
    device = res.scalars().first()
    if not device:
        raise HTTPException(status_code=404, detail="Appareil introuvable.")
    return _serialize_device_out(device)
