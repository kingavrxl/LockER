from datetime import datetime, timezone
from sqlalchemy import Column, Integer, String, DateTime, Text, Index
from app.core.database import Base


def _utcnow():
    return datetime.now(timezone.utc).replace(tzinfo=None)


class DeviceCommand(Base):
    __tablename__ = "device_commands"

    id = Column(Integer, primary_key=True, index=True)
    device_imei = Column(String(50), index=True, nullable=False)
    action = Column(String(50), nullable=False)
    title = Column(String(200), nullable=True)
    message = Column(Text, nullable=True)
    payload_json = Column(Text, nullable=True)
    status = Column(String(20), default="PENDING", index=True, nullable=False)
    created_at = Column(DateTime, default=_utcnow)
    delivered_at = Column(DateTime, nullable=True)

    __table_args__ = (
        Index("ix_device_commands_imei_status", "device_imei", "status"),
    )
