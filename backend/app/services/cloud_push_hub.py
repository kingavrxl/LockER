import asyncio
import logging
import time
from typing import Dict, Any, Optional
from fastapi import WebSocket

logger = logging.getLogger("CloudPushHub")


class CloudPushHub:
    """
    Gestionnaire Cloud-Native de Push & Synchronisation en temps réel (100% Hors Firebase).
    Maintient les liaisons WebSocket directes et persistantes avec les agents Android.
    Vérifie les accusés de réception applicatifs (cmd_ack) pour détecter immédiatement
    les sockets zombies lorsqu'un téléphone perd Internet.
    """
    _active_sockets: Dict[str, WebSocket] = {}
    _last_seen: Dict[str, float] = {}
    _pending_acks: Dict[int, asyncio.Future] = {}
    _lock = asyncio.Lock()

    @classmethod
    async def register_socket(cls, imei: str, websocket: WebSocket):
        async with cls._lock:
            # Si un ancien socket existe déjà pour cet IMEI, le fermer proprement
            old_ws = cls._active_sockets.get(imei)
            if old_ws and old_ws != websocket:
                try:
                    await old_ws.close(code=1000, reason="Replaced by new connection")
                except Exception:
                    pass
            cls._active_sockets[imei] = websocket
            cls._last_seen[imei] = time.monotonic()
            logger.info(f"[CloudPushHub] Terminal connecté en WebSocket Cloud direct : IMEI {imei}")

    @classmethod
    async def unregister_socket(cls, imei: str, websocket: Optional[WebSocket] = None):
        async with cls._lock:
            if imei in cls._active_sockets:
                current_ws = cls._active_sockets[imei]
                if websocket is None or current_ws == websocket:
                    del cls._active_sockets[imei]
                    cls._last_seen.pop(imei, None)
                    logger.info(f"[CloudPushHub] Terminal déconnecté du WebSocket Cloud : IMEI {imei}")

    @classmethod
    def touch_socket(cls, imei: str):
        if imei in cls._active_sockets:
            cls._last_seen[imei] = time.monotonic()

    @classmethod
    def ack_command(cls, command_id: int):
        fut = cls._pending_acks.get(command_id)
        if fut and not fut.done():
            fut.set_result(True)

    @classmethod
    def is_device_online(cls, imei: str) -> bool:
        if imei not in cls._active_sockets:
            return False
        return (time.monotonic() - cls._last_seen.get(imei, 0.0)) < 32.0

    @classmethod
    async def send_command_to_device(
        cls,
        imei: Optional[str],
        action: str,
        payload_data: Optional[Dict[str, Any]] = None,
        ack_timeout: float = 1.5,
    ) -> bool:
        """
        Envoie un ordre de commande en direct au terminal via WebSocket Cloud.
        Si un command_id est présent, attend brièvement l'ACK applicatif (cmd_ack)
        du smartphone pour ne pas confondre un socket TCP demi-ouvert avec un envoi réussi.
        """
        if not imei:
            logger.warning("[CloudPushHub] IMEI non fourni — commande ignorée.")
            return False

        data = dict(payload_data or {})
        message = {
            "action": action,
            "imei": imei,
            **data,
        }

        target_ws: Optional[WebSocket] = None
        async with cls._lock:
            target_ws = cls._active_sockets.get(imei)

        if not target_ws:
            logger.info(f"[CloudPushHub] IMEI {imei} non connecté en direct. L'ordre sera appliqué lors du prochain contact.")
            return False

        cmd_id = data.get("command_id")
        ack_fut: Optional[asyncio.Future] = None
        if isinstance(cmd_id, int) and cmd_id > 0 and ack_timeout > 0:
            loop = asyncio.get_running_loop()
            ack_fut = loop.create_future()
            cls._pending_acks[cmd_id] = ack_fut

        try:
            await target_ws.send_json(message)
            if ack_fut is not None:
                try:
                    await asyncio.wait_for(ack_fut, timeout=ack_timeout)
                    cls.touch_socket(imei)
                    logger.info(f"[CloudPushHub] Ordre '{action}' confirmé par cmd_ack #{cmd_id} pour IMEI {imei}")
                    return True
                except asyncio.TimeoutError:
                    logger.warning(
                        f"[CloudPushHub] Pas de cmd_ack #{cmd_id} sous {ack_timeout}s pour {imei} (téléphone probablement hors-ligne)."
                    )
                    return False
            logger.info(f"[CloudPushHub] Ordre direct '{action}' transmis avec succès à IMEI {imei}")
            return True
        except Exception as e:
            logger.warning(f"[CloudPushHub] Échec envoi WebSocket à {imei}: {e}. Fermeture du socket.")
            await cls.unregister_socket(imei, target_ws)
            return False
        finally:
            if isinstance(cmd_id, int):
                cls._pending_acks.pop(cmd_id, None)
