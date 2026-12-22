const $ = (selector) => document.querySelector(selector);
const $$ = (selector) => document.querySelectorAll(selector);
const uiState = {
  query: "", searchMode: "song", busy: false,
  hotPage: 1, hotPageSize: 10, hotBusy: false,
  localPage: 1, localQuery: "", localBusy: false, localLoaded: false,
  visible: true, connected: false, eqEnabled: false,
  equalizer: null, search: null, queueSize: 0
};
// 电视按它认出同一部手机换了关键词，好停掉上一次搜索。
const phoneId = Array.from(crypto.getRandomValues(new Uint8Array(8)), (n) => n.toString(16).padStart(2, "0")).join("");
let searchCount = 0;

// 只切换样式，保留当前页面、搜索结果和正在拖动的音量。
function applyTheme(light) {
  document.documentElement.dataset.theme = light ? "light" : "dark";
  document.querySelector("meta[name=theme-color]").content = light ? "#dde5ee" : "#070b12";
  const toggle = $("#themeToggle");
  toggle.textContent = light ? "深色" : "浅色";
  toggle.setAttribute("aria-label", "切换到" + toggle.textContent + "主题");
}
let lightTheme = false;
try { lightTheme = localStorage.getItem("maidong.theme") === "light"; } catch {}
applyTheme(lightTheme);
$("#themeToggle").onclick = () => {
  lightTheme = !lightTheme;
  applyTheme(lightTheme);
  try { localStorage.setItem("maidong.theme", document.documentElement.dataset.theme); } catch {}
};

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, (char) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;", "'": "&#39;"
  }[char]));
}

// 一张电视二维码可以给多部手机用。配对 ID 留在手机，避免同房间的麦互相顶掉。
function micClientId() {
  try {
    const saved = localStorage.getItem("maidong.mic.id");
    if (/^p_[a-f0-9]{24}$/.test(saved)) return saved;
  } catch {}
  const bytes = crypto.getRandomValues(new Uint8Array(12));
  const id = "p_" + Array.from(bytes, n => n.toString(16).padStart(2, "0")).join("");
  try { localStorage.setItem("maidong.mic.id", id); } catch {}
  return id;
}

const androidMic = /Android/i.test(navigator.userAgent);
$("#micInstall").classList.toggle("hidden", !androidMic);
const micId = androidMic ? micClientId() : "";
function setMicLink(data) {
  const link = $("#pairMic");
  const port = androidMic ? data.micPort : data.webMicPort;
  const hint = link.querySelector("small");
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    link.removeAttribute("href");
    link.setAttribute("aria-disabled", "true");
    hint.textContent = "电视麦克风服务暂不可用";
    return;
  }
  link.removeAttribute("aria-disabled");
  const host = location.hostname + ":" + port;
  if (androidMic) {
    // 复用 KalaMic 的 LaunchLink v1，未传昵称时由 App 读取手机型号。
    const server = encodeURIComponent("http://" + host);
    const fallback = encodeURIComponent(location.origin + "/mobile#micInstall");
    link.href = "intent://open?v=1&server=" + server + "&id=" + micId +
      "#Intent;scheme=kalaktv-mic;package=com.kalaktv.mic;S.browser_fallback_url=" + fallback + ";end";
    hint.textContent = "打开已安装的麦克风 App 并配对";
  } else {
    link.href = "https://" + host + "/phone/#/mic";
    hint.textContent = "打开网页麦克风 · iPhone 请用 Safari";
  }
}

function setConnected(connected) {
  uiState.connected = connected;
  if (!connected) setMicLink({});
  $("#offline").classList.toggle("hidden", connected);
  $("#connection").innerHTML = connected
    ? "<span></span>已连接KalaKTV"
    : "<span></span>正在连接KalaKTV…";
}

async function api(path, options = {}) {
  const response = await fetch(path, {
    cache: "no-store",
    headers: { "Content-Type": "application/json" },
    ...options
  });
  const data = await response.json();
  if (!response.ok || data.ok === false) throw new Error(data.error || "操作失败");
  setConnected(true);
  return data;
}

