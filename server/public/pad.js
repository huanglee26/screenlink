// Reads a real controller or the on-screen one and sends it to the phone.
// Button numbers are the browser's standard ones. Labels follow a Nintendo pad, where A is on the right.
const LABELS = ["B", "A", "Y", "X", "L", "R", "ZL", "ZR", "−", "+", "L3", "R3", "Up", "Down", "Left", "Right", "Home"];
const $ = (id) => document.getElementById(id);

const touch = { buttons: 0, axes: [0, 0, 0, 0] };
const packet = new DataView(new ArrayBuffer(17));
let channel = null, control = null, player = 0, asking = false, seq = 0, sentAt = 0, last = "", repeats = 0, showTouch = null, tell = () => {};

function hardware() {
  const all = [...(navigator.getGamepads?.() || [])].filter((g) => g?.connected);
  return all.sort((a, b) => b.timestamp - a.timestamp)[0] || null;
}

// Worn sticks never quite return to the middle; without this the character would creep.
function calm(x, y) {
  const size = Math.hypot(x, y);
  if (size < 0.1) return [0, 0];
  const k = Math.min(1, (size - 0.1) / 0.9) / size;
  return [x * k, y * k];
}

function read() {
  if (document.hidden) return { buttons: 0, axes: [0, 0, 0, 0], lt: 0, rt: 0 };
  const g = hardware();
  let buttons = touch.buttons, lt = (touch.buttons >> 6) & 1, rt = (touch.buttons >> 7) & 1;
  const axes = [...touch.axes];
  if (g) {
    g.buttons.forEach((b, i) => { if (i < 17 && b.pressed) buttons |= 1 << i; });
    lt = Math.max(lt, g.buttons[6]?.value || 0);
    rt = Math.max(rt, g.buttons[7]?.value || 0);
    for (const i of [0, 2]) {
      const [x, y] = calm(g.axes[i] || 0, g.axes[i + 1] || 0);
      if (Math.hypot(x, y) > Math.hypot(axes[i], axes[i + 1])) [axes[i], axes[i + 1]] = [x, y];
    }
  }
  return { buttons, axes, lt, rt };
}

function tick() {
  const testing = !$("tester").hidden;
  if (!player && !testing) return;
  const s = read();
  if (testing) report(s);
  if (!player || channel?.readyState !== "open") return;
  const now = performance.now(), key = [s.buttons, ...s.axes, s.lt, s.rt].join();
  // Changes go out at once, then twice more in case the first is lost on the way.
  // After that a slow repeat shows the phone we're still here.
  if (channel.bufferedAmount > 500) return;
  if (key !== last) repeats = 2;
  else if (repeats > 0 && now - sentAt >= 8) repeats--;
  else if (now - sentAt < 100) return;
  last = key;
  sentAt = now;
  seq = (seq + 1) & 0xffff;
  packet.setUint8(0, 1);
  packet.setUint16(1, seq, true);
  packet.setUint32(3, s.buttons, true);
  s.axes.forEach((v, i) => packet.setInt16(7 + i * 2, Math.round(Math.max(-1, Math.min(1, v)) * 32767), true));
  packet.setUint8(15, Math.round(s.lt * 255));
  packet.setUint8(16, Math.round(s.rt * 255));
  channel.send(packet.buffer);
}
setInterval(tick, 4);
document.addEventListener("visibilitychange", tick);

// Bounces a time stamp off the phone, along the same path the buttons take.
const ping = new DataView(new ArrayBuffer(9));
let trip = null;
setInterval(() => {
  if (channel?.readyState !== "open" || document.hidden) return;
  ping.setUint8(0, 2);
  ping.setFloat64(1, performance.now(), true);
  channel.send(ping.buffer);
}, 500);
function onEcho(e) {
  if (e.data.byteLength !== 11) return;
  const v = new DataView(e.data), ms = performance.now() - v.getFloat64(1, true);
  // The middle of the last few, so one slow reply doesn't make the number jump.
  const recent = [...(trip?.recent || []), ms].slice(-5);
  trip = { recent, ms: [...recent].sort((a, b) => a - b)[recent.length >> 1], phone: v.getUint16(9, true) };
}
/** One-way time for a button press, and the phone's own delay. Null with an older app. */
export const timing = () => trip && { button: trip.ms / 2, phone: trip.phone, playing: player > 0 };

