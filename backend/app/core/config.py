import logging
import os
import secrets
from typing import List, Optional
from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    PROJECT_NAME: str = "LockER - Device Lock & Fleet Management"
    API_V1_STR: str = "/api/v1"
    ENVIRONMENT: str = "production"

    # Base de données PostgreSQL Cloud Obligatoire (100% hors SQLite local)
    DATABASE_URL: str = "postgresql+asyncpg://locker_user:locker_pass@localhost:5432/locker_db"

    # Sécurité & Support
    SUPPORT_PHONE_NUMBER: str = "+2290191521518"  # Support Flotte Bénin (+229 01 91 52 15 18)
    ADMIN_SECRET_KEY: str = "locker_admin_prod_secret_2026_xof"
    DEVICE_ENROLLMENT_SECRET: str = "locker_device_enrollment_key_xof"

    # CORS — origines autorisées (séparées par des virgules dans .env)
    CORS_ORIGINS: str = "https://locker-2nuk.onrender.com,http://localhost:3000,http://localhost:5173"

    # Passerelles de paiement (lire depuis .env)
    STRIPE_SECRET_KEY: Optional[str] = None
    STRIPE_WEBHOOK_SECRET: Optional[str] = None
    FEDAPAY_SECRET_KEY: Optional[str] = None
    KKIAPAY_PRIVATE_KEY: Optional[str] = None

    # Passerelle SMS optionnelle pour envoi automatique hors-ligne (HTTP webhook POST)
    SMS_GATEWAY_WEBHOOK_URL: Optional[str] = None
    SMS_GATEWAY_AUTH_TOKEN: Optional[str] = None

    # Règles métier (Bénin / Journalier)
    DAILY_PAYMENT_AMOUNT_XOF: int = 5000  # 5 000 FCFA / jour
    OVERDUE_DAYS_BEFORE_LOCK: int = 3
    OFFLINE_GRACE_PERIOD_HOURS: int = 72  # 3 jours hors-ligne maximum
    LATEST_ANDROID_VERSION: str = "2.7.0"

    @property
    def cors_origins_list(self) -> List[str]:
        return [o.strip() for o in self.CORS_ORIGINS.split(",") if o.strip()]

    class Config:
        env_file = ".env"
        case_sensitive = True


settings = Settings()

if settings.ENVIRONMENT == "production" and settings.DATABASE_URL.startswith("sqlite"):
    logging.getLogger("LockER.Config").warning(
        "DATABASE_URL pointe vers SQLite en production (%s). "
        "Pensez à configurer PostgreSQL Cloud (postgresql+asyncpg://...) pour la persistance multi-redémarrage.",
        settings.DATABASE_URL,
    )
