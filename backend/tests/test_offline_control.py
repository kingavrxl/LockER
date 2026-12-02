import asyncio
import unittest
from httpx import AsyncClient, ASGITransport
from sqlalchemy.ext.asyncio import create_async_engine, async_sessionmaker, AsyncSession
from sqlalchemy.pool import StaticPool

from app.core.config import settings
from app.core.database import Base, get_db
from app.main import app
from app.services.cloud_push_hub import CloudPushHub
from app.services.offline_crypto import (
    build_signed_sms,
    compute_offline_code_raw,
    format_offline_code,
    verify_offline_code,
    verify_signed_sms,
)


class OfflineCryptoSyncTests(unittest.TestCase):
    def test_9digit_offline_code_generation_verification_and_anti_replay(self):
        token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        imei = "352965710999888"

        for action_key, expected_hours in (
            ("UNLOCK_24H", 24),
            ("UNLOCK_72H", 72),
            ("UNLOCK_7D", 168),
            ("UNLOCK_30D", 720),
            ("LOCK_NOW", 0),
        ):
            raw = compute_offline_code_raw(token, imei, action_key, counter=3)
            self.assertEqual(len(raw), 9)
            self.assertTrue(raw.isdigit())
            formatted = format_offline_code(raw)
            self.assertEqual(len(formatted), 11)

            matched = verify_offline_code(token, imei, formatted, last_consumed_counter=0)
            self.assertEqual(matched, (action_key, 3, expected_hours))

            # Anti-rejeu : une fois consommé à counter=3, le même code est refusé
            replay = verify_offline_code(token, imei, formatted, last_consumed_counter=3)
            self.assertIsNone(replay)

        # Mauvais IMEI / mauvaise clé rejetés
        raw_lock = compute_offline_code_raw(token, imei, "LOCK_NOW", counter=1)
        self.assertIsNone(verify_offline_code(token, "352965710000000", raw_lock, 0))
        self.assertIsNone(verify_offline_code("wrong_token", imei, raw_lock, 0))

    def test_signed_sms_generation_verification_and_anti_replay(self):
        token = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        imei = "352965710123456"

        sms_lock = build_signed_sms(token, imei, "LOCK", counter=10, arg="0")
        self.assertTrue(sms_lock.startswith("LOCKER#LOCK#10#0#"))
        self.assertEqual(verify_signed_sms(token, imei, sms_lock, last_sms_counter=0), ("LOCK", 10, "0"))
        self.assertIsNone(verify_signed_sms(token, imei, sms_lock, last_sms_counter=10))

        # Altération du SMS rejetée
        tampered = sms_lock.replace("#LOCK#", "#UNLOCK#")
        self.assertIsNone(verify_signed_sms(token, imei, tampered, last_sms_counter=0))

        sms_unlock = build_signed_sms(token, imei, "UNLOCK", counter=11, arg="72")
        self.assertEqual(
            verify_signed_sms(token, imei, f"Info opérateur: {sms_unlock}", last_sms_counter=10),
            ("UNLOCK", 11, "72"),
        )


