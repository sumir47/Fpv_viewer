"use strict";
const $ = (id) => document.getElementById(id);

let S = null;               // latest /api/status
let streaming = false;
let channelList = [];
let lastResultsKey = "";
let lastCapKey = "";
let lastCapFetch = 0;
let gainTimer = null;

// ---------------------------------------------------------------- helpers
function toast(msg, opts = {}) {
  const t = $("toast");
  t.textContent = msg;
  if (opts.href) {
    const a = document.createElement("a");
    a.href = opts.href; a.textContent = opts.linkText || "open"; a.target = "_blank";
    t.appendChild(a);
  }
  t.classList.toggle("err", !!opts.err);
  t.classList.remove("hidden");
  clearTimeout(toast._h);
  toast._h = setTimeout(() => t.classList.add("hidden"), opts.ms || 4500);
}

async function api(method, url, body) {
  try {
    const r = await fetch(url, {
      method, headers: { "Content-Type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    const d = await r.json();
    if (!d.ok) toast(d.error || "Something went wrong", { err: true, ms: 7000 });
    return d;
  } catch (e) {
    toast("Cannot reach the viewer - is it still running?", { err: true });
    return { ok: false };
  }
}

function fmtBytes(n) {
  if (n < 1024) return n + " B";
  if (n < 1048576) return (n / 1024).toFixed(0) + " KB";
  return (n / 1048576).toFixed(1) + " MB";
}
function fmtTime(s) {
  s = Math.max(0, Math.floor(s));
  return String(Math.floor(s / 60)).padStart(2, "0") + ":" + String(s % 60).padStart(2, "0");
}
function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}

// ---------------------------------------------------------------- tuning UI
async function loadChannels() {
  const r = await fetch("/api/channels");
  const d = await r.json();
  channelList = d.channels;
  const sel = $("sel-channel");
  for (const band of d.bands) {
    const g = document.createElement("optgroup");
    g.label = band.name;
    for (const ch of d.channels.filter((c) => c.band === band.code)) {
      const o = document.createElement("option");
      o.value = ch.mhz; o.textContent = `${ch.name} - ${ch.mhz} MHz`;
      g.appendChild(o);
    }
    sel.appendChild(g);
  }
  const ps = $("sel-preset");
  for (const p of d.presets) {
    const o = document.createElement("option");
    o.value = p.id; o.textContent = p.label; ps.appendChild(o);
  }
}

$("sel-channel").onchange = (e) => { if (e.target.value) $("in-freq").value = e.target.value; };
$("in-freq").oninput = (e) => {
  const v = parseFloat(e.target.value);
  const m = channelList.find((c) => c.mhz === v);
  $("sel-channel").value = m ? String(m.mhz) : "";
};

function currentGain() {
  return { auto_gain: $("chk-auto").checked, lna: +$("rng-lna").value, vga: +$("rng-vga").value };
}

async function watch(freq, std) {
  const f = parseFloat(freq);
  if (!f) { toast("Choose a channel or enter a frequency first", { err: true }); return; }
  const d = await api("POST", "/api/watch", Object.assign({ freq_mhz: f, standard: std }, currentGain()));
  if (d.ok) { streaming = false; toast(`Tuning to ${f} MHz…`); }
}

$("btn-watch").onclick = () => watch($("in-freq").value, $("sel-std").value);
$("btn-stop").onclick = () => api("POST", "/api/stop");
$("btn-scan").onclick = async () => {
  lastResultsKey = "";
  await api("POST", "/api/scan", { preset: $("sel-preset").value });
};
$("btn-recheck").onclick = async () => {
  const d = await api("POST", "/api/device/recheck");
  if (d.ok && d.device.ok) toast("Radio found");
};

$("btn-snap").onclick = async () => {
  const d = await api("POST", "/api/snapshot");
  if (d.ok) { toast("Saved " + d.name, { href: "/captures/" + encodeURIComponent(d.name), linkText: "view" }); refreshCaptures(true); }
};
$("btn-rec").onclick = async () => {
  if (S && S.record.active) {
    toast("Finishing recording…");
    const d = await api("POST", "/api/record/stop");
    if (d.ok && d.recording && d.recording.name) {
      const r = d.recording;
      toast(`Saved ${r.name} (${r.duration_s}s, ${fmtBytes(r.size_bytes)})`,
        { href: "/captures/" + encodeURIComponent(r.name), linkText: "play", ms: 8000, err: !!r.error });
    }
    refreshCaptures(true);
  } else {
    const d = await api("POST", "/api/record/start");
    if (d.ok) toast("Recording…");
  }
};

// gain
function sendGain() {
  clearTimeout(gainTimer);
  gainTimer = setTimeout(() => api("POST", "/api/gain",
    { auto: $("chk-auto").checked, lna: +$("rng-lna").value, vga: +$("rng-vga").value }), 150);
}
$("chk-auto").onchange = () => { $("manual-gain").classList.toggle("hidden", $("chk-auto").checked); sendGain(); };
$("rng-lna").oninput = () => { $("out-lna").textContent = $("rng-lna").value; sendGain(); };
$("rng-vga").oninput = () => { $("out-vga").textContent = $("rng-vga").value; sendGain(); };

document.addEventListener("keydown", (e) => {
  if (e.ctrlKey || e.metaKey || e.altKey) return;
  const tag = (e.target.tagName || "").toLowerCase();
  if (tag === "input" || tag === "select" || tag === "textarea") return;
  if (e.key === "s" || e.key === "S") { if (!$("btn-snap").disabled) $("btn-snap").click(); }
  else if (e.key === "r" || e.key === "R") { if (!$("btn-rec").disabled) $("btn-rec").click(); }
  else if (e.key === "Escape") { if (!$("btn-stop").disabled) $("btn-stop").click(); }
});

// ---------------------------------------------------------------- rendering
function badge(text, cls) { return el("span", "badge " + (cls || ""), text); }

function renderDevice(d, mode) {
  const pill = $("device-pill");
  if (!d.ok) { pill.textContent = "No radio"; pill.className = "pill bad"; }
  else {
    const name = d.simulate ? "Simulated radio" : "HackRF …" + (d.serial || "").slice(-6);
    const extra = mode === "scanning" ? " · scanning" : mode === "watching" ? " · watching" : "";
    pill.textContent = name + extra;
    pill.className = "pill " + (mode === "idle" ? "ok" : "busy");
  }
  $("device-alert").classList.toggle("hidden", d.ok);
  if (!d.ok) {
    $("alert-title").textContent = "Radio not ready";
    $("alert-detail").textContent = d.error || "";
    $("alert-hint").textContent = d.hint || "";
  }
}

function renderScreen(s) {
  const w = s.watch;
  const watching = s.mode === "watching";
  const img = $("video");
  if (watching && !streaming) {
    streaming = true;
    img.src = "/stream?t=" + Date.now();
    img.hidden = false;
  } else if (!watching && streaming) {
    streaming = false;
    img.hidden = true;
    img.removeAttribute("src");
  }
  const noPicture = !watching || (w.fps === 0 && !w.locked);
  $("placeholder").style.display = (watching && !noPicture) ? "none" : "";
  if (watching && noPicture) {
    $("placeholder").innerHTML = "";
    $("placeholder").append(el("div", "ph-title", "Looking for a signal…"),
      el("div", "ph-sub", `${w.freq_mhz} MHz${w.channel ? " (" + w.channel + ")" : ""} - if this stays here, check the transmitter is on and the antenna is attached.`));
    img.hidden = true;
  } else if (watching) {
    img.hidden = false;
  } else {
    $("placeholder").innerHTML = "";
    const scanning = s.mode === "scanning";
    $("placeholder").append(el("div", "ph-title", scanning ? "Scanning…" : "No picture"),
      el("div", "ph-sub", scanning ? "The radio is busy scanning." : ""));
    if (!scanning) {
      const sub = $("placeholder").lastChild;
      sub.append("Pick a channel and press ", el("b", "", "Watch"), ", or ", el("b", "", "Scan"), " to find one.");
    }
  }

  const b = $("badges");
  b.innerHTML = "";
  if (watching) {
    b.append(badge(`${w.freq_mhz} MHz${w.channel ? " · " + w.channel : ""}`));
    if (w.standard) b.append(badge(w.standard));
    b.append(badge(w.locked ? "LOCK" : "NO LOCK", w.locked ? "good" : "bad"));
    b.append(badge(w.colour ? "COLOUR" : "GREY", w.colour ? "good" : "warn"));
    if (w.fps) b.append(badge(w.fps + " fps"));
  }
  const eb = $("errbar");
  eb.textContent = w.error || "";
  eb.classList.toggle("hidden", !w.error);

  // signal meter: ADC RMS, ~12..60 counts is the healthy window
  const fill = $("meter-fill");
  const pct = watching ? Math.min(100, (w.adc_rms / 70) * 100) : 0;
  fill.style.width = pct + "%";
  fill.style.background = !watching ? "var(--ok)" : (w.adc_rms < 12 ? "var(--warn)" : (w.adc_rms > 60 ? "var(--bad)" : "var(--ok)"));
  $("meter-val").textContent = watching ? w.adc_rms : "";
  $("gain-now").textContent = watching
    ? `Now: LNA ${w.lna} dB · VGA ${w.vga} dB${w.auto_gain ? " (auto)" : ""}` : "";
}

function renderControls(s) {
  const ok = s.device.ok, mode = s.mode;
  const watching = mode === "watching";
  const hasPicture = watching && s.watch.fps > 0;
  $("btn-watch").disabled = !ok || mode === "scanning";
  $("btn-scan").disabled = !ok || mode === "scanning";
  $("btn-stop").disabled = !(watching || mode === "scanning");
  $("btn-snap").disabled = !hasPicture;
  $("btn-rec").disabled = !(watching || s.record.active);
  $("btn-rec").classList.toggle("on", s.record.active);
  $("rec-label").textContent = s.record.active ? "Stop recording" : "Record";
  $("recind").classList.toggle("hidden", !s.record.active);
  if (s.record.active) $("rectime").textContent = fmtTime(s.record.elapsed_s);
}

function renderScan(sc) {
  $("scan-msg").textContent = sc.error ? sc.error : (sc.message || "");
  const bar = $("scan-bar");
  bar.classList.toggle("hidden", !sc.running || !sc.total);
  $("scan-fill").style.width = sc.total ? (100 * sc.progress / sc.total) + "%" : "0";
  const key = JSON.stringify(sc.results.map((r) => [r.tune_mhz, r.analog, r.dbm, r.standard]));
  if (key === lastResultsKey) return;
  lastResultsKey = key;
  const ul = $("scan-results");
  ul.innerHTML = "";
  for (const r of sc.results) {
    const li = el("li", "result" + (r.analog ? " analog" : ""));
    const th = el("div", "thumb" + (r.thumb ? "" : " none"), r.thumb ? "" : "no video");
    if (r.thumb) th.style.backgroundImage = `url(${r.thumb})`;
    const mid = el("div");
    mid.append(el("div", "title", `${r.tune_mhz} MHz${r.channel ? " · " + r.channel : ""}`),
      el("div", "verdict", r.analog
        ? `Analog video (${r.standard}${r.colour ? ", colour" : ""})` : "Not analog video (Wi-Fi / digital / other)"),
      el("div", "verdict", `${r.dbm} dBm · ${r.over_db} dB over floor`));
    const btn = el("button", "btn", "Watch");
    btn.onclick = () => {
      $("in-freq").value = r.tune_mhz; $("in-freq").dispatchEvent(new Event("input"));
      $("sel-std").value = r.standard ? r.standard.toLowerCase() : "auto";
      watch(r.tune_mhz, $("sel-std").value);
    };
    li.append(th, mid, btn);
    ul.append(li);
  }
}

async function refreshCaptures(force) {
  const now = Date.now();
  if (!force && now - lastCapFetch < 4000) return;
  lastCapFetch = now;
  const r = await fetch("/api/captures");
  const d = await r.json();
  $("cap-dir").textContent = d.dir;
  const key = d.captures.map((c) => c.name + c.size_bytes).join("|");
  if (key === lastCapKey) return;
  lastCapKey = key;
  const ul = $("captures");
  ul.innerHTML = "";
  $("cap-empty").style.display = d.captures.length ? "none" : "";
  for (const c of d.captures.slice(0, 30)) {
    const li = el("li", "cap");
    const th = el("div", "thumb", c.kind === "video" ? "MP4" : "");
    if (c.kind === "image") th.style.backgroundImage = `url(/captures/${encodeURIComponent(c.name)})`;
    const nm = el("div");
    nm.append(el("div", "name", c.name), el("div", "muted small", fmtBytes(c.size_bytes)));
    const acts = el("div", "acts");
    const open = el("a", "", "open"); open.href = "/captures/" + encodeURIComponent(c.name); open.target = "_blank";
    const dl = el("a", "", "save"); dl.href = "/captures/" + encodeURIComponent(c.name) + "?download=1";
    const del = el("button", "del", "delete");
    del.onclick = async () => {
      if (!confirm("Delete " + c.name + "?")) return;
      const x = await api("DELETE", "/api/captures/" + encodeURIComponent(c.name));
      if (x.ok) refreshCaptures(true);
    };
    acts.append(open, dl, del);
    li.append(th, nm, acts);
    ul.append(li);
  }
}

// ---------------------------------------------------------------- main loop
let wasRecording = false;
async function tick() {
  try {
    const r = await fetch("/api/status");
    S = await r.json();
    renderDevice(S.device, S.mode);
    renderScreen(S);
    renderControls(S);
    renderScan(S.scan);
    if (wasRecording && !S.record.active) refreshCaptures(true);
    wasRecording = S.record.active;
    refreshCaptures(false);
  } catch (e) {
    $("device-pill").textContent = "viewer not responding";
    $("device-pill").className = "pill bad";
  }
  setTimeout(tick, 500);
}

loadChannels().then(() => { refreshCaptures(true); tick(); });
