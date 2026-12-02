import hashlib
import hmac
import re
from typing import Dict, Optional, Tuple
from urllib.parse import quote

# Actions codées sur 9 chiffres (RFC 4226 HOTP sur HMAC-SHA256)
OFFLINE_CODE_ACTION_HOURS: Dict[str, int] = {
    "UNLOCK_24H": 24,
    "UNLOCK_72H": 72,
    "UNLOCK_7D": 24 * 7,
    "UNLOCK_30D": 24 * 30,
    "LOCK_NOW": 0,
}

SMS_ALLOWED_ACTIONS = {"LOCK", "UNLOCK", "LEASE", "PING", "ALARM", "REVOKE"}
SMS_COMMAND_RE = re.compile(
    r"LOCKER#([A-Z0-9_]+)#(\d+)#([A-Za-z0-9_-]+)#([0-9A-Fa-f]{8,16})"
)


def compute_offline_code_raw(
    auth_token: str,
    imei: str,
    action_key: str,
    counter: int,
) -> str:
    """
    Calcule un code numérique déterministe à 9 chiffres (RFC 4226 sur HMAC-SHA256)
    lié de façon unique au terminal (auth_token + imei), à l'action et au compteur.
    """
    if not auth_token or not imei:
        raise ValueError("auth_token et imei requis pour générer un code hors-ligne.")
    if action_key not in OFFLINE_CODE_ACTION_HOURS:
        raise ValueError(f"Action code hors-ligne non supportée : {action_key}")
    if counter <= 0:
        raise ValueError("Le compteur hors-ligne doit être strictement positif.")

    msg = f"CODE|{imei.strip()}|{action_key}|{counter}".encode("utf-8")
    digest = hmac.new(auth_token.strip().encode("utf-8"), msg, hashlib.sha256).digest()
    offset = digest[-1] & 0x0F
    bin_code = (
        ((digest[offset] & 0x7F) << 24)
        | ((digest[offset + 1] & 0xFF) << 16)
        | ((digest[offset + 2] & 0xFF) << 8)
        | (digest[offset + 3] & 0xFF)
    )
    code_int = bin_code % 1_000_000_000
    return f"{code_int:09d}"


def format_offline_code(raw_9_digits: str) -> str:
    clean = re.sub(r"[^0-9]", "", raw_9_digits)
    if len(clean) != 9:
        return raw_9_digits
    return f"{clean[0:3]}-{clean[3:6]}-{clean[6:9]}"


def verify_offline_code(
    auth_token: str,
    imei: str,
    raw_code: str,
    last_consumed_counter: int = 0,
    lookahead: int = 200,
) -> Optional[Tuple[str, int, int]]:
    """
    Vérifie un code hors-ligne à 9 chiffres dans la fenêtre [last+1 .. last+lookahead].
    Retourne (action_key, counter_utilise, lease_hours) ou None si invalide.
    """
    clean = re.sub(r"[^0-9]", "", raw_code or "")
    if len(clean) != 9 or not auth_token or not imei:
        return None

    start = max(1, int(last_consumed_counter) + 1)
    end = start + max(1, int(lookahead))
    for counter in range(start, end):
        for action_key, hours in OFFLINE_CODE_ACTION_HOURS.items():
            expected = compute_offline_code_raw(auth_token, imei, action_key, counter)
            if hmac.compare_digest(clean, expected):
                return action_key, counter, hours
    return None


def _compute_sms_signature(
    auth_token: str,
    imei: str,
    action: str,
    counter: int,
    arg: str,
) -> str:
    msg = f"{imei.strip()}|{action.strip().upper()}|{counter}|{arg}".encode("utf-8")
    digest = hmac.new(auth_token.strip().encode("utf-8"), msg, hashlib.sha256).hexdigest()
    return digest[:10].upper()


def build_signed_sms(
    auth_token: str,
    imei: str,
    action: str,
    counter: int,
    arg: str = "0",
) -> str:
    """
    Génère une commande SMS compacte et signée par HMAC-SHA256 :
    LOCKER#<ACTION>#<COUNTER>#<ARG>#<SIG10>
    """
    clean_action = (action or "").strip().upper()
    if clean_action not in SMS_ALLOWED_ACTIONS:
        raise ValueError(f"Action SMS non supportée : {action}")
    if counter <= 0:
        raise ValueError("Le compteur SMS doit être strictement positif.")
    clean_arg = re.sub(r"[^A-Za-z0-9_-]", "", str(arg or "0")) or "0"
    sig = _compute_sms_signature(auth_token, imei, clean_action, counter, clean_arg)
    return f"LOCKER#{clean_action}#{counter}#{clean_arg}#{sig}"


def verify_signed_sms(
    auth_token: str,
    imei: str,
    sms_text: str,
    last_sms_counter: int = 0,
) -> Optional[Tuple[str, int, str]]:
    """
    Vérifie l'authenticité HMAC et l'anti-rejeu d'un SMS LockER.
    Retourne (action, counter, arg) ou None si invalide / rejoué.
    """
    if not auth_token or not imei or not sms_text:
        return None
    match = SMS_COMMAND_RE.search(sms_text.strip())
    if not match:
        return None
    action, counter_str, arg, sig = match.groups()
    action = action.upper()
    if action not in SMS_ALLOWED_ACTIONS:
        return None
    counter = int(counter_str)
    if counter <= int(last_sms_counter):
        return None
    expected = _compute_sms_signature(auth_token, imei, action, counter, arg)
    if not hmac.compare_digest(sig.upper(), expected):
        return None
    return action, counter, arg


def build_sms_uri(phone_number: Optional[str], sms_body: str) -> str:
    clean_phone = re.sub(r"[^\d+]", "", phone_number or "")
    encoded_body = quote(sms_body, safe="")
    if clean_phone:
        return f"sms:{clean_phone}?body={encoded_body}"
    return f"sms:?body={encoded_body}"
