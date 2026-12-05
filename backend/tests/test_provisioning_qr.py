import base64
import hashlib
import io
import json
import unittest
from PIL import Image
from httpx import AsyncClient, ASGITransport
from sqlalchemy.ext.asyncio import create_async_engine, async_sessionmaker, AsyncSession
from sqlalchemy.pool import StaticPool

from app.core.config import settings
from app.core.database import Base, get_db
from app.main import app
from app.services.provisioning_qr import (
    DEVICE_ADMIN_COMPONENT_NAME,
    find_apk_path,
)


class ProvisioningQRTests(unittest.IsolatedAsyncioTestCase):
    async def test_provisioning_payload_contains_android_enterprise_7tap_fields(self):
        """Vérifie que le payload de provisioning contient toutes les clés Android Enterprise 7-tap et le checksum SHA-256 exact."""
        apk_path = find_apk_path()
        self.assertIsNotNone(apk_path, "app-release.apk doit exister pour les tests de provisioning")

        with open(apk_path, "rb") as fh:
            expected_checksum = (
                base64.urlsafe_b64encode(hashlib.sha256(fh.read()).digest())
                .decode("ascii")
                .rstrip("=")
            )

        transport = ASGITransport(app=app)
        async with AsyncClient(transport=transport, base_url="https://locker-2nuk.onrender.com") as ac:
            res = await ac.get(
                "/api/v1/provisioning/payload",
                params={"wifi_ssid": "LockER_Office", "wifi_password": "secret123", "wifi_security": "WPA"},
            )
            self.assertEqual(res.status_code, 200)
            data = res.json()

            self.assertEqual(data["apk_checksum_sha256_b64url"], expected_checksum)
            payload = data["payload"]
            self.assertEqual(
                payload["android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME"],
                DEVICE_ADMIN_COMPONENT_NAME,
            )
            self.assertEqual(
                payload["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION"],
                "https://locker-2nuk.onrender.com/download/app-release.apk",
            )
            self.assertEqual(
                payload["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"],
                expected_checksum,
            )
            self.assertNotIn("=", payload["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"])
            self.assertIs(payload["android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"], True)
            self.assertIs(payload["android.app.extra.PROVISIONING_SKIP_ENCRYPTION"], True)
            self.assertIs(payload["android.app.extra.PROVISIONING_SKIP_EDUCATION_SCREENS"], True)
            self.assertIs(payload["android.app.extra.PROVISIONING_USE_MOBILE_DATA"], True)
            self.assertEqual(payload["android.app.extra.PROVISIONING_WIFI_SSID"], "LockER_Office")
            self.assertEqual(payload["android.app.extra.PROVISIONING_WIFI_SECURITY_TYPE"], "WPA")
            self.assertEqual(payload["android.app.extra.PROVISIONING_WIFI_PASSWORD"], "secret123")
            self.assertEqual(
                payload["android.app.extra.PROVISIONING_ADMIN_EXTRAS_BUNDLE"]["server_url"],
                "https://locker-2nuk.onrender.com",
            )

            parsed = json.loads(data["payload_json"])
            self.assertEqual(parsed, payload)

    async def test_provisioning_qr_png_returns_valid_png(self):
        """Vérifie que /api/v1/provisioning/qr.png génère une image PNG valide."""
        transport = ASGITransport(app=app)
        async with AsyncClient(transport=transport, base_url="https://locker-2nuk.onrender.com") as ac:
            res = await ac.get("/api/v1/provisioning/qr.png")
            self.assertEqual(res.status_code, 200)
            self.assertTrue(res.headers["content-type"].startswith("image/png"))
            img = Image.open(io.BytesIO(res.content))
            self.assertEqual(img.format, "PNG")
            self.assertGreater(img.width, 200)
            self.assertGreater(img.height, 200)

            head_qr = await ac.head("/api/v1/provisioning/qr.png")
            self.assertEqual(head_qr.status_code, 200)

            head_apk = await ac.head("/download/app-release.apk")
            self.assertEqual(head_apk.status_code, 200)
            self.assertEqual(head_apk.headers.get("content-type"), "application/vnd.android.package-archive")

    async def test_provisioning_rejects_invalid_server_url(self):
        """Vérifie qu'une URL invalide est rejetée avec HTTP 400."""
        transport = ASGITransport(app=app)
        async with AsyncClient(transport=transport, base_url="https://locker-2nuk.onrender.com") as ac:
            res = await ac.get("/api/v1/provisioning/payload", params={"server_url": "ftp://evil.example"})
            self.assertEqual(res.status_code, 400)

    async def test_purge_all_and_heartbeat_no_resurrection(self):
        """Vérifie que purge-all supprime tous les enregistrements et qu'un heartbeat inconnu ne recrée pas l'appareil."""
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
                reg = await ac.post("/api/v1/devices/register", json={"imei": "352965710999888", "model": "Galaxy A34"})
                self.assertEqual(reg.status_code, 200)

                purge = await ac.delete("/api/v1/devices/purge-all", headers=headers)
                self.assertEqual(purge.status_code, 200)
                self.assertEqual(purge.json()["deleted"]["devices"], 1)
                self.assertEqual(purge.json()["deleted"]["drivers"], 1)

                hb = await ac.post("/api/v1/devices/heartbeat", json={"imei": "352965710999888"})
                self.assertEqual(hb.status_code, 404)

                devs = await ac.get("/api/v1/devices", headers=headers)
                self.assertEqual(devs.status_code, 200)
                self.assertEqual(devs.json(), [])
        finally:
            if prev_override is not None:
                app.dependency_overrides[get_db] = prev_override
            else:
                app.dependency_overrides.pop(get_db, None)
            await eng.dispose()

    async def test_direct_install_endpoints_and_qr(self):
        """Vérifie les endpoints d'installation directe /install, install-info et install-qr.png."""
        transport = ASGITransport(app=app)
        async with AsyncClient(transport=transport, base_url="https://locker-2nuk.onrender.com") as ac:
            info = await ac.get("/api/v1/provisioning/install-info")
            self.assertEqual(info.status_code, 200)
            body = info.json()
            self.assertEqual(body["mode"], "DIRECT_INSTALL_UNIVERSAL")
            self.assertIn("/install?server_url=", body["install_url"])
            self.assertTrue(body["deep_link_url"].startswith("locker://enroll?server="))

            qr = await ac.get("/api/v1/provisioning/install-qr.png")
            self.assertEqual(qr.status_code, 200)
            self.assertTrue(qr.headers["content-type"].startswith("image/png"))
            img = Image.open(io.BytesIO(qr.content))
            self.assertEqual(img.format, "PNG")

            head_qr = await ac.head("/api/v1/provisioning/install-qr.png")
            self.assertEqual(head_qr.status_code, 200)

            install_page = await ac.get("/install", params={"server_url": "https://custom.example.com"})
            self.assertEqual(install_page.status_code, 200)
            self.assertIn("/download/app-release.apk", install_page.text)
            self.assertIn("locker://enroll?server=", install_page.text)

    async def test_universal_device_collisions_lock_delete_reenroll_and_audit(self):
        """Vérifie l'enrôlement multi-appareils sans collision de série/téléphone, suppression, ré-enrôlement et audit."""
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
                # Deux appareils différents partageant un serial factice et les mêmes 8 derniers chiffres
                dev1 = await ac.post("/api/v1/devices/register", json={
                    "imei": "aa1112345678",
                    "android_id": "aa1112345678",
                    "serial_number": "0123456789ABCDEF",
                    "model": "Tecno Spark",
                    "network_operator": "MTN Benin",
                })
                self.assertEqual(dev1.status_code, 200)
                d1 = dev1.json()

                dev2 = await ac.post("/api/v1/devices/register", json={
                    "imei": "bb2212345678",
                    "android_id": "bb2212345678",
                    "serial_number": "0123456789ABCDEF",
                    "model": "Xiaomi Redmi",
                })
                self.assertEqual(dev2.status_code, 200)
                d2 = dev2.json()
                self.assertNotEqual(d1["id"], d2["id"])
                self.assertNotEqual(d1["driver_id"], d2["driver_id"])

                # Verrouillage et vérification heartbeat + format UTC Z
                blk = await ac.post(f"/api/v1/block/{d1['driver_id']}", json={"reason": "Test universel"}, headers=headers)
                self.assertEqual(blk.status_code, 200)
                hb = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": d1["imei"],
                    "device_token": d1["auth_token"],
                    "battery_level": 80,
                })
                self.assertEqual(hb.status_code, 200)
                self.assertTrue(hb.json()["is_locked"])
                self.assertTrue(hb.json()["lease_expires_at"].endswith("Z"))

                # Audit Lockybee (vérifie l'import timezone + comparaisons naive UTC)
                audit = await ac.get("/api/v1/lockybee/audit", headers=headers)
                self.assertEqual(audit.status_code, 200)
                self.assertEqual(audit.json()["metrics"]["total_devices"], 2)

                # Révocation exclusive admin des droits d'un appareil (401 sans clé, 200 avec clé admin)
                unauth_rev = await ac.post(f"/api/v1/devices/{d1['imei']}/revoke-rights")
                self.assertEqual(unauth_rev.status_code, 401)
                rev = await ac.post(f"/api/v1/devices/{d1['imei']}/revoke-rights", headers=headers)
                self.assertEqual(rev.status_code, 200)
                self.assertTrue(rev.json()["rights_revoked"])

                hb_after_rev = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": d1["imei"],
                    "device_token": d1["auth_token"],
                })
                self.assertEqual(hb_after_rev.status_code, 200)
                self.assertTrue(hb_after_rev.json()["rights_revoked"])
                self.assertFalse(hb_after_rev.json()["is_locked"])

                # 4b. Nouvelles actions distantes par appareil (commande & desinstallation admin)
                unauth_cmd = await ac.post(
                    f"/api/v1/devices/{d1['imei']}/command",
                    json={"action": "PING_GPS"},
                )
                self.assertEqual(unauth_cmd.status_code, 401)

                bad_cmd = await ac.post(
                    f"/api/v1/devices/{d1['imei']}/command",
                    json={"action": "INVALID_ACTION"},
                    headers=headers,
                )
                self.assertEqual(bad_cmd.status_code, 400)

                for action_payload in (
                    {"action": "PING_GPS"},
                    {"action": "RING_ALARM", "message": "Test alarme"},
                    {"action": "SHOW_MESSAGE", "title": "Info Admin", "message": "Merci de contacter le bureau"},
                    {"action": "SYNC_NOW"},
                ):
                    cmd_res = await ac.post(
                        f"/api/v1/devices/{d1['imei']}/command",
                        json=action_payload,
                        headers=headers,
                    )
                    self.assertEqual(cmd_res.status_code, 200)
                    cmd_json = cmd_res.json()
                    self.assertEqual(cmd_json["imei"], d1["imei"])
                    self.assertEqual(cmd_json["action"], action_payload["action"])
                    self.assertTrue(cmd_json["queued"])
                    self.assertIsNotNone(cmd_json["command_id"])
                    self.assertIn("push_sent", cmd_json)

                unauth_uninst = await ac.post(f"/api/v1/devices/{d1['imei']}/uninstall")
                self.assertEqual(unauth_uninst.status_code, 401)

                uninst_res = await ac.post(
                    f"/api/v1/devices/{d1['imei']}/uninstall",
                    headers=headers,
                )
                self.assertEqual(uninst_res.status_code, 200)
                self.assertTrue(uninst_res.json()["queued"])

                hb_after_uninst = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": d1["imei"],
                    "device_token": d1["auth_token"],
                    "app_version": "2.7.0",
                })
                self.assertEqual(hb_after_uninst.status_code, 200)
                hb_json = hb_after_uninst.json()
                self.assertTrue(hb_json["uninstall_requested"])
                self.assertTrue(hb_json["rights_revoked"])
                self.assertFalse(hb_json["is_locked"])
                self.assertEqual(hb_json["latest_app_version"], "2.7.0")
                pending_actions = [c["action"] for c in hb_json["pending_commands"]]
                self.assertEqual(
                    pending_actions,
                    ["PING_GPS", "RING_ALARM", "SHOW_MESSAGE", "SYNC_NOW", "UNINSTALL_APP"],
                )

                # Le second heartbeat ne doit plus renvoyer les commandes déjà délivrées
                hb_second = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": d1["imei"],
                    "device_token": d1["auth_token"],
                })
                self.assertEqual(hb_second.status_code, 200)
                self.assertEqual(hb_second.json()["pending_commands"], [])

                # Ré-enrôlement explicite (re_enroll=True) réinitialise rights_revoked & uninstall_requested
                re_enroll_res = await ac.post("/api/v1/devices/register", json={
                    "imei": d1["imei"],
                    "device_token": d1["auth_token"],
                    "app_version": "2.7.0",
                    "permissions_granted": True,
                    "re_enroll": True,
                })
                self.assertEqual(re_enroll_res.status_code, 200)
                self.assertFalse(re_enroll_res.json()["rights_revoked"])
                self.assertFalse(re_enroll_res.json()["uninstall_requested"])

                # Suppression conducteur 1 puis vérification anti-résurrection via heartbeat, puis ré-enrôlement explicite
                del_res = await ac.delete(f"/api/v1/drivers/{d1['driver_id']}", headers=headers)
                self.assertEqual(del_res.status_code, 200)

                hb_deleted = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": "aa1112345678",
                    "android_id": "aa1112345678",
                    "battery_level": 75,
                })
                self.assertEqual(hb_deleted.status_code, 404)

                re_reg = await ac.post("/api/v1/devices/register", json={
                    "imei": "aa1112345678",
                    "android_id": "aa1112345678",
                    "model": "Tecno Spark",
                })
                self.assertEqual(re_reg.status_code, 200)
                self.assertIsNotNone(re_reg.json()["driver_id"])
                self.assertNotEqual(re_reg.json()["driver_id"], d1["driver_id"])
        finally:
            if prev_override is not None:
                app.dependency_overrides[get_db] = prev_override
            else:
                app.dependency_overrides.pop(get_db, None)
            await eng.dispose()

    async def test_heartbeat_auto_recovery_after_db_reset_and_lockscreen_unlock(self):
        """Vérifie la récupération automatique après perte de base : service actif -> UP_TO_DATE, écran bloqué -> LOCKED puis déblocage."""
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
                # 1. Service actif en arrière-plan sur une base réinitialisée -> réapparaît UP_TO_DATE avec son token
                hb_active = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": "352965710111222",
                    "android_id": "androidid_active_01",
                    "device_token": "old_device_token_0123456789abcdef",
                    "app_version": "2.7.0",
                    "device_mode": "DEVICE_OWNER",
                    "battery_level": 88,
                })
                self.assertEqual(hb_active.status_code, 200)
                hb_active_json = hb_active.json()
                self.assertFalse(hb_active_json["is_locked"])
                self.assertEqual(hb_active_json["auth_token"], "old_device_token_0123456789abcdef")

                # 2. Écran de verrouillage (bouton "Vérifier le paiement" : sans battery_level/device_mode/app_version) -> réapparaît LOCKED
                hb_locked_tap1 = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": "352965710333444",
                    "android_id": "androidid_locked_02",
                    "device_token": "",
                })
                self.assertEqual(hb_locked_tap1.status_code, 200)
                self.assertTrue(hb_locked_tap1.json()["is_locked"])

                devs = await ac.get("/api/v1/devices", headers=headers)
                self.assertEqual(devs.status_code, 200)
                locked_dev = next(d for d in devs.json() if d["imei"] == "352965710333444")
                self.assertTrue(locked_dev["is_locked"])

                # 3. L'administrateur débloque le téléphone depuis le Dashboard
                unblk = await ac.post(
                    f"/api/v1/unblock/{locked_dev['driver_id']}",
                    json={"reason": "Déblocage post-récupération"},
                    headers=headers,
                )
                self.assertEqual(unblk.status_code, 200)

                # 4. 2e clic sur "Vérifier le paiement" -> renvoie is_locked=False (déverrouillage immédiat)
                hb_locked_tap2 = await ac.post("/api/v1/devices/heartbeat", json={
                    "imei": "352965710333444",
                    "android_id": "androidid_locked_02",
                    "device_token": "",
                })
                self.assertEqual(hb_locked_tap2.status_code, 200)
                self.assertFalse(hb_locked_tap2.json()["is_locked"])

                # 5. Purge-all bloque le heartbeat jusqu'à activation explicite de recovery-mode
                purge = await ac.delete("/api/v1/devices/purge-all", headers=headers)
                self.assertEqual(purge.status_code, 200)
                hb_purged = await ac.post("/api/v1/devices/heartbeat", json={"imei": "352965710999777", "battery_level": 50})
                self.assertEqual(hb_purged.status_code, 404)

                rec_mode = await ac.post("/api/v1/devices/recovery-mode", headers=headers)
                self.assertEqual(rec_mode.status_code, 200)
                hb_after_rec = await ac.post("/api/v1/devices/heartbeat", json={"imei": "352965710999777", "battery_level": 50})
                self.assertEqual(hb_after_rec.status_code, 200)
                self.assertFalse(hb_after_rec.json()["is_locked"])
        finally:
            if prev_override is not None:
                app.dependency_overrides[get_db] = prev_override
            else:
                app.dependency_overrides.pop(get_db, None)
            await eng.dispose()


if __name__ == "__main__":
    unittest.main()