function toast(text) {
  const element = $("#toast");
  element.textContent = text;
  element.classList.add("show");
  window.setTimeout(() => element.classList.remove("show"), 1600);
}

function songRow(song, queue = false, current = false, index = 0, ranking = false) {
  const number = current ? "♪" : String(index + 1).padStart(2, "0");
  const actions = queue && !current
    ? '<button class="top">置顶</button><button class="delete" aria-label="删除">×</button>'
    : !queue ? '<button class="order">点歌</button>' : "";
  return `<div class="song${ranking && index < 3 ? " podium" : ""}" data-id="${escapeHtml(song.id)}">
    <div class="song-index">${number}</div>
    <div class="info">${current ? '<span class="playing">正在播放</span>' : ""}<b>${escapeHtml(song.title)}</b><p>${escapeHtml(song.singer)}${song.language ? " · " + escapeHtml(song.language) : ""}</p></div>
    ${actions}
  </div>`;
}

function openPage(name) {
  $$("nav button,.page").forEach((element) => element.classList.remove("active"));
  $(`nav button[data-page="${name}"]`)?.classList.add("active");
  $("#" + name)?.classList.add("active");
  if (name === "queue") loadQueue();
  if (name === "local" && !uiState.localLoaded) { uiState.localLoaded = true; loadLocal(true); }
  if (name === "search" && !$("#hotList").children.length) loadHot(1);
}

async function refresh() {
  try {
    const data = await api("/api/v1/state");
    if (uiState.search && uiState.catalogRevision && uiState.catalogRevision !== data.catalogRevision) {
      clearSearch();
      toast("电视曲库已更新，请重新搜索");
    }
    uiState.catalogRevision = data.catalogRevision;
    setMicLink(data);
    const current = data.current || {};
    const count = data.queueSize || 0;
    // 已点列表变了，搜索结果里的“已点”跟着变。
    if (uiState.search && count !== uiState.queueSize) pollSearch(uiState.search);
    uiState.queueSize = count;
    $("#nowTitle").textContent = current.title || "暂无歌曲";
    $("#nowSinger").textContent = current.singer || "请先点一首喜欢的歌";
    $("#queueBadge b").textContent = count;
    $("#navCount").textContent = count;
    $("#navCount").classList.toggle("hidden", count === 0);
    $("#playButton span:last-child").textContent = data.playing ? "暂停" : "继续";
    $("#playButton").dataset.action = data.playing ? "pause" : "resume";
    $("#playButton .control-icon").textContent = data.playing ? "Ⅱ" : "▶";
    $("#musicVolume").value = data.musicVolume ?? 85;
    $("#micVolume").value = data.micVolume ?? 70;
    $("#musicValue").textContent = data.musicVolume ?? 85;
    // 麦克风音量由功放/混音器硬件调节(滑杆已禁用), 仅保留显示值。
    const micHw = $("#micValue");
    if (micHw) micHw.textContent = data.micVolume ?? 70;
    $("#original").classList.toggle("active", data.vocalMode === "original");
    $("#accompany").classList.toggle("active", data.vocalMode !== "original");
    $("#nextSong").textContent = data.next?.title || "队列为空";
    // 均衡器卡片默认收起: 收起时跳过 DOM 更新(避免每秒轮询重绘), 展开时再渲染一次。
    uiState.equalizer = data.equalizer;
    if (!$("#eqBody")?.classList.contains("hidden")) renderEqualizer(data.equalizer);
  } catch (_) {
    setConnected(false);
  }
}

