// Regression test for the configurable Caddy log output destination.
//
// Renders the real Caddyfile with the caddy binary stubbed, checking that
// APPSMITH_CADDY_LOG_OUTPUT is applied and defaults to stdout. Run with:
//   node --test deploy/docker/tests/caddy-log-output.test.mjs

import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const GENERATOR = path.resolve(
  __dirname,
  "../fs/opt/appsmith/caddy-reconfigure.mjs",
);

function render(logOutput) {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "caddy-log-output-"));
  try {
    const wwwPath = path.join(tmp, "www");
    fs.mkdirSync(wwwPath, { recursive: true });
    const env = {
      ...process.env,
      TMP: tmp,
      WWW_PATH: wwwPath,
      _APPSMITH_CADDY: "true",
      APPSMITH_CUSTOM_DOMAIN: "",
    };
    delete env.APPSMITH_CADDY_LOG_OUTPUT;
    if (logOutput !== undefined) {
      env.APPSMITH_CADDY_LOG_OUTPUT = logOutput;
    }
    const result = spawnSync("node", [GENERATOR, "--no-finalize-index-html"], {
      encoding: "utf8",
      env,
    });
    assert.equal(
      result.status,
      0,
      `caddy-reconfigure.mjs failed:\n${result.stderr}\n${result.stdout}`,
    );
    const caddyfile = fs.readFileSync(path.join(tmp, "Caddyfile"), "utf8");
    const match = caddyfile.match(/^\s*output\s+(.+)$/m);
    assert.ok(match, "expected an output directive in the Caddyfile");
    return { logOutput: match[1].trim(), caddyfile };
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

test("defaults Caddy log output to stdout", () => {
  assert.equal(render(undefined).logOutput, "stdout");
  assert.equal(render("").logOutput, "stdout");
  assert.equal(render("   ").logOutput, "stdout");
});

test("supports a custom Caddy log output destination", () => {
  assert.equal(render("file /proc/1/fd/1").logOutput, "file /proc/1/fd/1");
  assert.equal(render("  file /proc/1/fd/1  ").logOutput, "file /proc/1/fd/1");
});
