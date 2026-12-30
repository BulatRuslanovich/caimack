// SPDX-License-Identifier: AGPL-3.0-only
// Run against the disposable localhost Caddy fixture only.
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { get as httpsGet } from "node:https";
import { gunzipSync } from "node:zlib";
import {
  network,
  ServerSession,
  syncAgent,
} from "../../desktop/app/server.mjs";

const url = new URL(process.env.FIXTURE_URL ?? "https://localhost:58443");
assert.equal(url.hostname, "localhost");
assert.equal(url.protocol, "https:");
const server = url.origin;
const path = "/api/sync/status";
const policy = {
  server,
  remote: true,
  generation: 0,
  agent: syncAgent(server),
};
const control = async (mode = "") => {
  const result = await fetch(new URL("/api/fixture?transport=" + mode, server));
  assert.equal(result.status, 200);
  return result.json();
};
async function responseBytes(path, encoding) {
  const response = await new Promise((resolve, reject) => {
    httpsGet(
      new URL(path, server),
      { headers: { "Accept-Encoding": encoding } },
      resolve,
    ).on("error", reject);
  });
  assert.equal(response.statusCode, 200);
  assert.equal(response.headers["content-encoding"] ?? "identity", encoding);
  const chunks = [];
  for await (const chunk of response) chunks.push(chunk);
  return Buffer.concat(chunks);
}

async function compareCompression() {
  const stage = new URL("/api/fixture?stage=like&mode=plain", server);
  assert.equal((await fetch(stage)).status, 200);
  for (const resource of ["snapshot", "state?catalogRevision=c1"]) {
    const path = "/api/sync/" + resource;
    stage.searchParams.set("mode", "plain");
    assert.equal((await fetch(stage)).status, 200);
    const plain = await responseBytes(path, "identity");
    const compressed = await responseBytes(path, "gzip");
    assert.deepEqual(gunzipSync(compressed), plain);
    assert.ok(compressed.length < plain.length);
    stage.searchParams.set("mode", "gzip");
    assert.equal((await fetch(stage)).status, 200);
    const upstream = await responseBytes(path, "gzip");
    assert.deepEqual(gunzipSync(upstream), plain);
    console.log(resource, {
      plain: plain.length,
      caddy: compressed.length,
      upstream: upstream.length,
    });
  }
}

const posts = [];
const jar = {
  get: async () => [],
  set: async () => posts.push("cookie"),
  flushStore: async () => {},
};
try {
  if (process.argv.includes("--untrusted")) {
    const session = new ServerSession({ server }, jar, {
      get: () => ({ id: "test" }),
    });
    await assert.rejects(
      session.request(path, { sync: { ...policy, userId: "test" } }),
      /certificate/,
    );
  } else {
    const env = { ...process.env };
    delete env.NODE_EXTRA_CA_CERTS;
    execFileSync(
      process.execPath,
      ["--use-bundled-ca", fileURLToPath(import.meta.url), "--untrusted"],
      { env },
    );
    await compareCompression();
    const { user } = await control();
    const session = new ServerSession({ server }, jar, {
      get: () => user,
      set: () => posts.push("account"),
    });
    const sync = { ...policy, userId: user.id };
    const get = () => session.json(path, { sync });
    assert.equal((await get()).userId, user.id);
    await assert.rejects(
      network("http://192.0.2.1", path, { lan: true }),
      /local address/,
    );
    await assert.rejects(
      network(server, "https://other.invalid/api/sync/status", { sync }),
      /Invalid server/,
    );
    await assert.rejects(
      network(server, "http://localhost/api/sync/status", { sync }),
      /HTTPS/,
    );
    for (const [mode, error] of [
      ["redirect", /redirected/],
      ["refreshRedirect", /redirected/],
      ["refreshOther", /another account/],
      ["refreshBusy", { status: 429, retryMs: 120000 }],
    ]) {
      await control(mode);
      await assert.rejects(get(), error);
      assert.deepEqual(posts, []);
    }
    await control();
    session.settings.server = "https://other.invalid";
    await assert.rejects(get(), /active account changed/);
    console.log(
      "HTTPS, untrusted CA, HTTP restrictions, redirects, refresh identity, Retry-After and server changes passed.",
    );
  }
} finally {
  policy.agent.destroy();
  if (!process.argv.includes("--untrusted")) await control();
}