// ─── 均衡器（与设备端 KtvEqualizer 同步，频段由设备真实能力决定）───
function renderEqualizer(eq) {
  if (!eq) return;
  uiState.eqEnabled = !!eq.enabled;
  const state = $("#eqState");
  if (state) state.textContent = eq.enabled ? (eq.preset || "自定义") : "已关闭";
  const toggle = $("#eqToggle");
  if (toggle) {
    toggle.textContent = eq.enabled ? "关闭均衡器" : "开启均衡器";
    toggle.classList.toggle("active", !!eq.enabled);
  }
  const hint = $("#eqHint");
  if (hint) {
    hint.textContent = eq.globalMix
      ? "当前作用于全局混音（会影响本机所有声音）"
      : "均衡器作用于本机播放输出，不改动系统音量";
  }
  const bands = Array.isArray(eq.bands) ? eq.bands : [];
  const container = $("#eqBands");
  if (container && container.childElementCount !== bands.length) {
    container.innerHTML = bands.map((band, index) => `<div class="eq-band"><span>${escapeHtml(band.label)}Hz</span><b><em id="eqValue${index}">${Number(band.level).toFixed(1)}</em>dB</b><input id="eqBand${index}" type="range" min="${eq.minDb}" max="${eq.maxDb}" step="1" value="${band.level}"></div>`).join("");
    bands.forEach((band, index) => {
      const input = $("#eqBand" + index);
      if (!input) return;
      attachThumbOnlyDrag(input);
      input.addEventListener("input", () => {
        const value = $("#eqValue" + index);
        if (value) value.textContent = Number(input.value).toFixed(1);
      });
      input.addEventListener("change", () => updateEqualizer({ levels: currentEqLevels() }));
    });
  } else if (container) {
    bands.forEach((band, index) => {
      const input = $("#eqBand" + index);
      // 正在拖动的那根滑杆不要被轮询覆盖。
      if (input && document.activeElement !== input) input.value = band.level;
      const value = $("#eqValue" + index);
      if (value) value.textContent = Number(band.level).toFixed(1);
    });
  }
  const presets = Array.isArray(eq.presets) ? eq.presets : [];
  const presetBox = $("#eqPresets");
  if (presetBox && presetBox.childElementCount !== presets.length) {
    presetBox.innerHTML = presets.map((name) => `<button type="button" class="eq-preset" data-preset="${escapeHtml(name)}">${escapeHtml(name)}</button>`).join("");
    presetBox.querySelectorAll(".eq-preset").forEach((button) => {
      button.addEventListener("click", () => updateEqualizer({ preset: button.dataset.preset }));
    });
  }
  presetBox?.querySelectorAll(".eq-preset").forEach((button) => {
    button.classList.toggle("active", button.dataset.preset === eq.preset);
  });
}

function currentEqLevels() {
  return Array.from($$("#eqBands input[type=range]")).map((input) => Number(input.value));
}

/**
 * 触控优化：滑块必须按住「控件点（滑块）」才能拖动，点轨道空白处不跳变数值。
 *
 * `<input type="range">` 默认点轨道任意位置都会跳值并开始拖动；这里在指针按下时先做
 * 命中判断 —— 命中滑块才放行浏览器原生拖动，否则 preventDefault 拦掉这次手势。
 * 只有粘性标记滑块处于按下状态时才放行，手指移出轨道仍可继续拖动（由原生处理）。
 */
function attachThumbOnlyDrag(input) {
  if (!input || input.dataset.thumbOnly === "1") return;
  input.dataset.thumbOnly = "1";
  const blocked = (event) => {
    const rect = input.getBoundingClientRect();
    const point = event.touches && event.touches.length ? event.touches[0] : event;
    const x = point.clientX;
    const y = point.clientY;
    // 粗略还原轨道几何：控件左右各留半个滑块宽度。
    const thumb = 32;
    const trackLeft = rect.left + thumb / 2;
    const trackRight = rect.right - thumb / 2;
    const span = trackRight - trackLeft;
    if (span <= 0 || y < rect.top - thumb || y > rect.bottom + thumb) return true;
    const min = Number(input.min || 0);
    const max = Number(input.max || 100);
    const ratio = (Number(input.value) - min) / (max - min || 1);
    const thumbX = trackLeft + ratio * span;
    // 命中滑块（含手指触控容差）→ 放行拖动；否则拦掉，避免点轨道跳值。
    return Math.abs(x - thumbX) > Math.max(thumb, 26);
  };
  const guard = (event) => { if (blocked(event)) event.preventDefault(); };
  input.addEventListener("pointerdown", guard, { passive: false });
  input.addEventListener("touchstart", guard, { passive: false });
  input.addEventListener("mousedown", guard);
}

