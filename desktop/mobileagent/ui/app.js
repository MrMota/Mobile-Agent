"use strict";
const TOKEN = new URLSearchParams(location.search).get("t") || "";
const $ = (s, el = document) => el.querySelector(s);
const $$ = (s, el = document) => [...el.querySelectorAll(s)];
const esc = s => String(s ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

async function api(path, body) {
  const opt = { headers: { "X-Token": TOKEN } };
  if (body !== undefined) { opt.method = "POST"; opt.headers["Content-Type"] = "application/json"; opt.body = JSON.stringify(body); }
  const r = await fetch("/api/" + path, opt);
  if (!r.ok) throw new Error(r.status + " " + (await r.text()).slice(0, 200));
  return r.json();
}
const fileUrl = p => `/api/file?path=${encodeURIComponent(p)}&t=${encodeURIComponent(TOKEN)}`;
const shotUrl = n => `/api/shot?name=${encodeURIComponent(n)}&t=${encodeURIComponent(TOKEN)}`;

/* ---------------- markdown (escaped first, so model output can never inject HTML) ---------------- */
function inline(s) {
  return s
    .replace(/`([^`]+)`/g, (_, c) => `<code>${c}</code>`)
    .replace(/\*\*([^*]+)\*\*/g, "<b>$1</b>")
    .replace(/(^|[^*])\*([^*\s][^*]*)\*/g, "$1<i>$2</i>")
    .replace(/\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>')
    .replace(/(^|[\s(])(https?:\/\/[^\s<)]+)/g, '$1<a href="$2" target="_blank" rel="noopener">$2</a>');
}
function md(src) {
  const out = [];
  const lines = esc(src || "").split("\n");
  let i = 0, list = null, para = [];
  const flushPara = () => { if (para.length) { out.push("<p>" + inline(para.join("<br>")) + "</p>"); para = []; } };
  const flushList = () => { if (list) { out.push(`<${list.t}>` + list.items.map(x => `<li>${inline(x)}</li>`).join("") + `</${list.t}>`); list = null; } };
  while (i < lines.length) {
    const l = lines[i];
    const fence = l.match(/^\s*```(.*)$/);
    if (fence) {
      flushPara(); flushList();
      const code = [];
      i++;
      while (i < lines.length && !/^\s*```/.test(lines[i])) code.push(lines[i++]);
      out.push(`<pre><code>${code.join("\n")}</code></pre>`);
      i++; continue;
    }
    const h = l.match(/^(#{1,4})\s+(.*)$/);
    if (h) { flushPara(); flushList(); out.push(`<h${h[1].length + 1}>${inline(h[2])}</h${h[1].length + 1}>`); i++; continue; }
    if (/^\s*\|.*\|\s*$/.test(l) && i + 1 < lines.length && /^\s*\|[\s:|-]+\|\s*$/.test(lines[i + 1])) {
      flushPara(); flushList();
      const cells = r => r.trim().replace(/^\||\|$/g, "").split("|").map(c => inline(c.trim()));
      let t = "<table><tr>" + cells(l).map(c => `<th>${c}</th>`).join("") + "</tr>";
      i += 2;
      while (i < lines.length && /^\s*\|.*\|\s*$/.test(lines[i])) t += "<tr>" + cells(lines[i++]).map(c => `<td>${c}</td>`).join("") + "</tr>";
      out.push(t + "</table>"); continue;
    }
    const li = l.match(/^\s*([-*+]|\d+[.)])\s+(.*)$/);
    if (li) {
      flushPara();
      const t = /\d/.test(li[1]) ? "ol" : "ul";
      if (!list || list.t !== t) { flushList(); list = { t, items: [] }; }
      list.items.push(li[2]); i++; continue;
    }
    if (!l.trim()) { flushPara(); flushList(); i++; continue; }
    flushList(); para.push(l); i++;
  }
  flushPara(); flushList();
  return out.join("");
}

/* ---------------- tabs ---------------- */
let tab = "chat";
const subOf = { lib: "media", set: "general" };
function showTab(t, subName) {
  tab = t;
  $$(".tabs button").forEach(b => b.classList.toggle("on", b.dataset.tab === t));
  $$(".tab").forEach(s => s.classList.toggle("on", s.id === "tab-" + t));
  if (subName) showSub(t === "library" ? "lib" : "set", subName, false);
  if (t === "library") loadLibrary();
  if (t === "settings") loadSettingsSub();
  if (t === "image" || t === "video") loadStudio();
}
function showSub(group, name, load = true) {
  subOf[group] = name;
  $$(`.subtabs[data-group="${group}"] button[data-sub]`).forEach(x => x.classList.toggle("on", x.dataset.sub === name));
  $$(`.sub[data-group="${group}"]`).forEach(x => x.classList.toggle("on", x.id === "sub-" + name));
  if (load) group === "lib" ? loadLibrary() : loadSettingsSub();
}
function loadSettingsSub() {
  const n = subOf.set;
  if (n === "general") loadSettings();
  else if (n === "mcp") loadMcp();
  else loadSkills();
}
$$(".tabs button").forEach(b => b.onclick = () => showTab(b.dataset.tab));
$$(".subtabs[data-group] button[data-sub]").forEach(b => b.onclick = () => showSub(b.closest(".subtabs").dataset.group, b.dataset.sub));
document.addEventListener("click", e => {
  const g = e.target.closest("[data-goto]"); if (!g) return;
  e.preventDefault();
  const to = g.dataset.goto;
  if (to === "mcp") showTab("settings", "mcp"); else if (to === "library") showTab("library", "media"); else showTab(to);
});

/* ---------------- chat ---------------- */
let state = null, version = -1, renderedKey = "";
const msgsEl = $("#msgs");

function argPreview(args) {
  try {
    const a = JSON.parse(args || "{}");
    const v = a.path || a.dir || a.command || a.url || a.query || a.apk || a.name || a.pattern || Object.values(a)[0] || "";
    return typeof v === "string" ? v : JSON.stringify(v);
  } catch { return args || ""; }
}

function renderMessages() {
  const s = state;
  const msgs = s.conversation.messages;
  const results = {};
  for (const m of msgs) if (m.role === "tool") results[m.tool_call_id] = m;
  const atBottom = msgsEl.scrollHeight - msgsEl.scrollTop - msgsEl.clientHeight < 80;
  const parts = [];
  for (const m of msgs) {
    if (m.role === "user") parts.push(`<div class="msg user">${esc(m.content)}</div>`);
    else if (m.role === "assistant") {
      let h = "";
      if (m.thinking) h += `<details class="think"><summary>Thinking</summary><div>${esc(m.thinking)}</div></details>`;
      if (m.content && m.content.trim()) h += `<div class="body">${md(m.content)}</div>`;
      for (const c of m.tool_calls || []) {
        const r = results[c.id];
        const cls = !r ? "wait" : r.is_error ? "err" : "";
        let detail = `ARGUMENTS\n${prettyArgs(c.arguments)}`;
        if (r) detail += `\n\nRESULT\n${r.content}`;
        const shots = (r?.images || []).map(n => `<img class="shot" loading="lazy" src="${shotUrl(n)}" alt="screenshot">`).join("");
        const undo = !r?.checkpoint ? "" : r.undone ? `<span class="undone">undone</span>` : s.running ? "" : `<button type="button" class="undo" data-undo="${esc(r.id)}" title="Put back the files this step changed">Undo</button>`;
        h += `<details class="tool ${cls}"><summary><i class="dot"></i><b>${esc(c.name)}</b><span class="arg">${esc(argPreview(c.arguments))}</span>${shots ? '<span class="cam">▣</span>' : ""}${undo}</summary>${shots ? `<div class="shots">${shots}</div>` : ""}<pre>${esc(detail)}</pre></details>`;
        const media = (r?.files || []).filter(isMedia);
        if (media.length) h += `<div class="attach">${media.map(mediaEl).join("")}</div>`;
      }
      if (h) parts.push(`<div class="msg assistant">${h}</div>`);
    } else if (m.role === "note") parts.push(`<div class="note">${esc(m.content)}</div>`);
    else if (m.role === "error") parts.push(`<div class="error">${esc(m.content)}</div>`);
    else if (m.role === "summary") parts.push(`<details class="summary"><summary>Earlier messages were summarized to save context</summary>${md(m.content)}</details>`);
  }
  if (s.streaming && (s.streaming.content || s.streaming.thinking)) {
    let h = "";
    if (s.streaming.thinking) h += `<details class="think" open><summary>Thinking…</summary><div>${esc(s.streaming.thinking.slice(-3000))}</div></details>`;
    if (s.streaming.content) h += `<div class="body">${md(s.streaming.content)}</div>`;
    parts.push(`<div class="msg assistant">${h}</div>`);
  }
  // keep <details> that the user opened
  const open = new Set($$("details[open]", msgsEl).map((d, i) => d.querySelector("summary")?.textContent + i));
  $("#empty").hidden = msgs.length > 0;
  $$(".msg,.note,.error,.summary", msgsEl).forEach(e => e.remove());
  msgsEl.insertAdjacentHTML("beforeend", parts.join(""));
  $$("details", msgsEl).forEach((d, i) => { if (open.has(d.querySelector("summary")?.textContent + i)) d.open = true; });
  if (atBottom) msgsEl.scrollTop = msgsEl.scrollHeight;
}
const VIDEO_RE = /\.(mp4|webm|mov|mkv)$/i, IMAGE_RE = /\.(png|jpe?g|webp|gif|bmp)$/i;
const isMedia = p => VIDEO_RE.test(p) || IMAGE_RE.test(p);
const mediaEl = p => VIDEO_RE.test(p)
  ? `<video controls preload="metadata" src="${fileUrl(p)}" data-path="${esc(p)}"></video>`
  : `<img loading="lazy" src="${fileUrl(p)}" alt="" data-open="${esc(p)}">`;
function prettyArgs(a) { try { return JSON.stringify(JSON.parse(a || "{}"), null, 2); } catch { return a; } }

function renderChrome() {
  const s = state;
  // chats
  $("#chatList").innerHTML = s.chats.map(c => `<div class="chatitem ${c.id === s.conversation.id ? "on" : ""}" data-id="${esc(c.id)}"><span>${esc(c.title)}</span><button class="x" title="Delete" data-del="${esc(c.id)}">✕</button></div>`).join("");
  // status / buttons
  $("#status").hidden = !s.running;
  $("#statusText").textContent = s.status || "Working…";
  $("#stopBtn").hidden = !s.running;
  $("#sendBtn").disabled = s.running;
  const last = s.conversation.messages[s.conversation.messages.length - 1];
  $("#continueBtn").hidden = s.running || !last || !["note", "error"].includes(last.role);
  // approval
  const ap = s.approval;
  $("#approval").hidden = !ap;
  if (ap) { $("#apTool").textContent = ap.tool; $("#apDetails").textContent = ap.details || "(no arguments)"; }
  // plan
  const plan = s.plan || [];
  $("#planBox").hidden = !plan.length && !s.stats?.prompt_tokens;
  let curSet = false;
  $("#planList").innerHTML = plan.map(p => {
    const done = /^\s*\[(x|X|✓)\]/.test(p);
    const text = p.replace(/^\s*\[[^\]]?\]\s*/, "");
    let cls = done ? "done" : "";
    if (!done && !curSet) { cls = "cur"; curSet = true; }
    return `<li class="${cls}">${esc(text)}</li>`;
  }).join("");
  const st = s.stats || {};
  $("#tokens").textContent = st.prompt_tokens ? `Last call: ${st.prompt_tokens.toLocaleString()} in · ${st.output_tokens.toLocaleString()} out${st.model ? " · " + st.model : ""}` : "";
  // connection
  const c = s.connection || {};
  const conn = $("#conn");
  conn.className = "conn " + (c.state === "connected" ? "ok" : c.state === "failed" ? "bad" : "");
  conn.querySelector("span").textContent = c.state === "connected" ? c.detail : c.state === "failed" ? "Not connected: " + c.detail : "Connecting…";
  conn.title = c.detail || "";
  $("#modelBadge").textContent = (s.model || "no model") + " ▾";
  if (s.setup) renderSetupJob(s.setup);
  if (s.studio) renderStudio(s.studio);
  if (tab === "settings" && subOf.set === "mcp") refreshMcpSoon();
}
let mcpTimer = 0;
function refreshMcpSoon() { if (!mcpTimer) mcpTimer = setTimeout(() => { mcpTimer = 0; if (!$("#mcpDlg").open) loadMcp(); }, 800); }

async function poll() {
  for (;;) {
    try {
      const s = await api("state?v=" + version);
      const changed = s.version !== version;
      version = s.version; state = s;
      if (changed) {
        const key = JSON.stringify([s.conversation.id, s.conversation.messages.length, s.conversation.messages.at(-1)?.id, s.streaming, s.approval?.id, s.running]);
        if (key !== renderedKey) { renderedKey = key; renderMessages(); }
        renderChrome();
      }
    } catch (e) {
      await new Promise(r => setTimeout(r, 1500));
    }
  }
}

const input = $("#input");
function autosize() { input.style.height = "auto"; input.style.height = Math.min(input.scrollHeight, 240) + "px"; }
input.addEventListener("input", autosize);
input.addEventListener("keydown", e => { if (e.key === "Enter" && !e.shiftKey && !e.isComposing) { e.preventDefault(); $("#composer").requestSubmit(); } });
$("#composer").onsubmit = async e => {
  e.preventDefault();
  const text = input.value.trim();
  if (!text || state?.running) return;
  input.value = ""; autosize();
  try { await api("send", { text }); } catch (err) { alert(err.message); input.value = text; }
};
$("#stopBtn").onclick = () => api("stop", {});
$("#continueBtn").onclick = () => api("continue", {});
$("#newChat").onclick = () => { api("new", {}); input.focus(); };
$("#chatList").onclick = e => {
  const del = e.target.closest("[data-del]");
  if (del) { e.stopPropagation(); if (confirm("Delete this chat?")) api("delete", { id: del.dataset.del }); return; }
  const it = e.target.closest(".chatitem");
  if (it) api("open", { id: it.dataset.id });
};
$("#approval").onclick = e => { const b = e.target.closest("[data-d]"); if (b) api("decide", { decision: b.dataset.d }); };
$$(".starters button").forEach(b => b.onclick = () => { input.value = b.dataset.p; autosize(); input.focus(); });
$("#modelBadge").onclick = () => showTab("settings");

/* ---------------- library ---------------- */
let libPath = "";
const human = n => n < 1024 ? n + " B" : n < 1048576 ? (n / 1024).toFixed(1) + " KB" : n < 1073741824 ? (n / 1048576).toFixed(1) + " MB" : (n / 1073741824).toFixed(2) + " GB";
const when = t => new Date(t * 1000).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });
function icon(it) {
  if (it.dir) return "📁";
  const e = it.name.split(".").pop().toLowerCase();
  return { apk: "📱", exe: "🎮", png: "🖼", jpg: "🖼", jpeg: "🖼", webp: "🖼", gif: "🖼", mp4: "🎬", webm: "🎬", py: "🐍", java: "☕", md: "📝", txt: "📝", json: "🧾", zip: "🗜", html: "🌐" }[e] || "📄";
}
async function loadLibrary() {
  if (subOf.lib === "files") {
    const d = await api("files?path=" + encodeURIComponent(libPath));
    libPath = d.path;
    const segs = d.path ? d.path.split("/") : [];
    $("#crumbs").innerHTML = `<a data-p="">${esc(d.root)}</a>` + segs.map((s, i) => ` / <a data-p="${esc(segs.slice(0, i + 1).join("/"))}">${esc(s)}</a>`).join("");
    $("#files").innerHTML = (d.path ? `<div class="frow" data-up="1"><span>↩</span><span>..</span><span></span><span></span></div>` : "") +
      (d.items.length || d.path ? d.items.map(it => `<div class="frow" data-path="${esc(it.path)}" data-dir="${it.dir ? 1 : ""}"><span>${icon(it)}</span><span>${esc(it.name)}</span><span class="s">${it.dir ? "" : human(it.size)}</span><span class="t">${when(it.mtime)}</span></div>`).join("")
        : `<div class="blank">The workspace is empty. Things the agent makes show up here.</div>`);
  } else {
    const d = await api("media");
    $("#media").innerHTML = d.items.length ? d.items.map(m => `<div class="tile" data-path="${esc(m.path)}">${m.video ? `<video src="${fileUrl(m.path)}" muted preload="metadata"></video>` : `<img loading="lazy" src="${fileUrl(m.path)}" alt="">`}<div>${esc(m.name)}</div></div>`).join("")
      : `<div class="blank">No images or videos in the workspace yet.</div>`;
  }
}
$("#crumbs").onclick = e => { const a = e.target.closest("a"); if (a) { libPath = a.dataset.p; loadLibrary(); } };
$("#files").onclick = e => {
  const r = e.target.closest(".frow"); if (!r) return;
  if (r.dataset.up) { libPath = libPath.split("/").slice(0, -1).join("/"); loadLibrary(); }
  else if (r.dataset.dir) { libPath = r.dataset.path; loadLibrary(); }
  else api("open_path", { path: r.dataset.path, reveal: true });
};
$("#media").onclick = e => { const t = e.target.closest(".tile"); if (t) api("open_path", { path: t.dataset.path }); };
$("#openWs").onclick = () => api("open_path", { path: libPath });

/* ---------------- skills ---------------- */
async function loadSkills() {
  const d = await api("skills");
  $("#skillsDir").textContent = d.dir;
  $("#skills").innerHTML = d.skills.map(s => `<label class="skill"><input type="checkbox" data-n="${esc(s.name)}" ${s.enabled ? "checked" : ""}><span><b>${esc(s.name)}</b><p>${esc(s.description)}</p></span></label>`).join("") || `<p class="muted">No skills.</p>`;
}
$("#skills").onchange = e => { const c = e.target.closest("input[data-n]"); if (c) api("skills/toggle", { name: c.dataset.n, enabled: c.checked }); };

/* ---------------- settings ---------------- */
let backend = "ollama";
function setBackend(b) {
  backend = b;
  $$("#backendSeg button").forEach(x => x.classList.toggle("on", x.dataset.b === b));
  $("#ollamaFields").hidden = b !== "ollama";
  $("#openaiFields").hidden = b !== "openai";
  $("#numCtx").disabled = b !== "ollama";
}
$$("#backendSeg button").forEach(b => b.onclick = () => setBackend(b.dataset.b));

async function loadSettings() {
  const d = await api("settings");
  const s = d.settings;
  setBackend(s.backend || "ollama");
  $("#ollamaUrl").value = s.ollama_url || "";
  $("#openaiUrl").value = s.openai_url || "";
  $("#openaiKey").value = "";
  $("#keyState").textContent = s.openai_key_set ? "(a key is saved)" : "(none saved; local servers usually need none)";
  $("#numCtx").value = s.num_ctx || "";
  $("#temperature").value = s.temperature ?? "";
  $("#think").checked = !!s.think;
  $("#approval").value = s.approval;
  $("#workspace").value = s.workspace;
  $("#maxSteps").value = s.max_steps;
  $("#custom").value = s.custom_instructions || "";
  $("#desktopControl").checked = s.desktop_control !== false;
  const vm = s.vision_model || "";
  $("#visionModel").innerHTML = [`<option value="">Automatic (the chat model if it can see, else an installed vision model)</option>`]
    .concat(d.models.filter(m => m.name !== "auto").map(m => `<option value="${esc(m.name)}" ${m.name === vm ? "selected" : ""}>${esc(m.name)}</option>`)).join("");
  if (vm && !d.models.some(m => m.name === vm)) $("#visionModel").insertAdjacentHTML("beforeend", `<option value="${esc(vm)}" selected>${esc(vm)}</option>`);
  fillModels(d.models, s.model);
  $("#connDetail").textContent = d.connection.state === "connected" ? "Connected · " + d.connection.detail : d.connection.state === "failed" ? d.connection.detail : "";
  $("#about").textContent = `Mobile Agent desktop ${d.version} · settings and chats: ${d.data_dir}`;
  $("#modelBadge").textContent = (s.model || "no model") + " ▾";
  loadBuildTools();
}
function fillModels(models, cur) {
  const sel = $("#model");
  const names = models.map(m => m.name);
  if (cur && !names.includes(cur)) names.unshift(cur);
  sel.innerHTML = names.map(n => {
    const m = models.find(x => x.name === n);
    const label = n === "auto" ? "auto (router picks an available model)" : n + (m?.detail ? `  ·  ${m.detail}` : "");
    return `<option value="${esc(n)}" ${n === cur ? "selected" : ""}>${esc(label)}</option>`;
  }).join("") || `<option value="">No models: connect first</option>`;
}
$("#saveConn").onclick = async () => {
  const changes = { backend, ollama_url: $("#ollamaUrl").value.trim(), openai_url: $("#openaiUrl").value.trim() };
  const key = $("#openaiKey").value.trim();
  if (key) changes.openai_key = key;
  $("#connDetail").textContent = "Connecting…";
  await api("settings", { changes });
  setTimeout(waitConnected, 400);
};
$("#clearKey").onclick = async () => { await api("settings", { changes: { clear_openai_key: true } }); loadSettings(); };
$("#refreshModels").onclick = async () => { $("#connDetail").textContent = "Connecting…"; await api("refresh_models", {}); setTimeout(waitConnected, 400); };
async function waitConnected(n = 0) {
  const d = await api("settings");
  if (d.connection.state === "checking" && n < 40) return setTimeout(() => waitConnected(n + 1), 400);
  loadSettings();
}
$("#model").onchange = async () => { await api("settings", { changes: { model: $("#model").value } }); $("#modelBadge").textContent = $("#model").value + " ▾"; };
$("#saveAgent").onclick = async () => {
  const t = $("#temperature").value.trim();
  await api("settings", { changes: {
    approval: $("#approval").value, workspace: $("#workspace").value.trim(), max_steps: parseInt($("#maxSteps").value) || 60,
    custom_instructions: $("#custom").value, num_ctx: parseInt($("#numCtx").value) || 0, temperature: t === "" ? null : parseFloat(t), think: $("#think").checked,
    desktop_control: $("#desktopControl").checked, vision_model: $("#visionModel").value,
  } });
  $("#savedNote").textContent = "Saved";
  setTimeout(() => $("#savedNote").textContent = "", 2000);
};
$("#think").onchange = () => api("settings", { changes: { think: $("#think").checked } });

async function loadBuildTools() {
  const d = await api("buildtools");
  const li = it => `<li><i class="${it.ok ? "ok" : "no"}">${it.ok ? "✓" : "✗"}</i><span><b>${esc(it.name)}</b><em>${esc(it.detail)}</em></span></li>`;
  $("#btAndroid").innerHTML = d.android.items.map(li).join("");
  $("#btGames").innerHTML = d.games.items.map(li).join("");
  $("#setupAndroid").textContent = d.android.ready ? "Android: ready ✓ (repair)" : "Set up Android";
  $("#setupGames").textContent = d.games.ready ? "PC games: ready ✓ (repair)" : "Set up PC games";
  renderSetupJob(d.job);
}
let lastJobRunning = false;
function renderSetupJob(j) {
  const busy = !!j.running;
  $("#setupAndroid").disabled = $("#setupGames").disabled = busy;
  const log = $("#setupLog");
  if (busy || j.log) { log.hidden = false; log.textContent = busy ? `${j.kind === "android" ? "Android" : "PC games"} setup: ${j.status}…` : j.log; }
  if (lastJobRunning && !busy && tab === "settings") loadBuildTools();
  lastJobRunning = busy;
}
$("#setupAndroid").onclick = () => {
  if (confirm("Set up Android build tools?\n\nThis downloads and installs JDK 17 (winget, Eclipse Temurin) if missing, and the Android SDK command-line tools, platform-tools, build-tools and an Android platform from Google (about 1 GB).\n\nBy continuing you accept the Android SDK License Agreement and the Temurin license.")) api("setup", { kind: "android" });
};
$("#setupGames").onclick = () => {
  if (confirm("Set up PC game tools?\n\nThis installs Python 3.12 with winget if it is missing (accepting its license), then pygame and PyInstaller in a private environment.")) api("setup", { kind: "games" });
};

/* ---------------- start ---------------- */
api("settings").then(d => { $("#modelBadge").textContent = (d.settings.model || "no model") + " ▾"; }).catch(() => {});
poll();
input.focus();

// click a screenshot in a tool result to see it full width
document.addEventListener("click", e => { const img = e.target.closest("img.shot"); if (img) img.classList.toggle("big"); });

/* ---------------- media in chat: click to open in the default app ---------------- */
document.addEventListener("click", e => {
  const im = e.target.closest("img[data-open]");
  if (im) api("open_path", { path: im.dataset.open });
});

/* ---------------- studio: Image and Video tabs ---------------- */
const IMG_RATIOS = ["1:1", "9:16", "16:9", "3:4", "4:3", "2:3", "3:2"];
const VID_RATIOS = ["1:1", "9:16", "16:9"];
const VID_LENGTHS = [3, 5, 8, 10];
const studioUi = { model: "krea2", ratio: "9:16", expand: { krea2: true, ming: false }, vRatio: "1:1", vLen: 5, frame: "" };
let studioState = { running: null, error: null, latest: {} }, comfyInfo = null, lastRunning = null;

function pills(el, options, cur, onPick, label = x => x) {
  el.innerHTML = options.map(o => `<button type="button" data-v="${esc(o)}" class="${String(o) === String(cur) ? "on" : ""}">${esc(label(o))}</button>`).join("");
  el.onclick = e => { const b = e.target.closest("button[data-v]"); if (b) { onPick(b.dataset.v); } };
}
function drawImageForm() {
  $$("#imgModel button").forEach(b => b.classList.toggle("on", b.dataset.v === studioUi.model));
  $("#imgModelHint").textContent = studioUi.model === "krea2" ? "Fast. Photoreal and illustrated scenes, characters, stickers." : "Design model. Posters, logos and layouts with readable text: put the words in \"quotes\".";
  pills($("#imgRatio"), IMG_RATIOS, studioUi.ratio, v => { studioUi.ratio = v; drawImageForm(); });
  $("#imgExpand").checked = studioUi.expand[studioUi.model];
  $("#imgExpandHint").textContent = studioUi.model === "krea2" ? "The workflow's text model rewrites a short prompt into a detailed one. Slower" : "The workflow's text model plans the layout first. Much slower";
}
$("#imgModel").onclick = e => { const b = e.target.closest("button[data-v]"); if (b) { studioUi.model = b.dataset.v; drawImageForm(); } };
$("#imgExpand").onchange = () => { studioUi.expand[studioUi.model] = $("#imgExpand").checked; };
function drawVideoForm() {
  pills($("#vidLen"), VID_LENGTHS, studioUi.vLen, v => { studioUi.vLen = +v; drawVideoForm(); }, v => v + "s");
  pills($("#vidRatio"), VID_RATIOS, studioUi.vRatio, v => { studioUi.vRatio = v; drawVideoForm(); });
  $("#vidFastHint").textContent = $("#vidFast").checked ? "4 steps, a few minutes" : "20 steps, higher quality, much slower";
  const f = $("#vidFrame");
  f.hidden = !studioUi.frame;
  f.innerHTML = studioUi.frame ? `<img src="${fileUrl(studioUi.frame)}" alt="First frame">` : "";
}
$("#vidFast").onchange = drawVideoForm;
$("#vidPick").onclick = () => $("#vidFile").click();
$("#vidFile").onchange = async () => {
  const file = $("#vidFile").files[0]; if (!file) return;
  const data = await new Promise((ok, bad) => { const r = new FileReader(); r.onload = () => ok(r.result); r.onerror = bad; r.readAsDataURL(file); });
  const d = await api("upload", { name: file.name, data });
  if (d.ok) { studioUi.frame = d.path; drawVideoForm(); loadStudio(); } else alert(d.error);
  $("#vidFile").value = "";
};
$("#vidImages").onclick = e => { const t = e.target.closest("[data-path]"); if (t) { studioUi.frame = t.dataset.path; drawVideoForm(); } };
$("#imgRecent").onclick = e => { const t = e.target.closest("[data-path]"); if (t) api("open_path", { path: t.dataset.path }); };

function thumb(m) {
  return `<div class="thumb" data-path="${esc(m.path)}" title="${esc(m.name)}">${m.video ? `<video src="${fileUrl(m.path)}" muted preload="metadata"></video><i class="play">▶</i>` : `<img loading="lazy" src="${fileUrl(m.path)}" alt="">`}</div>`;
}
async function loadStudio() {
  try { comfyInfo = await api("comfy"); } catch { return; }
  const on = comfyInfo.enabled && !!comfyInfo.url;
  $$("[data-setup]").forEach(x => x.hidden = on);
  $$("[data-studio]").forEach(x => x.hidden = !on);
  drawImageForm(); drawVideoForm();
  const imgs = comfyInfo.media.filter(m => !m.video);
  $("#imgRecentHead").hidden = !imgs.length;
  $("#imgRecent").innerHTML = imgs.slice(0, 12).map(thumb).join("");
  $("#vidPickNote").hidden = !imgs.length;
  $("#vidImages").innerHTML = imgs.slice(0, 16).map(m => thumb(m).replace('class="thumb"', `class="thumb${m.path === studioUi.frame ? " sel" : ""}"`)).join("");
  renderStudio(comfyInfo.studio);
}
function renderStudio(st) {
  studioState = st;
  for (const kind of ["image", "video"]) {
    const box = $(`.runctl[data-kind="${kind}"]`);
    if (!box) continue;
    const mine = st.running && st.running.kind === kind;
    const other = st.running && !mine;
    let h = "";
    if (mine) {
      h = `<div class="bar"><i></i></div><div class="prog">› ${esc(st.running.progress || "")}</div><button type="button" class="ghost wide" data-cancel>Cancel</button>`;
    } else {
      const ready = kind === "image" ? $("#imgPrompt").value.trim() : (studioUi.frame && $("#vidPrompt").value.trim());
      h = `<button type="button" class="primary wide" data-run="${kind}" ${!ready || other ? "disabled" : ""}>${other ? "Waiting for the other render" : kind === "image" ? "Generate image" : "Generate video"}</button>`;
    }
    if (st.error && st.error.kind === kind && !mine) h += `<p class="err small">${esc(st.error.message)}</p>`;
    if (box.innerHTML !== h) box.innerHTML = h;
    const res = (st.latest[kind] || []);
    const out = $(kind === "image" ? "#imgResults" : "#vidResults");
    const html = res.map(p => `<div class="glass result">${mediaEl(p)}<div class="row"><button class="ghost" data-openfile="${esc(p)}">Open</button>${kind === "image" && IMAGE_RE.test(p) ? `<button class="ghost" data-animate="${esc(p)}">Animate</button>` : ""}<span class="muted small">${esc(p.split("/").pop())}</span></div></div>`).join("");
    if (out.dataset.html !== html) { out.innerHTML = html; out.dataset.html = html; }
  }
  const was = lastRunning; lastRunning = st.running?.kind || null;
  if (was && !lastRunning && (tab === "image" || tab === "video")) loadStudio();
}
["#imgPrompt", "#vidPrompt"].forEach(s => $(s).addEventListener("input", () => renderStudio(studioState)));
document.addEventListener("click", async e => {
  const run = e.target.closest("[data-run]");
  if (run) {
    const d = run.dataset.run === "image"
      ? await api("studio/image", { model: studioUi.model, prompt: $("#imgPrompt").value.trim(), aspect_ratio: studioUi.ratio, expand_prompt: studioUi.expand[studioUi.model] })
      : await api("studio/video", { image: studioUi.frame, prompt: $("#vidPrompt").value.trim(), seconds: studioUi.vLen, aspect_ratio: studioUi.vRatio, fast: $("#vidFast").checked });
    if (!d.ok) alert(d.error);
    return;
  }
  if (e.target.closest("[data-cancel]")) { api("studio/cancel", {}); return; }
  const of = e.target.closest("[data-openfile]"); if (of) { api("open_path", { path: of.dataset.openfile }); return; }
  const an = e.target.closest("[data-animate]"); if (an) { studioUi.frame = an.dataset.animate; showTab("video"); }
});

/* ---------------- Settings > MCP servers ---------------- */
const WF_USE = { ming_image: "comfy_generate_image · ming", krea2_image: "comfy_generate_image · krea2", minimax_h3_i2v: "comfy_image_to_video" };
function setStat(el, state, text) { el.className = "stat " + (state > 0 ? "good" : state < 0 ? "bad" : ""); el.querySelector("span").textContent = text; }
async function loadMcp() {
  const [c, m] = await Promise.all([api("comfy"), api("mcp")]);
  comfyInfo = c;
  $("#comfyOn").checked = c.enabled;
  if (document.activeElement !== $("#comfyUrl")) $("#comfyUrl").value = c.url || "";
  $("#wfList").innerHTML = c.workflows.length ? c.workflows.map(w => `<div><span class="glyph">›</span><code>${esc(w)}</code><span class="muted small">${esc(WF_USE[w] || "comfy_run_workflow")}</span></div>`).join("") : `<span class="muted small">No workflows</span>`;
  renderMcp(m.servers);
}
let mcpOpen = new Set();
function renderMcp(servers) {
  $("#mcpList").innerHTML = servers.length ? servers.map(s => {
    const st = s.status || {};
    const [state, text] = !s.enabled ? [0, "off"] : st.state === "ok" ? [1, `${st.tools.length} tools`] : st.state === "error" ? [-1, st.message] : st.state === "connecting" ? [0, "connecting…"] : [0, "not connected"];
    const open = mcpOpen.has(s.id);
    return `<div class="card srv" data-id="${esc(s.id)}">
      <div class="cardhead"><div class="grow" data-toggleopen><b>${esc(s.name)}</b><div class="muted small mono">${esc(s.url || s.command)}</div></div>
        <label class="switch"><input type="checkbox" data-enable ${s.enabled ? "checked" : ""}><span></span></label></div>
      <span class="stat ${state > 0 ? "good" : state < 0 ? "bad" : ""}"><i></i><span>${esc(text)}</span></span>
      ${open ? `<div class="tools">${(st.tools || []).map(t => `<div><span class="glyph">›</span><div><code>${esc(t.name)}</code><p class="muted small">${esc(t.description)}</p></div></div>`).join("")}</div>
      <div class="row"><button class="ghost" data-reconnect>Reconnect</button><button class="ghost" data-edit>Edit</button><button class="ghost danger" data-remove>Remove</button></div>` : `<a class="small" data-toggleopen>Details</a>`}
    </div>`;
  }).join("") : `<p class="muted small">None yet</p>`;
  $("#mcpList")._servers = servers;
}
$("#mcpList").onclick = async e => {
  const card = e.target.closest(".srv"); if (!card) return;
  const id = card.dataset.id, s = ($("#mcpList")._servers || []).find(x => x.id === id);
  if (e.target.closest("[data-toggleopen]")) { mcpOpen.has(id) ? mcpOpen.delete(id) : mcpOpen.add(id); renderMcp($("#mcpList")._servers); }
  else if (e.target.closest("[data-reconnect]")) { await api("mcp/connect", { id }); loadMcp(); }
  else if (e.target.closest("[data-edit]")) openMcpDialog(s);
  else if (e.target.closest("[data-remove]")) { if (confirm(`Remove ${s.name}?\n\nThe agent loses this server's tools. Files on the server are not touched.`)) { await api("mcp/remove", { id }); loadMcp(); } }
};
$("#mcpList").onchange = async e => {
  const c = e.target.closest("[data-enable]"); if (!c) return;
  await api("mcp/toggle", { id: c.closest(".srv").dataset.id, enabled: c.checked }); loadMcp();
};
$("#comfyOn").onchange = async () => { await api("comfy/settings", { enabled: $("#comfyOn").checked }); loadMcp(); };
$("#comfySave").onclick = async () => {
  const url = $("#comfyUrl").value.trim();
  if (!url) return setStat($("#comfyStat"), -1, "Enter the address first");
  setStat($("#comfyStat"), 0, "Checking…");
  const s = await api("comfy/settings", { url });
  $("#comfyUrl").value = s.url;
  const t = await api("comfy/test", {});
  setStat($("#comfyStat"), t.ok ? 1 : -1, t.detail);
};
$("#wfImport").onclick = () => $("#wfFile").click();
$("#wfFile").onchange = async () => {
  const f = $("#wfFile").files[0]; if (!f) return;
  const d = await api("comfy/import", { name: f.name.replace(/\.json$/i, ""), text: await f.text() });
  $("#wfNote").textContent = d.ok ? "Imported workflow " + d.name : "Import failed: " + d.error;
  $("#wfFile").value = ""; loadMcp();
};

let mcpEditing = null, mcpKind = "url";
function setMcpKind(k) {
  mcpKind = k;
  $$("#mKind button").forEach(b => b.classList.toggle("on", b.dataset.k === k));
  $$("#mcpForm > div[data-k]").forEach(d => d.hidden = d.dataset.k !== k);
}
$("#mKind").onclick = e => { const b = e.target.closest("button[data-k]"); if (b) setMcpKind(b.dataset.k); };
function openMcpDialog(s) {
  mcpEditing = s || null;
  $("#mcpDlgTitle").textContent = s ? "Edit " + s.name : "Add MCP server";
  $("#mName").value = s?.name || "";
  $("#mUrl").value = s?.url || "";
  const h = Object.entries(s?.headers || {})[0];
  $("#mHeader").value = h ? `${h[0]}: ${h[1]}` : "";
  $("#mCmd").value = s?.command || "";
  $("#mCwd").value = s?.cwd || "";
  $("#mEnv").value = Object.entries(s?.env || {}).map(([k, v]) => `${k}=${v}`).join("\n");
  $("#mErr").hidden = true;
  setMcpKind(s?.command ? "cmd" : "url");
  $("#mcpDlg").showModal();
}
$("#mcpAdd").onclick = () => openMcpDialog(null);
$("#mCancel").onclick = () => $("#mcpDlg").close();
$("#mcpForm").onsubmit = async e => {
  e.preventDefault();
  const body = { id: mcpEditing?.id, name: $("#mName").value.trim() };
  if (mcpKind === "url") { body.url = $("#mUrl").value.trim(); body.header = $("#mHeader").value.trim(); }
  else { body.command = $("#mCmd").value.trim(); body.cwd = $("#mCwd").value.trim(); body.env = $("#mEnv").value; }
  const d = await api("mcp/save", body);
  if (!d.ok) { $("#mErr").textContent = d.error; $("#mErr").hidden = false; return; }
  $("#mcpDlg").close();
  mcpOpen.add(d.id);
  loadMcp();
  setTimeout(loadMcp, 1500); setTimeout(loadMcp, 5000);
};


/* ---------------- Undo file changes ---------------- */
let undoTarget = null;
msgsEl.addEventListener("click", e => {
  const b = e.target.closest("[data-undo]"); if (!b) return;
  e.preventDefault(); e.stopPropagation();
  const msgs = state.conversation.messages;
  const idx = msgs.findIndex(m => m.id === b.dataset.undo); if (idx < 0) return;
  const target = msgs[idx];
  const count = msgs.slice(idx).filter(m => m.checkpoint && !m.undone).length;
  const tool = target.tool_name || "this step";
  undoTarget = target.id;
  $("#undoText").textContent = count <= 1
    ? `Restores the files changed by ${tool} to how they were before it. Files it created are deleted.`
    : `Restores the files changed by ${tool} and by the ${count - 1} later file change${count > 2 ? "s" : ""} in this chat to how they were before. Files the agent created are deleted.`;
  $("#undoDlg").showModal();
});
$("#undoCancel").onclick = () => $("#undoDlg").close();
$("#undoOk").onclick = async () => {
  $("#undoDlg").close();
  if (!undoTarget) return;
  const d = await api("undo", { id: undoTarget });
  undoTarget = null;
  if (!d.ok && d.error && d.error !== "failed") alert(d.error);
};

/* ---------------- Attach files to a message ---------------- */
async function attachFiles(files) {
  for (const f of files) {
    const note = $("#attachNote");
    note.hidden = false; note.textContent = `Attaching ${f.name}…`;
    try {
      const r = await fetch(`/api/attach?name=${encodeURIComponent(f.name)}`, { method: "POST", headers: { "X-Token": TOKEN, "Content-Type": "application/octet-stream" }, body: f });
      const d = await r.json();
      if (!d.ok) { note.textContent = d.error || "Attach failed"; continue; }
      input.value = (input.value.trimEnd() + ` [attached file: ${d.path}] `).trimStart();
      autosize(); input.focus();
      note.hidden = true;
    } catch (err) { note.textContent = "Attach failed: " + err; }
  }
}
$("#attachBtn").onclick = () => $("#attachFile").click();
$("#attachFile").onchange = () => { attachFiles([...$("#attachFile").files]); $("#attachFile").value = ""; };
const chatTab = $("#tab-chat");
chatTab.addEventListener("dragover", e => { if ([...e.dataTransfer.types].includes("Files")) { e.preventDefault(); chatTab.classList.add("dropping"); } });
chatTab.addEventListener("dragleave", e => { if (!chatTab.contains(e.relatedTarget)) chatTab.classList.remove("dropping"); });
chatTab.addEventListener("drop", e => { e.preventDefault(); chatTab.classList.remove("dropping"); if (e.dataTransfer.files.length) attachFiles([...e.dataTransfer.files]); });
input.addEventListener("paste", e => {
  const files = [...(e.clipboardData?.files || [])];
  if (files.length) { e.preventDefault(); attachFiles(files); }
});
