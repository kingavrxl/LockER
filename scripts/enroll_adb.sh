#!/usr/bin/env bash
# Script d'enrôlement universel via ADB pour tout smartphone ou tablette Android
set -e

SERVER_URL="${1:-https://locker-2nuk.onrender.com}"

echo "=== LockER : Enrôlement Universel ADB ($SERVER_URL) ==="

if ! command -v adb &> /dev/null; then
    echo "[ERREUR] ADB n'est pas installé ou n'est pas dans le PATH."
    exit 1
fi

DEVICE_COUNT=$(adb devices | grep -w "device" | wc -l)
if [ "$DEVICE_COUNT" -eq 0 ]; then
    echo "[ERREUR] Aucun appareil connecté en mode débogage USB."
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK_PATH=""
for cand in \
    "$SCRIPT_DIR/../backend/static/app-release.apk" \
    "$SCRIPT_DIR/../android/app/build/outputs/apk/release/app-release.apk" \
    "$SCRIPT_DIR/../android/app/build/outputs/apk/debug/app-debug.apk"
do
    if [ -f "$cand" ]; then
        APK_PATH="$cand"
        break
    fi
done

if [ -n "$APK_PATH" ]; then
    echo "[1/4] Installation de l'APK ($APK_PATH)..."
    adb install -r -t "$APK_PATH"
fi

echo "[2/4] Tentative d'activation Device Owner..."
if ! adb shell dpm set-device-owner com.locker.agent/.receiver.LockerDeviceAdminReceiver 2>/dev/null; then
    echo "[INFO] Comptes existants détectés : bascule automatique en mode Standard + Superposition."
fi

echo "[3/4] Attribution des permissions & exemption batterie..."
for perm in \
    android.permission.CALL_PHONE \
    android.permission.READ_PHONE_STATE \
    android.permission.READ_PHONE_NUMBERS \
    android.permission.ACCESS_FINE_LOCATION \
    android.permission.ACCESS_COARSE_LOCATION \
    android.permission.ACCESS_BACKGROUND_LOCATION \
    android.permission.POST_NOTIFICATIONS \
    android.permission.RECEIVE_SMS
do
    adb shell pm grant com.locker.agent "$perm" 2>/dev/null || true
done
adb shell appops set com.locker.agent SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
adb shell dumpsys deviceidle whitelist +com.locker.agent 2>/dev/null || true

echo "[4/4] Configuration du serveur et démarrage de l'agent..."
adb shell am start -a android.intent.action.VIEW -d "locker://enroll?server=${SERVER_URL%/}" com.locker.agent

echo "=== Enrôlement terminé avec succès ! ==="
