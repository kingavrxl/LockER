import json
import logging
import secrets
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional
import httpx
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy import select, update
from app.models.driver import Driver, PaymentStatusEnum
from app.models.device import Device
from app.models.device_command import DeviceCommand
from app.models.audit_log import AuditLog
from app.services.cloud_push_hub import CloudPushHub
from app.services.offline_crypto import (
    build_signed_sms,
    build_sms_uri,
    compute_offline_code_raw,
    format_offline_code,
)
from app.core.config import settings

logger = logging.getLogger("LockService")


def _naive_utcnow() -> datetime:
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _format_utc_iso(dt: datetime) -> str:
    return dt.replace(tzinfo=timezone.utc).isoformat().replace("+00:00", "Z")


class LockService:
    @staticmethod
    async def _queue_and_dispatch(
        db: AsyncSession,
        imei: str,
        action: str,
        payload_data: Optional[Dict[str, Any]] = None,
    ) -> tuple[DeviceCommand, bool]:
        """
        Enregistre d'abord la commande en base PostgreSQL/SQLite (file d'attente fiable)
        puis tente la diffusion WebSocket immédiate (sub-50ms).
        Si l'appareil est hors-ligne au moment T, il la recevra au prochain heartbeat ou reconnexion WS.
        """
        data = dict(payload_data or {})
        now = _naive_utcnow()
        cmd = DeviceCommand(
            device_imei=imei,
            action=action,
            title=data.get("title"),
            message=data.get("message") or data.get("reason"),
            payload_json=json.dumps(data, ensure_ascii=False) if data else None,
            status="PENDING",
            created_at=now,
        )
        db.add(cmd)
        await db.flush()

        ws_payload = {**data, "command_id": cmd.id}
        push_sent = await CloudPushHub.send_command_to_device(imei, action, ws_payload)
        if push_sent:
            cmd.status = "DELIVERED"
            cmd.delivered_at = _naive_utcnow()

        return cmd, push_sent

    @staticmethod
    async def consume_pending_commands(
        db: AsyncSession,
        imei: str,
        limit: int = 25,
    ) -> List[Dict[str, Any]]:
        """
        Récupère toutes les commandes PENDING d'un appareil et les marque DELIVERED.
        """
        clean_imei = imei.strip()
        res = await db.execute(
            select(DeviceCommand)
            .where(DeviceCommand.device_imei == clean_imei, DeviceCommand.status == "PENDING")
            .order_by(DeviceCommand.id.asc())
            .limit(limit)
        )
        rows = list(res.scalars().all())
        if not rows:
            return []

        now = _naive_utcnow()
        out: List[Dict[str, Any]] = []
        for row in rows:
            item: Dict[str, Any] = {
                "command_id": row.id,
                "action": row.action,
                "imei": clean_imei,
            }
            if row.payload_json:
                try:
                    extra = json.loads(row.payload_json)
                    if isinstance(extra, dict):
                        item.update(extra)
                except Exception:
                    pass
            if row.title and "title" not in item:
                item["title"] = row.title
            if row.message and "message" not in item:
                item["message"] = row.message
            row.status = "DELIVERED"
            row.delivered_at = now
            out.append(item)

        await db.commit()
        return out

    @staticmethod
    async def clear_pending_actions(db: AsyncSession, imei: str, actions: Optional[List[str]] = None) -> None:
        now = _naive_utcnow()
        stmt = (
            update(DeviceCommand)
            .where(DeviceCommand.device_imei == imei.strip(), DeviceCommand.status == "PENDING")
        )
        if actions:
            stmt = stmt.where(DeviceCommand.action.in_(actions))
        await db.execute(stmt.values(status="DELIVERED", delivered_at=now))

    @staticmethod
    async def lock_driver_device_detailed(
        db: AsyncSession,
        driver_id: int,
        reason: str = "Paiement en retard de plus de 3 jours",
        performed_by: str = "SYSTEM"
    ) -> tuple[bool, bool, Optional[str]]:
        result = await db.execute(select(Driver).where(Driver.id == driver_id))
        driver = result.scalars().first()
        if not driver:
            logger.error(f"Conducteur ID {driver_id} introuvable pour le verrouillage.")
            return False, False, None

        device_res = await db.execute(select(Device).where(Device.driver_id == driver_id))
        device = device_res.scalars().first()

        driver.current_status = PaymentStatusEnum.LOCKED
        now = _naive_utcnow()
        push_sent = False

        if device:
            device.is_locked = True
            device.lock_reason = reason
            device.locked_at = now
            device.lease_expires_at = now

            await LockService.clear_pending_actions(db, device.imei, ["UNLOCK", "RENEW_LEASE"])
            payload = {
                "reason": reason,
                "support_phone": settings.SUPPORT_PHONE_NUMBER,
                "driver_name": driver.full_name,
                "driver_phone": driver.phone_number,
            }
            _, push_sent = await LockService._queue_and_dispatch(db, device.imei, "LOCK", payload)

        audit = AuditLog(
            driver_id=driver.id,
            device_imei=device.imei if device else None,
            action="LOCK_DEVICE",
            performed_by=performed_by,
            details=f"Motif: {reason} | CloudPush Direct confirmé: {push_sent}",
        )
        db.add(audit)
        await db.commit()
        return True, push_sent, (device.imei if device else None)

    @staticmethod
    async def lock_driver_device(
        db: AsyncSession,
        driver_id: int,
        reason: str = "Paiement en retard de plus de 3 jours",
        performed_by: str = "SYSTEM"
    ) -> bool:
        success, _, _ = await LockService.lock_driver_device_detailed(
            db=db,
            driver_id=driver_id,
            reason=reason,
            performed_by=performed_by,
        )
        return success

    @staticmethod
    async def unlock_driver_device_detailed(
        db: AsyncSession,
        driver_id: int,
        reason: str = "Paiement reçu avec succès",
        performed_by: str = "SYSTEM"
    ) -> tuple[bool, bool, Optional[str]]:
        result = await db.execute(select(Driver).where(Driver.id == driver_id))
        driver = result.scalars().first()
        if not driver:
            logger.error(f"Conducteur ID {driver_id} introuvable pour le déverrouillage.")
            return False, False, None

        device_res = await db.execute(select(Device).where(Device.driver_id == driver_id))
        device = device_res.scalars().first()

        driver.current_status = PaymentStatusEnum.UP_TO_DATE
        driver.consecutive_overdue_days = 0
        now = _naive_utcnow()
        push_sent = False

        if device:
            device.is_locked = False
            device.lock_reason = None
            device.unlocked_at = now
            new_lease = now + timedelta(hours=settings.OFFLINE_GRACE_PERIOD_HOURS)
            device.lease_expires_at = new_lease

            await LockService.clear_pending_actions(db, device.imei, ["LOCK"])
            payload = {
                "reason": reason,
                "lease_expires_at": _format_utc_iso(new_lease),
                "lease_remaining_seconds": int(settings.OFFLINE_GRACE_PERIOD_HOURS * 3600),
            }
            _, push_sent = await LockService._queue_and_dispatch(db, device.imei, "UNLOCK", payload)

        audit = AuditLog(
            driver_id=driver.id,
            device_imei=device.imei if device else None,
            action="UNLOCK_DEVICE",
            performed_by=performed_by,
            details=f"Motif: {reason} | CloudPush Direct confirmé: {push_sent}",
        )
        db.add(audit)
        await db.commit()
        return True, push_sent, (device.imei if device else None)

    @staticmethod
    async def unlock_driver_device(
        db: AsyncSession,
        driver_id: int,
        reason: str = "Paiement reçu avec succès",
        performed_by: str = "SYSTEM"
    ) -> bool:
        success, _, _ = await LockService.unlock_driver_device_detailed(
            db=db,
            driver_id=driver_id,
            reason=reason,
            performed_by=performed_by,
        )
        return success

    @staticmethod
    async def enforce_overdue_locks(db: AsyncSession) -> list[int]:
        result = await db.execute(
            select(Driver).where(
                Driver.consecutive_overdue_days >= settings.OVERDUE_DAYS_BEFORE_LOCK,
                Driver.current_status != PaymentStatusEnum.LOCKED,
            )
        )
        overdue_drivers = result.scalars().all()
        locked_ids = []

        for drv in overdue_drivers:
            success = await LockService.lock_driver_device(
                db=db,
                driver_id=drv.id,
                reason=f"Verrouillage automatique : impayé de {drv.consecutive_overdue_days} jours consécutifs",
                performed_by="AUTO_LOCK_ENGINE",
            )
            if success:
                locked_ids.append(drv.id)

        return locked_ids

    @staticmethod
    async def revoke_device_rights(
        db: AsyncSession,
        imei: str,
        performed_by: str = "ADMIN"
    ) -> dict | None:
        clean_imei = imei.strip()
        dev_res = await db.execute(select(Device).where(Device.imei == clean_imei))
        device = dev_res.scalars().first()
        if not device:
            return None

        now = _naive_utcnow()
        device.rights_revoked = True
        device.permissions_granted = False
        device.is_locked = False
        device.lock_reason = None
        device.unlocked_at = now

        if device.driver_id:
            drv_res = await db.execute(select(Driver).where(Driver.id == device.driver_id))
            driver = drv_res.scalars().first()
            if driver and driver.current_status == PaymentStatusEnum.LOCKED:
                driver.current_status = PaymentStatusEnum.UP_TO_DATE
                driver.consecutive_overdue_days = 0

        payload = {
            "reason": "Droits LockER révoqués par l'administrateur",
            "rights_revoked": True,
        }
        cmd, push_sent = await LockService._queue_and_dispatch(db, device.imei, "REVOKE_RIGHTS", payload)

        audit = AuditLog(
            driver_id=device.driver_id,
            device_imei=device.imei,
            action="REVOKE_RIGHTS",
            performed_by=performed_by,
            details=f"Révocation administrative des droits LockER | CloudPush envoyé: {push_sent} | Cmd #{cmd.id}",
        )
        db.add(audit)
        await db.commit()
        return {
            "status": "revoked",
            "imei": device.imei,
            "driver_id": device.driver_id,
            "rights_revoked": True,
            "push_sent": push_sent,
            "queued": True,
            "command_id": cmd.id,
            "app_version": device.app_version,
        }

    @staticmethod
    async def uninstall_device_app(
        db: AsyncSession,
        imei: str,
        performed_by: str = "ADMIN"
    ) -> dict | None:
        clean_imei = imei.strip()
        dev_res = await db.execute(select(Device).where(Device.imei == clean_imei))
        device = dev_res.scalars().first()
        if not device:
            return None

        now = _naive_utcnow()
        device.uninstall_requested = True
        device.rights_revoked = True
        device.permissions_granted = False
        device.is_locked = False
        device.lock_reason = None
        device.unlocked_at = now

        if device.driver_id:
            drv_res = await db.execute(select(Driver).where(Driver.id == device.driver_id))
            driver = drv_res.scalars().first()
            if driver and driver.current_status == PaymentStatusEnum.LOCKED:
                driver.current_status = PaymentStatusEnum.UP_TO_DATE
                driver.consecutive_overdue_days = 0

        payload = {
            "reason": "Désinstallation ordonnée par l'administrateur",
            "uninstall": True,
        }
        cmd, push_sent = await LockService._queue_and_dispatch(db, device.imei, "UNINSTALL_APP", payload)

        audit = AuditLog(
            driver_id=device.driver_id,
            device_imei=device.imei,
            action="UNINSTALL_DEVICE",
            performed_by=performed_by,
            details=f"Ordre de désinstallation à distance | CloudPush envoyé: {push_sent} | Cmd #{cmd.id}",
        )
        db.add(audit)
        await db.commit()
        return {
            "status": "uninstall_ordered",
            "imei": device.imei,
            "driver_id": device.driver_id,
            "uninstall_requested": True,
            "push_sent": push_sent,
            "queued": True,
            "command_id": cmd.id,
            "app_version": device.app_version,
        }

    @staticmethod
    async def send_device_command(
        db: AsyncSession,
        imei: str,
        action: str,
        payload_data: dict | None = None,
        performed_by: str = "ADMIN"
    ) -> dict | None:
        clean_imei = imei.strip()
        dev_res = await db.execute(select(Device).where(Device.imei == clean_imei))
        device = dev_res.scalars().first()
        if not device:
            return None

        cmd, push_sent = await LockService._queue_and_dispatch(db, device.imei, action, payload_data or {})
        audit = AuditLog(
            driver_id=device.driver_id,
            device_imei=device.imei,
            action=f"CMD_{action}",
            performed_by=performed_by,
            details=f"Commande {action} | CloudPush envoyé: {push_sent} | Cmd #{cmd.id}",
        )
        db.add(audit)
        await db.commit()
        return {
            "status": "sent" if push_sent else "queued_offline",
            "imei": device.imei,
            "action": action,
            "push_sent": push_sent,
            "queued": True,
            "command_id": cmd.id,
            "app_version": device.app_version,
        }

    @staticmethod
    def _resolve_unlock_action_key(lease_hours: int) -> tuple[str, int]:
        mapping = {
            24: "UNLOCK_24H",
            72: "UNLOCK_72H",
            168: "UNLOCK_7D",
            720: "UNLOCK_30D",
        }
        if lease_hours in mapping:
            return mapping[lease_hours], lease_hours
        if lease_hours <= 24:
            return "UNLOCK_24H", 24
        if lease_hours <= 72:
            return "UNLOCK_72H", 72
        if lease_hours <= 168:
            return "UNLOCK_7D", 168
        return "UNLOCK_30D", 720

    @staticmethod
    async def generate_offline_command(
        db: AsyncSession,
        imei: str,
        action: str,
        lease_hours: int = 72,
        target_phone: Optional[str] = None,
        reason: Optional[str] = None,
        send_via_gateway: bool = False,
        update_state: bool = True,
        performed_by: str = "ADMIN",
    ) -> Optional[Dict[str, Any]]:
        """
        Génère un ordre hors-ligne double canal pour un terminal sans Internet :
        1. Commande SMS signée HMAC-SHA256 (réseau GSM sans data).
        2. Code numérique cryptographique à 9 chiffres (zéro Internet & zéro SMS).
        Synchronise également l'état serveur pour éviter toute ré-application obsolète à la reconnexion.
        """
        clean_imei = imei.strip()
        dev_res = await db.execute(select(Device).where(Device.imei == clean_imei))
        device = dev_res.scalars().first()
        if not device:
            return None

        driver: Optional[Driver] = None
        if device.driver_id:
            drv_res = await db.execute(select(Driver).where(Driver.id == device.driver_id))
            driver = drv_res.scalars().first()

        if not device.auth_token:
            device.auth_token = secrets.token_hex(32)

        now = _naive_utcnow()
        clean_action = (action or "").strip().upper()
        next_counter = int(device.offline_counter or 0) + 1
        device.offline_counter = next_counter

        sms_action = "LOCK"
        sms_arg = "0"
        code_action_key: Optional[str] = None
        effective_hours = max(1, int(lease_hours or 72))
        push_sent = False

        if clean_action in {"LOCK", "LOCK_NOW"}:
            sms_action = "LOCK"
            sms_arg = "0"
            code_action_key = "LOCK_NOW"
            if update_state:
                lock_reason = (reason or "Verrouillage hors-ligne administratif").strip()
                device.is_locked = True
                device.lock_reason = lock_reason
                device.locked_at = now
                device.lease_expires_at = now
                if driver:
                    driver.current_status = PaymentStatusEnum.LOCKED
                await LockService.clear_pending_actions(db, device.imei, ["UNLOCK", "RENEW_LEASE"])
                _, push_sent = await LockService._queue_and_dispatch(
                    db,
                    device.imei,
                    "LOCK",
                    {
                        "reason": lock_reason,
                        "support_phone": settings.SUPPORT_PHONE_NUMBER,
                        "driver_name": driver.full_name if driver else "Conducteur",
                        "driver_phone": driver.phone_number if driver else "",
                    },
                )
        elif clean_action in {"UNLOCK", "UNLOCK_24H", "UNLOCK_72H", "UNLOCK_7D", "UNLOCK_30D"}:
            explicit_hours = {
                "UNLOCK_24H": 24,
                "UNLOCK_72H": 72,
                "UNLOCK_7D": 168,
                "UNLOCK_30D": 720,
            }.get(clean_action, effective_hours)
            code_action_key, effective_hours = LockService._resolve_unlock_action_key(explicit_hours)
            sms_action = "UNLOCK"
            sms_arg = str(effective_hours)
            if update_state:
                unlock_reason = (reason or f"Déblocage hors-ligne (+{effective_hours}h)").strip()
                new_lease = now + timedelta(hours=effective_hours)
                device.is_locked = False
                device.lock_reason = None
                device.unlocked_at = now
                device.lease_expires_at = new_lease
                if driver:
                    driver.current_status = PaymentStatusEnum.UP_TO_DATE
                    driver.consecutive_overdue_days = 0
                await LockService.clear_pending_actions(db, device.imei, ["LOCK"])
                _, push_sent = await LockService._queue_and_dispatch(
                    db,
                    device.imei,
                    "UNLOCK",
                    {
                        "reason": unlock_reason,
                        "lease_expires_at": _format_utc_iso(new_lease),
                        "lease_remaining_seconds": int(effective_hours * 3600),
                    },
                )
        elif clean_action == "SET_LEASE":
            sms_action = "LEASE"
            sms_arg = str(effective_hours)
            if effective_hours in {24, 72, 168, 720}:
                code_action_key, _ = LockService._resolve_unlock_action_key(effective_hours)
            if update_state:
                new_lease = now + timedelta(hours=effective_hours)
                device.lease_expires_at = new_lease
                _, push_sent = await LockService._queue_and_dispatch(
                    db,
                    device.imei,
                    "RENEW_LEASE",
                    {
                        "lease_expires_at": _format_utc_iso(new_lease),
                        "lease_remaining_seconds": int(effective_hours * 3600),
                    },
                )
        elif clean_action == "PING_GPS":
            sms_action = "PING"
            if update_state:
                _, push_sent = await LockService._queue_and_dispatch(db, device.imei, "PING_GPS", {})
        elif clean_action == "RING_ALARM":
            sms_action = "ALARM"
            if update_state:
                _, push_sent = await LockService._queue_and_dispatch(
                    db,
                    device.imei,
                    "RING_ALARM",
                    {"message": reason or "Localisation sonore déclenchée par l'administrateur"},
                )
        elif clean_action == "REVOKE_RIGHTS":
            sms_action = "REVOKE"
        else:
            raise ValueError(f"Action hors-ligne non supportée : {action}")

        sms_body = build_signed_sms(
            auth_token=device.auth_token,
            imei=device.imei,
            action=sms_action,
            counter=next_counter,
            arg=sms_arg,
        )
        resolved_phone = (
            (target_phone or "").strip()
            or (device.sim_phone_number or "").strip()
            or (driver.phone_number if driver else "")
            or ""
        )
        sms_uri = build_sms_uri(resolved_phone, sms_body)

        offline_code = None
        offline_code_action = None
        if code_action_key:
            raw_code = compute_offline_code_raw(
                auth_token=device.auth_token,
                imei=device.imei,
                action_key=code_action_key,
                counter=next_counter,
            )
            offline_code = format_offline_code(raw_code)
            offline_code_action = code_action_key

        gateway_sent = False
        gateway_status = "not_configured"
        if send_via_gateway and settings.SMS_GATEWAY_WEBHOOK_URL:
            if not resolved_phone:
                gateway_status = "missing_phone_number"
            else:
                try:
                    headers = {"Content-Type": "application/json"}
                    if settings.SMS_GATEWAY_AUTH_TOKEN:
                        headers["Authorization"] = f"Bearer {settings.SMS_GATEWAY_AUTH_TOKEN}"
                    async with httpx.AsyncClient(timeout=10.0) as client:
                        resp = await client.post(
                            settings.SMS_GATEWAY_WEBHOOK_URL,
                            headers=headers,
                            json={
                                "to": resolved_phone,
                                "message": sms_body,
                                "imei": device.imei,
                                "action": sms_action,
                            },
                        )
                    gateway_sent = 200 <= resp.status_code < 300
                    gateway_status = f"http_{resp.status_code}"
                except Exception as exc:
                    gateway_status = f"error:{exc}"

        audit = AuditLog(
            driver_id=device.driver_id,
            device_imei=device.imei,
            action=f"OFFLINE_{sms_action}",
            performed_by=performed_by,
            details=(
                f"Commande hors-ligne #{next_counter} ({clean_action}, {effective_hours}h) | "
                f"WS={push_sent} | GatewaySMS={gateway_status}"
            ),
        )
        db.add(audit)
        await db.commit()

        return {
            "status": "ready",
            "imei": device.imei,
            "driver_id": device.driver_id,
            "driver_name": driver.full_name if driver else "Conducteur",
            "phone_number": resolved_phone,
            "action": clean_action,
            "sms_action": sms_action,
            "counter": next_counter,
            "lease_hours": effective_hours,
            "lease_expires_at": _format_utc_iso(device.lease_expires_at) if device.lease_expires_at else None,
            "is_locked": bool(device.is_locked),
            "ws_online": CloudPushHub.is_device_online(device.imei),
            "push_sent": push_sent,
            "sms_body": sms_body,
            "sms_uri": sms_uri,
            "offline_code": offline_code,
            "offline_code_action": offline_code_action,
            "gateway_configured": bool(settings.SMS_GATEWAY_WEBHOOK_URL),
            "gateway_sent": gateway_sent,
            "gateway_status": gateway_status,
        }
