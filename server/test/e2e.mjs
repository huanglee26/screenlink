// Runs the real server locally with a pretend phone and a real browser viewer.
import { spawn } from "node:child_process";
import { mkdirSync } from "node:fs";
import assert from "node:assert/strict";
import { chromium } from "playwright-core";

const PORT = 8799, BASE = `http://127.0.0.1:${PORT}`, KEY = "test-host-key-123";
const env = { ...process.env, NO_PROXY: "*", WRANGLER_SEND_METRICS: "false", CI: "1" };
const dev = spawn("npx", ["wrangler", "dev", "--port", PORT, "--ip", "127.0.0.1", "--var", `HOST_KEY:${KEY}`, "--var", "TURN_HOST:turn:relay.invalid:3478", "--var", "TURN_USERNAME:user", "--var", "TURN_PASSWORD:pass"], { env, detached: true, stdio: ["ignore", "pipe", "pipe"] });
let log = "";
dev.stdout.on("data", (d) => (log += d));
dev.stderr.on("data", (d) => (log += d));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const until = async (what, fn, ms = 15000) => {
  for (const end = Date.now() + ms; Date.now() < end; await sleep(100)) { const v = await fn(); if (v) return v; }
  throw new Error("Timed out: " + what);
};
const pass = (s) => console.log("ok  " + s);
let browser;

class Phone {
  constructor(page) { this.page = page; this.seen = []; this.epochs = {}; }
  async connect(code = "", key = KEY) {
    this.ws = new WebSocket(`ws://127.0.0.1:${PORT}/ws/host?code=${code}`, { headers: { Authorization: "Bearer " + key } });
    this.ws.onmessage = (e) => { const m = JSON.parse(e.data); this.seen.push(m); this.on(m); };
    return new Promise((ok) => { this.ws.onopen = () => ok(true); this.ws.onerror = () => ok(false); });
  }
  send(m) { this.ws.send(JSON.stringify(m)); }
  on(m) {
    if (m.t === "room") { this.code = m.code; this.ice = m.iceServers; }
    if (m.t === "answer" || m.t === "ice") this.page.evaluate((m) => window.signal(m), m);
    if (m.t === "ready" || (m.t === "join" && m.approved && m.fresh)) this.offer(m.id);
  }
  async offer(id) {
    const epoch = (this.epochs[id] = (this.epochs[id] || 0) + 1);
    await this.page.evaluate(([id, epoch]) => window.offer(id, epoch), [id, epoch]);
  }
  find(t) { return until("phone message " + t, () => this.seen.find((m) => m.t === t)); }
}

