import * as THREE from 'three';
import { RtsPaletteEntry } from './RtsBinaryDecoder';

export interface BlockFaceSlots {
  top: number;
  side: number;
  bottom: number;
}

const ATLAS_SIZE = 1024;
const TILE_SIZE = 16;
const GRID_COLS = ATLAS_SIZE / TILE_SIZE; // 64 cols x 64 rows = 4096 tiles
const MAX_SLOTS = GRID_COLS * GRID_COLS;
const MAX_CONCURRENT = 6;
const RETRY_204_MS = 12000;

/**
 * Dynamically packs client-synced 48x16 ([TOP | SIDE | BOTTOM]) block face strip PNGs into a single
 * 1024x1024 pixelated THREE.CanvasTexture (NearestFilter) for 1-draw-call-per-chunk Minecraft visuals.
 * Gracefully falls back to Slot 0 (solid white * MapColor) when uncached or offline, with zero 404 errors.
 */
export class RtsTextureAtlas {
  public readonly texture: THREE.CanvasTexture;
  public readonly gridCols = GRID_COLS;

  private readonly canvas: HTMLCanvasElement;
  private readonly ctx: CanvasRenderingContext2D;
  private readonly slotsByKey = new Map<string, BlockFaceSlots>();
  private readonly retryAfter = new Map<string, number>();
  private readonly inFlight = new Set<string>();
  private readonly queue: Array<{ paletteKey: string; bfaceKey: string }> = [];
  private nextSlot = 1; // Slot 0 reserved for solid white fallback
  private activeFetches = 0;
  private disposed = false;
  private updateTimer: number | null = null;
  private readonly onAtlasUpdated: () => void;

  constructor(onAtlasUpdated: () => void) {
    this.onAtlasUpdated = onAtlasUpdated;
    this.canvas = document.createElement('canvas');
    this.canvas.width = ATLAS_SIZE;
    this.canvas.height = ATLAS_SIZE;
    const ctx = this.canvas.getContext('2d');
    if (!ctx) throw new Error('Failed to create 2D canvas for RTS texture atlas');
    ctx.imageSmoothingEnabled = false;
    // Slot 0 = pure white (multiplied by MapColor in shader)
    ctx.fillStyle = '#ffffff';
    ctx.fillRect(0, 0, TILE_SIZE, TILE_SIZE);
    this.ctx = ctx;

    this.texture = new THREE.CanvasTexture(this.canvas);
    this.texture.magFilter = THREE.NearestFilter;
    this.texture.minFilter = THREE.NearestFilter;
    this.texture.generateMipmaps = false;
    this.texture.flipY = false;
    this.texture.colorSpace = THREE.SRGBColorSpace;
    this.texture.needsUpdate = true;
  }

  public getSlotsForKey(paletteKey: string): BlockFaceSlots {
    return this.slotsByKey.get(paletteKey) || { top: 0, side: 0, bottom: 0 };
  }

  public get loadedCount(): number {
    return this.slotsByKey.size;
  }

  public ensurePalette(palette: Map<number, RtsPaletteEntry>): void {
    if (this.disposed) return;
    const now = Date.now();
    palette.forEach((entry) => {
      if (!entry.key || this.slotsByKey.has(entry.key) || this.inFlight.has(entry.key)) return;
      const retryTs = this.retryAfter.get(entry.key) || 0;
      if (now < retryTs) return;
      const bfaceKey = toBlockFaceKey(entry.key);
      if (!bfaceKey) return;
      this.inFlight.add(entry.key);
      this.queue.push({ paletteKey: entry.key, bfaceKey });
    });
    this.pumpQueue();
  }

  private pumpQueue(): void {
    while (!this.disposed && this.activeFetches < MAX_CONCURRENT && this.queue.length > 0) {
      const item = this.queue.shift()!;
      this.activeFetches++;
      void this.fetchStrip(item.paletteKey, item.bfaceKey).finally(() => {
        this.activeFetches--;
        this.inFlight.delete(item.paletteKey);
        this.pumpQueue();
      });
    }
  }

  private async fetchStrip(paletteKey: string, bfaceKey: string): Promise<void> {
    if (this.disposed || this.nextSlot + 3 > MAX_SLOTS) return;
    try {
      const resp = await fetch(`/api/assets/icons?key=${encodeURIComponent(bfaceKey)}`);
      if (resp.status !== 200) {
        // 204 No Content -> not synced from a live client yet; silently retry later
        this.retryAfter.set(paletteKey, Date.now() + RETRY_204_MS);
        return;
      }
      const blob = await resp.blob();
      if (this.disposed || blob.size < 16) return;
      const img = await blobToImage(blob);
      if (this.disposed || img.width < 16 || img.height < 16) return;

      const topSlot = this.nextSlot++;
      const sideSlot = this.nextSlot++;
      const botSlot = this.nextSlot++;

      if (img.width >= 48) {
        this.drawTile(topSlot, img, 0, 0, 16, 16);
        this.drawTile(sideSlot, img, 16, 0, 16, 16);
        this.drawTile(botSlot, img, 32, 0, 16, 16);
      } else {
        this.drawTile(topSlot, img, 0, 0, img.width, img.height);
        this.drawTile(sideSlot, img, 0, 0, img.width, img.height);
        this.drawTile(botSlot, img, 0, 0, img.width, img.height);
      }

      this.slotsByKey.set(paletteKey, { top: topSlot, side: sideSlot, bottom: botSlot });
      this.texture.needsUpdate = true;
      this.scheduleNotify();
    } catch {
      this.retryAfter.set(paletteKey, Date.now() + RETRY_204_MS);
    }
  }

  private drawTile(slot: number, img: HTMLImageElement, sx: number, sy: number, sw: number, sh: number): void {
    const col = slot % GRID_COLS;
    const row = Math.floor(slot / GRID_COLS);
    const dx = col * TILE_SIZE;
    const dy = row * TILE_SIZE;
    this.ctx.clearRect(dx, dy, TILE_SIZE, TILE_SIZE);
    this.ctx.drawImage(img, sx, sy, sw, sh, dx, dy, TILE_SIZE, TILE_SIZE);
  }

  private scheduleNotify(): void {
    if (this.updateTimer !== null) return;
    this.updateTimer = window.setTimeout(() => {
      this.updateTimer = null;
      if (!this.disposed) this.onAtlasUpdated();
    }, 180);
  }

  public dispose(): void {
    this.disposed = true;
    if (this.updateTimer !== null) {
      window.clearTimeout(this.updateTimer);
      this.updateTimer = null;
    }
    this.queue.length = 0;
    this.inFlight.clear();
    this.slotsByKey.clear();
    this.texture.dispose();
  }
}

function toBlockFaceKey(paletteKey: string): string | null {
  if (paletteKey.startsWith('gt:mte:')) {
    const id = paletteKey.slice(7);
    return id ? `bface:gregtech:gt.blockmachines@${id}` : null;
  }
  if (paletteKey.includes('@')) {
    return `bface:${paletteKey}`;
  }
  return null;
}

function blobToImage(blob: Blob): Promise<HTMLImageElement> {
  return new Promise((resolve, reject) => {
    const url = URL.createObjectURL(blob);
    const img = new Image();
    img.onload = () => {
      URL.revokeObjectURL(url);
      resolve(img);
    };
    img.onerror = (err) => {
      URL.revokeObjectURL(url);
      reject(err);
    };
    img.src = url;
  });
}
