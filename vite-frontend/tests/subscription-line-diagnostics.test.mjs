import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { build } from "esbuild";
import { test } from "node:test";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const moduleUrl = new URL(`file://${path.join(root, "src/utils/subscription-line-diagnostics.ts")}`);
const bundled = await build({ entryPoints: [fileURLToPath(moduleUrl)], bundle: true, format: "esm", write: false });
const source = bundled.outputFiles[0].text;
const imported = await import(`data:text/javascript;base64,${Buffer.from(source).toString("base64")}`);

test("mixed active and stopped line fixtures render one row per normalized node/landing key", () => {
  const active = { nodeId: 10, landingId: null, subToken: "legacy-token" };
  const diagnostics = [
    { nodeId: 10, landingId: 0, includedByAggregate: true, excludeReason: null },
    { nodeId: 11, landingId: 42, includedByAggregate: false, excludeReason: "line_expired" },
  ];
  const rows = imported.mergeSubscriptionLineDiagnostics([active], diagnostics);
  assert.equal(rows.length, 2);
  assert.equal(rows[0].nodeId, 10);
  assert.equal(rows[1].excludeReason, "line_expired");
  assert.equal(rows.filter((row) => row.nodeId === 10).length, 1);
  assert.equal(rows.filter((row) => row.diagnosticAvailable && !row.includedByAggregate && ![active].some((line) => imported.subscriptionLineKey(line) === imported.subscriptionLineKey(row))).length, 1);
});

test("legacy backends without diagnostics keep active lines unknown rather than eligible", () => {
  const active = { nodeId: 2, landingId: 0 };
  const rows = imported.mergeSubscriptionLineDiagnostics([active], null);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].diagnosticAvailable, false);
  assert.equal(rows[0].includedByAggregate, null);
  assert.equal(imported.mergeSubscriptionLineDiagnostics([], null).length, 0);
});

test("both subscription views merge diagnostics and legacy lines by the shared key", async () => {
  for (const page of ["src/pages/my-sub.tsx", "src/pages/user.tsx"]) {
    const text = await readFile(path.join(root, page), "utf8");
    assert.match(text, /mergeSubscriptionLineDiagnostics/);
    assert.match(text, /subscriptionLineKey/);
  }
});
