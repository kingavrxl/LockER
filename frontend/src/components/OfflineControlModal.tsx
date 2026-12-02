import React, { useState, useEffect } from 'react';
import {
  X,
  WifiOff,
  MessageSquareText,
  KeyRound,
  Copy,
  Check,
  Send,
  Lock,
  Unlock,
  Clock,
  LocateFixed,
  Bell,
  RefreshCw,
  PhoneCall
} from 'lucide-react';
import { Device, Driver, OfflineCommandBundle } from '../types';
import { secureFetch } from '../api';

interface OfflineControlModalProps {
  isOpen: boolean;
  onClose: () => void;
  driver: Driver | null;
  device: Device | null;
  apiUrl: string;
  theme: 'dark' | 'light';
  initialBundle?: OfflineCommandBundle | null;
  onActionApplied?: () => void;
}

type OfflineActionChoice =
  | 'LOCK'
  | 'UNLOCK_72H'
  | 'UNLOCK_24H'
  | 'UNLOCK_7D'
  | 'UNLOCK_30D'
  | 'SET_LEASE'
  | 'PING_GPS'
  | 'RING_ALARM';

export const OfflineControlModal: React.FC<OfflineControlModalProps> = ({
  isOpen,
  onClose,
  driver,
  device,
  apiUrl,
  theme,
  initialBundle = null,
  onActionApplied
}) => {
  const isDark = theme === 'dark';
  const [selectedAction, setSelectedAction] = useState<OfflineActionChoice>('LOCK');
  const [leaseHours, setLeaseHours] = useState<number>(72);
  const [targetPhone, setTargetPhone] = useState<string>('');
  const [bundle, setBundle] = useState<OfflineCommandBundle | null>(initialBundle);
  const [isGenerating, setIsGenerating] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [copiedSms, setCopiedSms] = useState(false);
  const [copiedCode, setCopiedCode] = useState(false);

  useEffect(() => {
    if (!isOpen) return;
    setErrorMsg(null);
    setCopiedSms(false);
    setCopiedCode(false);
    if (initialBundle) {
      setBundle(initialBundle);
      setTargetPhone(initialBundle.phone_number || device?.sim_phone_number || driver?.phone_number || '');
      if (initialBundle.action === 'LOCK') setSelectedAction('LOCK');
      else if (initialBundle.action === 'UNLOCK') setSelectedAction('UNLOCK_72H');
    } else {
      setBundle(null);
      setTargetPhone(device?.sim_phone_number || driver?.phone_number || '');
      setSelectedAction(driver?.current_status === 'LOCKED' ? 'UNLOCK_72H' : 'LOCK');
    }
  }, [isOpen, initialBundle, driver, device]);

  if (!isOpen || !driver || !device) return null;

  const generateOfflineOrder = async (
    actionOverride?: OfflineActionChoice,
    hoursOverride?: number,
    sendViaGateway = false
  ) => {
    const act = actionOverride || selectedAction;
    const hrs =
      hoursOverride ??
      (act === 'UNLOCK_24H'
        ? 24
        : act === 'UNLOCK_72H'
        ? 72
        : act === 'UNLOCK_7D'
        ? 168
        : act === 'UNLOCK_30D'
        ? 720
        : leaseHours);

    setSelectedAction(act);
    setLeaseHours(hrs);
    setIsGenerating(true);
    setErrorMsg(null);

    try {
      const cleanUrl = apiUrl.replace(/\/$/, '');
      const res = await secureFetch(
        `${cleanUrl}/api/v1/devices/${encodeURIComponent(device.imei)}/offline-command`,
        {
          method: 'POST',
          body: JSON.stringify({
            action: act,
            lease_hours: hrs,
            target_phone: targetPhone.trim() || undefined,
            send_via_gateway: sendViaGateway
          })
        }
      );

      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        throw new Error(err?.detail || `HTTP ${res.status}`);
      }
      const data: OfflineCommandBundle = await res.json();
      setBundle(data);
      if (data.phone_number && !targetPhone.trim()) {
        setTargetPhone(data.phone_number);
      }
      onActionApplied?.();
    } catch (err: any) {
      setErrorMsg(err?.message || 'Erreur lors de la génération de l’ordre hors-ligne.');
    } finally {
      setIsGenerating(false);
    }
  };

  const copyText = (text: string, which: 'sms' | 'code') => {
    if (!text) return;
    navigator.clipboard?.writeText(text);
    if (which === 'sms') {
      setCopiedSms(true);
      setTimeout(() => setCopiedSms(false), 2000);
    } else {
      setCopiedCode(true);
      setTimeout(() => setCopiedCode(false), 2000);
    }
  };

  const cleanedPhone = targetPhone.replace(/[^\d+]/g, '');
  const dynamicSmsUri = bundle
    ? `sms:${cleanedPhone}?body=${encodeURIComponent(bundle.sms_body)}`
    : '#';

  return (
    <div className="fixed inset-0 z-50 bg-black/80 backdrop-blur-md flex items-center justify-center p-4 overflow-y-auto">
      <div
        className={`relative w-full max-w-2xl rounded-3xl border shadow-2xl p-6 space-y-5 my-auto ${
          isDark ? 'bg-[#0B132B] border-[#1E3A5F] text-slate-100' : 'bg-white border-slate-200 text-slate-800'
        }`}
      >
        {/* Header */}
        <div className="flex items-start justify-between gap-3 pb-3 border-b border-slate-700/50">
          <div className="flex items-center gap-3">
            <span className="p-2.5 rounded-2xl bg-amber-500/15 text-amber-400 border border-amber-500/30">
              <WifiOff className="w-5 h-5" />
            </span>
            <div>
              <h3 className="text-base font-extrabold tracking-tight">
                Contrôle Hors-Ligne (Sans Internet)
              </h3>
              <p className="text-xs text-slate-400">
                {driver.full_name} • {device.model} •{' '}
                <span className="font-mono text-emerald-400">{device.imei}</span>
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={onClose}
            className="p-1.5 rounded-xl text-slate-400 hover:text-white hover:bg-slate-800/70 transition"
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Statut connexion & numéro cible */}
        <div
          className={`p-3.5 rounded-2xl border flex flex-col sm:flex-row sm:items-center justify-between gap-3 text-xs ${
            isDark ? 'bg-[#070D1E] border-[#1E2E56]' : 'bg-slate-50 border-slate-200'
          }`}
        >
          <div className="space-y-1">
            <div className="font-bold flex items-center gap-1.5">
              <span
                className={`w-2 h-2 rounded-full ${
                  device.ws_online ? 'bg-emerald-400' : 'bg-amber-400 animate-pulse'
                }`}
              />
              <span>
                {device.ws_online
                  ? 'WebSocket Internet Actif (SMS/Code aussi utilisables)'
                  : 'Téléphone sans Internet — Utilisez le SMS signé ou le Code 9 chiffres'}
              </span>
            </div>
            <div className="text-[11px] text-slate-400">
              État actuel :{' '}
              <b className={device.is_locked ? 'text-rose-400' : 'text-emerald-400'}>
                {device.is_locked ? 'BLOQUÉ (Kiosk)' : 'DÉBLOQUÉ'}
              </b>
              {device.app_version && ` • Agent v${device.app_version}`}
            </div>
          </div>

          <div className="flex items-center gap-2">
            <PhoneCall className="w-3.5 h-3.5 text-slate-400 shrink-0" />
            <input
              type="text"
              value={targetPhone}
              onChange={(e) => setTargetPhone(e.target.value)}
              placeholder="+229..."
              className={`px-3 py-1.5 rounded-xl border text-xs font-mono w-44 focus:outline-none focus:border-emerald-500 ${
                isDark ? 'bg-[#0B132B] border-slate-700 text-white' : 'bg-white border-slate-300 text-slate-900'
              }`}
            />
          </div>
        </div>

        {/* Boutons rapides d'actions hors-ligne */}
        <div className="space-y-2">
          <div className="text-[11px] font-bold uppercase tracking-wider text-slate-400">
            Choisissez l'ordre à générer (met aussi à jour le serveur) :
          </div>
          <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 text-xs">
            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('LOCK', 0)}
              className={`px-3 py-2.5 rounded-xl font-bold flex items-center justify-center gap-1.5 border transition ${
                selectedAction === 'LOCK'
                  ? 'bg-rose-600 text-white border-rose-500 shadow-lg shadow-rose-600/25'
                  : 'bg-rose-500/10 hover:bg-rose-500/20 text-rose-400 border-rose-500/30'
              }`}
            >
              <Lock className="w-3.5 h-3.5" />
              <span>Bloquer</span>
            </button>

            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('UNLOCK_72H', 72)}
              className={`px-3 py-2.5 rounded-xl font-bold flex items-center justify-center gap-1.5 border transition ${
                selectedAction === 'UNLOCK_72H'
                  ? 'bg-emerald-600 text-white border-emerald-500 shadow-lg shadow-emerald-600/25'
                  : 'bg-emerald-500/10 hover:bg-emerald-500/20 text-emerald-400 border-emerald-500/30'
              }`}
            >
              <Unlock className="w-3.5 h-3.5" />
              <span>Débloquer +72h</span>
            </button>

            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('UNLOCK_24H', 24)}
              className={`px-3 py-2.5 rounded-xl font-bold flex items-center justify-center gap-1.5 border transition ${
                selectedAction === 'UNLOCK_24H'
                  ? 'bg-teal-600 text-white border-teal-500'
                  : 'bg-teal-500/10 hover:bg-teal-500/20 text-teal-400 border-teal-500/30'
              }`}
            >
              <Clock className="w-3.5 h-3.5" />
              <span>Débloquer +24h</span>
            </button>

            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('UNLOCK_7D', 168)}
              className={`px-3 py-2.5 rounded-xl font-bold flex items-center justify-center gap-1.5 border transition ${
                selectedAction === 'UNLOCK_7D'
                  ? 'bg-cyan-600 text-white border-cyan-500'
                  : 'bg-cyan-500/10 hover:bg-cyan-500/20 text-cyan-400 border-cyan-500/30'
              }`}
            >
              <Unlock className="w-3.5 h-3.5" />
              <span>Débloquer +7j</span>
            </button>

            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('UNLOCK_30D', 720)}
              className={`px-3 py-2 rounded-xl font-bold flex items-center justify-center gap-1.5 border transition ${
                selectedAction === 'UNLOCK_30D'
                  ? 'bg-sky-600 text-white border-sky-500'
                  : 'bg-sky-500/10 hover:bg-sky-500/20 text-sky-400 border-sky-500/30'
              }`}
            >
              <Unlock className="w-3.5 h-3.5" />
              <span>Débloquer +30j</span>
            </button>

            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('SET_LEASE', 1)}
              title="Fixer l'expiration hors-ligne à 1 heure (utile pour test d'auto-verrouillage)"
              className={`px-3 py-2 rounded-xl font-bold flex items-center justify-center gap-1.5 border transition ${
                selectedAction === 'SET_LEASE'
                  ? 'bg-amber-600 text-white border-amber-500'
                  : 'bg-amber-500/10 hover:bg-amber-500/20 text-amber-400 border-amber-500/30'
              }`}
            >
              <Clock className="w-3.5 h-3.5" />
              <span>Auto-Lock 1h</span>
            </button>

            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('PING_GPS', 72)}
              className="px-3 py-2 rounded-xl font-bold flex items-center justify-center gap-1.5 border bg-slate-800/70 hover:bg-slate-700 text-slate-200 border-slate-700 transition"
            >
              <LocateFixed className="w-3.5 h-3.5 text-sky-400" />
              <span>Ping (SMS)</span>
            </button>

            <button
              type="button"
              disabled={isGenerating}
              onClick={() => generateOfflineOrder('RING_ALARM', 72)}
              className="px-3 py-2 rounded-xl font-bold flex items-center justify-center gap-1.5 border bg-slate-800/70 hover:bg-slate-700 text-slate-200 border-slate-700 transition"
            >
              <Bell className="w-3.5 h-3.5 text-indigo-400" />
              <span>Alarme (SMS)</span>
            </button>
          </div>
        </div>

        {errorMsg && (
          <div className="p-3 rounded-xl bg-rose-500/15 border border-rose-500/40 text-rose-300 text-xs font-semibold">
            {errorMsg}
          </div>
        )}

        {isGenerating && (
          <div className="flex items-center justify-center gap-2 py-4 text-xs text-emerald-400 font-bold">
            <RefreshCw className="w-4 h-4 animate-spin" />
            <span>Génération cryptographique HMAC-SHA256 en cours...</span>
          </div>
        )}

        {/* Résultat : SMS Signé + Code 9 Chiffres */}
        {bundle && !isGenerating && (
          <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
            {/* Canal 1 : SMS Signé */}
            <div
              className={`p-4 rounded-2xl border space-y-3 ${
                isDark ? 'bg-[#070D1E] border-emerald-500/30' : 'bg-emerald-50/60 border-emerald-200'
              }`}
            >
              <div className="flex items-center justify-between">
                <span className="text-xs font-extrabold text-emerald-400 flex items-center gap-1.5">
                  <MessageSquareText className="w-4 h-4" />
                  <span>1. Par SMS (0 Internet, GSM)</span>
                </span>
                <span className="text-[10px] font-mono text-slate-400">#{bundle.counter}</span>
              </div>

              <div
                className={`p-2.5 rounded-xl font-mono text-xs break-all border ${
                  isDark ? 'bg-black/40 border-slate-700 text-emerald-300' : 'bg-white border-slate-300 text-slate-800'
                }`}
              >
                {bundle.sms_body}
              </div>

              <div className="flex flex-wrap gap-2">
                <a
                  href={dynamicSmsUri}
                  className="flex-1 px-3 py-2 rounded-xl bg-emerald-600 hover:bg-emerald-500 text-white text-xs font-bold flex items-center justify-center gap-1.5 transition"
                >
                  <Send className="w-3.5 h-3.5" />
                  <span>Envoyer SMS</span>
                </a>

                <button
                  type="button"
                  onClick={() => copyText(bundle.sms_body, 'sms')}
                  className="px-3 py-2 rounded-xl bg-slate-800 hover:bg-slate-700 text-slate-200 text-xs font-bold flex items-center gap-1.5 border border-slate-700 transition"
                >
                  {copiedSms ? <Check className="w-3.5 h-3.5 text-emerald-400" /> : <Copy className="w-3.5 h-3.5" />}
                  <span>{copiedSms ? 'Copié' : 'Copier'}</span>
                </button>
              </div>

              {bundle.gateway_configured && (
                <button
                  type="button"
                  onClick={() => generateOfflineOrder(selectedAction, leaseHours, true)}
                  className="w-full px-3 py-1.5 rounded-xl bg-cyan-600/20 hover:bg-cyan-600/30 text-cyan-300 border border-cyan-500/40 text-[11px] font-bold transition"
                >
                  {bundle.gateway_sent
                    ? '✓ Envoyé via passerelle SMS serveur'
                    : '📡 Envoyer via passerelle SMS serveur'}
                </button>
              )}

              <p className="text-[11px] text-slate-400 leading-snug">
                Envoyez ce SMS exactement tel quel vers la carte SIM du téléphone cible : l'agent LockER v2.7.0 l'exécute instantanément sans données mobiles.
              </p>
            </div>

            {/* Canal 2 : Code à 9 chiffres */}
            <div
              className={`p-4 rounded-2xl border space-y-3 ${
                isDark ? 'bg-[#070D1E] border-amber-500/30' : 'bg-amber-50/70 border-amber-200'
              }`}
            >
              <div className="flex items-center justify-between">
                <span className="text-xs font-extrabold text-amber-400 flex items-center gap-1.5">
                  <KeyRound className="w-4 h-4" />
                  <span>2. Code 9 Chiffres (Mode Avion)</span>
                </span>
                <span className="text-[10px] font-mono text-slate-400">
                  {bundle.offline_code_action || 'SMS seul'}
                </span>
              </div>

              {bundle.offline_code ? (
                <>
                  <div
                    className={`p-3 rounded-xl font-mono text-2xl font-black tracking-widest text-center border ${
                      isDark ? 'bg-black/50 border-slate-700 text-amber-300' : 'bg-white border-amber-300 text-amber-700'
                    }`}
                  >
                    {bundle.offline_code}
                  </div>

                  <button
                    type="button"
                    onClick={() => copyText(bundle.offline_code || '', 'code')}
                    className="w-full px-3 py-2 rounded-xl bg-amber-600 hover:bg-amber-500 text-white text-xs font-bold flex items-center justify-center gap-1.5 transition"
                  >
                    {copiedCode ? <Check className="w-3.5 h-3.5" /> : <Copy className="w-3.5 h-3.5" />}
                    <span>{copiedCode ? 'Code copié !' : 'Copier le code 9 chiffres'}</span>
                  </button>

                  <p className="text-[11px] text-slate-400 leading-snug">
                    Fonctionne <b>sans Internet et sans SIM</b> : dictez ces 9 chiffres au chauffeur pour qu'il les saisisse sur <b>🔑 Code Hors-Ligne</b>.
                  </p>
                </>
              ) : (
                <p className="text-xs text-slate-400 py-4">
                  Cette action (Ping GPS / Alarme / Délai personnalisé) s'exécute uniquement via le canal SMS ci-contre.
                </p>
              )}
            </div>
          </div>
        )}
      </div>
    </div>
  );
};
