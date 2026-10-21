const NUMBERS = new Map(["one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten"].map((word, index) => [word, String(index + 1)]));
const FILLER = new Set(["a", "an", "the", "please", "can", "could", "would", "you", "me", "my", "for", "on", "in", "to", "from", "some", ...NUMBERS.keys()]);

function words(value) {
  return value.normalize("NFKC").toLowerCase().replace(/\{[^{}]*\}/g, "").match(/[\p{L}\p{N}]+/gu) ?? [];
}

function keywords(value) {
  return new Set(words(value).filter((word) => !FILLER.has(word) && !/^\d+$/.test(word))
    .map((word) => word.length > 3 && word.endsWith("s") ? word.slice(0, -1) : word));
}

/** Deliberately limited, deterministic overlap matcher. It never asks a provider. */
export function mockMatch({ command, lessons }) {
  const none = { lesson_id: null, params: {}, confidence: 0 };
  if (/\b(?:not|never|don't|dont|cancel)\b/i.test(command)) return none;
  const commandWords = keywords(command);
  const ranked = lessons.map((lesson) => {
    const nameWords = keywords(lesson.name);
    const intersection = [...commandWords].filter((word) => nameWords.has(word)).length;
    const union = new Set([...commandWords, ...nameWords]).size;
    return { lesson, score: union ? intersection / union : 0 };
  }).sort((a, b) => b.score - a.score || a.lesson.lesson_id.localeCompare(b.lesson.lesson_id, "en"));
  const best = ranked[0];
  if (!best || best.score < 0.3 || (ranked[1] && best.score - ranked[1].score < 0.15)) return none;
  const params = {};
  if (best.lesson.params.some((param) => param.name === "qty" && param.type === "integer")) {
    const quantities = words(command).map((word) => NUMBERS.get(word) ?? (/^[1-9]\d{0,3}$/.test(word) ? word : null)).filter(Boolean);
    if (quantities.length === 1) params.qty = quantities[0];
  }
  return { lesson_id: best.lesson.lesson_id, params, confidence: Math.min(0.75, Math.round(best.score * 100) / 100) };
}

/** Legacy prompts keep their existing envelope; structured matching lives at /match. */
export function mockGenerate(prompt) {
  if (prompt.startsWith("Reply with JSON only:")) return { ok: true };
  if (prompt.startsWith("You help a phone automation")) return { action: "wait", reason: "Local mock recovery." };
  return { flowId: null, confidence: 0, slots: {} };
}
