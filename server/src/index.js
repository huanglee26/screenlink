import { DurableObject } from "cloudflare:workers";

// No 0/O, 1/I/L: codes are sometimes read out loud.
const ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
const CODE = /^[2-9A-HJKMNP-Z]{8}$/;
const MAX_VIEWERS = 4;
const MAX_WAITING = 4;
const MAX_MESSAGE = 64 * 1024;
const HOST_GRACE_MS = 2 * 60 * 1000;
const DEVICES = ["iPhone", "iPad", "Mac", "Android", "Windows"];

const newCode = () => {
  let out = "";
  while (out.length < 8) {
    for (const b of crypto.getRandomValues(new Uint8Array(16))) {
      // Reject the uneven tail so every letter is equally likely.
      if (b < 248 && out.length < 8) out += ALPHABET[b % 31];
    }
  }
  return out;
};

const hex = (n) => [...crypto.getRandomValues(new Uint8Array(n))].map((b) => b.toString(16).padStart(2, "0")).join("");

async function sameSecret(a, b) {
  const enc = new TextEncoder();
  const [x, y] = await Promise.all([a, b].map((s) => crypto.subtle.digest("SHA-256", enc.encode(s))));
  return crypto.subtle.timingSafeEqual(x, y);
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname !== "/ws/host" && url.pathname !== "/ws/view") return new Response("Not found", { status: 404 });
    if (req.headers.get("Upgrade") !== "websocket") return new Response("Expected a WebSocket", { status: 426 });

    let code = (url.searchParams.get("code") || "").toUpperCase();
    if (url.pathname === "/ws/host") {
      if (!env.HOST_KEY || env.HOST_KEY.length < 12) return new Response("HOST_KEY is not set on the server", { status: 503 });
      const key = (req.headers.get("Authorization") || "").replace(/^Bearer /, "");
      if (!(await sameSecret(key, env.HOST_KEY))) return new Response("Wrong host key", { status: 401 });
      if (!code) code = newCode();
    }
    if (!CODE.test(code)) return new Response("Bad code", { status: 400 });
    url.searchParams.set("code", code);
    return env.ROOMS.getByName(code).fetch(new Request(url, req));
  },
};