class OfflineEndpointIntegrationTests(unittest.IsolatedAsyncioTestCase):
    async def test_offline_command_and_block_unblock_fallback_bundle(self):
        eng = create_async_engine(
            "sqlite+aiosqlite:///:memory:",
            connect_args={"check_same_thread": False},
            poolclass=StaticPool,
        )
        Sess = async_sessionmaker(bind=eng, class_=AsyncSession, expire_on_commit=False)

        async def override_db():
            async with Sess() as session:
                yield session

        prev_override = app.dependency_overrides.get(get_db)
        app.dependency_overrides[get_db] = override_db
        try:
            async with eng.begin() as conn:
                await conn.run_sync(Base.metadata.create_all)

            headers = {"X-API-Key": settings.ADMIN_SECRET_KEY}
            async with AsyncClient(transport=ASGITransport(app=app), base_url="https://locker-2nuk.onrender.com") as ac:
                reg = await ac.post("/api/v1/devices/register", json={
                    "imei": "352965710555666",
                    "model": "Tecno Camon",
                    "phone_number": "+2290197112233",
                    "app_version": "2.7.0",
                })
                self.assertEqual(reg.status_code, 200)
                dev = reg.json()
                self.assertEqual(dev["sim_phone_number"], "+2290197112233")

                # Sans auth -> 401
                unauth = await ac.post(
                    f"/api/v1/devices/{dev['imei']}/offline-command",
                    json={"action": "LOCK"},
                )
                self.assertEqual(unauth.status_code, 401)

                # Bloquer via /block alors que le tel est hors-ligne -> retourne offline_bundle
                blk = await ac.post(
                    f"/api/v1/block/{dev['driver_id']}",
                    json={"reason": "Test hors-ligne"},
                    headers=headers,
                )
                self.assertEqual(blk.status_code, 200)
                blk_json = blk.json()
                self.assertFalse(blk_json["push_sent"])
                bundle_lock = blk_json["offline_bundle"]
                self.assertIsNotNone(bundle_lock)
                self.assertIn("LOCKER#LOCK#", bundle_lock["sms_body"])
                self.assertIsNotNone(
                    verify_signed_sms(dev["auth_token"], dev["imei"], bundle_lock["sms_body"], 0)
                )
                self.assertIsNotNone(
                    verify_offline_code(dev["auth_token"], dev["imei"], bundle_lock["offline_code"], 0)
                )

                # Débloquer +24h via /offline-command -> débloque en base & génère SMS + code valide
                unlk = await ac.post(
                    f"/api/v1/devices/{dev['imei']}/offline-command",
                    json={"action": "UNLOCK_24H", "lease_hours": 24},
                    headers=headers,
                )
                self.assertEqual(unlk.status_code, 200)
                unlk_json = unlk.json()
                self.assertFalse(unlk_json["is_locked"])
                self.assertIn("LOCKER#UNLOCK#", unlk_json["sms_body"])
                self.assertEqual(
                    verify_offline_code(dev["auth_token"], dev["imei"], unlk_json["offline_code"], 0),
                    ("UNLOCK_24H", unlk_json["counter"], 24),
                )

                # Heartbeat renvoie lease_remaining_seconds (<= 24h préservé, non écrasé par 72h)
                hb = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": dev["imei"],
                    "device_token": dev["auth_token"],
                    "offline_code_counter": unlk_json["counter"],
                })
                self.assertEqual(hb.status_code, 200)
                hb_json = hb.json()
                self.assertFalse(hb_json["is_locked"])
                self.assertGreater(hb_json["lease_remaining_seconds"], 0)
                self.assertLessEqual(hb_json["lease_remaining_seconds"], 24 * 3600 + 5)
        finally:
            if prev_override is not None:
                app.dependency_overrides[get_db] = prev_override
            else:
                app.dependency_overrides.pop(get_db, None)
            await eng.dispose()

    async def test_cloud_push_hub_requires_cmd_ack_and_detects_zombie_socket(self):
        class FakeWebSocket:
            def __init__(self, send_ack: bool):
                self.send_ack = send_ack
                self.sent = []

            async def send_json(self, payload):
                self.sent.append(payload)
                if self.send_ack and payload.get("command_id"):
                    CloudPushHub.ack_command(int(payload["command_id"]))

            async def close(self, code=1000, reason=""):
                pass

        imei = "352965710777888"
        zombie_ws = FakeWebSocket(send_ack=False)
        await CloudPushHub.register_socket(imei, zombie_ws)
        try:
            self.assertTrue(CloudPushHub.is_device_online(imei))
            ok_zombie = await CloudPushHub.send_command_to_device(
                imei, "LOCK", {"command_id": 9001}, ack_timeout=0.05
            )
            self.assertFalse(ok_zombie)

            live_ws = FakeWebSocket(send_ack=True)
            await CloudPushHub.register_socket(imei, live_ws)
            ok_live = await CloudPushHub.send_command_to_device(
                imei, "LOCK", {"command_id": 9002}, ack_timeout=0.2
            )
            self.assertTrue(ok_live)
        finally:
            await CloudPushHub.unregister_socket(imei)


if __name__ == "__main__":
    unittest.main()