function report(s) {
  const g = hardware();
  const pressed = LABELS.filter((_, i) => (s.buttons >> i) & 1);
  const raw = (i) => (g ? Math.round(Math.hypot(g.axes[i] || 0, g.axes[i + 1] || 0) * 100) : 0);
  const pct = (v) => Math.round(v * 100);
  $("tester").textContent = [
    g ? g.id.replace(/\(.*$/, "").trim().slice(0, 40) || "Controller" : "No controller found. Press a button on it.",
    g && g.mapping !== "standard" ? "Unusual layout: some buttons may be swapped" : "",
    `Pressed: ${pressed.join(" ") || "nothing"}`,
    `Left stick ${pct(s.axes[0])}, ${pct(s.axes[1])}   Right stick ${pct(s.axes[2])}, ${pct(s.axes[3])}`,
    g ? `Stick drift: left ${raw(0)}%, right ${raw(2)}% (let go; under 10% is hidden)` : "",
    player ? `Sending as Player ${player}` : "Not playing yet, so nothing is sent",
  ].filter(Boolean).join("\n");
}

function draw() {
  const ready = control?.readyState === "open";
  $("play").hidden = !ready;
  $("play").textContent = player ? "Stop playing" : asking ? "Asking…" : "Play";
  $("play").disabled = asking;
  const on = player > 0 && (showTouch ?? !hardware());
  $("touch").hidden = !on;
  $("touchToggle").hidden = !player;
  $("touchToggle").textContent = on ? "Hide buttons" : "Show buttons";
}

export function attach(ch) {
  if (ch.label === "pad") {
    channel = ch;
    ch.binaryType = "arraybuffer";
    ch.onmessage = onEcho;
  }
  if (ch.label !== "control") return;
  control = ch;
  asking = false;
  ch.onopen = draw;
  ch.onclose = () => { if (control === ch) reset(); };
  ch.onmessage = (e) => {
    const n = Number(/^player ([0-4])$/.exec(e.data)?.[1] ?? NaN);
    if (Number.isNaN(n)) return;
    if (n !== player) {
      tell(n ? `You're Player ${n}. ${hardware() ? "Your controller is connected." : "Press a button on your controller, or use the ones on screen."}` : "You're watching again.");
      asking = false;
    }
    player = n;
    last = "";
    draw();
  };
  draw();
}

export function reset() {
  channel = control = null;
  trip = null;
  player = 0;
  asking = false;
  touch.buttons = 0;
  touch.axes.fill(0);
  draw();
}

function press(el, down) {
  const i = Number(el.dataset.i);
  touch.buttons = down ? touch.buttons | (1 << i) : touch.buttons & ~(1 << i);
  el.classList.toggle("down", down);
  tick();
}

function move(el, e) {
  const box = el.getBoundingClientRect(), r = box.width / 2, a = Number(el.dataset.axis);
  let x = 0, y = 0;
  if (e) {
    x = (e.clientX - box.left - r) / (r * 0.8);
    y = (e.clientY - box.top - r) / (r * 0.8);
    const size = Math.max(1, Math.hypot(x, y));
    x /= size;
    y /= size;
  }
  touch.axes[a] = x;
  touch.axes[a + 1] = y;
  el.firstElementChild.style.transform = `translate(${x * r * 0.6}px, ${y * r * 0.6}px)`;
  tick();
}

export function setup(onTell) {
  tell = onTell;
  const root = $("touch");
  for (const el of root.querySelectorAll("[data-i], [data-axis]")) {
    const stick = el.dataset.axis !== undefined;
    el.addEventListener("pointerdown", (e) => {
      e.preventDefault();
      el.setPointerCapture(e.pointerId);
      stick ? move(el, e) : press(el, true);
    });
    // Raw updates skip the wait for the next screen refresh, where the browser has them.
    if (stick) el.addEventListener("onpointerrawupdate" in window ? "pointerrawupdate" : "pointermove", (e) => { if (el.hasPointerCapture(e.pointerId)) move(el, e); });
    el.addEventListener("lostpointercapture", () => (stick ? move(el, null) : press(el, false)));
    el.addEventListener("contextmenu", (e) => e.preventDefault());
  }
  // Playing shouldn't keep the bar at the bottom awake.
  for (const t of ["pointerdown", "pointermove"]) root.addEventListener(t, (e) => e.stopPropagation());
  $("play").onclick = () => {
    if (control?.readyState !== "open") return;
    control.send(player ? "stop" : "play");
    asking = !player;
    draw();
    if (asking) tell("Asked the person sharing to let you play.");
  };
  $("touchToggle").onclick = () => { showTouch = $("touch").hidden; draw(); };
  $("test").onclick = () => { $("tester").hidden = !$("tester").hidden; };
  for (const t of ["gamepadconnected", "gamepaddisconnected"]) addEventListener(t, draw);
  draw();
}