async function updateEqualizer(values) {
  try {
    await api("/api/v1/player/equalizer", { method: "PATCH", body: JSON.stringify(values) });
    await refresh();
  } catch (error) { toast(error.message); }
}

async function playerAction(action) {
  try {
    await api("/api/v1/player/actions", { method: "POST", body: JSON.stringify({ action }) });
    await refresh();
  } catch (error) { toast(error.message); }
}

async function updateAudio(values) {
  try {
    await api("/api/v1/player/audio", { method: "PATCH", body: JSON.stringify(values) });
    await refresh();
  } catch (error) { toast(error.message); }
}

// 合并、排序和默认版本都由电视算好，这里只管显示和展开。
function resultRow(row, index) {
  const open = uiState.search.open.has(row.key);
  const many = row.versions.length > 1;
  const versions = !open ? "" : `<div class="versions">${row.versions.map((v, i) => `<div class="version" data-id="${escapeHtml(v.id)}">
      <b>${escapeHtml(v.source)}</b><span>${escapeHtml(v.detail)}</span>
      <button class="order" ${v.queued ? "disabled" : ""} aria-label="点${escapeHtml(v.source)}版本${i + 1}">${v.queued ? "已点" : "点歌"}</button>
    </div>`).join("")}</div>`;
  return `<div class="song result${open ? " open" : ""}" data-id="${escapeHtml(row.id)}" data-key="${escapeHtml(row.key)}">
    <div class="song-index">${String(index + 1).padStart(2, "0")}</div>
    <div class="info"><b>${escapeHtml(row.title)}</b><p>${escapeHtml(row.singer)} · ${escapeHtml(row.source)}</p></div>
    ${many ? `<button class="expand" aria-expanded="${open}">${row.versions.length} 个版本 <i>›</i></button>` : ""}
    <button class="order" ${row.queued ? "disabled" : ""}>${row.queued ? "已点" : "点歌"}</button>
    ${versions}
  </div>`;
}

function renderSearch() {
  const search = uiState.search;
  if (!search) return;
  const data = search.data;
  const rows = data?.rows || [];
  $("#searchNotice").textContent = data?.notice || (data ? "同歌合并 · 本地优先" : "");
  $("#results").innerHTML = rows.map(resultRow).join("") ||
    `<div class="empty compact">${search.error || (!data || data.pending ? "正在找…" : `没有找到“${escapeHtml(search.query)}”`)}</div>`;
  $("#more").classList.toggle("hidden", !data?.hasMore);
}

// 一直问到所有来源都回来；电视有新结果才应答，不用频繁轮询。
async function pollSearch(search) {
  if (search.polling) { search.again = true; return; }
  search.polling = true;
  let failures = 0;
  try {
    do {
      search.again = false;
      const params = new URLSearchParams({ q: search.query, type: search.type,
        session: search.id, limit: search.limit, rev: search.data?.rev || 0 });
      try {
        const data = await api("/api/v1/search?" + params, { signal: search.abort.signal });
        failures = 0;
        search.error = "";
        search.data = data;
      } catch (error) {
        if (search.abort.signal.aborted) return;
        if (++failures < 3) { await new Promise((done) => setTimeout(done, 800)); search.again = true; continue; }
        search.error = "暂时无法连接，请重新搜索";
        if (search.data) toast("加载失败，请重试");
      }
      if (search !== uiState.search) return;
      uiState.busy = false;
      renderSearch();
    } while (search.again || (search.data?.pending && !search.error));
  } finally { search.polling = false; }
}

function clearSearch() {
  uiState.search?.abort.abort();
  uiState.search = null;
  uiState.busy = false;
  $("#results").innerHTML = "";
  $("#searchResultBlock").classList.add("hidden");
  $("#more").classList.add("hidden");
}

