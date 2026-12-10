const DB_NAME = 'f2livescoring-judge-v1';
const DB_VERSION = 1;
const STORE_KV = 'kv';
const STORE_OUTBOX = 'outbox';

const memoryKv = new Map<string, unknown>();
const memoryOutbox = new Map<string, unknown>();
// Track memory-only entries whose IDB write/delete failed (e.g. QuotaExceededError) so reads still see them (AUD2-9)
const failedKvWrites = new Set<string>();
const failedKvDeletes = new Set<string>();
const failedOutboxWrites = new Set<string>();
const failedOutboxDeletes = new Set<string>();

let dbPromise: Promise<IDBDatabase | null> | null = null;

function openDb(): Promise<IDBDatabase | null> {
  if (typeof indexedDB === 'undefined') {
    return Promise.resolve(null);
  }
  if (!dbPromise) {
    const opening = new Promise<IDBDatabase | null>((resolve) => {
      try {
        const req = indexedDB.open(DB_NAME, DB_VERSION);
        req.onupgradeneeded = () => {
          const db = req.result;
          if (!db.objectStoreNames.contains(STORE_KV)) {
            db.createObjectStore(STORE_KV);
          }
          if (!db.objectStoreNames.contains(STORE_OUTBOX)) {
            db.createObjectStore(STORE_OUTBOX, { keyPath: 'key' });
          }
        };
        req.onsuccess = () => {
          const db = req.result;
          db.onclose = () => {
            if (dbPromise === opening) dbPromise = null;
          };
          db.onversionchange = () => {
            try {
              db.close();
            } catch {
              // ignore
            }
            if (dbPromise === opening) dbPromise = null;
          };
          resolve(db);
        };
        req.onerror = () => {
          if (dbPromise === opening) dbPromise = null;
          resolve(null);
        };
        req.onblocked = () => {
          if (dbPromise === opening) dbPromise = null;
          resolve(null);
        };
      } catch {
        dbPromise = null;
        resolve(null);
      }
    });
    dbPromise = opening;
  }
  return dbPromise;
}

function handleTxException(err: unknown): void {
  if (err && typeof err === 'object' && 'name' in err && (err as { name: unknown }).name === 'InvalidStateError') {
    dbPromise = null;
  }
}

export async function kvGet<T>(key: string): Promise<T | null> {
  if (failedKvDeletes.has(key)) return null;
  if (failedKvWrites.has(key)) {
    return (memoryKv.get(key) as T | undefined) ?? null;
  }
  const db = await openDb();
  if (!db) {
    return (memoryKv.get(key) as T | undefined) ?? null;
  }
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE_KV, 'readonly');
      const req = tx.objectStore(STORE_KV).get(key);
      req.onsuccess = () => resolve((req.result as T | undefined) ?? null);
      req.onerror = () => resolve((memoryKv.get(key) as T | undefined) ?? null);
      tx.onabort = () => resolve((memoryKv.get(key) as T | undefined) ?? null);
    } catch (err) {
      handleTxException(err);
      resolve((memoryKv.get(key) as T | undefined) ?? null);
    }
  });
}

export async function kvSet<T>(key: string, value: T): Promise<void> {
  memoryKv.set(key, value);
  failedKvDeletes.delete(key);
  const db = await openDb();
  if (!db) {
    failedKvWrites.add(key);
    return;
  }
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE_KV, 'readwrite');
      tx.objectStore(STORE_KV).put(value, key);
      tx.oncomplete = () => {
        failedKvWrites.delete(key);
        resolve();
      };
      tx.onerror = () => {
        failedKvWrites.add(key);
        resolve();
      };
      tx.onabort = () => {
        failedKvWrites.add(key);
        resolve();
      };
    } catch (err) {
      handleTxException(err);
      failedKvWrites.add(key);
      resolve();
    }
  });
}

