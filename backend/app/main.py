import html
import json
import logging
import os
import secrets
from contextlib import asynccontextmanager
from typing import Optional
from urllib.parse import urlparse
from fastapi import FastAPI, HTTPException, Request, WebSocket, WebSocketDisconnect, Query
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from fastapi.middleware.cors import CORSMiddleware
from sqlalchemy import select, text

from app.core.config import settings
from app.core.database import engine, Base, AsyncSessionLocal, is_sqlite
from app.models.device import Device
from app.models.device_command import DeviceCommand
from app.models.payment_schedule import PaymentScheduleRule
from app.models.system_flag import SystemState, DeletedDeviceTombstone
from app.api.v1.endpoints import drivers, devices, lock, webhooks, lockybee, rules, provisioning
from app.api.v1.endpoints.devices import resolve_target_device
from app.services.cloud_push_hub import CloudPushHub
from app.services.lock_service import LockService
from app.services.provisioning_qr import (
    build_deep_link_url,
    compute_apk_info,
    find_apk_path,
    normalize_server_base_url,
)

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("LockER")


import asyncio

@asynccontextmanager
async def lifespan(app: FastAPI):
    logger.info("Démarrage de LockER Cloud Platform (Mode Cloud Native - 100% Hors Firebase & Hors SQLite)...")
    try:
        async def _init_db():
            async with engine.begin() as conn:
                await conn.run_sync(Base.metadata.create_all)
                migrations = [
                    ("device_mode", "VARCHAR(40) DEFAULT 'STANDARD'"),
                    ("permissions_granted", "BOOLEAN DEFAULT FALSE"),
                    ("rights_revoked", "BOOLEAN DEFAULT FALSE"),
                    ("uninstall_requested", "BOOLEAN DEFAULT FALSE"),
                    ("sim_phone_number", "VARCHAR(50)"),
                    ("offline_counter", "INTEGER DEFAULT 0"),
                ]
                for col_name, col_def in migrations:
                    try:
                        if conn.dialect.name == "postgresql":
                            await conn.execute(text(f"ALTER TABLE devices ADD COLUMN IF NOT EXISTS {col_name} {col_def}"))
                        else:
                            await conn.execute(text(f"ALTER TABLE devices ADD COLUMN {col_name} {col_def}"))
                    except Exception:
                        pass
        await asyncio.wait_for(_init_db(), timeout=5.0)
        logger.info("Tables PostgreSQL Cloud initialisées avec succès.")
    except Exception as e:
        logger.warning(f"Initialisation BD non-bloquante ({e}).")
    yield
    logger.info("Arrêt de LockER Cloud Platform.")


app = FastAPI(
    title=settings.PROJECT_NAME,
    version="1.0.0",
    description="Plateforme Cloud MDM Unifiée LockER (Web Dashboard + API Rest + WebSocket direct sub-50ms)",
    lifespan=lifespan
)

# Configuration CORS stricte et conforme W3C
app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.cors_origins_list,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# Inclusion des routes API REST
app.include_router(drivers.router, prefix=settings.API_V1_STR)
app.include_router(devices.router, prefix=settings.API_V1_STR)
app.include_router(lock.router, prefix=settings.API_V1_STR)
app.include_router(webhooks.router, prefix=settings.API_V1_STR)
app.include_router(lockybee.router, prefix=settings.API_V1_STR)
app.include_router(rules.router, prefix=settings.API_V1_STR)
app.include_router(provisioning.router, prefix=settings.API_V1_STR)


# =========================================================================
# LIAISON CLOUD PUSH NATIVE : WebSocket Direct Sécurisé (100% Hors Firebase)
# =========================================================================
@app.websocket("/api/v1/devices/{imei}/ws")
async def device_websocket_endpoint(
    websocket: WebSocket,
    imei: str,
    token: Optional[str] = Query(None)
):
    """
    Canal de push Cloud direct et persistant avec les smartphones Android de la flotte.
    Vérifie cryptographiquement l'identité du terminal avant d'établir la socket.
    Permet de verrouiller ou déverrouiller instantanément en sub-50ms.
    """
    clean_imei = imei.strip()
    canonical_imei = clean_imei
    # Vérification d'authentification matérielle
    async with AsyncSessionLocal() as session:
        device = await resolve_target_device(session, clean_imei)
        if not device:
            await websocket.close(code=1008, reason="Terminal non enregistré")
            return

        if device.auth_token:
            if not token or (
                not secrets.compare_digest(token, device.auth_token) and
                not secrets.compare_digest(token, settings.ADMIN_SECRET_KEY)
            ):
                await websocket.close(code=1008, reason="Token matériel invalide")
                return
        canonical_imei = device.imei

    await websocket.accept()
    await CloudPushHub.register_socket(canonical_imei, websocket)
    try:
        # Diffuser immédiatement toutes les commandes en attente dès la reconnexion WebSocket
        async with AsyncSessionLocal() as session:
            pending_cmds = await LockService.consume_pending_commands(session, canonical_imei)
        for cmd in pending_cmds:
            await websocket.send_json(cmd)

        while True:
            # Timeout 35s (l'agent ping toutes les 20s) pour purger rapidement les sockets zombies
            data = await asyncio.wait_for(websocket.receive_text(), timeout=35.0)
            CloudPushHub.touch_socket(canonical_imei)
            try:
                msg = json.loads(data)
                if isinstance(msg, dict) and msg.get("type") == "cmd_ack" and msg.get("command_id") is not None:
                    CloudPushHub.ack_command(int(msg["command_id"]))
                    continue
            except Exception:
                pass
            await websocket.send_json({"status": "ack", "imei": canonical_imei})
    except (WebSocketDisconnect, asyncio.TimeoutError):
        await CloudPushHub.unregister_socket(canonical_imei, websocket)
    except Exception as e:
        logger.warning(f"Erreur WebSocket {canonical_imei}: {e}")
        await CloudPushHub.unregister_socket(canonical_imei, websocket)


