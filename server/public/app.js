import * as pad from "./pad.js";

const $ = (id) => document.getElementById(id);
const video = $("video"), stage = $("stage");
const clean = (s) => s.toUpperCase().replace(/[^2-9A-HJKMNP-Z]/g, "");

let code = "", ws = null, pc = null, epoch = null, iceServers = [];
let finished = true, retries = 0, retryTimer = 0, early = [], queue = Promise.resolve();
let lock = null, before = null;
// Opening the page with ?relay=1 uses only the backup relay, to check that it works.
const relayOnly = new URLSearchParams(location.search).get("relay") === "1";

const store = {
  get: () => { try { return sessionStorage.getItem("resume:" + code) || ""; } catch { return ""; } },
  set: (v) => { try { v ? sessionStorage.setItem("resume:" + code, v) : sessionStorage.removeItem("resume:" + code); } catch {} },
};

function device() {
  const ua = navigator.userAgent;
  if (/iPhone|iPod/.test(ua)) return "iPhone";
  if (/iPad/.test(ua) || (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1)) return "iPad";
  return /Android/.test(ua) ? "Android" : /Macintosh/.test(ua) ? "Mac" : /Windows/.test(ua) ? "Windows" : "";
}

function show(state, text) {
  document.body.dataset.state = state;
  if (text) $("message").textContent = text;
}

function start(raw) {
  code = clean(raw);
  if (code.length !== 8) return show("code", "The code has 8 letters and numbers. Check it and try again.");
  history.replaceState(null, "", "#" + code);
  finished = false;
  retries = 0;
  show("wait", "Connecting…");
  connect();
}

function connect() {
  clearTimeout(retryTimer);
  const q = new URLSearchParams({ code, device: device(), resume: store.get(), fresh: pc ? "0" : "1" });
  const sock = ws = new WebSocket(`${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/ws/view?${q}`);
  // One at a time: a candidate must never overtake the offer it belongs to.
  sock.onmessage = (e) => { if (e.data !== "pong") queue = queue.then(() => sock === ws && handle(JSON.parse(e.data))).catch(console.error); };
  sock.onclose = () => {
    if (sock !== ws || finished) return;
    if (!pc && retries >= 6) return stop("Couldn't reach the server. Check your internet connection.");
    retryTimer = setTimeout(connect, Math.min(8000, 500 * 2 ** retries++));
  };
}

const send = (m) => { if (ws?.readyState === 1) ws.send(JSON.stringify(m)); };

async function handle(m) {
  retries = 0;
  switch (m.t) {
    case "waiting": return show("wait", "Waiting for the person sharing to let you in…");
    case "approved":
      store.set(m.resume);
      iceServers = m.iceServers;
      if (!pc) show("wait", "You're in. Starting the video…");
      return;
    case "offer": return onOffer(m);
    case "ice":
      if (m.epoch !== epoch || !pc) return;
      return pc.remoteDescription ? pc.addIceCandidate(m.candidate) : void early.push(m.candidate);
    case "host-gone": return note("The phone lost its connection. Waiting for it to come back…");
    case "host-back": return note("");
    case "denied": return stop("The person sharing didn't let you in.", true);
    case "removed": return stop("The person sharing disconnected you.", true);
    case "ended": return stop("Sharing has ended.", true);
    case "error": return stop({
      "not-found": "Nobody is sharing with that code right now.",
      busy: "Too many people are waiting to join. Try again in a minute.",
      full: "This share already has the maximum number of viewers.",
    }[m.reason] || "Something went wrong.", true);
  }
}

function note(text) {
  $("banner").textContent = text;
  if (!pc && text) show("wait", text);
}

async function onOffer(m) {
  // A new epoch means the phone rebuilt its side, so this side must match.
  if (!pc || m.epoch !== epoch) newPeer(m.epoch);
  const mine = pc;
  await mine.setRemoteDescription({ type: "offer", sdp: m.sdp });
  for (const c of early.splice(0)) await mine.addIceCandidate(c);
  const answer = await mine.createAnswer();
  answer.sdp = stereo(answer.sdp);
  await mine.setLocalDescription(answer);
  if (mine === pc) send({ t: "answer", epoch, sdp: mine.localDescription.sdp });
}

// Safari and Chrome play game audio in mono unless the answer asks for stereo.
function stereo(sdp) {
  const pt = sdp.match(/a=rtpmap:(\d+) opus\/48000/i)?.[1];
  return pt ? sdp.replace(new RegExp(`(a=fmtp:${pt} [^\\r\\n]*)`), (l) => (/(^|[ ;])stereo=1/.test(l) ? l : l + ";stereo=1")) : sdp;
}

function newPeer(e) {
  pc?.close();
  epoch = e;
  early = [];
  before = null;
  const mine = pc = new RTCPeerConnection({ iceServers, bundlePolicy: "max-bundle", iceTransportPolicy: relayOnly ? "relay" : "all" });
  const media = new MediaStream();
  video.srcObject = media;
  mine.onicecandidate = (ev) => { if (ev.candidate) send({ t: "ice", epoch: e, candidate: ev.candidate.toJSON() }); };
  mine.ondatachannel = (ev) => { if (mine === pc) pad.attach(ev.channel); };
  mine.ontrack = ({ track, receiver }) => {
    media.addTrack(track);
    // Show each frame as soon as it arrives instead of building up a buffer.
    try { receiver.jitterBufferTarget = 0; } catch {}
    try { receiver.playoutDelayHint = 0; } catch {}
    video.play().catch(() => {});
  };
  mine.onconnectionstatechange = () => {
    if (mine !== pc) return;
    if (mine.connectionState === "connected") { note(""); show("play"); wake(); poke(); }
    else if (["disconnected", "failed"].includes(mine.connectionState)) note("Reconnecting…");
  };
}

