from datetime import datetime, timezone
from sqlalchemy import Column, DateTime, String
from app.core.database import Base


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


class SystemState(Base):
    """État persistant léger (ex: garde après purge-all explicite)."""
    __tablename__ = "system_states"

    key = Column(String(100), primary_key=True)
    value = Column(String(255), nullable=False)
    updated_at = Column(DateTime, default=_utcnow, onupdate=_utcnow)


class DeletedDeviceTombstone(Base):
    """Mémorise les terminaux supprimés manuellement par l'admin afin d'éviter leur résurrection."""
    __tablename__ = "deleted_device_tombstones"

    identifier = Column(String(100), primary_key=True)
    deleted_at = Column(DateTime, default=_utcnow)
