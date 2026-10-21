// Operator-only offline tool: no network, files, dotenv, Cloudflare login or API key access.
// Supply the signing key through this process's environment in a private terminal.
import { signInstallToken } from "../src/install-tokens.js";

try {
  const [who, duration = "7"] = process.argv.slice(2);
  if (process.argv.length > 4 || !(who === "--all" || /^beta-0[1-6]$/.test(who ?? "")) ||
      !/^\d+$/.test(duration) || Number(duration) < 1 || Number(duration) > 30) throw new Error();
  const secret = process.env.INSTALL_TOKEN_SIGNING_KEY;
  delete process.env.INSTALL_TOKEN_SIGNING_KEY;
  const now = Math.floor(Date.now() / 1000);
  const ids = who === "--all" ? Array.from({ length: 6 }, (_, i) => `beta-0${i + 1}`) : [who];
  // Validate all inputs before printing any token. Output is itself a credential.
  const tokens = await Promise.all(ids.map((id) => signInstallToken({
    v: 1, aud: "echoflow-ai-beta", id, iat: now, exp: now + Number(duration) * 86400,
  }, secret, now)));
  for (let i = 0; i < ids.length; i++) process.stdout.write(`${ids[i]}\t${tokens[i]}\n`);
} catch {
  process.stderr.write("Issuance failed. Use --all or beta-01..beta-06 and 1..30 days, with a private 64-hex-character signing key.\n");
  process.exitCode = 1;
}
