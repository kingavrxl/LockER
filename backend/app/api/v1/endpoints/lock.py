from typing import Optional
from fastapi import APIRouter, Depends, HTTPException, Body
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy import select
from app.core.database import get_db
from app.core.auth import verify_admin_api_key
from app.models.driver import Driver, PaymentStatusEnum
from app.services.lock_service import LockService

router = APIRouter(prefix="", tags=["Lock Operations"])


async def _build_action_response(
    db: AsyncSession,
    imei: Optional[str],
    push_sent: bool,
    action: str,
    reason: str,
    base_message: str,
):
    if not imei:
        return {
            "status": "success",
            "message": base_message,
            "push_sent": False,
            "ws_online": False,
            "offline_bundle": None,
        }

    offline_bundle = None
    if not push_sent:
        offline_bundle = await LockService.generate_offline_command(
            db=db,
            imei=imei,
            action=action,
            lease_hours=72,
            reason=reason,
            update_state=False,
            performed_by="ADMIN_OFFLINE_FALLBACK",
        )

    return {
        "status": "success",
        "message": base_message,
        "imei": imei,
        "ws_online": push_sent,
        "push_sent": push_sent,
        "offline_bundle": offline_bundle,
    }


@router.post("/block/{driver_id}")
async def block_driver(
    driver_id: int,
    reason: str = Body("Blocage manuel administratif", embed=True),
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Verrouille manuellement l'appareil d'un conducteur.
    Protégé par clé d'administration X-API-Key.
    Envoie le signal haute priorité sub-50ms avec vérification cmd_ack et génère les ordres hors-ligne (SMS + Code) si le téléphone est déconnecté.
    """
    success, push_sent, imei = await LockService.lock_driver_device_detailed(
        db=db,
        driver_id=driver_id,
        reason=reason,
        performed_by="ADMIN"
    )
    if not success:
        raise HTTPException(status_code=404, detail="Conducteur introuvable ou erreur de traitement.")
    return await _build_action_response(
        db=db,
        imei=imei,
        push_sent=push_sent,
        action="LOCK",
        reason=reason,
        base_message=f"Appareil du conducteur {driver_id} verrouillé.",
    )


@router.post("/unblock/{driver_id}")
async def unblock_driver(
    driver_id: int,
    reason: str = Body("Déblocage administratif", embed=True),
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Déverrouille l'appareil du conducteur.
    Protégé par clé d'administration X-API-Key.
    Restaure les fonctionnalités normales du smartphone Android (et génère SMS + Code hors-ligne si déconnecté).
    """
    success, push_sent, imei = await LockService.unlock_driver_device_detailed(
        db=db,
        driver_id=driver_id,
        reason=reason,
        performed_by="ADMIN"
    )
    if not success:
        raise HTTPException(status_code=404, detail="Conducteur introuvable ou erreur de traitement.")
    return await _build_action_response(
        db=db,
        imei=imei,
        push_sent=push_sent,
        action="UNLOCK",
        reason=reason,
        base_message=f"Appareil du conducteur {driver_id} déverrouillé.",
    )


@router.post("/lock/enforce-overdue")
async def enforce_overdue_locks(
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Déclencheur d'audit d'échéance automatique :
    Scanne tous les conducteurs ayant 3 jours ou plus de retard de versement
    et verrouille automatiquement leurs terminaux.
    """
    locked_ids = await LockService.enforce_overdue_locks(db)
    return {
        "status": "success",
        "message": f"Contrôle automatique exécuté. {len(locked_ids)} terminal(aux) verrouillé(s).",
        "locked_driver_ids": locked_ids
    }


@router.post("/lock/simulate-overdue/{driver_id}")
async def simulate_overdue_and_lock(
    driver_id: int,
    overdue_days: int = Body(3, embed=True),
    db: AsyncSession = Depends(get_db),
    admin_token: str = Depends(verify_admin_api_key)
):
    """
    Simule le passage d'un conducteur en impayé (ex: 3 jours de retard)
    et déclenche immédiatement le verrouillage automatique de sécurité.
    Protégé par clé d'administration X-API-Key.
    """
    res = await db.execute(select(Driver).where(Driver.id == driver_id))
    driver = res.scalars().first()
    if not driver:
        raise HTTPException(status_code=404, detail="Conducteur non trouvé.")

    driver.consecutive_overdue_days = overdue_days
    if overdue_days == 1:
        driver.current_status = PaymentStatusEnum.OVERDUE_1
    elif overdue_days == 2:
        driver.current_status = PaymentStatusEnum.OVERDUE_2
    else:
        driver.current_status = PaymentStatusEnum.LOCKED

    await db.commit()

    if overdue_days >= 3:
        await LockService.lock_driver_device(
            db=db,
            driver_id=driver_id,
            reason=f"Verrouillage automatique : impayé consécutif de {overdue_days} jours",
            performed_by="LOCKY_AUTOLOCK_ENGINE"
        )

    return {
        "status": "success",
        "driver_id": driver_id,
        "consecutive_overdue_days": driver.consecutive_overdue_days,
        "current_status": driver.current_status.value
    }
