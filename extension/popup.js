const $ = (id) => document.getElementById(id);
const t = (k) => chrome.i18n.getMessage(k);
document.querySelectorAll("[data-i18n]").forEach((e) => (e.textContent = t(e.dataset.i18n)));
document.documentElement.lang = chrome.i18n.getUILanguage();

// Thèmes : « auto » suit le système (sombre → nuit, clair → clair)
const lang = (chrome.i18n.getUILanguage() || "en").slice(0, 2);
const dark = matchMedia("(prefers-color-scheme: dark)");
function applyTheme(id) {
  const th = RAFALE_THEMES[id] || RAFALE_THEMES[dark.matches ? "nuit" : "clair"];
  const s = document.documentElement.style;
  for (const k of ["bg", "glow", "surface", "stroke", "text", "muted", "accentA", "accentB", "onAccent", "success", "danger", "info"])
    s.setProperty(`--${k}`, th[k]);
  s.colorScheme = th.dark ? "dark" : "light";
}
const sel = $("theme");
sel.append(new Option(t("themeAuto"), "auto"));
for (const [id, th] of Object.entries(RAFALE_THEMES)) sel.append(new Option(th.name[lang] || th.name.en, id));
chrome.storage.local.get("theme").then(({ theme = "auto" }) => {
  sel.value = theme;
  applyTheme(theme);
  dark.onchange = () => applyTheme(sel.value);
});
sel.onchange = () => {
  applyTheme(sel.value);
  chrome.storage.local.set({ theme: sel.value });
};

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
