import { RequestError } from "./validation.js";

const encoder = new TextEncoder();
const decoder = new TextDecoder("utf-8", { fatal: true });
const denied = () => new RequestError(401, "A valid beta install token is required.");

async function signingKey(secret, usage) {
  // Exactly 32 random bytes encoded as hex; supplied only as a Worker secret/operator input.
  if (typeof secret !== "string" || !/^[a-f0-9]{64}$/i.test(secret)) {
    throw new RequestError(503, "Beta authentication is unavailable.");
  }
  const bytes = Uint8Array.from(secret.match(/../g), (pair) => parseInt(pair, 16));
  return crypto.subtle.importKey("raw", bytes, { name: "HMAC", hash: "SHA-256" }, false, [usage]);
}

function encode(bytes) {
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function decode(value) {
  if (!/^[A-Za-z0-9_-]+$/.test(value)) throw denied();
  const bytes = Uint8Array.from(atob(value.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));
  if (encode(bytes) !== value) throw denied(); // canonical base64url only
  return bytes;
}

function validateClaims(claims, now) {
  if (!claims || Array.isArray(claims) || Object.keys(claims).sort().join(",") !== "aud,exp,iat,id,v" ||
      claims.v !== 1 || claims.aud !== "echoflow-ai-beta" || typeof claims.id !== "string" || !/^beta-0[1-6]$/.test(claims.id) ||
      !Number.isSafeInteger(claims.iat) || !Number.isSafeInteger(claims.exp) || claims.iat < 0 ||
      claims.iat > now + 60 || claims.exp <= now || claims.exp <= claims.iat ||
      claims.exp - claims.iat > 30 * 86400) throw denied();
  return claims;
}

export async function verifyInstallToken(token, secret, now = Math.floor(Date.now() / 1000)) {
  const key = await signingKey(secret, "verify");
  try {
    if (typeof token !== "string" || token.length > 2048) throw denied();
    const parts = token.split(".");
    if (parts.length !== 2) throw denied();
    const payload = decode(parts[0]);
    const signature = decode(parts[1]);
    if (payload.length > 512 || signature.length !== 32 ||
        !await crypto.subtle.verify("HMAC", key, signature, encoder.encode(parts[0]))) throw denied();
    return validateClaims(JSON.parse(decoder.decode(payload)), now);
  } catch {
    throw denied(); // never expose token, decoded claims or crypto exceptions
  }
}

// Offline hand-issuance only. There is deliberately no issuance endpoint.
export async function signInstallToken(claims, secret, now = Math.floor(Date.now() / 1000)) {
  validateClaims(claims, now);
  const key = await signingKey(secret, "sign");
  const payload = encode(encoder.encode(JSON.stringify(claims)));
  const signature = new Uint8Array(await crypto.subtle.sign("HMAC", key, encoder.encode(payload)));
  return `${payload}.${encode(signature)}`;
}