export async function kvDelete(key: string): Promise<void> {
  memoryKv.delete(key);
  failedKvWrites.delete(key);
  const db = await openDb();
  if (!db) {
    failedKvDeletes.add(key);
    return;
  }
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE_KV, 'readwrite');
      tx.objectStore(STORE_KV).delete(key);
      tx.oncomplete = () => {
        failedKvDeletes.delete(key);
        resolve();
      };
      tx.onerror = () => {
        failedKvDeletes.add(key);
        resolve();
      };
      tx.onabort = () => {
        failedKvDeletes.add(key);
        resolve();
      };
    } catch (err) {
      handleTxException(err);
      failedKvDeletes.add(key);
      resolve();
    }
  });
}

function mergeMemoryOutboxFallback<T extends { key: string }>(dbItems: T[]): T[] {
  if (failedOutboxWrites.size === 0 && failedOutboxDeletes.size === 0) {
    return dbItems;
  }
  const merged = new Map<string, T>();
  for (const item of dbItems) {
    if (!failedOutboxDeletes.has(item.key)) {
      merged.set(item.key, item);
    }
  }
  for (const key of failedOutboxWrites) {
    const mem = memoryOutbox.get(key) as T | undefined;
    if (mem) merged.set(key, mem);
  }
  return Array.from(merged.values());
}

export async function outboxGetAll<T extends { key: string }>(): Promise<T[]> {
  const db = await openDb();
  if (!db) {
    return Array.from(memoryOutbox.values()) as T[];
  }
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE_OUTBOX, 'readonly');
      const req = tx.objectStore(STORE_OUTBOX).getAll();
      req.onsuccess = () => resolve(mergeMemoryOutboxFallback((req.result as T[]) ?? []));
      req.onerror = () => resolve(Array.from(memoryOutbox.values()) as T[]);
      tx.onabort = () => resolve(Array.from(memoryOutbox.values()) as T[]);
    } catch (err) {
      handleTxException(err);
      resolve(Array.from(memoryOutbox.values()) as T[]);
    }
  });
}

export async function outboxPut<T extends { key: string }>(item: T): Promise<void> {
  memoryOutbox.set(item.key, item);
  failedOutboxDeletes.delete(item.key);
  const db = await openDb();
  if (!db) {
    failedOutboxWrites.add(item.key);
    return;
  }
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE_OUTBOX, 'readwrite');
      tx.objectStore(STORE_OUTBOX).put(item);
      tx.oncomplete = () => {
        failedOutboxWrites.delete(item.key);
        resolve();
      };
      tx.onerror = () => {
        failedOutboxWrites.add(item.key);
        resolve();
      };
      tx.onabort = () => {
        failedOutboxWrites.add(item.key);
        resolve();
      };
    } catch (err) {
      handleTxException(err);
      failedOutboxWrites.add(item.key);
      resolve();
    }
  });
}

export async function outboxDelete(key: string): Promise<void> {
  memoryOutbox.delete(key);
  failedOutboxWrites.delete(key);
  const db = await openDb();
  if (!db) {
    failedOutboxDeletes.add(key);
    return;
  }
  return new Promise((resolve) => {
    try {
      const tx = db.transaction(STORE_OUTBOX, 'readwrite');
      tx.objectStore(STORE_OUTBOX).delete(key);
      tx.oncomplete = () => {
        failedOutboxDeletes.delete(key);
        resolve();
      };
      tx.onerror = () => {
        failedOutboxDeletes.add(key);
        resolve();
      };
      tx.onabort = () => {
        failedOutboxDeletes.add(key);
        resolve();
      };
    } catch (err) {
      handleTxException(err);
      failedOutboxDeletes.add(key);
      resolve();
    }
  });
}

export async function clearMemoryForTests(): Promise<void> {
  memoryKv.clear();
  memoryOutbox.clear();
  failedKvWrites.clear();
  failedKvDeletes.clear();
  failedOutboxWrites.clear();
  failedOutboxDeletes.clear();
  dbPromise = null;
}
