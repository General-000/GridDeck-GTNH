/**
 * Per-anchor persistent Fog-of-War terrain memory stored in browser IndexedDB (with safe memory fallback).
 * Records the highest explored block color per world (wx, wz) column so previously explored regions remain
 * dimmed on the 2D tactical minimap even after shrinking radius, disconnecting, or switching nodes.
 */

export interface FogColumn {
  y: number;
  rgb: number;
}

const DB_NAME = 'griddeck_rts_fog_v1';
const STORE_NAME = 'anchor_memory';
const MAX_STORED_COLS = 18000;

function openDb(): Promise<IDBDatabase | null> {
  if (typeof indexedDB === 'undefined') return Promise.resolve(null);
  return new Promise((resolve) => {
    try {
      const req = indexedDB.open(DB_NAME, 1);
      req.onupgradeneeded = () => {
        const db = req.result;
        if (!db.objectStoreNames.contains(STORE_NAME)) {
          db.createObjectStore(STORE_NAME);
        }
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => resolve(null);
    } catch {
      resolve(null);
    }
  });
}

export class RtsFogMemory {
  private readonly memory = new Map<string, FogColumn>();
  private anchorKey = '';
  private saveTimer: number | null = null;
  private disposed = false;

  public async loadForAnchor(anchorKey: string): Promise<Map<string, FogColumn>> {
    this.anchorKey = anchorKey;
    this.memory.clear();
    if (!anchorKey) return this.memory;
    const db = await openDb();
    if (!db || this.disposed) {
      db?.close();
      return this.memory;
    }
    try {
      const saved = await new Promise<Array<[string, number, number]> | null>((resolve) => {
        const tx = db.transaction(STORE_NAME, 'readonly');
        const store = tx.objectStore(STORE_NAME);
        const req = store.get(anchorKey);
        req.onsuccess = () => resolve((req.result as Array<[string, number, number]>) || null);
        req.onerror = () => resolve(null);
      });
      if (saved && Array.isArray(saved) && this.anchorKey === anchorKey) {
        for (const [k, y, rgb] of saved) {
          this.memory.set(k, { y, rgb });
        }
      }
    } catch {
      // ignore IDB errors gracefully
    } finally {
      db.close();
    }
    return this.memory;
  }

  public mergeLiveColumns(live: Map<string, FogColumn>): Map<string, FogColumn> {
    let changed = false;
    live.forEach((v, k) => {
      const prev = this.memory.get(k);
      if (!prev || prev.y !== v.y || prev.rgb !== v.rgb) {
        this.memory.set(k, v);
        changed = true;
      }
    });
    if (changed && this.anchorKey) {
      this.schedulePersist();
    }
    return this.memory;
  }

  public getAll(): Map<string, FogColumn> {
    return this.memory;
  }

  private schedulePersist(): void {
    if (this.saveTimer !== null || this.disposed) return;
    this.saveTimer = window.setTimeout(() => {
      this.saveTimer = null;
      void this.persistNow();
    }, 2000);
  }

  private async persistNow(): Promise<void> {
    if (this.disposed || !this.anchorKey || this.memory.size === 0) return;
    const db = await openDb();
    if (!db) return;
    try {
      const packed: Array<[string, number, number]> = [];
      let count = 0;
      this.memory.forEach((v, k) => {
        if (count++ < MAX_STORED_COLS) {
          packed.push([k, v.y, v.rgb]);
        }
      });
      await new Promise<void>((resolve) => {
        const tx = db.transaction(STORE_NAME, 'readwrite');
        tx.objectStore(STORE_NAME).put(packed, this.anchorKey);
        tx.oncomplete = () => resolve();
        tx.onerror = () => resolve();
      });
    } catch {
      // ignore quota/private-mode errors
    } finally {
      db.close();
    }
  }

  public dispose(): void {
    this.disposed = true;
    if (this.saveTimer !== null) {
      window.clearTimeout(this.saveTimer);
      this.saveTimer = null;
    }
    this.memory.clear();
  }
}