# =========================================================================
# ROUTES UTILITAIRES CLOUD
# =========================================================================
@app.get("/api", tags=["API Root"])
async def api_root():
    return {
        "status": "online",
        "service": "LockER MDM Cloud Platform (Android - Bénin)",
        "version": "1.0.0",
        "docs_url": "/docs",
        "health_check": "/health",
        "apk_download_url": "/download/app-release.apk"
    }


@app.get("/health", tags=["Health"])
async def health_check():
    db_ok = False
    try:
        async with AsyncSessionLocal() as session:
            await asyncio.wait_for(session.execute(text("SELECT 1")), timeout=3.0)
        db_ok = True
    except Exception as exc:
        logger.warning(f"Healthcheck DB error: {exc}")

    return {
        "status": "healthy" if db_ok else "degraded",
        "service": settings.PROJECT_NAME,
        "region": "Bénin (XOF)",
        "cloud_mode": "NATIVE_CLOUD_PUSH_WEBSOCKET",
        "database": "POSTGRESQL_CLOUD" if not is_sqlite else "SQLITE_EPHEMERAL",
        "database_dialect": engine.dialect.name,
        "database_persistent": not is_sqlite,
        "database_connected": db_ok,
    }


@app.api_route("/download/app-release.apk", methods=["GET", "HEAD"], tags=["APK Download"])
async def download_apk():
    apk_path = find_apk_path()
    if apk_path:
        return FileResponse(apk_path, media_type="application/vnd.android.package-archive", filename="app-release.apk")
    raise HTTPException(status_code=404, detail="L'APK n'est pas encore compilé.")


def _resolve_public_base_url(request: Request, server_url: Optional[str] = None) -> str:
    if server_url and server_url.strip():
        clean = normalize_server_base_url(server_url)
        parsed = urlparse(clean)
        if parsed.scheme in {"http", "https"} and parsed.netloc:
            return clean
    forwarded_proto = request.headers.get("x-forwarded-proto")
    forwarded_host = request.headers.get("x-forwarded-host") or request.headers.get("host")
    if forwarded_host:
        scheme = forwarded_proto.split(",")[0].strip() if forwarded_proto else request.url.scheme
        return f"{scheme}://{forwarded_host}".rstrip("/")
    return normalize_server_base_url(str(request.base_url))


