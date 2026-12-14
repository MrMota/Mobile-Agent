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
function showTab(t) {
  tab = t;
  $$(".tabs button").forEach(b => b.classList.toggle("on", b.dataset.tab === t));
  $$(".tab").forEach(s => s.classList.toggle("on", s.id === "tab-" + t));
  if (t === "library") loadLibrary();
  if (t === "skills") loadSkills();
  if (t === "settings") loadSettings();
}
$$(".tabs button").forEach(b => b.onclick = () => showTab(b.dataset.tab));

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
        h += `<details class="tool ${cls}"><summary><i class="dot"></i><b>${esc(c.name)}</b><span class="arg">${esc(argPreview(c.arguments))}</span></summary><pre>${esc(detail)}</pre></details>`;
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
}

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
let sub = "files";
$$(".subtabs button[data-sub]").forEach(b => b.onclick = () => {
  sub = b.dataset.sub;
  $$(".subtabs button[data-sub]").forEach(x => x.classList.toggle("on", x === b));
  $$(".sub").forEach(s => s.classList.toggle("on", s.id === "sub-" + sub));
  loadLibrary();
});
const human = n => n < 1024 ? n + " B" : n < 1048576 ? (n / 1024).toFixed(1) + " KB" : n < 1073741824 ? (n / 1048576).toFixed(1) + " MB" : (n / 1073741824).toFixed(2) + " GB";
const when = t => new Date(t * 1000).toLocaleString([], { dateStyle: "medium", timeStyle: "short" });
function icon(it) {
  if (it.dir) return "📁";
  const e = it.name.split(".").pop().toLowerCase();
  return { apk: "📱", exe: "🎮", png: "🖼", jpg: "🖼", jpeg: "🖼", webp: "🖼", gif: "🖼", mp4: "🎬", webm: "🎬", py: "🐍", java: "☕", md: "📝", txt: "📝", json: "🧾", zip: "🗜", html: "🌐" }[e] || "📄";
}
async function loadLibrary() {
  if (sub === "files") {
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
