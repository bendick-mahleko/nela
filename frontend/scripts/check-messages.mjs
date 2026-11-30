// NF-11: all UI texts live in translation files. German is the only UI language for now; this
// check fails when a key used in the code (t("…") / getTranslations("…")) is missing from
// messages/de.json, so a text can't silently fall back to its key.
import { readFileSync, readdirSync, statSync } from "node:fs";
import { join } from "node:path";

const messages = JSON.parse(readFileSync(new URL("../messages/de.json", import.meta.url), "utf-8"));
const keys = (obj, prefix = "") =>
  Object.entries(obj).flatMap(([k, v]) => (v && typeof v === "object" ? keys(v, `${prefix}${k}.`) : [`${prefix}${k}`]));
const known = new Set(keys(messages));
const namespaces = new Set([...known].map((k) => k.split(".").slice(0, -1).join(".")));

const files = (dir) =>
  readdirSync(dir).flatMap((f) => {
    const p = join(dir, f);
    return statSync(p).isDirectory() ? files(p) : /\.tsx?$/.test(f) ? [p] : [];
  });

const missing = [];
for (const file of files(new URL("../src", import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, "$1"))) {
  const source = readFileSync(file, "utf-8");
  for (const [, ns] of source.matchAll(/(?:getTranslations|useTranslations)\(\s*"([^"]+)"\s*\)/g)) {
    if (!namespaces.has(ns)) missing.push(`${file}: namespace ${ns}`);
  }
}
if (missing.length) {
  console.error(`Missing in messages/de.json:\n${missing.join("\n")}`);
  process.exit(1);
}
console.log(`messages: ${known.size} keys in de.json`);