export class Room extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  async fetch(req) {
    const url = new URL(req.url);
    const [client, server] = Object.values(new WebSocketPair());
    if (url.pathname === "/ws/host") await this.joinHost(server, url);
    else await this.joinViewer(server, url, req.cf);
    return new Response(null, { status: 101, webSocket: client });
  }

  async joinHost(ws, url) {
    for (const old of this.ctx.getWebSockets("host")) this.close(old, 4001, "replaced");
    this.ctx.acceptWebSocket(ws, ["host"]);
    ws.serializeAttachment({ role: "host" });
    await this.ctx.storage.deleteAlarm();
    this.send(ws, { t: "room", code: url.searchParams.get("code"), iceServers: await this.iceServers() });
    for (const v of this.viewers()) {
      const a = v.deserializeAttachment();
      this.send(v, { t: "host-back" });
      this.send(ws, { t: "join", id: a.id, name: a.name, approved: a.approved, fresh: false });
    }
  }

  async joinViewer(ws, url, cf) {
    const host = this.host();
    const token = url.searchParams.get("resume") || "";
    const known = /^[0-9a-f]{32}$/.test(token) ? await this.ctx.storage.get("v:" + token) : null;
    if (!host && !known) return this.refuse(ws, "not-found");

    const others = this.viewers().map((v) => v.deserializeAttachment()).filter((a) => a.id !== known?.id);
    if (!known && others.filter((a) => !a.approved).length >= MAX_WAITING) return this.refuse(ws, "busy");
    if (others.filter((a) => a.approved).length >= MAX_VIEWERS) return this.refuse(ws, "full");

    const device = url.searchParams.get("device");
    const place = [cf?.city, cf?.country].filter(Boolean).join(", ");
    const me = known
      ? { ...known, role: "viewer", approved: true, token }
      : { role: "viewer", id: hex(4), approved: false, name: (DEVICES.includes(device) ? device : "Browser") + (place ? " · " + place : "") };

    for (const v of this.viewers()) if (v.deserializeAttachment().id === me.id) this.close(v, 4001, "replaced");
    this.ctx.acceptWebSocket(ws, ["viewer", "id:" + me.id]);
    ws.serializeAttachment(me);
    if (me.approved) await this.sendApproved(ws, me);
    else this.send(ws, { t: "waiting" });
    if (host) this.send(host, { t: "join", id: me.id, name: me.name, approved: me.approved, fresh: url.searchParams.get("fresh") !== "0" });
    else this.send(ws, { t: "host-gone" });
  }

  async webSocketMessage(ws, raw) {
    if (typeof raw !== "string" || raw.length > MAX_MESSAGE) return this.close(ws, 1009, "too large");
    let m;
    try { m = JSON.parse(raw); } catch { return; }
    if (!m || typeof m !== "object") return;
    const me = ws.deserializeAttachment();

    if (me.role === "viewer") {
      if (m.t === "bye") {
        if (me.token) await this.ctx.storage.delete("v:" + me.token);
        ws.serializeAttachment({ ...me, bye: true });
        return this.close(ws, 1000, "bye");
      }
      // Nobody reaches the phone until its owner has said yes.
      if (me.approved && (m.t === "answer" || m.t === "ice")) {
        const host = this.host();
        if (host) this.send(host, { ...m, id: me.id });
      }
      return;
    }

    if (m.t === "end") {
      for (const v of this.viewers()) { this.send(v, { t: "ended" }); this.close(v, 4000, "ended"); }
      await this.ctx.storage.deleteAll();
      return this.close(ws, 1000, "ended");
    }
    const target = this.open("id:" + String(m.id))[0];
    if (!target) return;
    const a = target.deserializeAttachment();
    if (m.t === "approve" && !a.approved) {
      if (this.viewers().filter((v) => v.deserializeAttachment().approved).length >= MAX_VIEWERS) {
        this.send(target, { t: "error", reason: "full" });
        return this.close(target, 4003, "full");
      }
      const next = { ...a, approved: true, token: hex(16) };
      target.serializeAttachment(next);
      await this.ctx.storage.put("v:" + next.token, { id: next.id, name: next.name });
      await this.sendApproved(target, next);
      this.send(ws, { t: "ready", id: next.id });
    } else if (m.t === "deny") {
      if (a.token) await this.ctx.storage.delete("v:" + a.token);
      this.send(target, { t: a.approved ? "removed" : "denied" });
      this.close(target, 4003, "denied");
    } else if (a.approved && (m.t === "offer" || m.t === "ice")) {
      this.send(target, m);
    }
  }

  async webSocketClose(ws) { await this.gone(ws); }
  async webSocketError(ws) { await this.gone(ws); }

  async gone(ws) {
    const me = ws.deserializeAttachment();
    try { ws.close(1000); } catch {}
    if (!me) return;
    if (me.role === "host") {
      if (this.host(ws)) return;
      for (const v of this.viewers()) this.send(v, { t: "host-gone" });
      const left = (await this.ctx.storage.list({ limit: 1 })).size;
      if (left || this.viewers().length) await this.ctx.storage.setAlarm(Date.now() + HOST_GRACE_MS);
    } else {
      const back = this.viewers().some((v) => v !== ws && v.deserializeAttachment().id === me.id);
      const host = this.host();
      if (!back && host) this.send(host, { t: "left", id: me.id, final: !!me.bye || !me.approved });
    }
  }

  async alarm() {
    if (this.host()) return;
    for (const v of this.viewers()) { this.send(v, { t: "ended" }); this.close(v, 4000, "ended"); }
    await this.ctx.storage.deleteAll();
  }

  open(tag, except) { return this.ctx.getWebSockets(tag).filter((w) => w !== except && w.readyState === WebSocket.OPEN); }
  host(except) { return this.open("host", except)[0]; }
  viewers() { return this.open("viewer"); }
  send(ws, m) { try { ws.send(JSON.stringify(m)); } catch {} }
  close(ws, code, why) { try { ws.close(code, why); } catch {} }

  refuse(ws, reason) {
    ws.accept();
    this.send(ws, { t: "error", reason });
    ws.close(4004, reason);
  }

  async sendApproved(ws, me) {
    this.send(ws, { t: "approved", resume: me.token, iceServers: await this.iceServers() });
  }

  async iceServers() {
    const stun = [{ urls: ["stun:stun.cloudflare.com:3478"] }];
    const { TURN_KEY_ID: id, TURN_KEY_API_TOKEN: token, TURN_HOST, TURN_USERNAME, TURN_PASSWORD } = this.env;
    // Any ordinary TURN provider with a fixed login, such as ExpressTURN.
    if (TURN_HOST && TURN_USERNAME && TURN_PASSWORD) {
      const host = TURN_HOST.trim().replace(/^turns?:/i, "").replace(/\?.*$/, "");
      const at = host.includes(":") ? host : host + ":3478";
      const urls = [`turn:${at}?transport=udp`, `turn:${at}?transport=tcp`];
      return [...stun, { urls, username: TURN_USERNAME.trim(), credential: TURN_PASSWORD.trim() }];
    }
    if (!id || !token) return stun;
    try {
      const r = await fetch(`https://rtc.live.cloudflare.com/v1/turn/keys/${id}/credentials/generate-ice-servers`, {
        method: "POST",
        headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
        body: JSON.stringify({ ttl: 43200 }),
        signal: AbortSignal.timeout(5000),
      });
      if (!r.ok) throw new Error("TURN " + r.status);
      // Browsers block port 53 and stall on it.
      return (await r.json()).iceServers.map((s) => ({ ...s, urls: [s.urls].flat().filter((u) => !/:53(\?|$)/.test(u)) }));
    } catch (e) {
      console.error("Relay credentials failed:", e.message);
      return stun;
    }
  }
}
