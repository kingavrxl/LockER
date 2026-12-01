import json
import logging
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy import select, update
from app.models.driver import Driver, PaymentStatusEnum
from app.models.device import Device
from app.models.device_command import DeviceCommand
from app.models.audit_log import AuditLog
from app.services.cloud_push_hub import CloudPushHub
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
    async def lock_driver_device(
        db: AsyncSession,
        driver_id: int,
        reason: str = "Paiement en retard de plus de 3 jours",
        performed_by: str = "SYSTEM"
    ) -> bool:
        result = await db.execute(select(Driver).where(Driver.id == driver_id))
        driver = result.scalars().first()
        if not driver:
            logger.error(f"Conducteur ID {driver_id} introuvable pour le verrouillage.")
            return False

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
            details=f"Motif: {reason} | CloudPush Direct envoyé: {push_sent}",
        )
        db.add(audit)
        await db.commit()
        return True

    @staticmethod
    async def unlock_driver_device(
        db: AsyncSession,
        driver_id: int,
        reason: str = "Paiement reçu avec succès",
        performed_by: str = "SYSTEM"
    ) -> bool:
        result = await db.execute(select(Driver).where(Driver.id == driver_id))
        driver = result.scalars().first()
        if not driver:
            logger.error(f"Conducteur ID {driver_id} introuvable pour le déverrouillage.")
            return False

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

            payload = {
                "reason": reason,
                "lease_expires_at": _format_utc_iso(new_lease),
            }
            _, push_sent = await LockService._queue_and_dispatch(db, device.imei, "UNLOCK", payload)

        audit = AuditLog(
            driver_id=driver.id,
            device_imei=device.imei if device else None,
            action="UNLOCK_DEVICE",
            performed_by=performed_by,
            details=f"Motif: {reason} | CloudPush Direct envoyé: {push_sent}",
        )
        db.add(audit)
        await db.commit()
        return True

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
