const $ = (id) => document.getElementById(id);
const t = (k) => chrome.i18n.getMessage(k);
document.querySelectorAll("[data-i18n]").forEach((e) => (e.textContent = t(e.dataset.i18n)));
document.documentElement.lang = chrome.i18n.getUILanguage();

chrome.runtime.sendMessage({ type: "ping" }, (ok) => {
  $("status").textContent = ok ? t("connected") : t("notFound");
  $("status").className = "status " + (ok ? "ok" : "ko");
});

chrome.storage.local.get(["intercept", "minMB"]).then(({ intercept = true, minMB = 1 }) => {
  $("intercept").checked = intercept;
  $("minMB").value = minMB;
});
$("intercept").onchange = (e) => chrome.storage.local.set({ intercept: e.target.checked });
$("minMB").onchange = (e) => chrome.storage.local.set({ minMB: Math.max(0, Number(e.target.value) || 0) });

chrome.tabs.query({ active: true, currentWindow: true }).then(async ([tab]) => {
  const key = `s${tab.id}`;
  const list = (await chrome.storage.session.get(key))[key] || [];
  const ul = $("streams");
  if (!list.length) {
    const li = document.createElement("li");
    li.className = "muted";
    li.textContent = t("noStreams");
    ul.append(li);
    return;
  }
  for (const s of list) {
    const li = document.createElement("li");
    const span = document.createElement("span");
    span.textContent = s.url;
    span.title = s.url;
    const btn = document.createElement("button");
    btn.textContent = t("download");
    btn.onclick = () =>
      chrome.runtime.sendMessage(
        { type: "send", url: s.url, referrer: tab.url, filename: tab.title },
        (ok) => (btn.textContent = ok ? t("sent") : t("failed"))
      );
    li.append(span, btn);
    ul.append(li);
  }
});
