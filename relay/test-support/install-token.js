import { signInstallToken } from "../src/install-tokens.js";

export const TEST_SIGNING_KEY = "ab".repeat(32);
const now = Math.floor(Date.now() / 1000);
export const TEST_INSTALL_TOKEN = await signInstallToken({
  v: 1, aud: "echoflow-ai-beta", id: "beta-01", iat: now, exp: now + 86400,
}, TEST_SIGNING_KEY, now);
