// SPDX-License-Identifier: AGPL-3.0-only
import { lookup } from "node:dns/promises";
import { Agent as HttpAgent, request as http } from "node:http";
import { Agent as HttpsAgent, request as https } from "node:https";
import { BlockList, isIP } from "node:net";
import { Readable } from "node:stream";

export const origin = "https://caimack.desktop.invalid";
const authCookies = ["ms_access", "ms_refresh"];
const offlineStatuses = new Set([
  502, 503, 504, 520, 521, 522, 523, 524, 525, 526, 527, 530,
]);
const local = new BlockList();
for (const [address, prefix] of [
  ["10.0.0.0", 8],
  ["127.0.0.0", 8],
  ["169.254.0.0", 16],
  ["172.16.0.0", 12],
  ["192.168.0.0", 16],
])
  local.addSubnet(address, prefix, "ipv4");
for (const [address, prefix] of [
  ["fc00::", 7],
  ["fe80::", 10],
  ["::1", 128],
]) {
  local.addSubnet(address, prefix, "ipv6");
}

export class Unavailable extends Error {}

export function interruptedTransfer(error) {
  // The socket may close after headers, while the response body is being saved.
  return (
    error instanceof Unavailable ||
    ["ECONNRESET", "ETIMEDOUT", "ERR_STREAM_PREMATURE_CLOSE"].includes(
      error.code,
    )
  );
}

export function retryableTransfer(error) {
  return (
    interruptedTransfer(error) ||
    error.status === 408 ||
    error.status === 429 ||
    error.status >= 500
  );
}

// One connection pool per run. A policy or account change aborts its
// requests, including any refresh, and closes all idle sockets.
export function syncAgent(server) {
  const Agent = new URL(server).protocol === "https:" ? HttpsAgent : HttpAgent;
  return new Agent({ keepAlive: true, maxSockets: 4, maxFreeSockets: 2 });
}

export function serverOrigin(value, allowHttp) {
  const url = new URL(value);
  if (
    (url.protocol !== "https:" && !(allowHttp && url.protocol === "http:")) ||
    url.username ||
    url.password ||
    url.pathname !== "/" ||
    url.search ||
    url.hash ||
    url.origin === origin
  )
    throw new Error("Enter a server origin such as https://music.example.com.");
  return url.origin;
}

function hostnameOf(url) {
  return url.hostname.replace(/^\[|\]$/g, "");
}

async function localAddresses(url) {
  const hostname = hostnameOf(url);
  const literal = isIP(hostname);
  const addresses = literal
    ? [{ address: hostname, family: literal }]
    : await lookup(hostname, { all: true });
  if (
    !addresses.length ||
    addresses.some(
      ({ address, family }) =>
        !local.check(address, family === 4 ? "ipv4" : "ipv6"),
    )
  )
    throw new Unavailable(
      "The server must resolve to a local address for this operation.",
    );
  return addresses;
}

export async function network(
  server,
  path,
  { method = "GET", headers = {}, body, signal, lan = false, sync } = {},
) {
  const url = new URL(path, server);
  if (
    sync &&
    (sync.server !== server || (sync.remote && url.protocol !== "https:"))
  ) {
    throw new Error("Synchronization requires the configured HTTPS server.");
  }
  if (
    url.username ||
    url.password ||
    url.origin !== server ||
    !url.pathname.startsWith("/api/")
  ) {
    throw new Error("Invalid server API path");
  }
  const plain = url.protocol === "http:";
  const gzip = sync && /^\/api\/sync\/(snapshot|state)$/.test(url.pathname);
  const addresses =
    (sync ? !sync.remote : lan) || plain ? await localAddresses(url) : null;
  const agentLookup =
    addresses &&
    ((_host, options, callback) => {
      if (options.all) callback(null, addresses);
      else callback(null, addresses[0].address, addresses[0].family);
    });
  return new Promise((resolve, reject) => {
    const request = (plain ? http : https)(
      url,
      {
        method,
        headers: { ...headers, "accept-encoding": gzip ? "gzip" : "identity" },
        ...(addresses && { lookup: agentLookup }),
        ...((addresses || sync) && { agent: sync?.agent ?? false }),
        signal,
      },
      (message) => {
        const status = message.statusCode;
        const raw = message.headersDistinct;
        const outgoing = new Headers();
        for (const name of [
          "accept-ranges",
          "cache-control",
          "content-disposition",
          "content-length",
          "content-encoding",
          "x-caimack-catalog-revision",
          "x-caimack-state-revision",
          "content-range",
          "content-type",
          "etag",
          "last-modified",
          "retry-after",
          "x-caimack-hls-status",
          "x-caimack-server-time-ms",
        ]) {
          for (const value of raw[name] ?? []) outgoing.append(name, value);
        }
        const empty = method === "HEAD" || [204, 205, 304].includes(status);
        if (empty) message.resume();
        resolve({
          cookies: raw["set-cookie"] ?? [],
          response: new Response(empty ? null : Readable.toWeb(message), {
            status,
            headers: outgoing,
          }),
        });
      },
    );
    request.setTimeout(sync || lan ? 180000 : 20000, () =>
      request.destroy(new Error("Server connection timed out.")),
    );
    request.on("error", (reason) => reject(reason));
    if (body instanceof ReadableStream) {
      const source = Readable.fromWeb(body);
      source.on("error", (reason) => request.destroy(reason));
      request.on("close", () => source.destroy());
      source.pipe(request);
    } else {
      request.end(body);
    }
  });
}

