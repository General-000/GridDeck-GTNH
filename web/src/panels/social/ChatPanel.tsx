import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { formatBytes, formatDateTime, formatTime } from '../../core/format';
import { socket } from '../../core/GridDeckSocket';
import { labelRole } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { Icon } from '../../shell/icons';

type ChatSource = 'game' | 'web' | 'screenshot' | 'system';
type SourceFilter = 'all' | ChatSource;

interface ChatMessage {
  id: string;
  ts: number;
  source: ChatSource;
  sender: string;
  role: string;
  text: string;
  attachmentId?: string;
  attachmentName?: string;
  attachmentExpired?: boolean;
}

interface OnlinePlayer {
  name: string;
  uuid?: string;
  dim: number;
  dimName?: string;
  ping: number;
  op: boolean;
  gameMode?: string;
  hasCoords: boolean;
  x?: number;
  y?: number;
  z?: number;
}

interface StagedImage {
  filename: string;
  mimeType: string;
  dataBase64: string;
  previewUrl: string;
  sizeBytes: number;
}

interface LightboxState {
  attachmentId: string;
  attachmentName: string;
  loading: boolean;
  found: boolean;
  expired: boolean;
  mimeType: string;
  dataBase64: string;
  filename: string;
  sender: string;
  uploadedAt: number;
  error: string;
}

interface CachedScreenshot {
  loading: boolean;
  found: boolean;
  expired: boolean;
  mimeType: string;
  dataBase64: string;
  filename: string;
  sender: string;
  uploadedAt: number;
  error?: string;
}

const CHAT_TOPIC = 'ext.social:chat:live';
const MAX_MESSAGE_LEN = 300;
const MAX_CHAT_ITEMS = 250;
const MAX_SCREENSHOT_BYTES = Math.floor(1.5 * 1024 * 1024); // 1.5 MiB
const ALLOWED_IMAGE_MIMES = new Set(['image/png', 'image/jpeg', 'image/webp']);

function asOptionalNum(v: unknown): number | undefined {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return undefined;
}

function sanitizeImageMime(raw: unknown): string {
  const normalized = asStr(raw, '').toLowerCase().trim();
  return ALLOWED_IMAGE_MIMES.has(normalized) ? normalized : 'image/png';
}

function sanitizeBase64(raw: unknown): string {
  return asStr(raw, '').replace(/[^A-Za-z0-9+/=]/g, '');
}

function buildSafeImageDataUri(mimeType: string, dataBase64: string): string {
  const safeMime = sanitizeImageMime(mimeType);
  const safeB64 = sanitizeBase64(dataBase64);
  return safeB64 ? `data:${safeMime};base64,${safeB64}` : '';
}

function downloadBase64Image(mimeType: string, dataBase64: string, filename: string): void {
  const safeMime = sanitizeImageMime(mimeType);
  const safeB64 = sanitizeBase64(dataBase64);
  if (!safeB64) return;
  try {
    const bin = atob(safeB64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) {
      bytes[i] = bin.charCodeAt(i);
    }
    const blob = new Blob([bytes], { type: safeMime });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename || `screenshot.${extForMime(safeMime)}`;
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  } catch {
    // ignore malformed base64 decode failure
  }
}

function normalizeSource(raw: unknown, hasAttachment: boolean): ChatSource {
  const s = asStr(raw, '').toLowerCase().trim();
  if (s === 'game' || s === 'mc' || s === 'ingame' || s === 'in_game') return 'game';
  if (s === 'screenshot' || s === 'image' || s === 'attachment') return 'screenshot';
  if (s === 'system' || s === 'sys' || s === 'alert' || s === 'server') return 'system';
  if (s === 'web') return hasAttachment ? 'screenshot' : 'web';
  return hasAttachment ? 'screenshot' : 'web';
}

function parseChatMessage(raw: unknown, fallbackIdx = 0): ChatMessage | null {
  const r = asRec(raw);
  if (Object.keys(r).length === 0) return null;
  const attachmentId = asStr(r.attachmentId, '').trim() || undefined;
  const source = normalizeSource(r.source, Boolean(attachmentId));
  const ts = asNum(r.ts ?? r.timestamp ?? r.createdAt, Date.now());
  const sender = asStr(r.sender ?? r.author ?? r.user, source === 'system' ? 'System' : 'Unknown');
  const text = asStr(r.text ?? r.message ?? r.content, '');
  const id = asStr(r.id, `msg-${ts}-${fallbackIdx}-${sender}`);
  const attachmentName = asStr(r.attachmentName ?? r.filename ?? r.attachmentFilename, '').trim() || undefined;
  const attachmentExpired = asBool(r.attachmentExpired ?? r.expired, false);
  return {
    id,
    ts,
    source,
    sender,
    role: asStr(r.role, ''),
    text,
    attachmentId,
    attachmentName,
    attachmentExpired
  };
}

function parsePlayersList(raw: unknown): OnlinePlayer[] {
  return asArr(raw)
    .map((item) => {
      const r = asRec(item);
      const name = asStr(r.name ?? r.username ?? r.player, '').trim();
      if (!name) return null;
      const x = asOptionalNum(r.x);
      const y = asOptionalNum(r.y);
      const z = asOptionalNum(r.z);
      const coordsPresent = x !== undefined && y !== undefined && z !== undefined;
      const hasCoords = typeof r.hasCoords === 'boolean' ? r.hasCoords && coordsPresent : coordsPresent;
      return {
        name,
        uuid: asStr(r.uuid, '') || undefined,
        dim: Math.round(asNum(r.dim ?? r.dimension, 0)),
        dimName: asStr(r.dimName ?? r.dimensionName, '') || undefined,
        ping: Math.max(0, Math.round(asNum(r.ping ?? r.pingMs ?? r.latencyMs, 0))),
        op: asBool(r.op ?? r.isOp, false),
        gameMode: asStr(r.gameMode ?? r.gamemode, '') || undefined,
        hasCoords,
        x,
        y,
        z
      } as OnlinePlayer;
    })
    .filter((p): p is OnlinePlayer => p !== null);
}

