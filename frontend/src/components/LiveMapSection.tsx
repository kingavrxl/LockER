import React, { useState, useEffect, useRef, useCallback } from 'react';
import {
  MapPin,
  Navigation as NavIcon,
  Compass,
  Car,
  Bus,
  Bike,
  Layers,
  Eye,
  Flame,
  Wind,
  X,
  ExternalLink,
  Building2,
  LocateFixed,
  Search
} from 'lucide-react';
import L from 'leaflet';
import { Device, Driver } from '../types';
import {
  computeRoadRoute,
  getCurrentBrowserPosition,
  PlaceSuggestion,
  searchPlaceOrigin
} from '../utils/routing';

interface LiveMapSectionProps {
  devices: Record<number, Device>;
  drivers: Driver[];
  theme: 'dark' | 'light';
  initialDriverId?: number | null;
  onSelectDriverForAction?: (driver: Driver) => void;
}

interface AirQualityData {
  lat: number;
  lon: number;
  europeanAqi: number | null;
  usAqi: number | null;
  pm25: number | null;
  pm10: number | null;
  no2: number | null;
  o3: number | null;
}

interface WildfireEvent {
  id: string;
  title: string;
  date: string;
  lat: number;
  lon: number;
}

export const LiveMapSection: React.FC<LiveMapSectionProps> = ({
  devices,
  drivers,
  theme,
  initialDriverId = null
}) => {
  const isDark = theme === 'dark';
  const mapContainerRef = useRef<HTMLDivElement>(null);
  const mapInstanceRef = useRef<L.Map | null>(null);
  const tileLayerRef = useRef<L.TileLayer | null>(null);
  const markersGroupRef = useRef<L.LayerGroup | null>(null);
  const envGroupRef = useRef<L.LayerGroup | null>(null);
  const routeLayerRef = useRef<L.Polyline | null>(null);
  const originMarkerRef = useRef<L.Marker | null>(null);
  const hasAutoCenteredRef = useRef<boolean>(false);

  const [selectedDriverId, setSelectedDriverId] = useState<number | null>(initialDriverId);
  // Google Maps Standard par défaut (lisible avec ambiance locale), jamais satellite par défaut
  const [baseStyle, setBaseStyle] = useState<'google' | 'relief' | 'satellite'>('google');
  const [layers, setLayers] = useState({
    traffic: true,
    transit: false,
    bike: false,
    buildings3d: true,
    streetView: false,
    wildfires: false,
    airQuality: false
  });

  // Choix flexible du point de départ de l'itinéraire (Ma position OU lieu recherché)
  const [originMode, setOriginMode] = useState<'my_location' | 'search_place'>('my_location');
  const [originCoords, setOriginCoords] = useState<{ lat: number; lon: number; label: string } | null>(null);
  const [placeQuery, setPlaceQuery] = useState('');
  const [placeResults, setPlaceResults] = useState<PlaceSuggestion[]>([]);
  const [isSearchingPlace, setIsSearchingPlace] = useState(false);
  const [isRouting, setIsRouting] = useState(false);
  const [routeError, setRouteError] = useState<string | null>(null);

  const [streetViewPoint, setStreetViewPoint] = useState<{ lat: number; lon: number; label: string } | null>(null);
  const [airQuality, setAirQuality] = useState<AirQualityData | null>(null);
  const [wildfires, setWildfires] = useState<WildfireEvent[]>([]);
  const [envStatusMsg, setEnvStatusMsg] = useState<string | null>(null);

  const [activeRouteInfo, setActiveRouteInfo] = useState<{
    driverName: string;
    originLabel: string;
    originLat: number;
    originLon: number;
    destLat: number;
    destLon: number;
    distance: string;
    duration: string;
    destination: string;
  } | null>(null);

  useEffect(() => {
    if (initialDriverId != null) {
      setSelectedDriverId(initialDriverId);
    }
  }, [initialDriverId]);

  const buildGoogleTileUrl = useCallback(() => {
    if (baseStyle === 'satellite') {
      return 'https://mt1.google.com/vt/lyrs=y&hl=fr&x={x}&y={y}&z={z}';
    }
    const baseCode = baseStyle === 'relief' || layers.buildings3d ? (baseStyle === 'relief' ? 'p' : 'm@221097413') : 'm@221097413';
    const extras: string[] = [];
    if (layers.traffic) extras.push('traffic');
    if (layers.transit) extras.push('transit');
    if (layers.bike) extras.push('bike');
    const lyrsParam = [baseCode, ...extras].join(',');
    return `https://mt1.google.com/vt?lyrs=${lyrsParam}&hl=fr&x={x}&y={y}&z={z}`;
  }, [baseStyle, layers.traffic, layers.transit, layers.bike, layers.buildings3d]);

  const fetchAirQualityFor = useCallback(async (lat: number, lon: number) => {
    try {
      setEnvStatusMsg('Chargement qualité de l’air...');
      const url = `https://air-quality-api.open-meteo.com/v1/air-quality?latitude=${lat.toFixed(4)}&longitude=${lon.toFixed(4)}&current=european_aqi,us_aqi,pm10,pm2_5,nitrogen_dioxide,ozone`;
      const res = await fetch(url);
      if (!res.ok) throw new Error();
      const data = await res.json();
      const cur = data.current || {};
      setAirQuality({
        lat,
        lon,
        europeanAqi: cur.european_aqi ?? null,
        usAqi: cur.us_aqi ?? null,
        pm25: cur.pm2_5 ?? null,
        pm10: cur.pm10 ?? null,
        no2: cur.nitrogen_dioxide ?? null,
        o3: cur.ozone ?? null
      });
      setEnvStatusMsg(null);
    } catch {
      setEnvStatusMsg('Qualité de l’air temporairement indisponible.');
    }
  }, []);

  const fetchWildfires = useCallback(async () => {
    try {
      setEnvStatusMsg('Chargement feux de forêt (NASA EONET)...');
      const res = await fetch('https://eonet.gsfc.nasa.gov/api/v3/events?category=wildfires&status=open&limit=60');
      if (!res.ok) throw new Error();
      const data = await res.json();
      const events: WildfireEvent[] = [];
      for (const ev of data.events || []) {
        const geom = Array.isArray(ev.geometry) && ev.geometry.length > 0 ? ev.geometry[ev.geometry.length - 1] : null;
        if (geom && Array.isArray(geom.coordinates) && geom.coordinates.length >= 2) {
          events.push({
            id: ev.id,
            title: ev.title || 'Feu actif détecté',
            date: geom.date || '',
            lon: Number(geom.coordinates[0]),
            lat: Number(geom.coordinates[1])
          });
        }
      }
      setWildfires(events);
      setEnvStatusMsg(null);
    } catch {
      setEnvStatusMsg('Flux NASA EONET indisponible.');
    }
  }, []);

  // Initialize Leaflet Map once
  useEffect(() => {
    if (!mapContainerRef.current || mapInstanceRef.current) return;

    const map = L.map(mapContainerRef.current, {
      center: [6.3654, 2.4183],
      zoom: 16,
      zoomControl: true
    });

    const tileLayer = L.tileLayer(buildGoogleTileUrl(), {
      attribution: '&copy; Google Maps &copy; LockER MDM',
      maxZoom: 21
    }).addTo(map);

    tileLayerRef.current = tileLayer;
    markersGroupRef.current = L.layerGroup().addTo(map);
    envGroupRef.current = L.layerGroup().addTo(map);
    mapInstanceRef.current = map;

    return () => {
      map.remove();
      mapInstanceRef.current = null;
      tileLayerRef.current = null;
      markersGroupRef.current = null;
      envGroupRef.current = null;
    };
  }, []);

  // Update Google Maps tile layer when baseStyle or overlay toggles change
  useEffect(() => {
    const map = mapInstanceRef.current;
    if (!map) return;

    if (tileLayerRef.current) {
      map.removeLayer(tileLayerRef.current);
    }
    const newLayer = L.tileLayer(buildGoogleTileUrl(), {
      attribution: '&copy; Google Maps &copy; LockER MDM',
      maxZoom: 21
    }).addTo(map);
    tileLayerRef.current = newLayer;

    // Si "Bâtiments en relief" est activé et zoom trop large, rapprocher pour afficher la géométrie 3D des bâtiments
    if (layers.buildings3d && map.getZoom() < 16) {
      map.setZoom(17);
    }
  }, [buildGoogleTileUrl, layers.buildings3d]);

  // Handle Map clicks (Street View mode or Air Quality inspection)
  useEffect(() => {
    const map = mapInstanceRef.current;
    if (!map) return;

    const handleClick = (e: L.LeafletMouseEvent) => {
      const { lat, lng } = e.latlng;
      if (layers.streetView) {
        setStreetViewPoint({
          lat,
          lon: lng,
          label: `Point sélectionné (${lat.toFixed(5)}°, ${lng.toFixed(5)}°)`
        });
      } else if (layers.airQuality) {
        fetchAirQualityFor(lat, lng);
      }
    };

    map.on('click', handleClick);
    return () => {
      map.off('click', handleClick);
    };
  }, [layers.streetView, layers.airQuality, fetchAirQualityFor]);

  // Load Air Quality / Wildfires when toggled ON
  useEffect(() => {
    if (layers.airQuality) {
      const activeDev =
        (selectedDriverId && devices[selectedDriverId]) ||
        drivers.map((d) => devices[d.id]).find((d) => d?.latitude != null && d?.longitude != null);
      const center = mapInstanceRef.current?.getCenter();
      const targetLat = activeDev?.latitude ?? center?.lat ?? 6.3654;
      const targetLon = activeDev?.longitude ?? center?.lng ?? 2.4183;
      fetchAirQualityFor(targetLat, targetLon);
    } else {
      setAirQuality(null);
    }
  }, [layers.airQuality, selectedDriverId, devices, drivers, fetchAirQualityFor]);

  useEffect(() => {
    if (layers.wildfires) {
      fetchWildfires();
    } else {
      setWildfires([]);
    }
  }, [layers.wildfires, fetchWildfires]);

  // Render Environmental Layers (Air Quality halo & NASA Wildfires)
  useEffect(() => {
    const group = envGroupRef.current;
    if (!group) return;
    group.clearLayers();

    if (layers.airQuality && airQuality) {
      const aqiVal = airQuality.europeanAqi ?? 25;
      const color =
        aqiVal <= 20 ? '#10B981' : aqiVal <= 40 ? '#84CC16' : aqiVal <= 60 ? '#F59E0B' : '#EF4444';
      L.circle([airQuality.lat, airQuality.lon], {
        radius: 1800,
        color,
        fillColor: color,
        fillOpacity: 0.16,
        weight: 2
      })
        .bindPopup(
          `<div style="font-family:sans-serif;font-size:12px;color:#0F172A;">
            <b>💨 Qualité de l'Air (AQI)</b><br/>
            Indice EU : <b>${airQuality.europeanAqi ?? '-'}</b> | US : <b>${airQuality.usAqi ?? '-'}</b><br/>
            PM2.5 : ${airQuality.pm25 ?? '-'} µg/m³ | PM10 : ${airQuality.pm10 ?? '-'} µg/m³<br/>
            O₃ : ${airQuality.o3 ?? '-'} | NO₂ : ${airQuality.no2 ?? '-'} µg/m³
          </div>`
        )
        .addTo(group);
    }

    if (layers.wildfires && wildfires.length > 0) {
      wildfires.forEach((wf) => {
        const fireIcon = L.divIcon({
          className: 'wildfire-marker',
          html: `<div style="background:#DC2626;color:#FFF;border:2px solid #FEF08A;border-radius:9999px;width:24px;height:24px;display:flex;align-items:center;justify-content:center;font-size:13px;box-shadow:0 0 10px rgba(220,38,38,.7);">🔥</div>`,
          iconSize: [24, 24],
          iconAnchor: [12, 12]
        });
        L.marker([wf.lat, wf.lon], { icon: fireIcon })
          .bindPopup(
            `<div style="font-family:sans-serif;font-size:12px;color:#0F172A;">
              <b style="color:#DC2626;">🔥 Feu de forêt actif (NASA EONET)</b><br/>
              ${wf.title}<br/>
              <span style="font-size:11px;color:#64748B;">${wf.date ? new Date(wf.date).toLocaleDateString('fr-FR') : ''}</span>
            </div>`
          )
          .addTo(group);
      });
    }
  }, [layers.airQuality, layers.wildfires, airQuality, wildfires]);

  // Update Device Markers when drivers or devices change
  useEffect(() => {
    const map = mapInstanceRef.current;
    const markersGroup = markersGroupRef.current;
    if (!map || !markersGroup) return;

    markersGroup.clearLayers();
    const realPoints: [number, number][] = [];

    drivers.forEach((driver, index) => {
      const dev = devices[driver.id];
      const hasRealGps = dev?.latitude != null && dev?.longitude != null;
      const fallbackLat = 6.3654 + ((index % 5) * 0.004) - 0.008;
      const fallbackLon = 2.4183 + ((index % 4) * 0.005) - 0.008;

      const lat = hasRealGps ? dev!.latitude! : fallbackLat;
      const lon = hasRealGps ? dev!.longitude! : fallbackLon;

      if (hasRealGps) {
        realPoints.push([lat, lon]);
      }

      const isLocked = driver.current_status === 'LOCKED';
      const isOverdue = driver.current_status.startsWith('OVERDUE');

      const markerHtml = isLocked
        ? `<div style="background-color:#EF4444; width:18px; height:18px; border-radius:50%; border:3px solid white; box-shadow:0 0 12px #EF4444;"></div>`
        : isOverdue
          ? `<div style="background-color:#F59E0B; width:18px; height:18px; border-radius:50%; border:3px solid white; box-shadow:0 0 12px #F59E0B;"></div>`
          : hasRealGps
            ? `<div class="pulsing-gps-marker"></div>`
            : `<div style="background-color:#64748B; width:16px; height:16px; border-radius:50%; border:3px solid white; box-shadow:0 0 8px #64748B;"></div>`;

      const customIcon = L.divIcon({
        className: 'custom-fleet-marker',
        html: markerHtml,
        iconSize: [20, 20],
        iconAnchor: [10, 10]
      });

      const marker = L.marker([lat, lon], { icon: customIcon });

      marker.bindPopup(`
        <div style="font-family: system-ui, sans-serif; font-size: 12px; color: #0F172A; min-width: 195px; padding: 4px;">
          <div style="font-weight: bold; font-size: 13px; color: ${isLocked ? '#DC2626' : hasRealGps ? '#059669' : '#475569'}; margin-bottom: 4px;">
            ${isLocked ? '🔒 Terminal Bloqué' : hasRealGps ? '● GPS Matériel Fixé' : '⏳ En attente de GPS réel'}
          </div>
          <b>${driver.full_name}</b><br/>
          Plaque : ${driver.vehicle_plate || 'RB-Benin'}<br/>
          IMEI : <span style="font-family: monospace;">${dev ? dev.imei : '-'}</span><br/>
          Opérateur : ${dev?.network_operator || '-'}<br/>
          Batterie : ${dev?.battery_level != null ? `${dev.battery_level}%` : '-'}<br/>
          Coords : ${hasRealGps ? `${lat.toFixed(5)}°, ${lon.toFixed(5)}°` : 'Non transmises'}
        </div>
      `);

      marker.on('click', () => {
        setSelectedDriverId(driver.id);
        if (layers.streetView) {
          setStreetViewPoint({ lat, lon, label: `${driver.full_name} (${dev?.model || 'Android'})` });
        }
      });

      markersGroup.addLayer(marker);
    });

    if (!hasAutoCenteredRef.current && realPoints.length > 0) {
      hasAutoCenteredRef.current = true;
      if (realPoints.length === 1) {
        map.setView(realPoints[0], 17);
      } else {
        map.fitBounds(L.latLngBounds(realPoints), { padding: [50, 50], maxZoom: 17 });
      }
    }
  }, [drivers, devices, layers.streetView]);

  const resolveOriginPoint = useCallback(async (): Promise<{ lat: number; lon: number; label: string } | null> => {
    setRouteError(null);
    if (originMode === 'my_location') {
      try {
        const pos = await getCurrentBrowserPosition();
        const resolved = { lat: pos.lat, lon: pos.lon, label: 'Ma position actuelle' };
        setOriginCoords(resolved);
        return resolved;
      } catch (err: any) {
        if (originCoords && originCoords.label === 'Ma position actuelle') {
          return originCoords;
        }
        setRouteError(
          err?.message
            ? `Position actuelle indisponible (${err.message}). Autorisez la localisation ou recherchez un lieu de départ.`
            : 'Position actuelle indisponible. Utilisez « Rechercher un lieu ».'
        );
        return null;
      }
    }

    if (originCoords && originCoords.label !== 'Ma position actuelle') {
      return originCoords;
    }

    if (placeQuery.trim().length >= 2) {
      setIsSearchingPlace(true);
      try {
        const results = await searchPlaceOrigin(placeQuery);
        setPlaceResults(results);
        if (results.length > 0) {
          const first = results[0];
          const chosen = { lat: first.lat, lon: first.lon, label: first.displayName.split(',')[0] };
          setOriginCoords(chosen);
          return chosen;
        }
      } finally {
        setIsSearchingPlace(false);
      }
    }

    setRouteError('Veuillez rechercher et sélectionner un lieu de départ.');
    return null;
  }, [originMode, originCoords, placeQuery]);

  const handleSearchPlace = async (e?: React.FormEvent) => {
    if (e) e.preventDefault();
    if (placeQuery.trim().length < 2) return;
    setRouteError(null);
    setIsSearchingPlace(true);
    try {
      const results = await searchPlaceOrigin(placeQuery);
      setPlaceResults(results);
      if (results.length === 0) {
        setRouteError('Aucun lieu trouvé pour cette recherche.');
      }
    } finally {
      setIsSearchingPlace(false);
    }
  };

  const handleTraceRouteForDriver = async (
    driver: Driver,
    overrideOrigin?: { lat: number; lon: number; label: string }
  ) => {
    if (!mapInstanceRef.current) return;
    const dev = devices[driver.id];
    setSelectedDriverId(driver.id);
    setIsRouting(true);
    setRouteError(null);

    try {
      const origin = overrideOrigin || (await resolveOriginPoint());
      if (!origin) return;

      const destLat = dev?.latitude ?? 6.3685;
      const destLon = dev?.longitude ?? 2.4280;

      if (routeLayerRef.current) {
        mapInstanceRef.current.removeLayer(routeLayerRef.current);
      }
      if (originMarkerRef.current) {
        mapInstanceRef.current.removeLayer(originMarkerRef.current);
      }

      const originIcon = L.divIcon({
        html: `<div style="background-color:#2563EB;color:white;font-size:10px;font-weight:800;padding:3px 7px;border-radius:8px;border:2px solid white;box-shadow:0 2px 8px rgba(0,0,0,0.4);white-space:nowrap;">🚩 Départ</div>`,
        className: 'origin-route-marker',
        iconSize: [70, 22],
        iconAnchor: [35, 11]
      });

      originMarkerRef.current = L.marker([origin.lat, origin.lon], { icon: originIcon })
        .addTo(mapInstanceRef.current)
        .bindPopup(`<b>Départ :</b> ${origin.label}`)
        .openPopup();

      const computed = await computeRoadRoute(origin.lat, origin.lon, destLat, destLon);

      const polyline = L.polyline(computed.points, {
        color: '#10B981',
        weight: 5,
        opacity: 0.92
      }).addTo(mapInstanceRef.current);

      routeLayerRef.current = polyline;
      mapInstanceRef.current.fitBounds(polyline.getBounds(), { padding: [55, 55] });

      setActiveRouteInfo({
        driverName: driver.full_name,
        originLabel: origin.label,
        originLat: origin.lat,
        originLon: origin.lon,
        destLat,
        destLon,
        distance: computed.distanceKm,
        duration: `${computed.durationText}${computed.usedOsrm ? ' (Route réelle)' : ' (Estimé)'}`,
        destination: `${driver.vehicle_plate || 'RB-Bénin'} - ${dev?.model || 'Terminal Android'}`
      });
    } finally {
      setIsRouting(false);
    }
  };

  const toggleLayer = (key: keyof typeof layers) => {
    setLayers((prev) => ({ ...prev, [key]: !prev[key] }));
  };

  const activeDev =
    (selectedDriverId && devices[selectedDriverId]) ||
    drivers.map((d) => devices[d.id]).find((d) => d?.latitude != null) ||
    (drivers[0] ? devices[drivers[0].id] : undefined);

  const displayLat = activeDev?.latitude ?? 6.3654;
  const displayLon = activeDev?.longitude ?? 2.4183;

  return (
    <div className="space-y-5 animate-fadeIn">
      {/* Section Header */}
      <div className="flex flex-col sm:flex-row items-start sm:items-center justify-between gap-4">
        <div className="flex items-center gap-2.5">
          <span className="p-2 rounded-xl bg-emerald-500/15 text-emerald-400 border border-emerald-500/30">
            <MapPin className="w-5 h-5" />
          </span>
          <div>
            <h2 className="text-xl font-bold tracking-tight">
              Google Maps Localisation &amp; Couches Temps Réel
            </h2>
            <p className={`text-xs ${isDark ? 'text-slate-400' : 'text-slate-500'}`}>
              Carte Google Maps standard lisible (ambiance locale, trafic, transports, vélo, relief 3D, Street View, feux &amp; qualité de l’air)
            </p>
          </div>
        </div>

        {/* Legend */}
        <div className={`flex flex-wrap items-center gap-3 px-3.5 py-2 rounded-xl border text-xs font-semibold ${
          isDark ? 'bg-[#0B152B] border-[#1E2E56]' : 'bg-white border-slate-200'
        }`}>
          <div className="flex items-center gap-1.5">
            <span className="w-3 h-3 rounded-full bg-emerald-500"></span>
            <span>GPS Fixé</span>
          </div>
          <div className="flex items-center gap-1.5">
            <span className="w-3 h-3 rounded-full bg-amber-500"></span>
            <span>Impayé</span>
          </div>
          <div className="flex items-center gap-1.5">
            <span className="w-3 h-3 rounded-full bg-rose-500"></span>
            <span>Bloqué</span>
          </div>
        </div>
      </div>

      {/* Google Maps Layers & Environment Toolbar */}
      <div className={`p-3 rounded-2xl border flex flex-wrap items-center justify-between gap-3 ${
        isDark ? 'bg-[#0B132B] border-[#1E3A5F]' : 'bg-white border-slate-200 shadow-sm'
      }`}>
        {/* Base Map Modes */}
        <div className="flex items-center gap-1.5">
          <span className="text-[11px] font-bold text-slate-400 uppercase mr-1 flex items-center gap-1">
            <Layers className="w-3.5 h-3.5 text-emerald-400" />
            <span>Fond :</span>
          </span>
          <button
            type="button"
            onClick={() => setBaseStyle('google')}
            className={`px-3 py-1.5 rounded-xl text-xs font-bold transition ${
              baseStyle === 'google'
                ? 'bg-emerald-600 text-white shadow'
                : isDark ? 'bg-[#070D1E] text-slate-300 hover:text-white' : 'bg-slate-100 text-slate-700'
            }`}
          >
            🗺️ Google Maps
          </button>
          <button
            type="button"
            onClick={() => setBaseStyle('relief')}
            className={`px-3 py-1.5 rounded-xl text-xs font-bold transition ${
              baseStyle === 'relief'
                ? 'bg-emerald-600 text-white shadow'
                : isDark ? 'bg-[#070D1E] text-slate-300 hover:text-white' : 'bg-slate-100 text-slate-700'
            }`}
          >
            🏔️ Relief
          </button>
          <button
            type="button"
            onClick={() => setBaseStyle('satellite')}
            className={`px-3 py-1.5 rounded-xl text-xs font-bold transition ${
              baseStyle === 'satellite'
                ? 'bg-emerald-600 text-white shadow'
                : isDark ? 'bg-[#070D1E] text-slate-300 hover:text-white' : 'bg-slate-100 text-slate-700'
            }`}
          >
            🛰️ Satellite
          </button>
        </div>

        {/* Rich Detail Toggles */}
        <div className="flex flex-wrap items-center gap-1.5 text-xs font-semibold">
          <button
            type="button"
            onClick={() => toggleLayer('traffic')}
            className={`px-2.5 py-1.5 rounded-xl border flex items-center gap-1 transition ${
              layers.traffic
                ? 'bg-emerald-500/20 border-emerald-500 text-emerald-300'
                : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-400' : 'bg-slate-50 border-slate-300 text-slate-600'
            }`}
          >
            <Car className="w-3.5 h-3.5" />
            <span>Trafic</span>
          </button>

          <button
            type="button"
            onClick={() => toggleLayer('transit')}
            className={`px-2.5 py-1.5 rounded-xl border flex items-center gap-1 transition ${
              layers.transit
                ? 'bg-cyan-500/20 border-cyan-500 text-cyan-300'
                : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-400' : 'bg-slate-50 border-slate-300 text-slate-600'
            }`}
          >
            <Bus className="w-3.5 h-3.5" />
            <span>Transport</span>
          </button>

          <button
            type="button"
            onClick={() => toggleLayer('bike')}
            className={`px-2.5 py-1.5 rounded-xl border flex items-center gap-1 transition ${
              layers.bike
                ? 'bg-lime-500/20 border-lime-500 text-lime-300'
                : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-400' : 'bg-slate-50 border-slate-300 text-slate-600'
            }`}
          >
            <Bike className="w-3.5 h-3.5" />
            <span>Vélo</span>
          </button>

          <button
            type="button"
            onClick={() => toggleLayer('buildings3d')}
            className={`px-2.5 py-1.5 rounded-xl border flex items-center gap-1 transition ${
              layers.buildings3d
                ? 'bg-indigo-500/20 border-indigo-400 text-indigo-300'
                : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-400' : 'bg-slate-50 border-slate-300 text-slate-600'
            }`}
          >
            <Building2 className="w-3.5 h-3.5" />
            <span>Bâtiments 3D</span>
          </button>

          <button
            type="button"
            onClick={() => toggleLayer('streetView')}
            className={`px-2.5 py-1.5 rounded-xl border flex items-center gap-1 transition ${
              layers.streetView
                ? 'bg-amber-500/20 border-amber-400 text-amber-300'
                : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-400' : 'bg-slate-50 border-slate-300 text-slate-600'
            }`}
          >
            <Eye className="w-3.5 h-3.5" />
            <span>Street View</span>
          </button>

          <button
            type="button"
            onClick={() => toggleLayer('wildfires')}
            className={`px-2.5 py-1.5 rounded-xl border flex items-center gap-1 transition ${
              layers.wildfires
                ? 'bg-rose-500/20 border-rose-500 text-rose-300'
                : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-400' : 'bg-slate-50 border-slate-300 text-slate-600'
            }`}
          >
            <Flame className="w-3.5 h-3.5" />
            <span>Feux de forêt{layers.wildfires && wildfires.length ? ` (${wildfires.length})` : ''}</span>
          </button>

          <button
            type="button"
            onClick={() => toggleLayer('airQuality')}
            className={`px-2.5 py-1.5 rounded-xl border flex items-center gap-1 transition ${
              layers.airQuality
                ? 'bg-teal-500/20 border-teal-400 text-teal-300'
                : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-400' : 'bg-slate-50 border-slate-300 text-slate-600'
            }`}
          >
            <Wind className="w-3.5 h-3.5" />
            <span>Qualité de l’air</span>
          </button>
        </div>
      </div>

      {/* Origin Selection Panel for Itinerary */}
      <div className={`p-3.5 rounded-2xl border space-y-3 ${
        isDark ? 'bg-[#0B132B] border-[#1E3A5F]' : 'bg-white border-slate-200 shadow-sm'
      }`}>
        <div className="flex flex-col md:flex-row md:items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-xs font-bold text-emerald-400 flex items-center gap-1.5">
              <NavIcon className="w-3.5 h-3.5" />
              <span>Point de départ de l’itinéraire :</span>
            </span>

            <button
              type="button"
              onClick={async () => {
                setOriginMode('my_location');
                setRouteError(null);
                try {
                  const pos = await getCurrentBrowserPosition();
                  const chosen = { lat: pos.lat, lon: pos.lon, label: 'Ma position actuelle' };
                  setOriginCoords(chosen);
                  if (selectedDriverId) {
                    const drv = drivers.find((d) => d.id === selectedDriverId);
                    if (drv) handleTraceRouteForDriver(drv, chosen);
                  }
                } catch (err: any) {
                  setRouteError(err?.message || 'Autorisez la géolocalisation du navigateur.');
                }
              }}
              className={`px-3 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 border transition ${
                originMode === 'my_location'
                  ? 'bg-emerald-600 border-emerald-500 text-white shadow'
                  : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-300' : 'bg-slate-100 border-slate-300 text-slate-700'
              }`}
            >
              <LocateFixed className="w-3.5 h-3.5" />
              <span>Ma position actuelle</span>
            </button>

            <button
              type="button"
              onClick={() => {
                setOriginMode('search_place');
                setRouteError(null);
              }}
              className={`px-3 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 border transition ${
                originMode === 'search_place'
                  ? 'bg-cyan-600 border-cyan-500 text-white shadow'
                  : isDark ? 'bg-[#070D1E] border-slate-700 text-slate-300' : 'bg-slate-100 border-slate-300 text-slate-700'
              }`}
            >
              <Search className="w-3.5 h-3.5" />
              <span>Chercher un lieu de départ</span>
            </button>
          </div>

          {originCoords && (
            <div className="text-[11px] font-mono text-cyan-300">
              Départ actif : <b>{originCoords.label}</b> ({originCoords.lat.toFixed(4)}°, {originCoords.lon.toFixed(4)}°)
            </div>
          )}
        </div>

        {originMode === 'search_place' && (
          <div className="space-y-2">
            <form onSubmit={handleSearchPlace} className="flex flex-col sm:flex-row gap-2">
              <input
                type="text"
                value={placeQuery}
                onChange={(e) => setPlaceQuery(e.target.value)}
                placeholder="Ex : Étoile Rouge Cotonou, Abomey-Calavi, Akpakpa, Porto-Novo..."
                className={`flex-1 px-3 py-2 rounded-xl border text-xs focus:outline-none focus:border-cyan-500 ${
                  isDark ? 'bg-[#070D1E] border-slate-700 text-white' : 'bg-slate-50 border-slate-300 text-slate-800'
                }`}
              />
              <button
                type="submit"
                disabled={isSearchingPlace}
                className="px-4 py-2 rounded-xl bg-cyan-600 hover:bg-cyan-500 text-white text-xs font-bold flex items-center justify-center gap-1.5 disabled:opacity-50"
              >
                <Search className="w-3.5 h-3.5" />
                <span>{isSearchingPlace ? 'Recherche...' : 'Rechercher lieu'}</span>
              </button>
            </form>

            {placeResults.length > 0 && (
              <div className={`rounded-xl border divide-y text-xs max-h-40 overflow-y-auto ${
                isDark ? 'bg-[#070D1E] border-slate-700 divide-slate-800' : 'bg-slate-50 border-slate-200 divide-slate-200'
              }`}>
                {placeResults.map((place, idx) => (
                  <button
                    key={`${place.lat}-${place.lon}-${idx}`}
                    type="button"
                    onClick={() => {
                      const shortName = place.displayName.split(',').slice(0, 2).join(', ');
                      const chosen = { lat: place.lat, lon: place.lon, label: shortName };
                      setOriginCoords(chosen);
                      setPlaceResults([]);
                      setPlaceQuery(shortName);
                      const targetDrv =
                        (selectedDriverId && drivers.find((d) => d.id === selectedDriverId)) || drivers[0];
                      if (targetDrv) {
                        handleTraceRouteForDriver(targetDrv, chosen);
                      } else if (mapInstanceRef.current) {
                        mapInstanceRef.current.flyTo([chosen.lat, chosen.lon], 15);
                      }
                    }}
                    className={`w-full text-left px-3 py-2 flex items-center justify-between gap-2 transition ${
                      isDark ? 'hover:bg-slate-800 text-slate-200' : 'hover:bg-slate-200 text-slate-800'
                    }`}
                  >
                    <span className="truncate">{place.displayName}</span>
                    <span className="text-[10px] font-mono text-emerald-400 shrink-0">Choisir</span>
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

      {/* Active Air Quality Banner */}
      {layers.airQuality && airQuality && (
        <div className={`p-3.5 rounded-2xl border flex flex-wrap items-center justify-between gap-3 text-xs ${
          isDark ? 'bg-[#0B152B] border-teal-500/40 text-slate-200' : 'bg-teal-50 border-teal-300 text-slate-800'
        }`}>
          <div className="flex items-center gap-2 font-bold text-teal-400">
            <Wind className="w-4 h-4" />
            <span>Qualité de l’air en direct ({airQuality.lat.toFixed(4)}°, {airQuality.lon.toFixed(4)}°) :</span>
          </div>
          <div className="flex flex-wrap items-center gap-4 font-mono">
            <span>Indice EU AQI : <b className="text-emerald-400">{airQuality.europeanAqi ?? '-'}</b></span>
            <span>US AQI : <b>{airQuality.usAqi ?? '-'}</b></span>
            <span>PM2.5 : <b>{airQuality.pm25 ?? '-'} µg/m³</b></span>
            <span>PM10 : <b>{airQuality.pm10 ?? '-'} µg/m³</b></span>
            <span>O₃ : <b>{airQuality.o3 ?? '-'}</b></span>
            <span>NO₂ : <b>{airQuality.no2 ?? '-'}</b></span>
          </div>
        </div>
      )}

      {envStatusMsg && (
        <div className="text-xs text-cyan-400 font-semibold px-1">{envStatusMsg}</div>
      )}

      {/* Itinerary Banner if Active */}
      {activeRouteInfo && (
        <div className="p-4 rounded-2xl bg-emerald-950/70 border border-emerald-500/50 text-emerald-100 flex flex-col sm:flex-row items-center justify-between gap-4 shadow-xl animate-scale-up">
          <div className="flex items-center gap-3">
            <div className="p-2.5 rounded-xl bg-emerald-500/20 text-emerald-400 border border-emerald-500/30">
              <NavIcon className="w-5 h-5" />
            </div>
            <div>
              <div className="text-sm font-bold text-emerald-300">
                Itinéraire : {activeRouteInfo.originLabel} → {activeRouteInfo.driverName}
              </div>
              <div className="text-xs text-emerald-200/80">
                Véhicule : {activeRouteInfo.destination}
              </div>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-4 font-mono font-bold text-xs">
            <div>
              <span className="text-slate-400 block text-[10px] uppercase">Distance</span>
              <span className="text-base text-white">{activeRouteInfo.distance}</span>
            </div>
            <div>
              <span className="text-slate-400 block text-[10px] uppercase">Temps Estimé</span>
              <span className="text-base text-emerald-400">{activeRouteInfo.duration}</span>
            </div>
            <a
              href={`https://www.google.com/maps/dir/?api=1&origin=${activeRouteInfo.originLat},${activeRouteInfo.originLon}&destination=${activeRouteInfo.destLat},${activeRouteInfo.destLon}&travelmode=driving`}
              target="_blank"
              rel="noreferrer"
              className="text-xs px-3 py-1.5 rounded-lg bg-emerald-600 hover:bg-emerald-500 text-white transition flex items-center gap-1 font-sans"
            >
              <span>Navigation Google Maps</span>
              <ExternalLink className="w-3 h-3" />
            </a>
            <button
              onClick={() => {
                setActiveRouteInfo(null);
                if (routeLayerRef.current && mapInstanceRef.current) {
                  mapInstanceRef.current.removeLayer(routeLayerRef.current);
                  routeLayerRef.current = null;
                }
                if (originMarkerRef.current && mapInstanceRef.current) {
                  mapInstanceRef.current.removeLayer(originMarkerRef.current);
                  originMarkerRef.current = null;
                }
              }}
              className="text-xs px-3 py-1.5 rounded-lg bg-emerald-800/60 hover:bg-emerald-700 text-white transition font-sans"
            >
              Fermer
            </button>
          </div>
        </div>
      )}

      {/* Map Layout: Left Sidebar + Map View */}
      <div className="grid grid-cols-1 lg:grid-cols-4 gap-6">
        {/* Left Column: Device & Driver GPS Quick List */}
        <div className={`lg:col-span-1 rounded-2xl border p-4 space-y-3.5 max-h-[580px] overflow-y-auto ${
          isDark ? 'bg-[#0B132B] border-[#1E3A5F]' : 'bg-white border-slate-200 shadow-sm'
        }`}>
          <div className="flex items-center justify-between pb-2 border-b border-slate-700/50">
            <h3 className="text-xs font-bold uppercase tracking-wider text-emerald-400">
              Terminaux Détectés ({drivers.length})
            </h3>
            <Compass className="w-4 h-4 text-emerald-400" />
          </div>

          {drivers.length === 0 ? (
            <p className="text-xs text-slate-500 py-6 text-center">
              Aucun terminal connecté. Utilisez « + Ajouter un Téléphone ».
            </p>
          ) : (
            drivers.map((driver) => {
              const dev = devices[driver.id];
              const isSelected = selectedDriverId === driver.id;
              const isLocked = driver.current_status === 'LOCKED';
              const hasRealGps = dev?.latitude != null && dev?.longitude != null;

              return (
                <div
                  key={driver.id}
                  className={`p-3.5 rounded-xl border transition-all cursor-pointer space-y-2 ${
                    isSelected
                      ? 'bg-emerald-500/15 border-emerald-500 shadow-md'
                      : isDark
                        ? 'bg-[#070D1E] border-[#1E2E56] hover:border-emerald-500/50'
                        : 'bg-slate-50 border-slate-200 hover:border-emerald-500/50'
                  }`}
                  onClick={() => {
                    setSelectedDriverId(driver.id);
                    if (mapInstanceRef.current) {
                      const lat = dev?.latitude ?? 6.3654;
                      const lon = dev?.longitude ?? 2.4183;
                      mapInstanceRef.current.flyTo([lat, lon], 17);
                    }
                  }}
                >
                  <div className="flex items-center justify-between">
                    <div className="font-semibold text-xs truncate max-w-[140px]">
                      {driver.full_name}
                    </div>
                    {isLocked ? (
                      <span className="text-[10px] font-bold px-2 py-0.5 rounded bg-rose-500/20 text-rose-400 border border-rose-500/30">
                        Bloqué
                      </span>
                    ) : (
                      <span className="text-[10px] font-bold px-2 py-0.5 rounded bg-emerald-500/20 text-emerald-400 border border-emerald-500/30 flex items-center gap-1">
                        <span className="w-1.5 h-1.5 rounded-full bg-emerald-400 animate-ping"></span>
                        En Ligne
                      </span>
                    )}
                  </div>

                  <div className="text-[11px] text-slate-400 space-y-0.5 font-mono">
                    <div>IMEI : {dev ? dev.imei : '-'}</div>
                    <div className="text-[10px] text-emerald-400/90 font-semibold">
                      📍 GPS : {hasRealGps ? `${dev!.latitude!.toFixed(5)}°N, ${dev!.longitude!.toFixed(5)}°E` : 'En attente signal'}
                    </div>
                    <div className="flex items-center justify-between text-[10px] text-slate-400 pt-1">
                      <span>🔋 {dev?.battery_level != null ? `${dev.battery_level}%` : '-'}</span>
                      <span>📶 {dev?.network_operator || '-'}</span>
                    </div>
                  </div>

                  <div className="grid grid-cols-2 gap-1.5 pt-1">
                    <button
                      onClick={(e) => {
                        e.stopPropagation();
                        handleTraceRouteForDriver(driver);
                      }}
                      disabled={isRouting}
                      className="py-1.5 px-2 rounded-lg bg-emerald-600 hover:bg-emerald-500 text-white text-[11px] font-bold transition flex items-center justify-center gap-1 shadow disabled:opacity-50"
                    >
                      <NavIcon className="w-3 h-3" />
                      <span>{isRouting && selectedDriverId === driver.id ? 'Calcul...' : 'Itinéraire'}</span>
                    </button>

                    <button
                      onClick={(e) => {
                        e.stopPropagation();
                        setStreetViewPoint({
                          lat: dev?.latitude ?? 6.3654,
                          lon: dev?.longitude ?? 2.4183,
                          label: `${driver.full_name} (${dev?.model || 'Android'})`
                        });
                      }}
                      className="py-1.5 px-2 rounded-lg bg-amber-600/20 hover:bg-amber-600/30 border border-amber-500/40 text-amber-300 text-[11px] font-bold transition flex items-center justify-center gap-1"
                    >
                      <Eye className="w-3 h-3" />
                      <span>Street View</span>
                    </button>
                  </div>
                </div>
              );
            })
          )}
        </div>

        {/* Right Column: Full Google Maps Standard View */}
        <div className="lg:col-span-3 rounded-2xl border overflow-hidden shadow-2xl relative border-slate-700 min-h-[580px]">
          <div
            ref={mapContainerRef}
            className={`w-full h-full min-h-[580px] z-0 ${layers.streetView ? 'cursor-crosshair' : ''}`}
          />

          {/* Top Left: Active Map Mode Badge */}
          <div className="absolute top-4 left-14 z-10 bg-[#070D1E]/90 backdrop-blur-md px-3.5 py-2 rounded-xl border border-[#1E2E56] text-xs font-semibold text-emerald-400 shadow-lg flex items-center gap-2">
            <span className="w-2.5 h-2.5 rounded-full bg-emerald-400 animate-ping"></span>
            <span>
              {baseStyle === 'google'
                ? '🗺️ Google Maps Ambiance Locale (Détails & Bâtiments)'
                : baseStyle === 'relief'
                  ? '🏔️ Google Maps Relief & Topographie'
                  : '🛰️ Vue Satellite'}
              {layers.streetView ? ' • Cliquez sur la carte pour Street View' : ''}
            </span>
          </div>

          {/* Bottom Left: Real GPS Coordinates Badge */}
          <div className="absolute bottom-4 left-4 z-10 bg-[#070D1E]/90 backdrop-blur-md px-3.5 py-2 rounded-xl border border-[#1E2E56] text-xs font-mono text-slate-200 shadow-xl flex items-center gap-3">
            <div className="flex items-center gap-1.5 text-emerald-400 font-bold">
              <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse"></span>
              <span>GPS Matériel :</span>
            </div>
            <span className="text-white font-bold">
              {displayLat.toFixed(6)}° N, {displayLon.toFixed(6)}° E
            </span>
            <span className="text-emerald-400 text-[10px] hidden sm:inline">
              {activeDev?.latitude != null ? '• Signal Réel Fixé' : '• Position par défaut'}
            </span>
          </div>
        </div>
      </div>

      {/* Interactive Street View Modal */}
      {streetViewPoint && (
        <div className="fixed inset-0 z-50 bg-black/80 backdrop-blur-md flex items-center justify-center p-4">
          <div className={`w-full max-w-4xl rounded-3xl border overflow-hidden shadow-2xl ${
            isDark ? 'bg-[#0B132B] border-[#1E3A5F] text-slate-100' : 'bg-white border-slate-200 text-slate-800'
          }`}>
            <div className="p-4 border-b border-slate-700/50 flex items-center justify-between">
              <div className="flex items-center gap-2">
                <Eye className="w-5 h-5 text-amber-400" />
                <div>
                  <h3 className="text-sm font-bold">Google Street View — {streetViewPoint.label}</h3>
                  <p className="text-[11px] text-slate-400 font-mono">
                    {streetViewPoint.lat.toFixed(6)}, {streetViewPoint.lon.toFixed(6)}
                  </p>
                </div>
              </div>
              <div className="flex items-center gap-2">
                <a
                  href={`https://www.google.com/maps/@?api=1&map_action=pano&viewpoint=${streetViewPoint.lat},${streetViewPoint.lon}`}
                  target="_blank"
                  rel="noreferrer"
                  className="px-3 py-1.5 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-bold flex items-center gap-1"
                >
                  <span>Ouvrir Google Street View</span>
                  <ExternalLink className="w-3.5 h-3.5" />
                </a>
                <button
                  type="button"
                  onClick={() => setStreetViewPoint(null)}
                  className="p-2 rounded-xl bg-slate-800 hover:bg-slate-700 text-slate-300"
                >
                  <X className="w-4 h-4" />
                </button>
              </div>
            </div>
            <div className="w-full h-[460px] bg-slate-950">
              <iframe
                title="Google Street View"
                src={`https://maps.google.com/maps?q=&layer=c&cbll=${streetViewPoint.lat},${streetViewPoint.lon}&cbp=11,0,0,0,0&hl=fr&output=svembed`}
                className="w-full h-full border-0"
                allowFullScreen
                loading="lazy"
              />
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