function stop(text, forget) {
  finished = true;
  clearTimeout(retryTimer);
  if (forget) store.set("");
  pc?.close();
  pc = null;
  epoch = null;
  pad.reset();
  const old = ws;
  ws = null;
  old?.close();
  video.srcObject = null;
  $("banner").textContent = "";
  lock?.release().catch(() => {});
  if (document.fullscreenElement) document.exitFullscreen();
  show("stopped", text);
}

async function wake() {
  try { lock = await navigator.wakeLock?.request("screen"); } catch {}
}

// The longest wait between two pictures each second is what a stutter looks like.
let shownAt = 0, worstGap = 0;
function watchFrames(now) {
  if (shownAt) worstGap = Math.max(worstGap, now - shownAt);
  shownAt = now;
  video.requestVideoFrameCallback(watchFrames);
}
video.requestVideoFrameCallback?.(watchFrames);

async function readStats() {
  if (!pc || document.body.dataset.state !== "play") return;
  const mine = pc, all = new Map();
  (await mine.getStats()).forEach((r) => all.set(r.id, r));
  if (mine !== pc) return;
  const rows = [...all.values()];
  const v = rows.find((r) => r.type === "inbound-rtp" && r.kind === "video");
  const pairId = rows.find((r) => r.type === "transport")?.selectedCandidatePairId;
  const pair = all.get(pairId) || rows.find((r) => r.type === "candidate-pair" && r.nominated && r.state === "succeeded");
  if (!v) return;
  const now = {
    at: v.timestamp, bytes: v.bytesReceived || 0, frames: v.framesDecoded || 0, decode: v.totalDecodeTime || 0,
    wait: v.jitterBufferDelay || 0, out: v.jitterBufferEmittedCount || 0, lost: v.packetsLost || 0, frozen: v.freezeCount || 0,
  };
  const was = before;
  before = now;
  if (!was || now.at <= was.at) return;
  const per = (a, b, n) => (n > 0 ? ((a - b) / n) * 1000 : 0);
  const rtt = (pair?.currentRoundTripTime || 0) * 1000;
  const buffer = per(now.wait, was.wait, now.out - was.out), decode = per(now.decode, was.decode, now.frames - was.frames);
  const t = pad.timing(), phone = t?.phone || 0;
  const delay = phone + rtt / 2 + buffer + decode;
  const secs = (now.at - was.at) / 1000;
  const relayed = [pair?.localCandidateId, pair?.remoteCandidateId].some((id) => all.get(id)?.candidateType === "relay");
  $("summary").textContent = [
    `Delay ~${Math.round(delay)} ms`,
    t?.playing ? `Button to picture ~${Math.round(t.button + delay)} ms` : "",
    relayed ? "Relay" : "Direct",
    `${Math.round((now.frames - was.frames) / secs)} fps`,
    video.videoHeight ? `${video.videoWidth}×${video.videoHeight}` : "",
    `${(((now.bytes - was.bytes) * 8) / secs / 1e6).toFixed(1)} Mbps`,
  ].filter(Boolean).join(" · ");
  const codec = all.get(v.codecId)?.mimeType?.split("/")[1];
  $("detail").textContent = [
    t ? `phone ${phone}` : "", `network ${Math.round(rtt / 2)}`, `buffer ${Math.round(buffer)}`, `decode ${Math.round(decode)} ms`,
    `lost ${now.lost - was.lost}/s`, `longest gap ${Math.round(worstGap)} ms`, `freezes ${now.frozen - was.frozen}/s`, codec, v.decoderImplementation,
  ].filter(Boolean).join(" · ");
  worstGap = 0;
}
setInterval(() => readStats().catch(() => {}), 1000);
setInterval(() => { if (ws?.readyState === 1) ws.send("ping"); }, 25000);

let hintTimer = 0;
pad.setup((text) => {
  clearTimeout(hintTimer);
  note(text);
  hintTimer = setTimeout(() => { if ($("banner").textContent === text) note(""); }, 5000);
});

let idleTimer = 0;
function poke() {
  stage.classList.remove("idle");
  clearTimeout(idleTimer);
  idleTimer = setTimeout(() => stage.classList.add("idle"), 4000);
}
for (const e of ["pointermove", "pointerdown", "focusin"]) stage.addEventListener(e, poke);

$("form").onsubmit = (e) => { e.preventDefault(); start($("code").value); };
$("retry").onclick = () => (code.length === 8 ? start(code) : show("code"));
$("leave").onclick = () => { send({ t: "bye" }); stop("You left.", true); };
$("sound").onclick = () => {
  video.muted = !video.muted;
  video.play().catch(() => {});
  $("sound").textContent = video.muted ? "Sound on" : "Sound off";
};
$("full").onclick = () => {
  if (document.fullscreenElement) document.exitFullscreen();
  else if (stage.requestFullscreen) stage.requestFullscreen().catch(() => {});
  else video.webkitEnterFullscreen?.();
};
addEventListener("pagehide", (e) => { if (!e.persisted) pc?.close(); });
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState !== "visible" || finished) return;
  if (document.body.dataset.state === "play") { wake(); video.play().catch(() => {}); }
  // iOS drops sockets while Safari is in the background.
  if (!ws || ws.readyState > 1) { retries = 0; connect(); }
});
addEventListener("hashchange", () => { if (finished && clean(location.hash).length === 8) start(location.hash); });

if (clean(location.hash).length === 8) start(location.hash);