function search() {
  const q = $("#query").value.trim();
  if (!q) { toast("请输入歌名或歌手"); $("#query").focus(); return; }
  clearSearch();
  uiState.busy = true;
  uiState.search = { query: q, type: uiState.searchMode, id: `${phoneId}.${++searchCount}`, limit: 20,
    open: new Set(), data: null, error: "", abort: new AbortController() };
  $("#searchResultBlock").classList.remove("hidden");
  $("#resultTitle").textContent = `“${q}”`;
  renderSearch();
  window.scrollTo(0, 0);
  pollSearch(uiState.search);
}

async function loadLocal(reset = true) {
  if (uiState.localBusy) return;
  if (reset) {
    uiState.localPage = 1;
    uiState.localQuery = $("#localQuery").value.trim();
    $("#localResults").innerHTML = "";
    $("#localMore").classList.add("hidden");
    $("#localCountLabel").textContent = "正在加载…";
  }
  const page = uiState.localPage;
  uiState.localBusy = true;
  try {
    const q = uiState.localQuery ? `&q=${encodeURIComponent(uiState.localQuery)}` : "";
    const data = await api(`/api/v1/songs?scope=local${q}&type=song&page=${page}&pageSize=20`);
    const rows = (data.songs || []).map((song, index) => songRow(song, false, false, (page - 1) * 20 + index)).join("");
    if (rows) $("#localResults").insertAdjacentHTML("beforeend", rows);
    else if (reset) $("#localResults").innerHTML = '<div class="empty">本地还没有歌曲<br><small>把歌放进 U 盘的 KTV 文件夹，插上电视后在「设置 → 数据设置」里点「立即加歌」</small></div>';
    if (typeof data.localCount === "number") {
      $("#localCountLabel").textContent = `${data.localCount} 首`;
    }
    $("#localMore").classList.toggle("hidden", !data.hasMore);
    uiState.localPage = page + 1;
  } catch (error) {
    toast(error.message);
    if (reset) $("#localCountLabel").textContent = "加载失败";
  } finally { uiState.localBusy = false; }
}

async function loadHot(page) {
  if (uiState.hotBusy || page < 1) return;
  uiState.hotBusy = true;
  $("#hotPrev").disabled = true;
  $("#hotNext").disabled = true;
  $("#hotSummary").textContent = "正在加载…";
  try {
    const data = await api(`/api/v1/hot?page=${page}&pageSize=${uiState.hotPageSize}`);
    uiState.hotPage = data.page || page;
    const songs = data.songs || [];
    $("#hotList").innerHTML = songs.map((song, index) =>
      songRow(song, false, false, (uiState.hotPage - 1) * uiState.hotPageSize + index, true)
    ).join("") || '<div class="empty compact">暂无热歌排行</div>';
    $("#hotPage").textContent = `第 ${uiState.hotPage} 页`;
    $("#hotSummary").textContent = songs.length ? `第 ${(uiState.hotPage - 1) * uiState.hotPageSize + 1}-${(uiState.hotPage - 1) * uiState.hotPageSize + songs.length} 名` : "暂无数据";
    $("#hotPrev").disabled = !data.hasPrevious;
    $("#hotNext").disabled = !data.hasMore;
    if (page > 1) $("#hot").scrollIntoView({ behavior: "smooth", block: "start" });
  } catch (error) {
    $("#hotList").innerHTML = '<div class="empty compact">热歌排行加载失败</div>';
    $("#hotSummary").textContent = "请点击翻页重试";
    $("#hotPrev").disabled = uiState.hotPage <= 1;
    $("#hotNext").disabled = false;
    toast(error.message);
  } finally { uiState.hotBusy = false; }
}

async function loadQueue() {
  try {
    const data = await api("/api/v1/queue");
    const queue = data.queue || [];
    $("#queueCount").textContent = `${queue.length} 首`;
    $("#queueList").innerHTML = queue.map((song, index) => songRow(song, true, index === 0, index)).join("") || '<div class="empty">还没有点歌<br><small>去曲库选一首喜欢的歌吧</small></div>';
  } catch (error) { toast(error.message); }
}