function mergeMessages(existing: ChatMessage[], incoming: ChatMessage[]): ChatMessage[] {
  if (incoming.length === 0) return existing;
  const byId = new Map<string, ChatMessage>();
  for (const m of existing) {
    byId.set(m.id, m);
  }
  for (const m of incoming) {
    const prev = byId.get(m.id);
    byId.set(m.id, prev ? { ...prev, ...m } : m);
  }
  const merged = Array.from(byId.values()).sort((a, b) => a.ts - b.ts);
  return merged.length > MAX_CHAT_ITEMS ? merged.slice(-MAX_CHAT_ITEMS) : merged;
}

function formatDimShort(dim: number, dimName: string | undefined, isEn: boolean): string {
  const prefix = isEn ? `Dim ${dim}` : `维度 ${dim}`;
  if (dimName) return `${prefix} · ${dimName}`;
  if (dim === 0) return isEn ? 'Dim 0 · Overworld' : '维度 0 · 主世界';
  if (dim === -1) return isEn ? 'Dim -1 · Nether' : '维度 -1 · 下界';
  if (dim === 1) return isEn ? 'Dim 1 · The End' : '维度 1 · 末地';
  return prefix;
}

function formatGameMode(gm: string, isEn: boolean): string {
  const k = (gm || '').trim().toLowerCase();
  if (k === 'survival' || k === '0') return isEn ? 'Survival' : '生存模式';
  if (k === 'creative' || k === '1') return isEn ? 'Creative' : '创造模式';
  if (k === 'adventure' || k === '2') return isEn ? 'Adventure' : '冒险模式';
  if (k === 'spectator' || k === '3') return isEn ? 'Spectator' : '旁观模式';
  return gm;
}

function formatSenderName(sender: string, isSystem: boolean, isEn: boolean): string {
  if (isEn) return sender;
  const k = (sender || '').trim().toLowerCase();
  if (isSystem || k === 'system' || k === 'alerts' || k === 'server') {
    if (k === 'system') return '系统';
    if (k === 'alerts' || k === 'alert') return '告警中心';
    if (k === 'server') return '服务端';
  }
  if (k === 'unknown') return '未知';
  return sender;
}

function pingPillClass(ping: number): string {
  if (ping >= 180) return 'gd-pill pill-err';
  if (ping >= 80) return 'gd-pill pill-warn';
  return 'gd-pill pill-ok';
}

function sourceMeta(src: ChatSource, isEn: boolean): { label: string; badgeCls: string; accent: string } {
  switch (src) {
    case 'game':
      return { label: isEn ? 'GAME' : '游戏内', badgeCls: 'b-ok', accent: 'var(--green)' };
    case 'screenshot':
      return { label: isEn ? 'SHOT' : '截图', badgeCls: 'b-info', accent: 'var(--indigo)' };
    case 'system':
      return { label: isEn ? 'SYS' : '系统', badgeCls: 'b-warn', accent: 'var(--amber)' };
    default:
      return { label: isEn ? 'WEB' : '网页', badgeCls: 'b-info', accent: 'var(--cyan)' };
  }
}

function extForMime(mime: string): string {
  if (mime === 'image/jpeg') return 'jpg';
  if (mime === 'image/webp') return 'webp';
  return 'png';
}

function ImageIcon({ size = 14 }: { size?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      stroke-width="1.8"
      stroke-linecap="round"
      stroke-linejoin="round"
      style="flex-shrink:0"
    >
      <rect x="3" y="3" width="18" height="18" rx="2" />
      <circle cx="8.5" cy="8.5" r="1.5" />
      <polyline points="21 15 16 10 5 21" />
    </svg>
  );
}

function SendIcon({ size = 14 }: { size?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      stroke-width="1.8"
      stroke-linecap="round"
      stroke-linejoin="round"
      style="flex-shrink:0"
    >
      <line x1="22" y1="2" x2="11" y2="13" />
      <polygon points="22 2 15 22 11 13 2 9 22 2" />
    </svg>
  );
}

