import { DailyQuotas } from "../src/quotas.js";

// Serialized, rollback-capable storage fixture. Runtime tests separately exercise SQLite.
export class MemoryQuotaStorage {
  store = new Map();
  alarm = null;
  tail = Promise.resolve();
  failures = {};

  transaction(callback) {
    const run = this.tail.then(async () => {
      const draft = new Map(structuredClone([...this.store]));
      let alarm = this.alarm;
      const fail = (operation) => { if (this.failures[operation]) throw new Error("private storage detail"); };
      const txn = {
        async get(key) { fail("get"); return structuredClone(draft.get(key)); },
        async put(key, value) { fail("put"); draft.set(key, structuredClone(value)); },
        async delete(key) { fail("delete"); draft.delete(key); },
      };
      this.activeAlarm = {
        async set(value) { fail("alarm"); alarm = value; },
        async get() { return alarm; },
        async delete() { fail("alarm"); alarm = null; },
      };
      try {
        const result = await callback(txn);
        this.store.clear();
        for (const [key, value] of draft) this.store.set(key, value);
        this.alarm = alarm;
        return result;
      } finally { this.activeAlarm = undefined; }
    });
    this.tail = run.catch(() => {});
    return run;
  }

  setAlarm(value) { return this.activeAlarm.set(value); }
  getAlarm() { return this.activeAlarm.get(); }
  deleteAlarm() { return this.activeAlarm.delete(); }
}

export function quotaNamespace(storage = new MemoryQuotaStorage()) {
  const object = new DailyQuotas({ storage });
  return {
    storage, object, calls: 0,
    idFromName(name) { return name; },
    get(id) {
      if (id !== "shared-daily-quotas") throw new Error("Unexpected quota coordinator.");
      return { fetch: (url, init) => { this.calls++; return object.fetch(new Request(url, init)); } };
    },
  };
}

export function seedQuota(namespace, total, installs = {}, day = new Date().toISOString().slice(0, 10)) {
  namespace.storage.store.set("daily", { day, total, installs });
}
