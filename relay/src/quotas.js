import { RequestError, readJson } from "./validation.js";

// One stable coordinator for every endpoint/install/edge. Changing this name resets caps.
export const QUOTA_OBJECT_NAME = "shared-daily-quotas";
export const QUOTA_TIMEOUT_MS = 1_000;
const RETENTION_MS = 2 * 24 * 60 * 60 * 1_000;
const unavailable = () => new RequestError(503, "AI help limits are unavailable.");
const positiveInteger = (value) => Number.isSafeInteger(value) && value > 0;
const hashPattern = /^[a-f0-9]{64}$/;

function validState(state, today) {
  if (!state || Object.keys(state).sort().join(",") !== "day,installs,total" ||
      typeof state.day !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(state.day) ||
      !Number.isFinite(Date.parse(state.day)) || new Date(state.day).toISOString().slice(0, 10) !== state.day ||
      state.day > today || !Number.isSafeInteger(state.total) || state.total < 0 ||
      !state.installs || Array.isArray(state.installs) || typeof state.installs !== "object") throw unavailable();
  const entries = Object.entries(state.installs);
  if (entries.length > 6 || entries.some(([key, count]) => !hashPattern.test(key) || !positiveInteger(count)) ||
      entries.reduce((sum, [, count]) => sum + count, 0) > state.total) throw unavailable();
}

// SQLite-backed Durable Object, using its transactional key/value API (not Workers KV).
// The plain class/fetch interface also lets offline tests inject storage without cloud APIs.
export class DailyQuotas {
  constructor(ctx) { this.storage = ctx.storage; }

  async fetch(request) {
    if (request.method !== "POST" || new URL(request.url).pathname !== "/reserve") return reply(404, { error: "Not found." });
    try {
      const input = await readJson(request, 512);
      if (!input || Object.keys(input).sort().join(",") !== "globalLimit,installHash,installLimit" ||
          !positiveInteger(input.globalLimit) ||
          (input.installHash === null ? input.installLimit !== null :
            typeof input.installHash !== "string" || !hashPattern.test(input.installHash) || !positiveInteger(input.installLimit))) throw unavailable();
      const result = await this.storage.transaction(async (txn) => {
        // Authoritative date is read inside the transaction, never supplied by a caller.
        const now = Date.now();
        const today = new Date(now).toISOString().slice(0, 10);
        let state = await txn.get("daily");
        if (state !== undefined) validState(state, today);
        if (state === undefined || state.day < today) state = { day: today, total: 0, installs: {} };
        if (state.total >= input.globalLimit) return { allowed: false, reason: "global" };
        const used = input.installHash === null ? 0 : state.installs[input.installHash] ?? 0;
        if (input.installHash !== null && used >= input.installLimit) return { allowed: false, reason: "install" };
        if (input.installHash !== null) {
          if (used === 0 && Object.keys(state.installs).length >= 6) throw unavailable();
          state.installs[input.installHash] = used + 1;
        }
        state.total++;
        // Both reservations commit together before the Worker can construct a provider client.
        await txn.put("daily", state);
        // SQLite includes storage operations in the active transaction. No allowUnconfirmed.
        await this.storage.setAlarm(now + RETENTION_MS);
        return { allowed: true };
      });
      return reply(200, result);
    } catch {
      // Never log or expose storage exceptions, hashes or request data.
      return reply(503, { error: "AI help limits are unavailable." });
    }
  }

  async alarm() {
    // A delayed alarm must not erase counts from a newer reservation.
    await this.storage.transaction(async (txn) => {
      const scheduled = await this.storage.getAlarm();
      if (scheduled !== null && scheduled > Date.now()) return;
      await txn.delete("daily");
      await this.storage.deleteAlarm();
    });
  }
}

export async function reserveQuota(env, install, timeoutMs = QUOTA_TIMEOUT_MS) {
  const globalLimit = env.PER_DAY === undefined ? 900 : Number(env.PER_DAY);
  const installLimit = install ? (env.PER_INSTALL_PER_DAY === undefined ? 25 : Number(env.PER_INSTALL_PER_DAY)) : null;
  if (!positiveInteger(globalLimit) || (install && !positiveInteger(installLimit)) || !env.QUOTAS) throw unavailable();
  const installHash = install ? await hashInstall(install.id) : null;
  const controller = new AbortController();
  let timer;
  try {
    const reservation = async () => {
      const stub = env.QUOTAS.get(env.QUOTAS.idFromName(QUOTA_OBJECT_NAME));
      const response = await stub.fetch("https://quota.internal/reserve", {
        method: "POST", headers: { "content-type": "application/json" },
        body: JSON.stringify({ globalLimit, installLimit, installHash }), signal: controller.signal,
      });
      if (response.status !== 200) throw unavailable();
      const result = await response.json();
      if (result?.allowed === true && Object.keys(result).join(",") === "allowed") return null;
      if (result?.allowed === false && Object.keys(result).sort().join(",") === "allowed,reason" &&
          ["global", "install"].includes(result.reason)) return result.reason;
      throw unavailable();
    };
    return await Promise.race([reservation(), new Promise((_, reject) => {
      timer = setTimeout(() => { controller.abort(); reject(unavailable()); }, timeoutMs);
    })]);
  } catch {
    throw unavailable();
  } finally { clearTimeout(timer); }
}

export async function hashInstall(id) {
  const bytes = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(id)));
  return [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function reply(status, body) {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
}
