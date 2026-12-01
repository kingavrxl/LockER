import logging
from datetime import datetime, timezone, timedelta
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy import select
from app.models.driver import Driver, PaymentStatusEnum
from app.models.device import Device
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
    async def lock_driver_device(
        db: AsyncSession,
        driver_id: int,
        reason: str = "Paiement en retard de plus de 3 jours",
        performed_by: str = "SYSTEM"
    ) -> bool:
        """
        Verrouille l'appareil du conducteur :
        1. Marque le statut en base (LOCKED)
        2. Révocation immédiate de la validité locale
        3. Envoie la commande Cloud Directe (sub-50ms via WebSocket)
        4. Enregistre une trace d'audit conforme
        """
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
            device.lease_expires_at = now  # Révocation immédiate du bail hors-ligne local

            payload = {
                "reason": reason,
                "support_phone": settings.SUPPORT_PHONE_NUMBER,
                "driver_name": driver.full_name,
                "driver_phone": driver.phone_number
            }
            # Diffusion Cloud-Native directe (100% Hors Firebase)
            push_sent = await CloudPushHub.send_command_to_device(device.imei, "LOCK", payload)

        audit = AuditLog(
            driver_id=driver.id,
            device_imei=device.imei if device else None,
            action="LOCK_DEVICE",
            performed_by=performed_by,
            details=f"Motif: {reason} | CloudPush Direct envoyé: {push_sent}"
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
        """
        Déverrouille immédiatement l'appareil :
        1. Rétablit le statut UP_TO_DATE
        2. Prolonge le bail de validité locale (72h)
        3. Envoie la commande Cloud Directe UNLOCK (sub-50ms via WebSocket)
        """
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
            # Renouvellement du bail hors-ligne pour 72 heures
            new_lease = now + timedelta(hours=settings.OFFLINE_GRACE_PERIOD_HOURS)
            device.lease_expires_at = new_lease

            payload = {
                "reason": reason,
                "lease_expires_at": _format_utc_iso(new_lease)
            }
            # Diffusion Cloud-Native directe (100% Hors Firebase)
            push_sent = await CloudPushHub.send_command_to_device(device.imei, "UNLOCK", payload)

        audit = AuditLog(
            driver_id=driver.id,
            device_imei=device.imei if device else None,
            action="UNLOCK_DEVICE",
            performed_by=performed_by,
            details=f"Motif: {reason} | CloudPush Direct envoyé: {push_sent}"
        )
        db.add(audit)
        await db.commit()
        return True

    @staticmethod
    async def enforce_overdue_locks(db: AsyncSession) -> list[int]:
        """
        Contrôle d'audit automatique des impayés :
        Verrouille automatiquement tout terminal dont le retard est >= 3 jours.
        """
        result = await db.execute(
            select(Driver).where(
                Driver.consecutive_overdue_days >= settings.OVERDUE_DAYS_BEFORE_LOCK,
                Driver.current_status != PaymentStatusEnum.LOCKED
            )
        )
        overdue_drivers = result.scalars().all()
        locked_ids = []

        for drv in overdue_drivers:
            success = await LockService.lock_driver_device(
                db=db,
                driver_id=drv.id,
                reason=f"Verrouillage automatique : impayé de {drv.consecutive_overdue_days} jours consécutifs",
                performed_by="AUTO_LOCK_ENGINE"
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
        """
        Révoque exclusivement côté administrateur les droits MDM/Admin/Permissions
        d'un terminal enregistré, libère tout verrouillage Kiosk et ordonne à l'agent
        de retirer ses privilèges Device Owner / Device Admin.
        """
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
        push_sent = await CloudPushHub.send_command_to_device(device.imei, "REVOKE_RIGHTS", payload)

        audit = AuditLog(
            driver_id=device.driver_id,
            device_imei=device.imei,
            action="REVOKE_RIGHTS",
            performed_by=performed_by,
            details=f"Révocation administrative des droits LockER | CloudPush envoyé: {push_sent}",
        )
        db.add(audit)
        await db.commit()
        return {
            "status": "revoked",
            "imei": device.imei,
            "driver_id": device.driver_id,
            "rights_revoked": True,
            "push_sent": push_sent,
        }

    @staticmethod
    async def uninstall_device_app(
        db: AsyncSession,
        imei: str,
        performed_by: str = "ADMIN"
    ) -> dict | None:
        """
        Ordonne à un appareil enrôlé de libérer ses droits Device Owner/Admin,
        retirer le verrouillage et lancer la désinstallation de l'application LockER.
        """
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
        push_sent = await CloudPushHub.send_command_to_device(device.imei, "UNINSTALL_APP", payload)

        audit = AuditLog(
            driver_id=device.driver_id,
            device_imei=device.imei,
            action="UNINSTALL_DEVICE",
            performed_by=performed_by,
            details=f"Ordre de désinstallation à distance | CloudPush envoyé: {push_sent}",
        )
        db.add(audit)
        await db.commit()
        return {
            "status": "uninstall_ordered",
            "imei": device.imei,
            "driver_id": device.driver_id,
            "uninstall_requested": True,
            "push_sent": push_sent,
        }

    @staticmethod
    async def send_device_command(
        db: AsyncSession,
        imei: str,
        action: str,
        payload_data: dict | None = None,
        performed_by: str = "ADMIN"
    ) -> dict | None:
        """
        Envoie une action de contrôle direct à un appareil (PING_GPS, RING_ALARM, SHOW_MESSAGE, SYNC_NOW).
        """
        clean_imei = imei.strip()
        dev_res = await db.execute(select(Device).where(Device.imei == clean_imei))
        device = dev_res.scalars().first()
        if not device:
            return None

        push_sent = await CloudPushHub.send_command_to_device(device.imei, action, payload_data or {})
        audit = AuditLog(
            driver_id=device.driver_id,
            device_imei=device.imei,
            action=f"CMD_{action}",
            performed_by=performed_by,
            details=f"Commande {action} | CloudPush envoyé: {push_sent}",
        )
        db.add(audit)
        await db.commit()
        return {
            "status": "sent" if push_sent else "queued_offline",
            "imei": device.imei,
            "action": action,
            "push_sent": push_sent,
        }
