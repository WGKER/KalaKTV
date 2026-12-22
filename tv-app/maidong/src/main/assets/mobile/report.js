const $ = (selector) => document.querySelector(selector);
try { if (localStorage.getItem("maidong.theme") === "light") document.documentElement.dataset.theme = "light"; } catch {}

let report = "";
const content = $("#content");
const description = $("#description");

function refresh() {
  const text = description.value.trim();
  content.value = (text ? text + "\n\n" : "") + report;
}

function hint(text) {
  $("#hint").textContent = text;
}

// 局域网的 http 页面里 navigator.clipboard 不可用，用选中后 execCommand 复制。
function copyAll() {
  content.focus();
  content.select();
  content.setSelectionRange(0, content.value.length);
  let copied = false;
  try { copied = document.execCommand("copy"); } catch {}
  if (copied) {
    content.blur();
    window.getSelection().removeAllRanges();
  }
  return copied;
}

async function request(path, options) {
  const response = await fetch(path, { cache: "no-store", headers: { "Content-Type": "application/json" }, ...options });
  const data = await response.json();
  if (!response.ok || data.ok === false) throw new Error(data.error || "操作失败");
  return data;
}

description.addEventListener("input", refresh);

$("#copy").onclick = () => {
  hint(copyAll() ? "已复制。" : "这个浏览器不让自动复制：内容已选中，请长按它选“复制”。");
};

$("#submit").onclick = async () => {
  // 复制必须在点击当下做，等网络返回后浏览器会拒绝。
  const copied = copyAll();
  try {
    const link = await request("/api/v1/report/link", { method: "POST", body: JSON.stringify({ description: description.value }) });
    const paste = link.truncated ? "链接里放不下全部日志，请在 GitHub 正文里粘贴已复制的内容。" : "";
    const anchor = $("#githubLink");
    anchor.href = link.url;
    anchor.classList.remove("hidden");
    if (copied || !link.truncated) {
      hint(paste);
      location.assign(link.url);
    } else {
      hint("自动复制失败：请先长按上面的内容选“复制”，再点下面的链接，在 GitHub 正文里粘贴。");
    }
  } catch {
    hint("连不上电视。请让电视停在 KalaKTV 界面，手机和电视连同一个网络后重试。");
  }
};

request("/api/v1/report").then((data) => {
  report = data.report;
  refresh();
  $("#copy").disabled = false;
  $("#submit").disabled = false;
}).catch(() => {
  content.value = "读取失败。请让电视停在 KalaKTV 界面，然后刷新本页。";
});
