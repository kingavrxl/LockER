export interface PlaceSuggestion {
  displayName: string;
  lat: number;
  lon: number;
}

export interface ComputedRouteResult {
  points: [number, number][];
  distanceKm: string;
  durationText: string;
  usedOsrm: boolean;
}

/**
 * Récupère la position GPS actuelle du navigateur (Geolocation API).
 */
export function getCurrentBrowserPosition(): Promise<{ lat: number; lon: number }> {
  return new Promise((resolve, reject) => {
    if (typeof navigator === 'undefined' || !navigator.geolocation) {
      reject(new Error('Géolocalisation non supportée par ce navigateur.'));
      return;
    }
    navigator.geolocation.getCurrentPosition(
      (pos) => {
        resolve({
          lat: pos.coords.latitude,
          lon: pos.coords.longitude
        });
      },
      (err) => {
        reject(new Error(err.message || 'Autorisation de localisation refusée.'));
      },
      {
        enableHighAccuracy: true,
        timeout: 10000,
        maximumAge: 30000
      }
    );
  });
}

/**
 * Recherche des lieux (villes, quartiers, adresses, points d'intérêt) via OpenStreetMap Nominatim.
 */
export async function searchPlaceOrigin(query: string): Promise<PlaceSuggestion[]> {
  const clean = query.trim();
  if (clean.length < 2) return [];
  const url = `https://nominatim.openstreetmap.org/search?format=json&limit=5&accept-language=fr&q=${encodeURIComponent(clean)}`;
  const res = await fetch(url);
  if (!res.ok) return [];
  const rows = await res.json();
  if (!Array.isArray(rows)) return [];
  return rows.map((item: any) => ({
    displayName: String(item.display_name || clean),
    lat: parseFloat(item.lat),
    lon: parseFloat(item.lon)
  })).filter((p) => !Number.isNaN(p.lat) && !Number.isNaN(p.lon));
}

function formatDurationSeconds(seconds: number): string {
  const totalMin = Math.max(1, Math.round(seconds / 60));
  if (totalMin < 60) return `${totalMin} min`;
  const h = Math.floor(totalMin / 60);
  const m = totalMin % 60;
  return m > 0 ? `${h} h ${m} min` : `${h} h`;
}

function haversineKm(lat1: number, lon1: number, lat2: number, lon2: number): number {
  const R = 6371;
  const dLat = ((lat2 - lat1) * Math.PI) / 180;
  const dLon = ((lon2 - lon1) * Math.PI) / 180;
  const a =
    Math.sin(dLat / 2) * Math.sin(dLat / 2) +
    Math.cos((lat1 * Math.PI) / 180) *
      Math.cos((lat2 * Math.PI) / 180) *
      Math.sin(dLon / 2) *
      Math.sin(dLon / 2);
  return 2 * R * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

/**
 * Calcule l'itinéraire routier réel entre deux coordonnées via OSRM, avec repli géodésique.
 */
export async function computeRoadRoute(
  originLat: number,
  originLon: number,
  destLat: number,
  destLon: number
): Promise<ComputedRouteResult> {
  try {
    const url = `https://router.project-osrm.org/route/v1/driving/${originLon},${originLat};${destLon},${destLat}?overview=full&geometries=geojson`;
    const res = await fetch(url);
    if (res.ok) {
      const data = await res.json();
      const route = data?.routes?.[0];
      const coords = route?.geometry?.coordinates;
      if (route && Array.isArray(coords) && coords.length > 0) {
        const points: [number, number][] = coords.map((c: [number, number]) => [c[1], c[0]]);
        const distKm = (Number(route.distance || 0) / 1000).toFixed(1);
        const durationText = formatDurationSeconds(Number(route.duration || 60));
        return { points, distanceKm: `${distKm} km`, durationText, usedOsrm: true };
      }
    }
  } catch {
    // Repli vers calcul géodésique si OSRM indisponible
  }

  const dist = haversineKm(originLat, originLon, destLat, destLon);
  const estMinutes = Math.max(1, Math.round((dist / 35) * 60));
  return {
    points: [
      [originLat, originLon],
      [destLat, destLon]
    ],
    distanceKm: `${dist.toFixed(1)} km`,
    durationText: formatDurationSeconds(estMinutes * 60),
    usedOsrm: false
  };
}