export default function ChatPanel({ hello, lang, browsingMode, onFocusInRts }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const currentUserName = hello?.user?.name || '';
  const canSend = !isGuest && !browsingMode;

  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [players, setPlayers] = useState<OnlinePlayer[]>([]);
  const [onlineCount, setOnlineCount] = useState(0);
  const [maxPlayers, setMaxPlayers] = useState(0);

  const [sourceFilter, setSourceFilter] = useState<SourceFilter>('all');
  const [autoScroll, setAutoScroll] = useState(true);
  const [playerQuery, setPlayerQuery] = useState('');

  const [draft, setDraft] = useState('');
  const [stagedImage, setStagedImage] = useState<StagedImage | null>(null);
  const [sending, setSending] = useState(false);
  const [loading, setLoading] = useState(false);
  const [liveSubscribed, setLiveSubscribed] = useState(false);

  const [lightbox, setLightbox] = useState<LightboxState | null>(null);
  const [screenshotCache, setScreenshotCache] = useState<Record<string, CachedScreenshot>>({});
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  const feedRef = useRef<HTMLDivElement | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const inflightScreenshotsRef = useRef<Set<string>>(new Set());

  const disabledReason = isGuest
    ? isEn
      ? 'Guest accounts are read-only and cannot send chat messages or upload screenshots.'
      : '访客账号仅可浏览记录，禁止发送聊天消息或上传截图。'
    : browsingMode
      ? isEn
        ? 'Browsing Mode is active. Turn off Browsing Mode in the top bar to send messages or upload screenshots.'
        : '当前已开启只读浏览模式，关闭顶栏浏览模式后即可发言与上传截图。'
      : '';

  async function loadHistory() {
    setLoading(true);
    try {
      const res = await socket.request('ext.social.chat.history', { payload: { limit: 120 } }, 8000);
      const p = asRec(res.payload);
      const parsed = asArr(p.messages ?? p.items ?? p.history)
        .map((m, i) => parseChatMessage(m, i))
        .filter((m): m is ChatMessage => m !== null);
      setMessages((prev) => mergeMessages(prev.length > 0 ? [] : prev, parsed));
      if (Array.isArray(p.players)) {
        const pl = parsePlayersList(p.players);
        setPlayers(pl);
        setOnlineCount(asNum(p.onlineCount, pl.length));
      } else if (p.onlineCount !== undefined) {
        setOnlineCount(asNum(p.onlineCount, 0));
      }
      if (p.maxPlayers !== undefined) {
        setMaxPlayers(asNum(p.maxPlayers, 0));
      }
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  async function loadPlayers() {
    try {
      const res = await socket.request('ext.social.players.list', { payload: {} }, 6000);
      const p = asRec(res.payload);
      const pl = parsePlayersList(p.players ?? p.list);
      setPlayers(pl);
      setOnlineCount(asNum(p.onlineCount, pl.length));
      if (p.maxPlayers !== undefined) {
        setMaxPlayers(asNum(p.maxPlayers, 0));
      }
    } catch {
      // Keep last known roster if temporary fetch error occurs
    }
  }

  async function refreshAll() {
    await Promise.all([loadHistory(), loadPlayers()]);
  }

  // Ref-counted subscription to ext.social:chat:live strictly while mounted
  useEffect(() => {
    let active = true;
    const unsubTopic = socket.subscribeTopic(CHAT_TOPIC, { wantBinary: false });
    setLiveSubscribed(socket.isOpen);
    void refreshAll();

    const offStatus = socket.onStatus((st) => {
      if (!active) return;
      if (st === 'open') {
        setLiveSubscribed(true);
        void refreshAll();
      } else if (st === 'closed') {
        setLiveSubscribed(false);
      }
    });

    const offText = socket.onText((msg) => {
      if (!active) return;
      if (msg.type === 'ext.social.chat.message') {
        const p = asRec(msg.payload);
        const rawMsg = p.message && typeof p.message === 'object' ? p.message : p;
        const parsed = parseChatMessage(rawMsg);
        if (parsed) {
          setMessages((prev) => mergeMessages(prev, [parsed]));
        }
      } else if (msg.type === 'ext.social.players.update') {
        const p = asRec(msg.payload);
        const pl = parsePlayersList(p.players ?? p.list);
        setPlayers(pl);
        setOnlineCount(asNum(p.onlineCount, pl.length));
        if (p.maxPlayers !== undefined) {
          setMaxPlayers(asNum(p.maxPlayers, 0));
        }
      }
    });

    return () => {
      active = false;
      offStatus();
      offText();
      unsubTopic();
    };
  }, []);

  // Close lightbox on Escape
  useEffect(() => {
    if (!lightbox) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setLightbox(null);
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [lightbox]);

  const counts = useMemo(() => {
    let game = 0;
    let web = 0;
    let screenshot = 0;
    let system = 0;
    for (const m of messages) {
      if (m.source === 'game') game++;
      else if (m.source === 'system') system++;
      else if (m.source === 'screenshot' || m.attachmentId) screenshot++;
      else web++;
    }
    return { all: messages.length, game, web, screenshot, system };
  }, [messages]);

  const filteredMessages = useMemo(() => {
    if (sourceFilter === 'all') return messages;
    if (sourceFilter === 'screenshot') {
      return messages.filter((m) => m.source === 'screenshot' || Boolean(m.attachmentId));
    }
    return messages.filter((m) => m.source === sourceFilter);
  }, [messages, sourceFilter]);

  // Auto-scroll chat feed to bottom when new messages arrive
  useEffect(() => {
    if (!autoScroll || !feedRef.current) return;
    const el = feedRef.current;
    el.scrollTop = el.scrollHeight;
  }, [filteredMessages.length, autoScroll]);

  const filteredPlayers = useMemo(() => {
    const q = playerQuery.trim().toLowerCase();
    const list = q
      ? players.filter(
          (p) =>
            p.name.toLowerCase().includes(q) ||
            String(p.dim).includes(q) ||
            (p.dimName || '').toLowerCase().includes(q)
        )
      : players;
    return [...list].sort((a, b) => {
      if (a.op !== b.op) return a.op ? -1 : 1;
      return a.name.localeCompare(b.name);
    });
  }, [players, playerQuery]);

  function handleSelectImageFile(file: File) {
    if (!canSend) {
      setNotice(disabledReason);
      return;
    }
    const mime = (file.type || '').toLowerCase().trim();
    if (!ALLOWED_IMAGE_MIMES.has(mime)) {
      setErr(
        isEn
          ? `Unsupported image format (${mime || 'unknown'}). Allowed: PNG, JPEG, WEBP.`
          : `不支持的图片格式（${mime || '未知'}），仅允许 PNG / JPEG / WEBP。`
      );
      return;
    }
    if (file.size <= 0) {
      setErr(isEn ? 'Selected image file is empty.' : '所选图片文件为空。');
      return;
    }
    if (file.size > MAX_SCREENSHOT_BYTES) {
      setErr(
        isEn
          ? `Screenshot is ${formatBytes(file.size)}, exceeding the 1.50 MiB limit.`
          : `截图体积为 ${formatBytes(file.size)}，超出单张 1.50 MiB 上限，请压缩后再上传。`
      );
      return;
    }

    const reader = new FileReader();
    reader.onload = () => {
      const result = typeof reader.result === 'string' ? reader.result : '';
      const commaIdx = result.indexOf(',');
      const dataBase64 = sanitizeBase64(commaIdx >= 0 ? result.slice(commaIdx + 1) : result);
      const safeMime = sanitizeImageMime(mime);
      if (!dataBase64) {
        setErr(isEn ? 'Failed to decode image data.' : '图片编码读取失败。');
        return;
      }
      const stamp = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
      const fallbackName = `screenshot-${stamp}.${extForMime(safeMime)}`;
      const cleanName = (file.name || '').trim() || fallbackName;
      setStagedImage({
        filename: cleanName,
        mimeType: safeMime,
        dataBase64,
        previewUrl: buildSafeImageDataUri(safeMime, dataBase64),
        sizeBytes: file.size
      });
      setErr('');
      setNotice(
        isEn
          ? `Image "${cleanName}" ready (${formatBytes(file.size)}). Add an optional caption and click Send.`
          : `已就绪截图「${cleanName}」（${formatBytes(file.size)}），可输入配文后按回车或点击发送。`
      );
    };
    reader.onerror = () => {
      setErr(isEn ? 'Failed to read selected image file.' : '读取本地图片文件失败。');
    };
    reader.readAsDataURL(file);
  }

  function handleFileInputChange(e: Event) {
    const input = e.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (file) handleSelectImageFile(file);
  }

  function handleInputPaste(e: ClipboardEvent) {
    if (!canSend) return;
    const dt = e.clipboardData;
    if (!dt) return;
    let imgFile: File | null = null;
    if (dt.items && dt.items.length > 0) {
      for (let i = 0; i < dt.items.length; i++) {
        const item = dt.items[i];
        if (item.kind === 'file' && item.type.startsWith('image/')) {
          imgFile = item.getAsFile();
          if (imgFile) break;
        }
      }
    }
    if (!imgFile && dt.files && dt.files.length > 0) {
      for (let i = 0; i < dt.files.length; i++) {
        if (dt.files[i].type.startsWith('image/')) {
          imgFile = dt.files[i];
          break;
        }
      }
    }
    if (imgFile) {
      e.preventDefault();
      handleSelectImageFile(imgFile);
    }
  }

  async function handleSend() {
    if (!canSend || sending) return;
    const text = draft.trim().slice(0, MAX_MESSAGE_LEN);

    if (stagedImage) {
      setSending(true);
      setErr('');
      try {
        const res = await socket.request(
          'ext.social.screenshot.upload',
          {
            payload: {
              filename: stagedImage.filename,
              mimeType: stagedImage.mimeType,
              dataBase64: stagedImage.dataBase64,
              caption: text
            }
          },
          15000
        );
        const p = asRec(res.payload);
        const uploadedId = asStr(p.attachmentId, '');
        if (uploadedId) {
          setScreenshotCache((prev) => ({
            ...prev,
            [uploadedId]: {
              loading: false,
              found: true,
              expired: false,
              mimeType: stagedImage.mimeType,
              dataBase64: stagedImage.dataBase64,
              filename: stagedImage.filename,
              sender: currentUserName || '',
              uploadedAt: Date.now()
            }
          }));
        }
        if (p.message && typeof p.message === 'object') {
          const parsed = parseChatMessage(p.message);
          if (parsed) setMessages((prev) => mergeMessages(prev, [parsed]));
        }
        setStagedImage(null);
        setDraft('');
        setNotice(isEn ? 'Screenshot uploaded and shared.' : '截图已上传并发送至聊天频道。');
      } catch (ex) {
        setErr((ex as Error).message);
      } finally {
        setSending(false);
      }
      return;
    }

    if (!text) return;
    setSending(true);
    setErr('');
    try {
      const res = await socket.request('ext.social.chat.send', { payload: { text } }, 8000);
      const p = asRec(res.payload);
      if (p.message && typeof p.message === 'object') {
        const parsed = parseChatMessage(p.message);
        if (parsed) setMessages((prev) => mergeMessages(prev, [parsed]));
      }
      setDraft('');
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setSending(false);
    }
  }

  async function fetchInlineScreenshot(msg: ChatMessage, force = false): Promise<CachedScreenshot | null> {
    const id = msg.attachmentId;
    if (!id) return null;
    if (!force && inflightScreenshotsRef.current.has(id)) return null;
    const fallbackName = msg.attachmentName || `${id}.png`;
    inflightScreenshotsRef.current.add(id);
    setScreenshotCache((prev) => {
      if (!force && prev[id] && (prev[id].found || prev[id].expired)) {
        return prev;
      }
      return {
        ...prev,
        [id]: {
          loading: true,
          found: false,
          expired: Boolean(msg.attachmentExpired),
          mimeType: 'image/png',
          dataBase64: '',
          filename: fallbackName,
          sender: msg.sender,
          uploadedAt: msg.ts
        }
      };
    });

    try {
      const res = await socket.request(
        'ext.social.screenshot.get',
        { payload: { attachmentId: id } },
        12000
      );
      const p = asRec(res.payload);
      const expired = asBool(p.expired, false);
      const mimeType = sanitizeImageMime(p.mimeType);
      const dataBase64 = sanitizeBase64(p.dataBase64);
      const found = asBool(p.found, Boolean(dataBase64));
      const filename = asStr(p.filename, fallbackName) || fallbackName;
      const sender = asStr(p.sender, msg.sender);
      const uploadedAt = asNum(p.uploadedAt, msg.ts);

      if (expired) {
        setMessages((prev) =>
          prev.map((m) => (m.attachmentId === id ? { ...m, attachmentExpired: true } : m))
        );
      }

      const entry: CachedScreenshot = {
        loading: false,
        found: found && Boolean(dataBase64),
        expired,
        mimeType,
        dataBase64,
        filename,
        sender,
        uploadedAt
      };
      setScreenshotCache((prev) => ({ ...prev, [id]: entry }));
      return entry;
    } catch (ex) {
      const entry: CachedScreenshot = {
        loading: false,
        found: false,
        expired: false,
        mimeType: 'image/png',
        dataBase64: '',
        filename: fallbackName,
        sender: msg.sender,
        uploadedAt: msg.ts,
        error: (ex as Error).message
      };
      setScreenshotCache((prev) => ({ ...prev, [id]: entry }));
      return entry;
    } finally {
      inflightScreenshotsRef.current.delete(id);
    }
  }

  // Automatically fetch inline image previews for all non-expired screenshot attachments in chat
  useEffect(() => {
    let dispatched = 0;
    for (const msg of filteredMessages) {
      if (!msg.attachmentId || msg.attachmentExpired) continue;
      if (screenshotCache[msg.attachmentId] || inflightScreenshotsRef.current.has(msg.attachmentId)) continue;
      void fetchInlineScreenshot(msg);
      dispatched++;
      if (dispatched >= 4) break;
    }
  }, [filteredMessages, screenshotCache]);

  async function openScreenshot(msg: ChatMessage) {
    if (!msg.attachmentId) return;
    const fallbackName = msg.attachmentName || `${msg.attachmentId}.png`;
    const cached = screenshotCache[msg.attachmentId];
    if (cached && !cached.loading && (cached.found || cached.expired)) {
      setLightbox({
        attachmentId: msg.attachmentId,
        attachmentName: fallbackName,
        loading: false,
        found: cached.found,
        expired: cached.expired,
        mimeType: cached.mimeType,
        dataBase64: cached.dataBase64,
        filename: cached.filename,
        sender: cached.sender,
        uploadedAt: cached.uploadedAt,
        error: cached.error || ''
      });
      return;
    }

    setLightbox({
      attachmentId: msg.attachmentId,
      attachmentName: fallbackName,
      loading: true,
      found: false,
      expired: Boolean(msg.attachmentExpired),
      mimeType: 'image/png',
      dataBase64: '',
      filename: fallbackName,
      sender: msg.sender,
      uploadedAt: msg.ts,
      error: ''
    });

    const entry = await fetchInlineScreenshot(msg, true);
    if (!entry) return;
    setLightbox((cur) =>
      cur && cur.attachmentId === msg.attachmentId
        ? {
            ...cur,
            loading: false,
            found: entry.found,
            expired: entry.expired,
            mimeType: entry.mimeType,
            dataBase64: entry.dataBase64,
            filename: entry.filename,
            sender: entry.sender,
            uploadedAt: entry.uploadedAt,
            error: entry.error || ''
          }
        : cur
    );
  }

  function handleKeyDown(e: KeyboardEvent) {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
      e.preventDefault();
      void handleSend();
    }
  }

  return (
    <div>
      {/* Top Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" style={liveSubscribed ? '' : 'background:var(--amber);box-shadow:0 0 8px var(--amber)'} />
            <Icon name="chat" size={18} />
            <span>{isEn ? 'Bidirectional Chat & Screenshots' : '双向聊天与截图共享'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Real-time Minecraft ↔ Web chat bridge, clipboard/file authenticated screenshot sharing (up to 1.5 MiB), and live player roster.'
              : '游戏内 ↔ 网页实时双向聊天桥接、支持剪贴板粘贴/选择上传认证截图（单张上限 1.5 MiB）及在线玩家实时定位。'}
          </div>
        </div>
        <div class="row" style="gap:8px">
          <span class={`gd-pill ${onlineCount > 0 ? 'pill-ok' : 'pill-warn'}`}>
            {isEn
              ? `Online ${onlineCount}${maxPlayers > 0 ? ` / ${maxPlayers}` : ''}`
              : `在线 ${onlineCount}${maxPlayers > 0 ? ` / ${maxPlayers}` : ''}`}
          </span>
          <span class={`badge ${liveSubscribed ? 'b-ok' : 'b-warn'}`}>
            {liveSubscribed ? (isEn ? 'LIVE' : '实时订阅') : isEn ? 'SYNCING' : '等待订阅'}
          </span>
          <button class="btn" disabled={loading} onClick={() => void refreshAll()}>
            <span class="row" style="gap:5px">
              <Icon name="refresh" size={14} />
              <span>{loading ? (isEn ? 'Refreshing…' : '刷新中…') : isEn ? 'Refresh' : '刷新'}</span>
            </span>
          </button>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--accent);border-left:3px solid var(--accent);background:var(--panel-alt);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:8px">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);border-left:3px solid var(--red);background:var(--panel-alt);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:8px">
          <span>{err}</span>
          <button class="btn btn-xs" onClick={() => setErr('')}>✕</button>
        </div>
      )}

      {/* 2-Column Responsive Layout (~70% Chat Feed Left, ~30% Online Players Right) */}
      <div style="display:flex;flex-wrap:wrap;gap:14px;align-items:stretch">
        {/* LEFT COLUMN: Chat Feed + Compose Bar (~70%) */}
        <div
          class="card"
          style="flex:7 1 520px;min-width:0;margin-bottom:0;display:flex;flex-direction:column;height:min(74vh,720px);min-height:480px;padding:14px 16px"
        >
          {/* Feed Filter Tabs + Auto-scroll toggle */}
          <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;border-bottom:1px solid var(--border);padding-bottom:10px;margin-bottom:10px">
            <div class="gd-tabbar" style="border-bottom:none;padding-bottom:0;margin-bottom:0">
              {(
                [
                  { id: 'all', zh: '全部', en: 'All', count: counts.all },
                  { id: 'game', zh: '游戏内', en: 'In-Game', count: counts.game },
                  { id: 'web', zh: '网页', en: 'Web', count: counts.web },
                  { id: 'screenshot', zh: '截图', en: 'Screenshots', count: counts.screenshot },
                  { id: 'system', zh: '系统', en: 'System', count: counts.system }
                ] as Array<{ id: SourceFilter; zh: string; en: string; count: number }>
              ).map((tab) => (
                <button
                  key={tab.id}
                  class={`gd-tab ${sourceFilter === tab.id ? 'active' : ''}`}
                  style="padding:5px 9px;font-size:0.92rem"
                  onClick={() => setSourceFilter(tab.id)}
                >
                  <span>{isEn ? tab.en : tab.zh}</span>
                  <span class="badge" style="font-size:0.85rem;padding:1px 6px">{tab.count}</span>
                </button>
              ))}
            </div>

            <button
              class={`btn btn-xs ${autoScroll ? 'active' : ''}`}
              onClick={() => setAutoScroll((v) => !v)}
              title={isEn ? 'Auto-scroll feed when new messages arrive' : '收到新消息时自动滚动至底部'}
            >
              {autoScroll
                ? isEn
                  ? 'Auto-scroll: ON'
                  : '自动滚底：开'
                : isEn
                  ? 'Auto-scroll: OFF'
                  : '自动滚底：关'}
            </button>
          </div>

          {/* Scrollable Message List */}
          <div
            ref={feedRef}
            style="flex:1;min-height:0;overflow-y:auto;display:flex;flex-direction:column;gap:8px;padding-right:4px"
          >
            {filteredMessages.length === 0 ? (
              <div class="muted" style="margin:auto;text-align:center;padding:36px 16px">
                {messages.length === 0
                  ? isEn
                    ? 'No chat history yet. Send a message below or speak in Minecraft to bridge messages live.'
                    : '暂无聊天记录。在下方发言或在游戏内聊天即可实时双向同步。'
                  : isEn
                    ? 'No messages match the selected source filter.'
                    : '当前来源筛选条件下暂无消息。'}
              </div>
            ) : (
              filteredMessages.map((msg) => {
                const meta = sourceMeta(msg.source, isEn);
                const isSelf = Boolean(currentUserName && msg.sender === currentUserName && msg.source !== 'system');
                const isSystem = msg.source === 'system';

                return (
                  <div
                    key={msg.id}
                    style={`background:${isSystem ? 'var(--accent-dim)' : isSelf ? 'var(--panel-alt)' : 'var(--slot-bg)'};border:1px solid ${isSystem ? 'rgba(240,173,56,0.42)' : isSelf ? 'var(--border-strong)' : 'var(--border)'};border-left:3px solid ${meta.accent};border-radius:3px;padding:8px 11px`}
                  >
                    <div class="row" style="gap:6px;margin-bottom:4px;justify-content:space-between">
                      <div class="row" style="gap:6px">
                        <span class={`badge ${meta.badgeCls}`} style="font-size:0.85rem;padding:1px 6px">
                          {meta.label}
                        </span>
                        <span
                          style={`font-weight:700;font-size:0.95rem;color:${isSystem ? 'var(--amber)' : isSelf ? 'var(--cyan)' : 'var(--text)'}`}
                        >
                          {formatSenderName(msg.sender, isSystem, isEn)}
                        </span>
                        {msg.role && msg.role.toUpperCase() === 'OP' && (
                          <span class="badge b-info" style="font-size:0.85rem;padding:0px 5px">
                            {labelRole(lang, msg.role)}
                          </span>
                        )}
                      </div>
                      <span class="muted mono-sm" style="font-size:0.85rem" title={formatDateTime(msg.ts)}>
                        {formatTime(msg.ts)}
                      </span>
                    </div>

                    {msg.text &&
                      !(
                        msg.attachmentId &&
                        !msg.attachmentExpired &&
                        (msg.text.trim() === `[截图] ${msg.attachmentName}` ||
                          msg.text.trim() === `[Screenshot] ${msg.attachmentName}`)
                      ) && (
                        <div
                          style={`font-size:1rem;line-height:1.45;white-space:pre-wrap;word-break:break-word;overflow-wrap:anywhere;color:${isSystem ? 'var(--amber)' : 'var(--text)'}`}
                        >
                          {msg.text}
                        </div>
                      )}

                    {msg.attachmentId && (
                      <div style="margin-top:6px">
                        {msg.attachmentExpired ? (
                          <span
                            class="badge"
                            style="color:var(--muted);border-style:dashed;display:inline-flex;align-items:center;gap:5px;padding:3px 9px"
                          >
                            <ImageIcon size={13} />
                            <span>
                              {isEn ? 'Screenshot expired & cleaned' : '截图已过期清理'}
                              {msg.attachmentName ? ` (${msg.attachmentName})` : ''}
                            </span>
                          </span>
                        ) : (
                          (() => {
                            const cached = screenshotCache[msg.attachmentId];
                            if (cached && cached.found && cached.dataBase64) {
                              const safeSrc = buildSafeImageDataUri(cached.mimeType, cached.dataBase64);
                              if (!safeSrc) return null;
                              return (
                                <div style="display:inline-flex;flex-direction:column;gap:4px;max-width:100%">
                                  <img
                                    src={safeSrc}
                                    alt={msg.attachmentName || msg.attachmentId}
                                    title={isEn ? 'Click to view full size' : '点击查看大图'}
                                    onClick={() => void openScreenshot(msg)}
                                    onLoad={() => {
                                      if (autoScroll && feedRef.current) {
                                        feedRef.current.scrollTop = feedRef.current.scrollHeight;
                                      }
                                    }}
                                    style="display:block;max-width:min(380px,100%);max-height:280px;width:auto;height:auto;padding:3px;border-radius:3px;border:1px solid var(--border-strong);background:var(--slot-bg);box-shadow:inset 1px 1px 0 var(--bevel-hi),inset -1px -1px 0 var(--bevel-lo);cursor:zoom-in;object-fit:contain"
                                  />
                                </div>
                              );
                            }
                            if (!cached || cached.loading) {
                              return (
                                <div
                                  class="muted"
                                  style="display:inline-flex;align-items:center;gap:6px;padding:10px 14px;border-radius:3px;border:1px dashed var(--border-strong);background:var(--panel-alt);font-size:0.88rem"
                                >
                                  <ImageIcon size={14} />
                                  <span>{isEn ? 'Loading image…' : '正在加载图片…'}</span>
                                </div>
                              );
                            }
                            return (
                              <button
                                class="btn btn-xs"
                                style="display:inline-flex;align-items:center;gap:6px;border-color:var(--border-strong);color:var(--cyan)"
                                onClick={() => void fetchInlineScreenshot(msg, true)}
                              >
                                <ImageIcon size={13} />
                                <span>{isEn ? 'Reload Image' : '重新加载图片'}</span>
                              </button>
                            );
                          })()
                        )}
                      </div>
                    )}
                  </div>
                );
              })
            )}
          </div>

          {/* Compose Area */}
          <div style="border-top:1px solid var(--border);padding-top:10px;margin-top:10px">
            {!canSend && (
              <div
                class="muted"
                style="font-size:0.88rem;margin-bottom:8px;padding:6px 10px;border-radius:3px;background:var(--accent-dim);border:1px solid rgba(240,173,56,0.42);border-left:3px solid var(--amber);color:var(--amber)"
              >
                {disabledReason}
              </div>
            )}

            {/* Staged Image Preview Bar */}
            {stagedImage && (
              <div
                class="gd-list-row"
                style="margin-bottom:8px;border-color:var(--accent);border-left:3px solid var(--accent);background:var(--panel-alt);border-radius:3px"
              >
                <div class="row" style="gap:10px;min-width:0;flex:1">
                  <img
                    src={stagedImage.previewUrl}
                    alt={stagedImage.filename}
                    style="width:44px;height:44px;object-fit:cover;border-radius:3px;border:1px solid var(--border-strong);background:var(--slot-bg);flex-shrink:0"
                  />
                  <div style="min-width:0">
                    <div style="font-size:0.92rem;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                      {stagedImage.filename}
                    </div>
                    <div class="muted mono-sm" style="font-size:0.85rem">
                      {stagedImage.mimeType} · {formatBytes(stagedImage.sizeBytes)} / 1.50 MiB
                    </div>
                  </div>
                </div>
                <button
                  type="button"
                  class="btn btn-xs danger"
                  disabled={sending}
                  onClick={() => setStagedImage(null)}
                >
                  {isEn ? 'Remove' : '取消图片'}
                </button>
              </div>
            )}

            <div class="row" style="gap:8px;flex-wrap:nowrap">
              <input
                ref={fileInputRef}
                type="file"
                accept="image/png,image/jpeg,image/webp"
                style="display:none"
                onChange={handleFileInputChange}
              />

              <button
                type="button"
                class="btn"
                disabled={!canSend || sending}
                title={
                  !canSend
                    ? disabledReason
                    : isEn
                      ? 'Upload PNG/JPEG/WEBP screenshot (<= 1.5 MiB), or paste directly in input'
                      : '上传 PNG/JPEG/WEBP 截图（上限 1.5 MiB），也可在输入框直接 Ctrl+V 粘贴'
                }
                onClick={() => fileInputRef.current?.click()}
                style="display:inline-flex;align-items:center;gap:5px;white-space:nowrap"
              >
                <ImageIcon size={14} />
                <span>{isEn ? 'Screenshot' : '上传截图'}</span>
              </button>

              <div style="position:relative;flex:1;min-width:0;display:flex">
                <input
                  type="text"
                  style="width:100%;padding-right:58px"
                  maxLength={MAX_MESSAGE_LEN}
                  disabled={!canSend || sending}
                  title={!canSend ? disabledReason : undefined}
                  placeholder={
                    !canSend
                      ? isEn
                        ? 'Read-only mode'
                        : '当前为只读状态'
                      : stagedImage
                        ? isEn
                          ? 'Optional caption for screenshot (Enter to upload)…'
                          : '可选：输入截图配文（按回车立即上传）…'
                        : isEn
                          ? 'Type message (Enter to send, Ctrl+V to paste screenshot)…'
                          : '输入消息（回车发送，支持 Ctrl+V 直接粘贴截图）…'
                  }
                  value={draft}
                  onInput={(e) => setDraft((e.target as HTMLInputElement).value.slice(0, MAX_MESSAGE_LEN))}
                  onKeyDown={handleKeyDown}
                  onPaste={handleInputPaste}
                />
                <span
                  class="mono-sm"
                  style={`position:absolute;right:9px;top:50%;transform:translateY(-50%);font-size:0.85rem;pointer-events:none;color:${draft.length >= MAX_MESSAGE_LEN ? 'var(--red)' : draft.length >= 260 ? 'var(--amber)' : 'var(--muted)'}`}
                >
                  {draft.length}/{MAX_MESSAGE_LEN}
                </span>
              </div>

              <button
                type="button"
                class="btn primary"
                disabled={!canSend || sending || (!draft.trim() && !stagedImage)}
                title={!canSend ? disabledReason : undefined}
                onClick={() => void handleSend()}
                style="display:inline-flex;align-items:center;gap:5px;white-space:nowrap"
              >
                <SendIcon size={14} />
                <span>
                  {sending
                    ? isEn
                      ? 'Sending…'
                      : '发送中…'
                    : stagedImage
                      ? isEn
                        ? 'Upload'
                        : '发送截图'
                      : isEn
                        ? 'Send'
                        : '发送'}
                </span>
              </button>
            </div>
          </div>
        </div>

        {/* RIGHT COLUMN: Online Players Sidebar (~30%) */}
        <div
          class="card"
          style="flex:3 1 260px;min-width:250px;margin-bottom:0;display:flex;flex-direction:column;height:min(74vh,720px);min-height:360px;padding:14px 15px"
        >
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <div class="row" style="gap:6px">
              <Icon name="users" size={16} />
              <h3 style="margin:0;font-size:1.07rem">{isEn ? 'Online Players' : '在线玩家'}</h3>
            </div>
            <span class="gd-pill pill-ok">
              {onlineCount}
              {maxPlayers > 0 ? ` / ${maxPlayers}` : ''}
            </span>
          </div>

          {players.length > 5 && (
            <input
              type="text"
              style="width:100%;margin-bottom:10px;padding:6px 9px;font-size:0.92rem"
              placeholder={isEn ? 'Filter player or DIM…' : '筛选玩家名或维度…'}
              value={playerQuery}
              onInput={(e) => setPlayerQuery((e.target as HTMLInputElement).value)}
            />
          )}

          <div style="flex:1;min-height:0;overflow-y:auto;display:flex;flex-direction:column;gap:8px;padding-right:2px">
            {filteredPlayers.length === 0 ? (
              <div class="muted" style="margin:auto;text-align:center;padding:28px 10px">
                {players.length === 0
                  ? isEn
                    ? 'No players currently online in-game.'
                    : '当前游戏服务端暂无在线玩家。'
                  : isEn
                    ? 'No players match filter.'
                    : '没有匹配的在线玩家。'}
              </div>
            ) : (
              filteredPlayers.map((player) => {
                const canFocus =
                  player.hasCoords &&
                  player.x !== undefined &&
                  player.y !== undefined &&
                  player.z !== undefined;

                return (
                  <div
                    key={player.uuid || player.name}
                    class="gd-list-row"
                    style={`flex-direction:column;align-items:stretch;gap:6px;padding:9px 10px;border-radius:3px;border-left:3px solid ${player.op ? 'var(--accent)' : 'var(--green)'}`}
                  >
                    <div class="row" style="justify-content:space-between;gap:6px">
                      <div class="row" style="gap:5px;min-width:0">
                        <span
                          class="gd-live-dot"
                          style="width:6px;height:6px;flex-shrink:0"
                        />
                        <span style="font-weight:700;font-size:1rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                          {player.name}
                        </span>
                        {player.op && (
                          <span class="badge b-info" style="font-size:0.85rem;padding:1px 5px">
                            {labelRole(lang, 'OP', true)}
                          </span>
                        )}
                      </div>
                      <span class={pingPillClass(player.ping)} style="font-size:0.85rem;padding:1px 6px">
                        {player.ping} ms
                      </span>
                    </div>

                    <div class="row" style="justify-content:space-between;gap:6px">
                      <span class="badge" style="font-size:0.85rem">
                        {formatDimShort(player.dim, player.dimName, isEn)}
                      </span>
                      {player.gameMode && (
                        <span class="muted mono-sm" style="font-size:0.85rem">
                          {formatGameMode(player.gameMode, isEn)}
                        </span>
                      )}
                    </div>

                    {canFocus && (
                      <div
                        class="row"
                        style="justify-content:space-between;gap:6px;padding-top:5px;border-top:1px dashed var(--border)"
                      >
                        <span class="muted mono-sm" style="font-size:0.85rem">
                          {Math.round(player.x!)}, {Math.round(player.y!)}, {Math.round(player.z!)}
                        </span>
                        {onFocusInRts && (
                          <button
                            type="button"
                            class="btn btn-xs"
                            style="border-color:rgba(56,189,248,0.5);color:var(--cyan)"
                            onClick={() =>
                              onFocusInRts({
                                dim: player.dim,
                                x: Math.round(player.x!),
                                y: Math.round(player.y!),
                                z: Math.round(player.z!),
                                label: player.name
                              })
                            }
                          >
                            {isEn ? '🎯 3D Focus' : '🎯 3D 定位'}
                          </button>
                        )}
                      </div>
                    )}
                  </div>
                );
              })
            )}
          </div>

          <div class="muted" style="font-size:0.85rem;margin-top:10px;padding-top:8px;border-top:1px solid var(--border)">
            {isEn
              ? 'Coordinates are shown for OP / self only. Screenshots are authenticated & kept up to 30 FIFO slots.'
              : '仅管理员或本人可见玩家坐标；截图需认证访问，服务端按 FIFO 最多保留 30 张。'}
          </div>
        </div>
      </div>

      {/* Authenticated Screenshot Lightbox Modal */}
      {lightbox && (
        <div
          class="ae-modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-label={lightbox.filename}
          onClick={(e) => {
            if (e.target === e.currentTarget) setLightbox(null);
          }}
        >
          <div class="ae-modal" style="max-width:920px">
            <div class="row" style="justify-content:space-between;margin-bottom:12px">
              <div style="min-width:0">
                <div style="font-weight:700;font-size:1.07rem;color:var(--accent);overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                  {lightbox.filename}
                </div>
                <div class="muted" style="font-size:0.88rem">
                  {isEn ? 'Shared by' : '分享者'}: <strong>{lightbox.sender || '—'}</strong> ·{' '}
                  {formatDateTime(lightbox.uploadedAt)}
                </div>
              </div>
              <div class="row" style="gap:6px">
                {lightbox.found && lightbox.dataBase64 && (
                  <button
                    type="button"
                    class="btn btn-xs"
                    onClick={() => downloadBase64Image(lightbox.mimeType, lightbox.dataBase64, lightbox.filename)}
                  >
                    {isEn ? 'Download' : '下载原图'}
                  </button>
                )}
                <button type="button" class="btn btn-xs" onClick={() => setLightbox(null)}>
                  {isEn ? 'Close' : '关闭'} ✕
                </button>
              </div>
            </div>

            {lightbox.loading ? (
              <div class="muted" style="text-align:center;padding:48px 16px">
                {isEn ? 'Loading authenticated screenshot…' : '正在加载认证截图…'}
              </div>
            ) : lightbox.error ? (
              <div class="card" style="border-color:var(--red);color:var(--red);margin-bottom:0;text-align:center;padding:30px">
                {lightbox.error}
              </div>
            ) : lightbox.expired || !lightbox.found || !lightbox.dataBase64 ? (
              <div class="card" style="border-color:var(--amber);margin-bottom:0;text-align:center;padding:34px 18px">
                <div style="font-weight:700;color:var(--amber);margin-bottom:6px">
                  {lightbox.expired
                    ? isEn
                      ? 'Screenshot Expired'
                      : '截图已过期清理'
                    : isEn
                      ? 'Screenshot Not Found'
                      : '未找到该截图'}
                </div>
                <div class="muted" style="font-size:0.92rem">
                  {isEn
                    ? 'Older screenshots are automatically rotated once the 30-file server ring buffer is full.'
                    : '服务端按 FIFO 策略最多保留最近 30 张截图，超出上限的旧截图已被自动清理。'}
                </div>
              </div>
            ) : (
              <div style="display:flex;justify-content:center;background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;padding:10px">
                <img
                  src={buildSafeImageDataUri(lightbox.mimeType, lightbox.dataBase64)}
                  alt={lightbox.filename}
                  style="max-width:100%;max-height:68vh;object-fit:contain;border-radius:2px"
                />
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