document.addEventListener("click", async (event) => {
  const button = event.target.closest("button");
  if (!button) return;
  if (button.dataset.page) openPage(button.dataset.page);
  if (button.dataset.action) playerAction(button.dataset.action);
  if (button.dataset.vocal) updateAudio({ vocalMode: button.dataset.vocal });
  if (button.dataset.searchMode) {
    clearSearch();
    uiState.searchMode = button.dataset.searchMode;
    $$('[data-search-mode]').forEach((item) => item.classList.toggle("active", item === button));
    $("#query").placeholder = uiState.searchMode === "singer" ? "输入歌手名或拼音" : "输入歌曲名或拼音";
    $("#query").value = "";
    $("#query").focus();
  }
  if (button.classList.contains("expand")) {
    const { key } = button.closest(".song").dataset;
    const { open } = uiState.search;
    if (!open.delete(key)) open.add(key);
    renderSearch();
    return;
  }
  const row = button.closest("[data-id]");
  if (row && button.classList.contains("order")) {
    try {
      await api("/api/v1/queue", { method: "POST", body: JSON.stringify({ songId: row.dataset.id }) });
      button.textContent = "已点"; button.disabled = true; toast("已加入歌单"); refresh();
    } catch (error) { toast(error.message); }
  }
  if (row && button.classList.contains("top")) {
    try {
      await api("/api/v1/queue/" + encodeURIComponent(row.dataset.id), { method: "PATCH", body: "{}" });
      toast("已置顶为下一首"); loadQueue();
    } catch (error) { toast(error.message); }
  }
  if (row && button.classList.contains("delete")) {
    try {
      await api("/api/v1/queue/" + encodeURIComponent(row.dataset.id), { method: "DELETE" });
      toast("已从歌单移除"); loadQueue(); refresh();
    } catch (error) { toast(error.message); }
  }
});

$("#searchForm").addEventListener("submit", (event) => { event.preventDefault(); search(); });
$("#more").addEventListener("click", () => {
  uiState.search.limit += 20;
  pollSearch(uiState.search);
});
$("#hotPrev").addEventListener("click", () => loadHot(uiState.hotPage - 1));
$("#hotNext").addEventListener("click", () => loadHot(uiState.hotPage + 1));
// 本地歌曲頁: 列出 / 搜尋已推到電視的檔案
$("#localForm").addEventListener("submit", (event) => { event.preventDefault(); loadLocal(true); });
$("#localMore").addEventListener("click", () => loadLocal(false));
// 音乐音量可调; 麦克风音量由功放硬件控制, 不再向设备发送无效果请求。
attachThumbOnlyDrag($("#musicVolume"));
$("#musicVolume").addEventListener("input", (event) => { $("#musicValue").textContent = event.target.value; });
$("#musicVolume").addEventListener("change", (event) => updateAudio({ musicVolume: Number(event.target.value) }));
// 均衡器入口(与设备端弹窗等价): 开关 / 恢复标准
$("#eqToggle")?.addEventListener("click", () => updateEqualizer({ enabled: !uiState.eqEnabled }));
$("#eqReset")?.addEventListener("click", () => updateEqualizer({ preset: "标准" }));
// 均衡器文字栏作为折叠按钮: 默认收起; 展开后在同一次页面会话内保持, 重新加载页面回到收起态。
$("#eqCollapse")?.addEventListener("click", () => {
  const body = $("#eqBody");
  if (!body) return;
  const collapsed = body.classList.toggle("hidden");
  $("#eqCollapse").setAttribute("aria-expanded", collapsed ? "false" : "true");
  // 展开时补一次渲染(收起期间轮询跳过了 EQ 的 DOM 更新)。
  if (!collapsed) renderEqualizer(uiState.equalizer);
});
document.addEventListener("visibilitychange", () => { uiState.visible = !document.hidden; if (uiState.visible) refresh(); });
// 搜索进行中暂停状态轮询: 避免与设备端 1GB 曲库查询抢 I/O。
window.setInterval(() => { if (uiState.visible && !uiState.busy) refresh(); }, 1000);
refresh();
loadHot(1);