export class ServerSession {
  constructor(settings, cookies, state) {
    this.settings = settings;
    this.cookies = cookies;
    this.state = state;
    this.refreshing = null;
    this.generation = 0;
  }

  async clear() {
    this.generation++;
    this.state.set("user", null);
    await Promise.all(
      authCookies.map((name) => this.cookies.remove(origin, name)),
    );
    await this.cookies.flushStore();
  }

  async raw(path, options = {}) {
    if (!this.settings.server)
      throw new Unavailable("Choose a Caimack server first.");
    const generation = this.generation;
    const server = this.settings.server;
    const check = () => {
      options.signal?.throwIfAborted();
      if (
        generation !== this.generation ||
        server !== this.settings.server ||
        (options.sync &&
          (options.sync.generation !== generation ||
            options.sync.userId !== this.state.get("user")?.id ||
            options.sync.server !== server))
      )
        throw new Error("The active account changed.");
    };
    check();
    const cookies = await this.cookies.get({ url: origin });
    const headers = { "user-agent": "Caimack Desktop", ...options.headers };
    const session = cookies.filter((cookie) =>
      authCookies.includes(cookie.name),
    );
    if (session.length)
      headers.cookie = session
        .map(({ name, value }) => name + "=" + value)
        .join("; ");
    check();
    let incoming;
    try {
      incoming = await network(server, path, {
        ...options,
        headers,
      });
    } catch (reason) {
      options.signal?.throwIfAborted();
      if (
        options.sync &&
        /CERT|TLS|SSL|VERIFY|SELF_SIGNED/.test(reason.code ?? "")
      )
        throw new Error("Cannot verify the TLS certificate.", {
          cause: reason,
        });
      throw new Unavailable(reason.message, { cause: reason });
    }
    try {
      check();
    } catch (reason) {
      await incoming.response.body?.cancel();
      throw reason;
    }
    const status = incoming.response.status;
    if (!options.sync && offlineStatuses.has(status)) {
      await incoming.response.body?.cancel();
      throw new Unavailable("Server unavailable (" + status + ").");
    }
    if (status >= 300 && status < 400 && status !== 304) {
      await incoming.response.body?.cancel();
      throw new Error(
        "The API redirected. Set the final HTTPS server address in connection settings.",
      );
    }
    if (options.sync && path === "/api/auth/refresh" && incoming.response.ok) {
      const account = await incoming.response.clone().json();
      check();
      if (account?.id !== options.sync.userId) {
        await incoming.response.body?.cancel();
        throw new Error("The refreshed session belongs to another account.");
      }
    }
    if (incoming.cookies.length) {
      for (const header of incoming.cookies) {
        check();
        const [pair, ...attributes] = header.split(";");
        const separator = pair.indexOf("=");
        const name = pair.slice(0, separator);
        if (!authCookies.includes(name)) continue;
        const value = pair.slice(separator + 1);
        const expires = attributes.find((attribute) =>
          /^\s*expires=/i.test(attribute),
        );
        const expirationDate = expires
          ? Date.parse(expires.trim().slice(8)) / 1000
          : NaN;
        if (!value || expirationDate <= Date.now() / 1000) {
          await this.cookies.remove(origin, name);
        } else {
          await this.cookies.set({
            url: origin,
            name,
            value,
            secure: true,
            httpOnly: true,
            sameSite: "lax",
            ...(Number.isFinite(expirationDate) && { expirationDate }),
          });
        }
      }
      await this.cookies.flushStore();
    }
    return incoming.response;
  }

  async refresh({ lan = false, sync, signal } = {}) {
    // Serialize cookie rotation but never borrow a refresh on a different route.
    while (this.refreshing) {
      if (this.refreshPolicy === sync && this.refreshLan === lan)
        return this.refreshing;
      await this.refreshing.catch(() => {});
    }
    this.refreshPolicy = sync;
    this.refreshLan = lan;
    this.refreshing = (async () => {
      const response = await this.raw("/api/auth/refresh", {
        method: "POST",
        lan,
        sync,
        signal,
      });
      if (response.ok) {
        const account = await response.json();
        signal?.throwIfAborted();
        this.state.set("user", account);
      } else {
        await response.body?.cancel();
        if (sync && ![401, 403].includes(response.status))
          throw httpError(response);
        if (!sync && response.status === 401) await this.clear();
      }
      return response.status;
    })().finally(() => {
      this.refreshing = null;
    });
    return this.refreshing;
  }

  async request(path, options = {}) {
    const response = await this.raw(path, options);
    if (response.status !== 401 || options.body instanceof ReadableStream)
      return response;
    try {
      if ((await this.refresh(options)) !== 200) return response;
    } catch (reason) {
      await response.body?.cancel();
      throw reason;
    }
    await response.body?.cancel();
    return this.raw(path, options);
  }

  async json(path, options) {
    const response = await this.request(path, options);
    if (!response.ok) {
      await response.body?.cancel();
      throw httpError(response);
    }
    return response.json();
  }
}

export function httpError(response) {
  const hint = response.headers.get("retry-after");
  const seconds = Number(hint);
  const retryMs = Number.isFinite(seconds)
    ? seconds * 1000
    : Date.parse(hint) - Date.now();
  return Object.assign(new Error("Transfer returned HTTP " + response.status), {
    status: response.status,
    retryMs: Math.max(0, retryMs || 0),
  });
}
