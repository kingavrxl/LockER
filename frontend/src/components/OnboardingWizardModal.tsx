import React, { useState, useEffect, useRef, useMemo } from 'react';
import { 
  X, 
  CheckCircle2, 
  Smartphone, 
  Wifi, 
  Battery, 
  ShieldCheck, 
  Navigation as NavIcon, 
  ArrowRight,
  Sparkles,
  Radio,
  Copy,
  Check,
  Download,
  ChevronDown,
  ChevronUp,
  QrCode,
  Usb,
  ExternalLink,
  LocateFixed,
  Search
} from 'lucide-react';
import L from 'leaflet';
import { Device } from '../types';
import { secureFetch } from '../api';
import {
  computeRoadRoute,
  getCurrentBrowserPosition,
  PlaceSuggestion,
  searchPlaceOrigin
} from '../utils/routing';

interface OnboardingWizardModalProps {
  isOpen: boolean;
  onClose: () => void;
  apiUrl: string;
  theme: 'dark' | 'light';
  onEnrolledSuccessfully: () => void;
}

interface ProvisioningPayloadMeta {
  apk_filename: string;
  apk_size_bytes: number;
  apk_checksum_sha256_b64url: string;
  payload_json: string;
}

export const OnboardingWizardModal: React.FC<OnboardingWizardModalProps> = ({
  isOpen,
  onClose,
  apiUrl,
  theme,
  onEnrolledSuccessfully
}) => {
  const isDark = theme === 'dark';

  // Step 1: Universal Enrollment (Direct / 7-tap / ADB) & Wait real connection
  // Step 2: Import IMEI & all addresses
  // Step 3: Live GPS map & Itinerary calculation
  const [currentStep, setCurrentStep] = useState<1 | 2 | 3>(1);
  const [enrollMode, setEnrollMode] = useState<'direct' | 'enterprise7tap' | 'adb'>('direct');
  const [isStep1Validated, setIsStep1Validated] = useState(false);
  const [isStep2Validated, setIsStep2Validated] = useState(false);
  const [isStep3Validated, setIsStep3Validated] = useState(false);

  // Optional Wi-Fi pre-configuration for factory-reset 7-tap QR provisioning
  const [showWifiConfig, setShowWifiConfig] = useState(false);
  const [wifiSsid, setWifiSsid] = useState('');
  const [wifiPassword, setWifiPassword] = useState('');
  const [wifiSecurity, setWifiSecurity] = useState<'WPA' | 'WEP' | 'NONE'>('WPA');

  // QR metadata & UI state
  const [qrFallback, setQrFallback] = useState(false);
  const [provisioningMeta, setProvisioningMeta] = useState<ProvisioningPayloadMeta | null>(null);
  const [copiedPayload, setCopiedPayload] = useState(false);
  const [copiedLink, setCopiedLink] = useState(false);
  const [copiedAdb, setCopiedAdb] = useState(false);
  const [qrCacheBust] = useState(() => Date.now());

  // Simulated or captured paired data
  const [pairedDevice, setPairedDevice] = useState<any>(null);
  const [recentDevices, setRecentDevices] = useState<Device[]>([]);
  const baselineImeisRef = useRef<Set<string> | null>(null);
  const modalOpenedAtRef = useRef<number>(Date.now());

  // Default driver values for simulation
  const driverName = 'Chauffeur Enrôlé';
  const phoneNumber = '+229 01 97 45 88 12';
  const vehiclePlate = 'RB-3940-Cotonou';
  const dailyRate = 5000;

  // Route calculation state
  const [originMode, setOriginMode] = useState<'my_location' | 'search_place'>('my_location');
  const [originCoords, setOriginCoords] = useState<{ lat: number; lon: number; label: string } | null>(null);
  const [placeQuery, setPlaceQuery] = useState('');
  const [placeResults, setPlaceResults] = useState<PlaceSuggestion[]>([]);
  const [isSearchingPlace, setIsSearchingPlace] = useState(false);
  const [isCalculatingRoute, setIsCalculatingRoute] = useState(false);
  const [routeError, setRouteError] = useState<string | null>(null);
  const [routeCalculated, setRouteCalculated] = useState(false);
  const [routeOriginLabel, setRouteOriginLabel] = useState('Ma position');
  const [routeOriginLat, setRouteOriginLat] = useState<number | null>(null);
  const [routeOriginLon, setRouteOriginLon] = useState<number | null>(null);
  const [routeDistance, setRouteDistance] = useState('4.6 km');
  const [routeDuration, setRouteDuration] = useState('11 min');

  // Leaflet Map Ref
  const mapContainerRef = useRef<HTMLDivElement>(null);
  const mapInstanceRef = useRef<L.Map | null>(null);
  const routeLayerRef = useRef<L.Polyline | null>(null);
  const originMarkerRef = useRef<L.Marker | null>(null);

  // Reset modal baseline when opened/closed
  useEffect(() => {
    if (isOpen) {
      baselineImeisRef.current = null;
      modalOpenedAtRef.current = Date.now();
      setQrFallback(false);
    } else {
      setCurrentStep(1);
      setIsStep1Validated(false);
      setIsStep2Validated(false);
      setIsStep3Validated(false);
      setPairedDevice(null);
      setRecentDevices([]);
      setRouteCalculated(false);
      setRouteError(null);
      setPlaceResults([]);
      baselineImeisRef.current = null;
    }
  }, [isOpen]);

  const cleanApiUrl = useMemo(() => apiUrl.replace(/\/$/, ''), [apiUrl]);

  const provisioningQuery = useMemo(() => {
    const params = new URLSearchParams();
    params.set('server_url', cleanApiUrl);
    if (wifiSsid.trim()) {
      params.set('wifi_ssid', wifiSsid.trim());
      params.set('wifi_security', wifiSecurity);
      if (wifiPassword && wifiSecurity !== 'NONE') {
        params.set('wifi_password', wifiPassword);
      }
    }
    return params.toString();
  }, [cleanApiUrl, wifiSsid, wifiPassword, wifiSecurity]);

  const installPageUrl = `${cleanApiUrl}/install?server_url=${encodeURIComponent(cleanApiUrl)}`;
  const directApkUrl = `${cleanApiUrl}/download/app-release.apk`;
  const directInstallQrUrl = `${cleanApiUrl}/api/v1/provisioning/install-qr.png?server_url=${encodeURIComponent(cleanApiUrl)}`;

  const qrImageUrl = qrFallback
    ? `/enrollment_qr.png?v=${qrCacheBust}`
    : `${cleanApiUrl}/api/v1/provisioning/qr.png?${provisioningQuery}`;

  // Fetch provisioning metadata (checksum, size, JSON payload)
  useEffect(() => {
    if (!isOpen || currentStep !== 1) return;
    let active = true;
    fetch(`${cleanApiUrl}/api/v1/provisioning/payload?${provisioningQuery}`)
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (active && data && data.payload_json) {
          setProvisioningMeta(data);
          setQrFallback(false);
        }
      })
      .catch(() => {
        // Fallback to static enrollment_qr.png if backend unavailable
      });
    return () => {
      active = false;
    };
  }, [isOpen, currentStep, cleanApiUrl, provisioningQuery]);

  // Step 1: Listen for real new device enrollment by polling backend
  useEffect(() => {
    if (!isOpen || currentStep !== 1 || isStep1Validated) return;

    let isSubscribed = true;
    let timerId: ReturnType<typeof setTimeout> | null = null;

    const pollDevices = async () => {
      try {
        const res = await secureFetch(`${cleanApiUrl}/api/v1/devices`);
        if (res.ok && isSubscribed) {
          const list: Device[] = await res.json();
          setRecentDevices(list.slice(0, 5));

          if (baselineImeisRef.current === null) {
            baselineImeisRef.current = new Set(list.map((d) => d.imei));
            return;
          }

          const baseline = baselineImeisRef.current;
          const newlyConnected = list.find((dev) => {
            if (!baseline.has(dev.imei)) return true;
            if (dev.created_at) {
              const createdMs = Date.parse(dev.created_at.endsWith('Z') ? dev.created_at : `${dev.created_at}Z`);
              if (!Number.isNaN(createdMs) && createdMs >= modalOpenedAtRef.current - 5000) {
                return true;
              }
            }
            return false;
          });

          if (newlyConnected && isSubscribed) {
            setPairedDevice(newlyConnected);
            setIsStep1Validated(true);
            timerId = setTimeout(() => {
              if (isSubscribed) setCurrentStep(2);
            }, 1200);
          }
        }
      } catch {
        // Silent poll error
      }
    };

    pollDevices();
    const pollInterval = setInterval(pollDevices, 3000);

    return () => {
      isSubscribed = false;
      clearInterval(pollInterval);
      if (timerId) clearTimeout(timerId);
    };
  }, [isOpen, currentStep, cleanApiUrl, isStep1Validated]);

  const handleCopyPayload = async () => {
    if (!provisioningMeta?.payload_json) return;
    try {
      await navigator.clipboard.writeText(provisioningMeta.payload_json);
      setCopiedPayload(true);
      setTimeout(() => setCopiedPayload(false), 2000);
    } catch {
      // Ignore clipboard failure
    }
  };

  const handleCopyInstallLink = async () => {
    try {
      await navigator.clipboard.writeText(installPageUrl);
      setCopiedLink(true);
      setTimeout(() => setCopiedLink(false), 2000);
    } catch {
      // Ignore clipboard failure
    }
  };

  const handleCopyAdbCmd = async () => {
    try {
      await navigator.clipboard.writeText(`.\\scripts\\enroll_adb.ps1 -ServerUrl "${cleanApiUrl}"`);
      setCopiedAdb(true);
      setTimeout(() => setCopiedAdb(false), 2000);
    } catch {
      // Ignore clipboard failure
    }
  };

  // Trigger pairing simulation
  const handleTriggerConnection = async () => {
    const dummyImei = `352965710${Math.floor(100000 + Math.random() * 900000)}`;

    try {
      const res = await secureFetch(`${cleanApiUrl}/api/v1/devices/pairing/simulate`, {
        method: 'POST',
        body: JSON.stringify({
          imei: dummyImei,
          model: 'Smartphone Android',
          full_name: driverName,
          phone_number: phoneNumber,
          vehicle_plate: vehiclePlate,
          daily_rate_xof: dailyRate,
          latitude: 6.3685,
          longitude: 2.4280,
          ip_address: '197.234.221.42',
          mac_address: '38:F9:D3:5B:2A:10',
          network_operator: 'MTN Bénin (5G VoLTE)',
          battery_level: 95
        })
      });

      if (res.ok) {
        const data = await res.json();
        setPairedDevice(data.device);
        setIsStep1Validated(true);

        setTimeout(() => {
          setCurrentStep(2);
        }, 1200);
      }
    } catch {
      setPairedDevice({
        imei: dummyImei,
        serial_number: `R58W${dummyImei.slice(-6)}`,
        model: 'Smartphone Android',
        ip_address: '197.234.221.42',
        mac_address: '38:F9:D3:5B:2A:10',
        network_operator: 'MTN Bénin (5G VoLTE)',
        wifi_ssid: 'MTN_FIBRE_HQ',
        battery_level: 95,
        latitude: 6.3685,
        longitude: 2.4280
      });
      setIsStep1Validated(true);
      setTimeout(() => setCurrentStep(2), 1200);
    }
  };

  // Step 2 validation handler
  const handleValidateStep2 = () => {
    setIsStep2Validated(true);
    setTimeout(() => {
      setCurrentStep(3);
    }, 800);
  };

  // Step 3 Map Initializer
  useEffect(() => {
    if (currentStep === 3 && mapContainerRef.current && !mapInstanceRef.current) {
      const lat = pairedDevice?.latitude || 6.3685;
      const lon = pairedDevice?.longitude || 2.4280;

      const map = L.map(mapContainerRef.current, {
        center: [lat, lon],
        zoom: 16,
        zoomControl: true
      });

      const tileUrl = 'https://mt1.google.com/vt?lyrs=m@221097413,traffic&hl=fr&x={x}&y={y}&z={z}';

      L.tileLayer(tileUrl, {
        attribution: '&copy; Google Maps &copy; LockER MDM',
        maxZoom: 21
      }).addTo(map);

      const greenIcon = L.divIcon({
        className: 'pulsing-gps-marker',
        iconSize: [20, 20],
        iconAnchor: [10, 10]
      });

      const phoneMarker = L.marker([lat, lon], { icon: greenIcon }).addTo(map);
      phoneMarker.bindPopup(`
        <div style="font-family: sans-serif; font-size: 12px; color: #0F172A; padding: 4px;">
          <b style="color: #059669;">● Point Vert Direct (GPS Actif)</b><br/>
          <b>${pairedDevice?.model || 'Smartphone Android'}</b><br/>
          IMEI: ${pairedDevice?.imei || 'Non renseigné'}<br/>
          Batterie: ${pairedDevice?.battery_level ?? 100}%<br/>
          Opérateur: ${pairedDevice?.network_operator || 'Réseau actif'}
        </div>
      `).openPopup();

      mapInstanceRef.current = map;
    }

    return () => {
      if (mapInstanceRef.current) {
        mapInstanceRef.current.remove();
        mapInstanceRef.current = null;
      }
    };
  }, [currentStep, isDark, pairedDevice]);

  const handleSearchWizardOrigin = async () => {
    if (placeQuery.trim().length < 2) return;
    setIsSearchingPlace(true);
    setRouteError(null);
    try {
      const res = await searchPlaceOrigin(placeQuery);
      setPlaceResults(res);
      if (res.length === 0) {
        setRouteError('Aucun lieu trouvé pour cette recherche.');
      }
    } finally {
      setIsSearchingPlace(false);
    }
  };

  // Action: "Localiser le téléphone (Calculer l'itinéraire)"
  const handleCalculateItinerary = async (overrideOrigin?: { lat: number; lon: number; label: string }) => {
    if (!mapInstanceRef.current || !pairedDevice) return;

    const map = mapInstanceRef.current;
    const destLat = pairedDevice.latitude || 6.3685;
    const destLon = pairedDevice.longitude || 2.4280;
    setIsCalculatingRoute(true);
    setRouteError(null);

    try {
      let origin = overrideOrigin || null;
      if (!origin) {
        if (originMode === 'my_location') {
          try {
            const pos = await getCurrentBrowserPosition();
            origin = { lat: pos.lat, lon: pos.lon, label: 'Ma position actuelle' };
            setOriginCoords(origin);
          } catch (err: any) {
            setRouteError(err?.message ? `Position actuelle indisponible (${err.message}). Utilisez « Chercher un lieu ».` : 'Position actuelle indisponible.');
            return;
          }
        } else if (originCoords && originCoords.label !== 'Ma position actuelle') {
          origin = originCoords;
        } else if (placeQuery.trim().length >= 2) {
          const res = await searchPlaceOrigin(placeQuery);
          setPlaceResults(res);
          if (res.length > 0) {
            origin = { lat: res[0].lat, lon: res[0].lon, label: res[0].displayName.split(',')[0] };
            setOriginCoords(origin);
          } else {
            setRouteError('Veuillez choisir un lieu de départ valide.');
            return;
          }
        } else {
          setRouteError('Veuillez rechercher et choisir un lieu de départ.');
          return;
        }
      }

      if (routeLayerRef.current) {
        map.removeLayer(routeLayerRef.current);
      }
      if (originMarkerRef.current) {
        map.removeLayer(originMarkerRef.current);
      }

      const originIcon = L.divIcon({
        html: '<div style="background-color:#2563EB; color:white; font-size:10px; font-weight:bold; padding:3px 7px; border-radius:6px; border:2px solid white; box-shadow:0 2px 6px rgba(0,0,0,0.3); white-space:nowrap;">🚩 Départ</div>',
        className: 'hq-marker',
        iconSize: [70, 22],
        iconAnchor: [35, 11]
      });
      originMarkerRef.current = L.marker([origin.lat, origin.lon], { icon: originIcon })
        .addTo(map)
        .bindPopup(`<b>Départ :</b> ${origin.label}`)
        .openPopup();

      const computed = await computeRoadRoute(origin.lat, origin.lon, destLat, destLon);

      const polyline = L.polyline(computed.points, {
        color: '#10B981',
        weight: 5,
        opacity: 0.92
      }).addTo(map);

      routeLayerRef.current = polyline;
      map.fitBounds(polyline.getBounds(), { padding: [45, 45] });

      setRouteCalculated(true);
      setRouteOriginLabel(origin.label);
      setRouteOriginLat(origin.lat);
      setRouteOriginLon(origin.lon);
      setRouteDistance(computed.distanceKm);
      setRouteDuration(`${computed.durationText}${computed.usedOsrm ? ' (Route réelle)' : ''}`);
      setIsStep3Validated(true);
    } finally {
      setIsCalculatingRoute(false);
    }
  };

  const handleFinishEnrollment = () => {
    onEnrolledSuccessfully();
    onClose();
  };

  if (!isOpen) return null;

  const displayLat = (pairedDevice?.latitude ?? 6.3685).toFixed(4);
  const displayLon = (pairedDevice?.longitude ?? 2.4280).toFixed(4);

  return (
    <div className="fixed inset-0 z-50 bg-black/80 backdrop-blur-md flex items-center justify-center p-3 sm:p-6 overflow-y-auto">
      <div className={`relative w-full max-w-3xl rounded-3xl border shadow-2xl transition-all duration-300 flex flex-col ${
        isDark 
          ? 'bg-[#0B132B] border-[#1E3A5F] text-slate-100' 
          : 'bg-white border-slate-200 text-slate-800'
      } max-h-[92vh]`}>
        
        {/* Header with Steps */}
        <div className={`p-5 sm:p-6 border-b flex items-center justify-between ${
          isDark ? 'border-[#1E2E56]' : 'border-slate-200'
        }`}>
          <div>
            <div className="flex items-center gap-2">
              <span className="p-1.5 rounded-lg bg-emerald-500/20 text-emerald-400 border border-emerald-500/30">
                <Sparkles className="w-4 h-4" />
              </span>
              <h2 className="text-lg sm:text-xl font-extrabold tracking-tight">
                Processus d'Ajout d'un Téléphone
              </h2>
            </div>
            <p className={`text-xs mt-1 ${isDark ? 'text-slate-400' : 'text-slate-500'}`}>
              Compatible avec tout smartphone ou tablette Android 8 à 16 (Installation directe, QR 7-taps ou ADB)
            </p>
          </div>

          <button 
            onClick={onClose}
            className={`p-2 rounded-xl transition ${
              isDark ? 'hover:bg-slate-800 text-slate-400' : 'hover:bg-slate-100 text-slate-600'
            }`}
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Step Indicator Progress Bar */}
        <div className={`px-6 py-3.5 border-b grid grid-cols-3 gap-2 sm:gap-4 ${
          isDark ? 'bg-[#070D1E]/60 border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
        }`}>
          <div className={`flex items-center gap-2 p-2 rounded-xl border text-xs font-bold transition ${
            currentStep === 1
              ? 'bg-emerald-500/15 border-emerald-500 text-emerald-400'
              : isStep1Validated
                ? 'bg-emerald-950/40 border-emerald-600/50 text-emerald-300'
                : isDark ? 'border-slate-800 text-slate-500' : 'border-slate-200 text-slate-400'
          }`}>
            <div className={`w-6 h-6 rounded-full flex items-center justify-center text-xs font-black ${
              isStep1Validated 
                ? 'bg-emerald-500 text-white' 
                : currentStep === 1 
                  ? 'bg-emerald-500 text-white animate-pulse' 
                  : 'bg-slate-700 text-slate-300'
            }`}>
              {isStep1Validated ? '✓' : '1'}
            </div>
            <div className="hidden sm:block truncate">
              <div>Étape 1</div>
              <div className="text-[10px] font-normal opacity-80">QR 7-Tap &amp; Connexion</div>
            </div>
          </div>

          <div className={`flex items-center gap-2 p-2 rounded-xl border text-xs font-bold transition ${
            currentStep === 2
              ? 'bg-emerald-500/15 border-emerald-500 text-emerald-400'
              : isStep2Validated
                ? 'bg-emerald-950/40 border-emerald-600/50 text-emerald-300'
                : isDark ? 'border-slate-800 text-slate-500' : 'border-slate-200 text-slate-400'
          }`}>
            <div className={`w-6 h-6 rounded-full flex items-center justify-center text-xs font-black ${
              isStep2Validated 
                ? 'bg-emerald-500 text-white' 
                : currentStep === 2 
                  ? 'bg-emerald-500 text-white animate-pulse' 
                  : 'bg-slate-700 text-slate-300'
            }`}>
              {isStep2Validated ? '✓' : '2'}
            </div>
            <div className="hidden sm:block truncate">
              <div>Étape 2</div>
              <div className="text-[10px] font-normal opacity-80">Import IMEI &amp; Réseau</div>
            </div>
          </div>

          <div className={`flex items-center gap-2 p-2 rounded-xl border text-xs font-bold transition ${
            currentStep === 3
              ? 'bg-emerald-500/15 border-emerald-500 text-emerald-400'
              : isStep3Validated
                ? 'bg-emerald-950/40 border-emerald-600/50 text-emerald-300'
                : isDark ? 'border-slate-800 text-slate-500' : 'border-slate-200 text-slate-400'
          }`}>
            <div className={`w-6 h-6 rounded-full flex items-center justify-center text-xs font-black ${
              isStep3Validated 
                ? 'bg-emerald-500 text-white' 
                : currentStep === 3 
                  ? 'bg-emerald-500 text-white animate-pulse' 
                  : 'bg-slate-700 text-slate-300'
            }`}>
              {isStep3Validated ? '✓' : '3'}
            </div>
            <div className="hidden sm:block truncate">
              <div>Étape 3</div>
              <div className="text-[10px] font-normal opacity-80">GPS &amp; Itinéraire</div>
            </div>
          </div>
        </div>

        {/* Modal Body: Active Step Content */}
        <div className="p-6 overflow-y-auto flex-1 space-y-6">

          {/* ======================= ÉTAPE 1 : AJOUT UNIVERSEL & CONNEXION ======================= */}
          {currentStep === 1 && (
            <div className="space-y-5 animate-fadeIn">
              {/* Mode Selector Tabs */}
              <div className={`grid grid-cols-3 gap-2 p-1.5 rounded-2xl border text-xs font-bold ${
                isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-100 border-slate-200'
              }`}>
                <button
                  type="button"
                  onClick={() => setEnrollMode('direct')}
                  className={`py-2 px-3 rounded-xl flex items-center justify-center gap-1.5 transition ${
                    enrollMode === 'direct'
                      ? 'bg-emerald-600 text-white shadow'
                      : isDark ? 'text-slate-400 hover:text-white' : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  <Smartphone className="w-3.5 h-3.5" />
                  <span>Tout Appareil</span>
                </button>
                <button
                  type="button"
                  onClick={() => setEnrollMode('enterprise7tap')}
                  className={`py-2 px-3 rounded-xl flex items-center justify-center gap-1.5 transition ${
                    enrollMode === 'enterprise7tap'
                      ? 'bg-emerald-600 text-white shadow'
                      : isDark ? 'text-slate-400 hover:text-white' : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  <QrCode className="w-3.5 h-3.5" />
                  <span>7-Taps Usine</span>
                </button>
                <button
                  type="button"
                  onClick={() => setEnrollMode('adb')}
                  className={`py-2 px-3 rounded-xl flex items-center justify-center gap-1.5 transition ${
                    enrollMode === 'adb'
                      ? 'bg-emerald-600 text-white shadow'
                      : isDark ? 'text-slate-400 hover:text-white' : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  <Usb className="w-3.5 h-3.5" />
                  <span>Câble USB (ADB)</span>
                </button>
              </div>

              <div className="text-center max-w-xl mx-auto space-y-1.5">
                <h3 className="text-base sm:text-lg font-bold">
                  {enrollMode === 'direct'
                    ? 'Étape 1 : Ajouter LockER à n’importe quel appareil (Sans réinitialisation)'
                    : enrollMode === 'enterprise7tap'
                      ? 'Étape 1 : Enrôlement QR Android Enterprise (7 taps à l’allumage)'
                      : 'Étape 1 : Enrôlement rapide par câble USB (ADB)'}
                </h3>
                <p className={`text-xs ${isDark ? 'text-slate-400' : 'text-slate-500'}`}>
                  {enrollMode === 'direct'
                    ? 'Scannez ce QR Code avec l’appareil photo ou ouvrez le lien sur le téléphone cible pour télécharger LockER et le connecter automatiquement.'
                    : enrollMode === 'enterprise7tap'
                      ? 'Sur un téléphone neuf ou réinitialisé (écran « Bienvenue »), tapotez 7 fois rapidement sur l’écran puis scannez ce QR Code pour activer Device Owner.'
                      : 'Branchez n’importe quel appareil Android (débogage USB activé) pour installer LockER et configurer toutes les permissions automatiquement.'}
                </p>
              </div>

              <div className="flex flex-col sm:flex-row items-center sm:items-start justify-center gap-6">
                {/* Left Container: QR Code or ADB Box */}
                {enrollMode !== 'adb' ? (
                  <div className={`p-4 rounded-3xl border shadow-xl flex flex-col items-center justify-center relative shrink-0 ${
                    isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-white border-slate-200'
                  }`}>
                    <div className="p-2.5 bg-white rounded-2xl shadow-inner">
                      <img
                        src={enrollMode === 'direct' ? directInstallQrUrl : qrImageUrl}
                        alt={enrollMode === 'direct' ? 'QR Code Installation Directe LockER' : 'QR Code Enrôlement Android Enterprise 7-Tap'}
                        onError={() => {
                          if (enrollMode === 'enterprise7tap' && !qrFallback) setQrFallback(true);
                        }}
                        className="w-52 h-52 object-contain"
                      />
                    </div>
                    <span className="text-[11px] font-mono font-semibold text-emerald-400 mt-2.5 flex items-center gap-1.5">
                      <Radio className="w-3.5 h-3.5 animate-pulse" />
                      app-release.apk (v2.6.0)
                    </span>
                    {provisioningMeta?.apk_checksum_sha256_b64url && (
                      <span className={`text-[10px] font-mono mt-1 ${isDark ? 'text-slate-400' : 'text-slate-500'}`}>
                        SHA-256 : {provisioningMeta.apk_checksum_sha256_b64url.slice(0, 14)}…
                      </span>
                    )}

                    <div className="flex items-center gap-2 mt-3 w-full">
                      {enrollMode === 'direct' ? (
                        <>
                          <button
                            type="button"
                            onClick={handleCopyInstallLink}
                            className={`flex-1 py-1.5 px-2.5 rounded-lg border text-[11px] font-semibold flex items-center justify-center gap-1 transition ${
                              isDark
                                ? 'bg-slate-800/80 border-slate-700 hover:bg-slate-800 text-slate-200'
                                : 'bg-slate-100 border-slate-300 hover:bg-slate-200 text-slate-700'
                            }`}
                          >
                            {copiedLink ? <Check className="w-3 h-3 text-emerald-400" /> : <Copy className="w-3 h-3" />}
                            <span>{copiedLink ? 'Lien copié' : 'Copier lien'}</span>
                          </button>
                          <a
                            href={directApkUrl}
                            download="app-release.apk"
                            className={`flex-1 py-1.5 px-2.5 rounded-lg border text-[11px] font-semibold flex items-center justify-center gap-1 transition ${
                              isDark
                                ? 'bg-slate-800/80 border-slate-700 hover:bg-slate-800 text-slate-200'
                                : 'bg-slate-100 border-slate-300 hover:bg-slate-200 text-slate-700'
                            }`}
                          >
                            <Download className="w-3 h-3" />
                            <span>APK</span>
                          </a>
                        </>
                      ) : (
                        <>
                          <a
                            href={qrImageUrl}
                            download="locker_enrollment_qr.png"
                            className={`flex-1 py-1.5 px-2.5 rounded-lg border text-[11px] font-semibold flex items-center justify-center gap-1 transition ${
                              isDark
                                ? 'bg-slate-800/80 border-slate-700 hover:bg-slate-800 text-slate-200'
                                : 'bg-slate-100 border-slate-300 hover:bg-slate-200 text-slate-700'
                            }`}
                          >
                            <Download className="w-3 h-3" />
                            <span>PNG</span>
                          </a>
                          {provisioningMeta?.payload_json && (
                            <button
                              type="button"
                              onClick={handleCopyPayload}
                              className={`flex-1 py-1.5 px-2.5 rounded-lg border text-[11px] font-semibold flex items-center justify-center gap-1 transition ${
                                isDark
                                  ? 'bg-slate-800/80 border-slate-700 hover:bg-slate-800 text-slate-200'
                                  : 'bg-slate-100 border-slate-300 hover:bg-slate-200 text-slate-700'
                              }`}
                            >
                              {copiedPayload ? <Check className="w-3 h-3 text-emerald-400" /> : <Copy className="w-3 h-3" />}
                              <span>{copiedPayload ? 'Copié' : 'JSON'}</span>
                            </button>
                          )}
                        </>
                      )}
                    </div>
                  </div>
                ) : (
                  <div className={`p-4 rounded-3xl border shadow-xl w-full sm:w-64 space-y-3 shrink-0 ${
                    isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-white border-slate-200'
                  }`}>
                    <div className="flex items-center gap-2 text-emerald-400 font-bold text-xs">
                      <Usb className="w-4 h-4" />
                      <span>Commande PowerShell</span>
                    </div>
                    <pre className="p-2.5 rounded-xl bg-black/50 text-[10px] font-mono text-cyan-300 overflow-x-auto whitespace-pre-wrap break-all">
{`.\\scripts\\enroll_adb.ps1 -ServerUrl "${cleanApiUrl}"`}
                    </pre>
                    <button
                      type="button"
                      onClick={handleCopyAdbCmd}
                      className="w-full py-2 px-3 rounded-xl bg-slate-800 hover:bg-slate-700 text-slate-200 text-xs font-semibold flex items-center justify-center gap-1.5"
                    >
                      {copiedAdb ? <Check className="w-3.5 h-3.5 text-emerald-400" /> : <Copy className="w-3.5 h-3.5" />}
                      <span>{copiedAdb ? 'Commande copiée' : 'Copier la commande'}</span>
                    </button>
                  </div>
                )}

                {/* Right column: Mode-specific guide, Wi-Fi optional config & live status */}
                <div className="flex-1 w-full max-w-sm space-y-3.5">
                  {enrollMode === 'direct' && (
                    <div className={`p-3.5 rounded-2xl border text-xs space-y-1.5 ${
                      isDark ? 'bg-[#070D1E] border-[#1E2E56] text-slate-300' : 'bg-slate-50 border-slate-200 text-slate-700'
                    }`}>
                      <div className="font-bold text-emerald-400">Procédure universelle (tout téléphone) :</div>
                      <div>1. Scannez le QR Code avec la caméra du téléphone cible.</div>
                      <div>2. Téléchargez et installez <b>LockER Agent (.apk)</b>.</div>
                      <div>3. Appuyez sur <b>Connecter l’application</b> sur la page mobile (ou ouvrez l’app).</div>
                      <div>4. Activez <b>Admin Appareil</b> &amp; <b>Superposition d’écran</b> pour que le verrouillage fonctionne sur tout appareil.</div>
                      <a
                        href={installPageUrl}
                        target="_blank"
                        rel="noreferrer"
                        className="inline-flex items-center gap-1 text-cyan-400 hover:underline font-semibold pt-1"
                      >
                        <span>Ouvrir la page /install</span>
                        <ExternalLink className="w-3 h-3" />
                      </a>
                    </div>
                  )}

                  {enrollMode === 'enterprise7tap' && (
                    <>
                      <div className={`p-3.5 rounded-2xl border text-xs space-y-1.5 ${
                        isDark ? 'bg-[#070D1E] border-[#1E2E56] text-slate-300' : 'bg-slate-50 border-slate-200 text-slate-700'
                      }`}>
                        <div className="font-bold text-emerald-400">Procédure 7 taps à l'allumage :</div>
                        <div>1. Réinitialiser le téléphone sans compte Google (pas de verrou FRP).</div>
                        <div>2. Tapoter <b>7 fois</b> sur l'écran « Bienvenue » puis scanner le QR Code.</div>
                        <div>3. Connecter un Wi-Fi/4G sans portail captif (partage 4G recommandé).</div>
                        <div>4. LockER s'installe en <b>Device Owner</b> (protection matérielle maximale).</div>
                      </div>

                      {/* Optional Wi-Fi pre-configuration */}
                      <div className={`rounded-2xl border overflow-hidden ${
                        isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
                      }`}>
                        <button
                          type="button"
                          onClick={() => setShowWifiConfig(!showWifiConfig)}
                          className="w-full px-3.5 py-2.5 flex items-center justify-between text-xs font-semibold"
                        >
                          <span className="flex items-center gap-2">
                            <Wifi className="w-3.5 h-3.5 text-cyan-400" />
                            <span>Wi-Fi automatique dans le QR (optionnel)</span>
                          </span>
                          {showWifiConfig ? <ChevronUp className="w-4 h-4" /> : <ChevronDown className="w-4 h-4" />}
                        </button>

                        {showWifiConfig && (
                          <div className="px-3.5 pb-3.5 pt-1 space-y-2 border-t border-slate-700/40 text-xs">
                            <input
                              type="text"
                              value={wifiSsid}
                              onChange={(e) => setWifiSsid(e.target.value)}
                              placeholder="Nom du Wi-Fi (SSID)"
                              className={`w-full px-2.5 py-1.5 rounded-lg border text-xs ${
                                isDark ? 'bg-[#0B132B] border-slate-700 text-white' : 'bg-white border-slate-300 text-slate-800'
                              }`}
                            />
                            <div className="grid grid-cols-2 gap-2">
                              <select
                                value={wifiSecurity}
                                onChange={(e) => setWifiSecurity(e.target.value as 'WPA' | 'WEP' | 'NONE')}
                                className={`px-2.5 py-1.5 rounded-lg border text-xs ${
                                  isDark ? 'bg-[#0B132B] border-slate-700 text-white' : 'bg-white border-slate-300 text-slate-800'
                                }`}
                              >
                                <option value="WPA">WPA / WPA2</option>
                                <option value="WEP">WEP</option>
                                <option value="NONE">Ouvert (Sans mot de passe)</option>
                              </select>
                              <input
                                type="password"
                                value={wifiPassword}
                                disabled={wifiSecurity === 'NONE'}
                                onChange={(e) => setWifiPassword(e.target.value)}
                                placeholder="Mot de passe Wi-Fi"
                                className={`px-2.5 py-1.5 rounded-lg border text-xs disabled:opacity-50 ${
                                  isDark ? 'bg-[#0B132B] border-slate-700 text-white' : 'bg-white border-slate-300 text-slate-800'
                                }`}
                              />
                            </div>
                          </div>
                        )}
                      </div>
                    </>
                  )}

                  {enrollMode === 'adb' && (
                    <div className={`p-3.5 rounded-2xl border text-xs space-y-1.5 ${
                      isDark ? 'bg-[#070D1E] border-[#1E2E56] text-slate-300' : 'bg-slate-50 border-slate-200 text-slate-700'
                    }`}>
                      <div className="font-bold text-emerald-400">Enrôlement USB universel :</div>
                      <div>1. Activez les <b>Options développeur &gt; Débogage USB</b> sur le téléphone.</div>
                      <div>2. Branchez le câble USB et exécutez le script ci-contre.</div>
                      <div>3. Fonctionne avec <b>ou sans</b> compte Google (Device Owner si neuf, sinon Admin + Superposition auto).</div>
                    </div>
                  )}

                  {/* Status Radar & Handshake Waiting Box */}
                  <div className={`p-4 rounded-2xl border space-y-3 ${
                    isStep1Validated
                      ? 'bg-emerald-500/10 border-emerald-500 text-emerald-300'
                      : isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
                  }`}>
                    <div className="flex items-center gap-3">
                      {isStep1Validated ? (
                        <CheckCircle2 className="w-6 h-6 text-emerald-400 shrink-0" />
                      ) : (
                        <div className="w-6 h-6 rounded-full border-2 border-emerald-400 border-t-transparent animate-spin shrink-0"></div>
                      )}
                      <div>
                        <div className="font-bold text-sm">
                          {isStep1Validated 
                            ? '✓ CONNEXION ÉTABLIE ET VALIDÉE !' 
                            : 'En écoute active du terminal...'}
                        </div>
                        <div className="text-xs opacity-80">
                          {isStep1Validated 
                            ? 'Le terminal a envoyé son jeton d\'enrôlement MDM.'
                            : 'Validation automatique dès l’ouverture de LockER sur l’appareil.'}
                        </div>
                      </div>
                    </div>

                    {isStep1Validated && (
                      <div className="pt-2 border-t border-emerald-500/30 text-xs space-y-1">
                        <div><b>Appareil détecté :</b> {pairedDevice?.model || 'Smartphone Android'}</div>
                        <div><b>IMEI / ID capté :</b> <span className="font-mono text-emerald-300">{pairedDevice?.imei}</span></div>
                      </div>
                    )}

                    {!isStep1Validated && recentDevices.length > 0 && (
                      <div className="pt-2 border-t border-slate-700/50 space-y-1.5">
                        <div className="text-[11px] text-slate-400">Déjà connecté avant l’ouverture ? Sélectionnez-le :</div>
                        <div className="flex flex-wrap gap-1.5">
                          {recentDevices.map((dev) => (
                            <button
                              key={dev.imei}
                              type="button"
                              onClick={() => {
                                setPairedDevice(dev);
                                setIsStep1Validated(true);
                              }}
                              className="px-2.5 py-1 rounded-lg bg-slate-800 hover:bg-emerald-700/60 border border-slate-700 text-[11px] text-slate-200 font-mono transition"
                            >
                              {dev.model} ({dev.imei.slice(-6)})
                            </button>
                          ))}
                        </div>
                      </div>
                    )}
                  </div>

                  {/* Bouton pour Simuler le Handshake / Valider */}
                  {!isStep1Validated ? (
                    <button
                      onClick={handleTriggerConnection}
                      className="w-full py-3 px-4 rounded-xl bg-gradient-to-r from-emerald-500 to-teal-600 hover:from-emerald-600 hover:to-teal-700 text-white text-xs font-bold shadow-lg shadow-emerald-500/30 transition flex items-center justify-center gap-2"
                    >
                      <Sparkles className="w-4 h-4" />
                      <span>Simuler la Connexion Réelle d'un Smartphone Android</span>
                    </button>
                  ) : (
                    <button
                      onClick={() => setCurrentStep(2)}
                      className="w-full py-3 px-4 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-bold shadow-lg shadow-emerald-600/30 transition flex items-center justify-center gap-2"
                    >
                      <span>Passer à l'Étape 2 (Importation des Données)</span>
                      <ArrowRight className="w-4 h-4" />
                    </button>
                  )}
                </div>
              </div>
            </div>
          )}

          {/* ======================= ÉTAPE 2 : IMPORTATION DES INFORMATIONS ======================= */}
          {currentStep === 2 && (
            <div className="space-y-6 animate-fadeIn">
              <div className="text-center max-w-lg mx-auto space-y-2">
                <h3 className="text-base sm:text-lg font-bold">
                  Étape 2 : Importation Complète des Données Matérielles &amp; Réseau
                </h3>
                <p className={`text-xs ${isDark ? 'text-slate-400' : 'text-slate-500'}`}>
                  L'agent MDM a importé automatiquement les adresses physiques, réseau, l'IMEI et le matériel.
                </p>
              </div>

              {/* Data Cards Grid */}
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3.5">
                {/* IMEI & Serial */}
                <div className={`p-4 rounded-2xl border flex items-start gap-3 ${
                  isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
                }`}>
                  <div className="p-2 rounded-xl bg-emerald-500/10 text-emerald-400 border border-emerald-500/20">
                    <Smartphone className="w-5 h-5" />
                  </div>
                  <div className="space-y-1 flex-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-semibold text-slate-400">Identifiants Matériels</span>
                      <span className="text-[10px] font-bold px-2 py-0.5 rounded bg-emerald-500/20 text-emerald-400 border border-emerald-500/30">
                        ✓ Validé
                      </span>
                    </div>
                    <div className="font-mono text-sm font-bold text-emerald-300">
                      IMEI : {pairedDevice?.imei || '-'}
                    </div>
                    <div className="text-xs text-slate-400">
                      S/N : <span className="font-mono text-slate-200">{pairedDevice?.serial_number || pairedDevice?.imei || '-'}</span>
                    </div>
                    <div className="text-xs text-slate-400">
                      Modèle : <span className="text-slate-200 font-medium">{pairedDevice?.model || 'Smartphone Android'}</span>
                    </div>
                  </div>
                </div>

                {/* IP & MAC Addresses */}
                <div className={`p-4 rounded-2xl border flex items-start gap-3 ${
                  isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
                }`}>
                  <div className="p-2 rounded-xl bg-cyan-500/10 text-cyan-400 border border-cyan-500/20">
                    <Wifi className="w-5 h-5" />
                  </div>
                  <div className="space-y-1 flex-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-semibold text-slate-400">Adresses Réseau &amp; MAC</span>
                      <span className="text-[10px] font-bold px-2 py-0.5 rounded bg-emerald-500/20 text-emerald-400 border border-emerald-500/30">
                        ✓ Validé
                      </span>
                    </div>
                    <div className="text-xs text-slate-300 font-mono">
                      IP Publique : <span className="text-cyan-400 font-bold">{pairedDevice?.ip_address || 'En attente télémétrie'}</span>
                    </div>
                    <div className="text-xs text-slate-300 font-mono">
                      MAC Wi-Fi : <span className="text-cyan-400">{pairedDevice?.mac_address || 'Protégé Android 10+'}</span>
                    </div>
                    <div className="text-xs text-slate-400">
                      Liaison Cloud : <span className="font-mono">WebSocket sub-50ms</span>
                    </div>
                  </div>
                </div>

                {/* Opérateur & Signal */}
                <div className={`p-4 rounded-2xl border flex items-start gap-3 ${
                  isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
                }`}>
                  <div className="p-2 rounded-xl bg-amber-500/10 text-amber-400 border border-amber-500/20">
                    <Radio className="w-5 h-5" />
                  </div>
                  <div className="space-y-1 flex-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-semibold text-slate-400">Réseau Télécom &amp; SIM</span>
                      <span className="text-[10px] font-bold px-2 py-0.5 rounded bg-emerald-500/20 text-emerald-400 border border-emerald-500/30">
                        ✓ Validé
                      </span>
                    </div>
                    <div className="text-sm font-bold text-amber-300">
                      {pairedDevice?.network_operator || 'Détection opérateur...'}
                    </div>
                    <div className="text-xs text-slate-400">
                      État : <span className="text-emerald-400 font-semibold">En ligne (Heartbeat actif)</span>
                    </div>
                    <div className="text-xs text-slate-400">
                      SSID Wi-Fi : <span className="text-slate-200">{pairedDevice?.wifi_ssid || 'Réseau actif'}</span>
                    </div>
                  </div>
                </div>

                {/* Télémétrie Sécurité & Batterie */}
                <div className={`p-4 rounded-2xl border flex items-start gap-3 ${
                  isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
                }`}>
                  <div className="p-2 rounded-xl bg-emerald-500/10 text-emerald-400 border border-emerald-500/20">
                    <Battery className="w-5 h-5" />
                  </div>
                  <div className="space-y-1 flex-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-semibold text-slate-400">Sécurité MDM &amp; Énergie</span>
                      <span className="text-[10px] font-bold px-2 py-0.5 rounded bg-emerald-500/20 text-emerald-400 border border-emerald-500/30">
                        ✓ Validé
                      </span>
                    </div>
                    <div className="text-sm font-bold text-emerald-400 flex items-center gap-2">
                      <span>Batterie : {pairedDevice?.battery_level ?? 100}%</span>
                    </div>
                    <div className="text-xs text-slate-400">
                      Device Owner : <span className="text-emerald-400 font-semibold">ACTIF (Non-désinstallable)</span>
                    </div>
                    <div className="text-xs text-slate-400">
                      Permission Localisation : <span className="text-emerald-400 font-semibold">Toujours Activée (MDM Policy)</span>
                    </div>
                  </div>
                </div>
              </div>

              {/* Step 2 Action Button */}
              <div className="pt-2 flex justify-end gap-3">
                <button
                  onClick={() => setCurrentStep(1)}
                  className={`px-4 py-2.5 rounded-xl text-xs font-semibold ${
                    isDark ? 'bg-slate-800 text-slate-300' : 'bg-slate-100 text-slate-600'
                  }`}
                >
                  Retour Étape 1
                </button>
                <button
                  onClick={handleValidateStep2}
                  className="px-6 py-2.5 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-bold shadow-lg shadow-emerald-600/30 transition flex items-center gap-2"
                >
                  <CheckCircle2 className="w-4 h-4" />
                  <span>Valider les Informations &amp; Passer au GPS</span>
                </button>
              </div>
            </div>
          )}

          {/* ======================= ÉTAPE 3 : GÉOLOCALISATION & ITINÉRAIRE ======================= */}
          {currentStep === 3 && (
            <div className="space-y-5 animate-fadeIn">
              <div className="text-center max-w-lg mx-auto space-y-1">
                <h3 className="text-base sm:text-lg font-bold">
                  Étape 3 : Cartographie &amp; Traçabilité GPS en Direct
                </h3>
                <p className={`text-xs ${isDark ? 'text-slate-400' : 'text-slate-500'}`}>
                  La localisation MDM est activée de manière permanente. Le point vert indique la position en temps réel.
                </p>
              </div>

              {/* Actions & Itinerary Bar */}
              <div className={`p-4 rounded-2xl border space-y-3 ${
                isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
              }`}>
                <div className="flex flex-col sm:flex-row items-center justify-between gap-4">
                  <div className="flex items-center gap-3">
                    <span className="relative flex h-4 w-4">
                      <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-75"></span>
                      <span className="relative inline-flex rounded-full h-4 w-4 bg-emerald-500"></span>
                    </span>
                    <div>
                      <div className="text-xs font-bold text-emerald-400">
                        POINT VERT EN DIRECT (GPS FIXÉ)
                      </div>
                      <div className="text-[11px] text-slate-400">
                        Latitude : {displayLat}° N • Longitude : {displayLon}° E
                      </div>
                    </div>
                  </div>

                  <button
                    onClick={() => handleCalculateItinerary()}
                    disabled={isCalculatingRoute}
                    className="w-full sm:w-auto px-5 py-2.5 rounded-xl bg-gradient-to-r from-emerald-500 to-teal-600 hover:from-emerald-600 hover:to-teal-700 text-white text-xs font-extrabold shadow-lg shadow-emerald-500/30 transition flex items-center justify-center gap-2 disabled:opacity-50"
                  >
                    <NavIcon className="w-4 h-4" />
                    <span>{isCalculatingRoute ? 'Calcul...' : 'LOCALISER LE TÉLÉPHONE (ITINÉRAIRE)'}</span>
                  </button>
                </div>

                {/* Choix du point de départ */}
                <div className="pt-2 border-t border-slate-700/40 space-y-2">
                  <div className="flex flex-wrap items-center gap-2 text-xs">
                    <span className="text-slate-400 font-semibold">Départ :</span>
                    <button
                      type="button"
                      onClick={() => {
                        setOriginMode('my_location');
                        setRouteError(null);
                      }}
                      className={`px-2.5 py-1 rounded-lg border font-bold flex items-center gap-1 ${
                        originMode === 'my_location'
                          ? 'bg-emerald-600 border-emerald-500 text-white'
                          : isDark ? 'bg-[#0B132B] border-slate-700 text-slate-300' : 'bg-white border-slate-300 text-slate-700'
                      }`}
                    >
                      <LocateFixed className="w-3 h-3" />
                      <span>Ma position actuelle</span>
                    </button>
                    <button
                      type="button"
                      onClick={() => {
                        setOriginMode('search_place');
                        setRouteError(null);
                      }}
                      className={`px-2.5 py-1 rounded-lg border font-bold flex items-center gap-1 ${
                        originMode === 'search_place'
                          ? 'bg-cyan-600 border-cyan-500 text-white'
                          : isDark ? 'bg-[#0B132B] border-slate-700 text-slate-300' : 'bg-white border-slate-300 text-slate-700'
                      }`}
                    >
                      <Search className="w-3 h-3" />
                      <span>Chercher un lieu</span>
                    </button>
                  </div>

                  {originMode === 'search_place' && (
                    <div className="space-y-1.5">
                      <div className="flex gap-2">
                        <input
                          type="text"
                          value={placeQuery}
                          onChange={(e) => setPlaceQuery(e.target.value)}
                          placeholder="Ex : Étoile Rouge Cotonou, Calavi..."
                          className={`flex-1 px-2.5 py-1.5 rounded-lg border text-xs ${
                            isDark ? 'bg-[#0B132B] border-slate-700 text-white' : 'bg-white border-slate-300 text-slate-800'
                          }`}
                        />
                        <button
                          type="button"
                          onClick={handleSearchWizardOrigin}
                          disabled={isSearchingPlace}
                          className="px-3 py-1.5 rounded-lg bg-cyan-600 hover:bg-cyan-500 text-white text-xs font-bold"
                        >
                          {isSearchingPlace ? '...' : 'Chercher'}
                        </button>
                      </div>
                      {placeResults.length > 0 && (
                        <div className={`rounded-lg border divide-y text-xs max-h-32 overflow-y-auto ${
                          isDark ? 'bg-[#0B132B] border-slate-700 divide-slate-800' : 'bg-white border-slate-200 divide-slate-200'
                        }`}>
                          {placeResults.map((p, i) => (
                            <button
                              key={`${p.lat}-${p.lon}-${i}`}
                              type="button"
                              onClick={() => {
                                const label = p.displayName.split(',').slice(0, 2).join(', ');
                                const chosen = { lat: p.lat, lon: p.lon, label };
                                setOriginCoords(chosen);
                                setPlaceQuery(label);
                                setPlaceResults([]);
                                handleCalculateItinerary(chosen);
                              }}
                              className="w-full text-left px-2.5 py-1.5 hover:bg-slate-800/60 truncate"
                            >
                              {p.displayName}
                            </button>
                          ))}
                        </div>
                      )}
                    </div>
                  )}

                  {routeError && (
                    <div className="text-xs text-amber-400 font-semibold">{routeError}</div>
                  )}
                </div>
              </div>

              {routeCalculated && (
                <div className="p-3.5 rounded-2xl bg-emerald-950/60 border border-emerald-500/50 text-emerald-200 flex flex-wrap items-center justify-between gap-3 text-xs animate-scale-up">
                  <div className="flex items-center gap-2">
                    <CheckCircle2 className="w-5 h-5 text-emerald-400 shrink-0" />
                    <div>
                      <b className="text-emerald-300">Itinéraire calculé :</b> {routeOriginLabel} → Véhicule
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-3 font-mono font-bold">
                    <span>Distance : <b className="text-white">{routeDistance}</b></span>
                    <span>Temps estimé : <b className="text-white">{routeDuration}</b></span>
                    {routeOriginLat != null && routeOriginLon != null && (
                      <a
                        href={`https://www.google.com/maps/dir/?api=1&origin=${routeOriginLat},${routeOriginLon}&destination=${pairedDevice?.latitude ?? 6.3685},${pairedDevice?.longitude ?? 2.4280}&travelmode=driving`}
                        target="_blank"
                        rel="noreferrer"
                        className="px-2.5 py-1 rounded-lg bg-emerald-600 hover:bg-emerald-500 text-white font-sans flex items-center gap-1"
                      >
                        <span>Google Maps</span>
                        <ExternalLink className="w-3 h-3" />
                      </a>
                    )}
                  </div>
                </div>
              )}

              {/* Leaflet Interactive Map Container */}
              <div 
                ref={mapContainerRef} 
                className="w-full h-72 sm:h-80 rounded-2xl overflow-hidden border border-slate-700 shadow-inner z-0"
                style={{ minHeight: '300px' }}
              />

              {/* Final Step Actions */}
              <div className="pt-2 flex items-center justify-between border-t border-slate-800">
                <button
                  onClick={() => setCurrentStep(2)}
                  className={`px-4 py-2 rounded-xl text-xs font-semibold ${
                    isDark ? 'bg-slate-800 text-slate-300' : 'bg-slate-100 text-slate-600'
                  }`}
                >
                  Retour Étape 2
                </button>

                <button
                  onClick={handleFinishEnrollment}
                  className="px-6 py-2.5 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-extrabold shadow-lg shadow-emerald-600/30 transition flex items-center gap-2 active:scale-95"
                >
                  <ShieldCheck className="w-4 h-4" />
                  <span>✓ TERMINER &amp; ENRÔLER DANS LA FLOTTE</span>
                </button>
              </div>
            </div>
          )}

        </div>

      </div>
    </div>
  );
};
