# Script d'enrôlement universel via ADB pour tout smartphone ou tablette Android
# Compatibilité : Android 8.0 à 16 (Samsung, Tecno, Infinix, Xiaomi, Oppo, Pixel, etc.)
param(
    [string]$ServerUrl = "https://locker-2nuk.onrender.com"
)

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "     LockER - Enrôlement Universel ADB (Tout Android)     " -ForegroundColor Cyan
Write-Host "==========================================================" -ForegroundColor Cyan

$adbCmd = Get-Command adb -ErrorAction SilentlyContinue
$adbExe = if ($adbCmd) { $adbCmd.Source } elseif (Test-Path "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe") { "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" } else { $null }

if (-not $adbExe) {
    Write-Host "[ERREUR] ADB introuvable dans le PATH ni dans %LOCALAPPDATA%\Android\Sdk\platform-tools." -ForegroundColor Red
    Exit 1
}

$devices = & $adbExe devices | Select-String "device$"
if (-not $devices) {
    Write-Host "[ERREUR] Aucun appareil Android détecté via ADB." -ForegroundColor Red
    Write-Host "Activez le débogage USB sur le téléphone, branchez le câble et acceptez la clé RSA." -ForegroundColor Yellow
    Exit 1
}

Write-Host "[OK] Appareil Android détecté." -ForegroundColor Green

# 1. Installation de l'APK Agent
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$possiblePaths = @(
    (Join-Path $scriptDir "..\backend\static\app-release.apk"),
    (Join-Path $scriptDir "..\android\app\build\outputs\apk\release\app-release.apk"),
    (Join-Path $scriptDir "..\android\app\build\outputs\apk\debug\app-debug.apk"),
    (Join-Path $scriptDir "app-release.apk"),
    (Join-Path $scriptDir "app-debug.apk")
)
$apkPath = $null
foreach ($path in $possiblePaths) {
    if (Test-Path $path) {
        $apkPath = (Resolve-Path $path).Path
        break
    }
}

if ($apkPath) {
    Write-Host "[1/4] Installation de l'APK LockER ($apkPath)..." -ForegroundColor Yellow
    & $adbExe install -r -t $apkPath
} else {
    Write-Host "[INFO] APK non trouvé localement. Assurez-vous que com.locker.agent est déjà installé." -ForegroundColor Yellow
}

# 2. Tentative d'attribution Device Owner (réussit si aucun compte Google/OEM n'est configuré)
Write-Host "[2/4] Tentative d'activation du mode Device Owner..." -ForegroundColor Yellow
$dpmOutput = & $adbExe shell dpm set-device-owner com.locker.agent/.receiver.LockerDeviceAdminReceiver 2>&1

if ($dpmOutput -match "Success") {
    Write-Host "[SUCCÈS] LockER est activé en mode Device Owner complet !" -ForegroundColor Green
} else {
    Write-Host "[INFO] Mode Device Owner non activé ($dpmOutput)." -ForegroundColor Yellow
    Write-Host "       Bascule automatique en mode Standard + Admin + Superposition (sans réinitialisation)." -ForegroundColor Cyan
}

# 3. Octroi automatique de toutes les permissions critiques + Overlay + Batterie
Write-Host "[3/4] Configuration automatique des permissions et de la superposition..." -ForegroundColor Yellow
$perms = @(
    "android.permission.CALL_PHONE",
    "android.permission.READ_PHONE_STATE",
    "android.permission.READ_PHONE_NUMBERS",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_BACKGROUND_LOCATION",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.RECEIVE_SMS"
)
foreach ($perm in $perms) {
    & $adbExe shell pm grant com.locker.agent $perm 2>$null
}
& $adbExe shell appops set com.locker.agent SYSTEM_ALERT_WINDOW allow 2>$null
& $adbExe shell dumpsys deviceidle whitelist +com.locker.agent 2>$null

# 4. Configuration du serveur Cloud via deep-link et lancement de l'application
Write-Host "[4/4] Connexion de l'appareil au serveur : $ServerUrl" -ForegroundColor Yellow
$encodedServer = [System.Uri]::EscapeDataString($ServerUrl.TrimEnd('/'))
& $adbExe shell am start -a android.intent.action.VIEW -d "locker://enroll?server=$encodedServer" com.locker.agent

Write-Host "==========================================================" -ForegroundColor Green
Write-Host "   Enrôlement terminé ! Vérifiez l'appareil dans LockER.   " -ForegroundColor Green
Write-Host "==========================================================" -ForegroundColor Green