try {
  await until("server start", () => fetch(BASE).then((r) => r.ok, () => false), 60000);
  browser = await chromium.launch({ executablePath: process.env.CHROME || "/usr/bin/google-chrome", args: ["--no-sandbox", "--no-proxy-server", "--disable-features=WebRtcHideLocalIpsWithMdns", "--force-fieldtrials=WebRTC-ForceSendPlayoutDelay/min_ms:0,max_ms:80/"] });
  const hostPage = await browser.newPage();
  await hostPage.goto(BASE + "/style.css");
  await hostPage.evaluate(() => {
    const c = Object.assign(document.createElement("canvas"), { width: 1280, height: 720 }), g = c.getContext("2d");
    let n = 0;
    setInterval(() => { g.fillStyle = `hsl(${n++ % 360} 70% 40%)`; g.fillRect(0, 0, 1280, 720); g.fillStyle = "#fff"; g.font = "120px sans-serif"; g.fillText("Game " + n, 380, 400); }, 16);
    const stream = c.captureStream(60), peers = {};
    const ac = new AudioContext(), osc = ac.createOscillator(), dst = ac.createMediaStreamDestination();
    osc.connect(dst); osc.start(); stream.addTrack(dst.stream.getAudioTracks()[0]);
    window.offer = async (id, epoch) => {
      peers[id]?.pc.close();
      const pc = new RTCPeerConnection(); peers[id] = { pc, epoch, q: [] };
      stream.getTracks().forEach((t) => pc.addTransceiver(t, { direction: "sendonly", streams: [new MediaStream([t])] }));
      const v = pc.getTransceivers().find((t) => t.sender.track.kind === "video");
      const caps = RTCRtpSender.getCapabilities("video").codecs;
      const h = caps.filter((c) => c.mimeType === "video/H264"); window.h264 = h.length > 0;
      v.setCodecPreferences([...h, ...caps.filter((c) => c.mimeType !== "video/H264")]);
      pc.onicecandidate = (e) => e.candidate && window.out({ t: "ice", id, epoch, candidate: e.candidate.toJSON() });
      await pc.setLocalDescription(); await window.out({ t: "offer", id, epoch, sdp: pc.localDescription.sdp });
    };
    window.signal = async (m) => {
      const p = peers[m.id]; if (!p || p.epoch !== m.epoch) return;
      if (m.t === "answer") { await p.pc.setRemoteDescription({ type: "answer", sdp: m.sdp }); for (const c of p.q.splice(0)) await p.pc.addIceCandidate(c); }
      else p.pc.remoteDescription ? await p.pc.addIceCandidate(m.candidate) : p.q.push(m.candidate);
    };
  }).catch((e) => { throw e; });
  const phone = new Phone(hostPage);
  await hostPage.exposeFunction("out", (m) => phone.send(m));

  assert.equal(await new Phone(hostPage).connect("", "wrong-key-wrong"), false); pass("wrong host key is refused");
  assert.equal(await phone.connect(), true);
  await phone.find("room");
  assert.match(phone.code, /^[2-9A-HJKMNP-Z]{8}$/); pass("phone gets a code");
  assert.deepEqual(phone.ice[1], { urls: ["turn:relay.invalid:3478?transport=udp", "turn:relay.invalid:3478?transport=tcp"], username: "user", credential: "pass" }); pass("phone gets the relay login");

  const errors = [];
  const open = async (code, size = { width: 390, height: 844 }) => {
    const ctx = await browser.newContext({ viewport: size, userAgent: "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) Version/18.0 Mobile Safari/604.1" });
    const p = await ctx.newPage();
    p.on("pageerror", (e) => errors.push(e.message));
    p.on("console", (m) => m.type() === "error" && errors.push(m.text()));
    await p.goto(`${BASE}/#${code}`);
    return p;
  };
  const says = (p, re) => until("text " + re, async () => re.test(await p.textContent("#message")));
  const plays = (p) => until("video", () => p.evaluate(() => document.body.dataset.state === "play" && document.querySelector("video").videoWidth > 0 && document.querySelector("video").currentTime > 0.5), 20000);
  const shots = process.env.SHOTS; if (shots) mkdirSync(shots, { recursive: true });
  const shot = (p, n) => shots && p.screenshot({ path: `${shots}/${n}.png` });

  const bad = await open("ZZZZ2222"); await says(bad, /Nobody is sharing/); pass("unknown code is refused");
  const start = await open(""); await shot(start, "1-code");

  const a = await open(phone.code); await says(a, /Waiting for the person/); await shot(a, "2-waiting");
  const join = await phone.find("join");
  assert.equal(join.approved, false); assert.match(join.name, /^iPhone/);
  phone.send({ t: "offer", id: join.id, epoch: 1, sdp: "x" });
  await sleep(300); await says(a, /Waiting/); pass("nothing reaches a viewer before approval");

  phone.send({ t: "approve", id: join.id }); await plays(a); pass("approved viewer sees live video");
  await until("stats", async () => /Delay ~\d+ ms.*fps/.test(await a.textContent("#stats"))); await sleep(2500);
  console.log("    " + (await a.innerText("#stats")).replace("\n", " | ") + (await hostPage.evaluate(() => window.h264) ? "  (H.264 offered)" : "  (no H.264 in this browser)"));
  const delay = Number((await a.textContent("#summary")).match(/~(\d+)/)[1]);
  assert.ok(delay < 150, "delay was " + delay); pass("delay stays low");
  await a.mouse.move(100, 200); await sleep(300); await shot(a, "3-playing");
  assert.equal(await a.evaluate(() => document.querySelector("video").srcObject.getAudioTracks().length), 1); pass("sound track arrives");

  const n = phone.seen.length;
  await a.reload(); await plays(a);
  const again = phone.seen.slice(n).find((m) => m.t === "join");
  assert.equal(again.approved, true); assert.equal(again.id, join.id); pass("reload comes back without asking again");

  phone.ws.close(); await until("banner", async () => /lost its connection/.test(await a.textContent("#banner")));
  const t1 = await a.evaluate(() => document.querySelector("video").currentTime);
  await sleep(800);
  assert.ok((await a.evaluate(() => document.querySelector("video").currentTime)) > t1);
  await phone.connect(phone.code); await until("banner clears", async () => (await a.textContent("#banner")) === ""); pass("video survives a server dropout");

  const r = phone.seen.length;
  const forced = await open("", undefined); await forced.goto(`${BASE}/?relay=1#${phone.code}`); await says(forced, /Waiting/);
  const jr = await until("relay join", () => phone.seen.slice(r).find((x) => x.t === "join" && !x.approved));
  phone.send({ t: "approve", id: jr.id }); await says(forced, /Starting the video/); await sleep(3000);
  assert.equal(await forced.evaluate(() => document.body.dataset.state), "wait"); pass("relay test link never falls back to direct");
  phone.send({ t: "deny", id: jr.id }); await says(forced, /disconnected you/);

  const m = phone.seen.length;
  const b = await open(phone.code); await says(b, /Waiting/);
  const jb = await until("second join", () => phone.seen.slice(m).find((x) => x.t === "join" && !x.approved));
  phone.send({ t: "deny", id: jb.id }); await says(b, /didn't let you in/); pass("denied viewer is told");

  const k = phone.seen.length;
  const c = await open(phone.code); await says(c, /Waiting/);
  const jc = await until("third join", () => phone.seen.slice(k).find((x) => x.t === "join"));
  phone.send({ t: "approve", id: jc.id }); await plays(c); pass("two viewers at once");
  await c.click("#leave"); await until("left", () => phone.seen.find((x) => x.t === "left" && x.id === jc.id && x.final)); pass("leaving tells the phone");

  phone.send({ t: "end" }); await says(a, /Sharing has ended/); await shot(a, "4-ended"); pass("ending stops everyone");
  assert.deepEqual(errors, []); pass("no page errors");
} catch (e) {
  console.error("FAILED", e, "\n--- server log\n" + log.slice(-3000));
  process.exitCode = 1;
} finally {
  await browser?.close();
  try { process.kill(-dev.pid); } catch {}
}
