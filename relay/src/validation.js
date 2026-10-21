export const MAX_MATCH_BYTES = 32 * 1024;
// Keep the legacy 30,000-character prompt contract, including JSON-escaped Unicode.
export const MAX_GENERATE_BYTES = 256 * 1024;

export class RequestError extends Error {
  constructor(status, message) {
    super(message);
    this.status = status;
  }
}

export async function readJson(request, maxBytes) {
  const length = request.headers.get("content-length");
  if (length !== null && (!/^\d+$/.test(length) || Number(length) > maxBytes)) {
    throw new RequestError(413, "Request is too large.");
  }
  const reader = request.body?.getReader();
  if (!reader) throw new RequestError(400, "Bad request.");
  const chunks = [];
  let size = 0;
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      size += value.byteLength;
      if (size > maxBytes) {
        await reader.cancel();
        throw new RequestError(413, "Request is too large.");
      }
      chunks.push(value);
    }
    const bytes = new Uint8Array(size);
    let offset = 0;
    for (const chunk of chunks) {
      bytes.set(chunk, offset);
      offset += chunk.byteLength;
    }
    return JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
  } catch (error) {
    if (error instanceof RequestError) throw error;
    throw new RequestError(400, "Bad request.");
  } finally {
    reader.releaseLock();
  }
}

const record = (value) => value !== null && typeof value === "object" && !Array.isArray(value);
const keysOnly = (value, keys) => Object.keys(value).every((key) => keys.includes(key));
const text = (value, max) => typeof value === "string" && value.trim().length > 0 && value.length <= max;
const identifier = (value) => typeof value === "string" && /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/.test(value);
const paramName = (value) => typeof value === "string" && /^[A-Za-z][A-Za-z0-9_]{0,31}$/.test(value) &&
  !["constructor", "prototype"].includes(value);

export function requireSafeScreen(safety) {
  if (!record(safety) || !keysOnly(safety, ["screen"]) || safety.screen !== "SAFE") {
    throw new RequestError(403, "AI help is not allowed on this screen.");
  }
}

/** Strict public input schema. No arbitrary provider parameters or extra screen data. */
export function validateMatch(body) {
  if (!record(body) || !keysOnly(body, ["command", "lessons", "safety"])) {
    throw new RequestError(400, "Bad match request.");
  }
  requireSafeScreen(body.safety);
  if (!text(body.command, 1000) || !Array.isArray(body.lessons) || body.lessons.length < 1 || body.lessons.length > 50) {
    throw new RequestError(400, "Bad match request.");
  }
  const ids = new Set();
  const lessons = body.lessons.map((lesson) => {
    if (!record(lesson) || !keysOnly(lesson, ["lesson_id", "name", "params"]) ||
        !identifier(lesson.lesson_id) || ids.has(lesson.lesson_id) || !text(lesson.name, 256) ||
        !Array.isArray(lesson.params) || lesson.params.length > 16) {
      throw new RequestError(400, "Bad lesson catalog.");
    }
    ids.add(lesson.lesson_id);
    const names = new Set();
    const params = lesson.params.map((param) => {
      if (!record(param) || !keysOnly(param, ["name", "type"]) || !paramName(param.name) ||
          names.has(param.name) || !["string", "integer"].includes(param.type)) {
        throw new RequestError(400, "Bad lesson parameters.");
      }
      names.add(param.name);
      return { name: param.name, type: param.type };
    });
    return { lesson_id: lesson.lesson_id, name: lesson.name.trim(), params };
  });
  return { command: body.command.trim(), lessons, safety: { screen: "SAFE" } };
}

export function parseMatchReply(raw, lessons) {
  if (typeof raw !== "string" || raw.length > 8192) throw new Error("Invalid match reply.");
  // Strip one enclosing fence; do not search arbitrary prose for a JSON substring.
  const trimmed = raw.trim();
  const fenced = /^```(?:json)?\s*([\s\S]*?)\s*```$/i.exec(trimmed);
  const result = JSON.parse(fenced ? fenced[1].trim() : trimmed);
  if (!record(result) || Object.keys(result).length !== 3 || !keysOnly(result, ["lesson_id", "params", "confidence"]) ||
      !record(result.params) || typeof result.confidence !== "number" ||
      !Number.isFinite(result.confidence) || result.confidence < 0 || result.confidence > 1) {
    throw new Error("Invalid match reply.");
  }
  if (result.lesson_id === null) {
    if (Object.keys(result.params).length || result.confidence !== 0) throw new Error("Invalid no-match reply.");
    return { lesson_id: null, params: {}, confidence: 0 };
  }
  const lesson = lessons.find((candidate) => candidate.lesson_id === result.lesson_id);
  if (!lesson) throw new Error("Unknown lesson.");
  const params = {};
  for (const [name, value] of Object.entries(result.params)) {
    const definition = lesson.params.find((param) => param.name === name);
    if (!definition || !text(value, 256) || value !== value.trim() ||
        (definition.type === "integer" && !/^[1-9]\d{0,3}$/.test(value))) {
      throw new Error("Invalid parameter.");
    }
    params[name] = value;
  }
  return { lesson_id: lesson.lesson_id, params, confidence: result.confidence };
}