@app.get("/install", response_class=HTMLResponse, tags=["Mobile Enrollment"])
@app.get("/enroll", response_class=HTMLResponse, tags=["Mobile Enrollment"])
async def mobile_install_page(request: Request, server_url: Optional[str] = Query(None)):
    """
    Page d'installation et de connexion rapide optimisée pour mobile.
    Permet d'ajouter LockER sur n'importe quel smartphone ou tablette Android déjà configuré.
    """
    resolved_url = _resolve_public_base_url(request, server_url)
    apk_path = find_apk_path()
    size_label = "APK Android"
    if apk_path:
        info = compute_apk_info(apk_path)
        size_mb = info["size_bytes"] / (1024 * 1024)
        size_label = f"{size_mb:.1f} Mo"

    apk_url = f"{resolved_url}/download/app-release.apk"
    deep_link = build_deep_link_url(resolved_url, settings.SUPPORT_PHONE_NUMBER)

    safe_server = html.escape(resolved_url, quote=True)
    safe_apk = html.escape(apk_url, quote=True)
    safe_deep_link = html.escape(deep_link, quote=True)
    safe_size = html.escape(size_label, quote=True)

    page = f"""<!doctype html>
<html lang="fr">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>Installer LockER Agent</title>
  <style>
    body {{ margin:0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; background:#070D1E; color:#F8FAFC; padding:20px; }}
    .card {{ max-width:440px; margin:16px auto; background:#0B152B; border:1px solid #1E3A5F; border-radius:24px; padding:24px; box-shadow:0 20px 50px rgba(0,0,0,.45); }}
    .badge {{ display:inline-block; padding:6px 12px; border-radius:999px; background:rgba(16,185,129,.15); border:1px solid rgba(16,185,129,.35); color:#34D399; font-size:11px; font-weight:700; letter-spacing:.06em; text-transform:uppercase; }}
    h1 {{ font-size:22px; margin:14px 0 6px; }}
    p {{ font-size:13px; color:#94A3B8; line-height:1.5; margin:0 0 18px; }}
    .btn {{ display:block; width:100%; box-sizing:border-box; text-align:center; padding:15px 18px; border-radius:14px; font-weight:800; font-size:14px; text-decoration:none; margin-bottom:12px; border:none; cursor:pointer; }}
    .btn-primary {{ background:linear-gradient(90deg,#10B981,#0D9488); color:#FFFFFF; }}
    .btn-secondary {{ background:#16284F; color:#34D399; border:1px solid #2A457A; }}
    .btn-copy {{ background:#0F172A; color:#E2E8F0; border:1px solid #334155; font-size:12px; padding:11px; }}
    .steps {{ background:#070D1E; border:1px solid #1E2E56; border-radius:16px; padding:14px 16px; margin-top:16px; font-size:12px; color:#CBD5E1; line-height:1.6; }}
    .steps b {{ color:#34D399; }}
    .url-box {{ background:#070D1E; border:1px solid #1E2E56; border-radius:12px; padding:10px 12px; font-family:monospace; font-size:11px; color:#38BDF8; word-break:break-all; margin:10px 0; }}
  </style>
</head>
<body>
  <div class="card">
    <span class="badge">LockER MDM v{html.escape(settings.LATEST_ANDROID_VERSION)} • Installation Universelle</span>
    <h1>Installer ou mettre à jour LockER</h1>
    <p>Compatible Android 8 à 16 (Samsung, Tecno, Infinix, Xiaomi, Oppo, Pixel…) sans réinitialisation. Si une version précédente (ex: v2.3.0) est déjà installée, installez simplement cet APK par-dessus pour la mettre à jour.</p>

    <a class="btn btn-primary" href="{safe_apk}">📥 1. Télécharger LockER Agent ({safe_size})</a>
    <a class="btn btn-secondary" href="{safe_deep_link}">⚡ 2. Connecter l'application au serveur</a>

    <div class="url-box" id="srv">{safe_server}</div>
    <button class="btn btn-copy" type="button" onclick="copyUrl()">📋 Copier l'URL du serveur</button>

    <div class="steps">
      <div><b>Étape 1 :</b> Téléchargez et ouvrez le fichier <code>app-release.apk</code> (autorisez « Sources inconnues » si Android le demande).</div>
      <div><b>Étape 2 :</b> Revenez ici et appuyez sur <b>Connecter l'application au serveur</b> (ou ouvrez <b>LockER Agent</b>).</div>
      <div><b>Étape 3 :</b> Activez <b>Admin Appareil</b>, <b>Superposition d'écran</b> et la <b>Localisation</b> dans l'app pour finaliser l'enrôlement.</div>
    </div>
  </div>
  <script>
    function copyUrl() {{
      var text = document.getElementById('srv').innerText;
      if (navigator.clipboard) {{
        navigator.clipboard.writeText(text).then(function() {{ alert('URL copiée : ' + text); }});
      }}
    }}
  </script>
</body>
</html>"""
    return HTMLResponse(content=page)


# =========================================================================
# HÉBERGEMENT CLOUD UNIFIÉ DU FRONTEND REACT SPA (100% Hors Firebase)
# =========================================================================
possible_dist_dirs = [
    os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "static", "dist")),
    os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "frontend", "dist")),
]
dist_dir: Optional[str] = None
for candidate in possible_dist_dirs:
    if os.path.exists(candidate) and os.path.exists(os.path.join(candidate, "index.html")):
        dist_dir = candidate
        break

if dist_dir:
    logger.info(f"Frontend SPA LockER monté avec succès depuis {dist_dir}")
    assets_dir = os.path.join(dist_dir, "assets")
    if os.path.exists(assets_dir):
        app.mount("/assets", StaticFiles(directory=assets_dir), name="assets")

    @app.get("/{full_path:path}", tags=["Frontend Cloud Dashboard"])
    async def serve_frontend_spa(full_path: str):
        if full_path.startswith("api") or full_path in ["docs", "openapi.json", "health", "download/app-release.apk"]:
            raise HTTPException(status_code=404, detail="Not Found")

        file_path = os.path.abspath(os.path.join(dist_dir, full_path))
        # Protection stricte contre Path Traversal
        if not file_path.startswith(dist_dir):
            raise HTTPException(status_code=403, detail="Forbidden")

        if full_path and os.path.isfile(file_path):
            return FileResponse(file_path)

        index_path = os.path.join(dist_dir, "index.html")
        if os.path.exists(index_path):
            return FileResponse(index_path)

        raise HTTPException(status_code=404, detail="Dashboard Web index.html introuvable.")
else:
    logger.warning("Dossier frontend/dist introuvable. Exécutez 'npm run build' dans frontend.")
    @app.get("/")
    async def fallback_root():
        return {
            "status": "online",
            "message": "Backend Cloud LockER opérationnel. Compilez le frontend avec 'npm run build' pour afficher le Dashboard."
        }
