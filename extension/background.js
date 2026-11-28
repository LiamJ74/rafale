const HOST = "com.liamj74.rafale";
importScripts("themes.js");

// Icône de la barre d'outils aux couleurs du thème choisi (« auto » garde l'icône d'origine :
// le service worker ne voit pas le mode clair/sombre du système).
function iconFor(th, n) {
  const c = new OffscreenCanvas(n, n), g = c.getContext("2d"), k = n / 32;
  const grad = g.createLinearGradient(0, 0, n, n);
  grad.addColorStop(0, th.accentA);
  grad.addColorStop(1, th.accentB);
  g.fillStyle = grad;
  g.beginPath();
  g.roundRect(1 * k, 1 * k, 30 * k, 30 * k, 7 * k);
  g.fill();
  g.strokeStyle = th.onAccent;
  g.lineWidth = 3.4 * k;
  g.lineCap = g.lineJoin = "round";
  for (const [y, a] of [[9.5, 0.55], [16, 1]]) {
    g.globalAlpha = a;
    g.beginPath();
    g.moveTo(9.5 * k, y * k);
    g.lineTo(16 * k, (y + 6.5) * k);
    g.lineTo(22.5 * k, y * k);
    g.stroke();
  }
  return g.getImageData(0, 0, n, n);
}
function applyIcon(id) {
  const th = RAFALE_THEMES[id];
  if (!th) return chrome.action.setIcon({ path: { 16: "icons/icon16.png", 32: "icons/icon32.png" } });
  chrome.action.setIcon({ imageData: { 16: iconFor(th, 16), 32: iconFor(th, 32) } });
}
chrome.storage.local.get("theme").then(({ theme }) => applyIcon(theme));
chrome.storage.onChanged.addListener((ch) => { if (ch.theme) applyIcon(ch.theme.newValue); });

chrome.runtime.onInstalled.addListener(() => {
  chrome.contextMenus.create({
    id: "rafale",
    title: chrome.i18n.getMessage("menuDownload"),
    contexts: ["link", "video", "audio", "image"],
  });
});

async function cookieHeader(url) {
  try {
    const cs = await chrome.cookies.getAll({ url });
    return cs.map((c) => `${c.name}=${c.value}`).join("; ");
  } catch {
    return "";
  }
}

function native(msg) {
  return new Promise((resolve) => {
    chrome.runtime.sendNativeMessage(HOST, msg, (r) => {
      resolve(!chrome.runtime.lastError && r && r.ok);
    });
  });
}

async function sendToRafale(p) {
  p.cookies = await cookieHeader(p.url);
  p.userAgent = navigator.userAgent;
  return native(p);
}

const isHLS = (u) => /\.m3u8(\?|#|$)/i.test(u);

// Clic droit
chrome.contextMenus.onClicked.addListener((info) => {
  const url = info.linkUrl || info.srcUrl;
  if (!url || !/^https?:/.test(url)) return;
  sendToRafale({ url, referrer: info.pageUrl || "", kind: isHLS(url) ? "hls" : "http", ask: true });
});

// Interception des téléchargements du navigateur.
// onDeterminingFilename arrive AVANT la fenêtre « Enregistrer sous » : en annulant ici,
// le navigateur n'affiche rien et c'est la fenêtre de Rafale qui prend le relais.
chrome.downloads.onDeterminingFilename.addListener((item, suggest) => {
  (async () => {
    const { intercept = true, minMB = 1 } = await chrome.storage.local.get(["intercept", "minMB"]);
    const url = item.finalUrl || item.url;
    // un .torrent pèse quelques Ko : on le prend toujours, malgré la taille minimale
    const torrent = /\.torrent$/i.test(item.filename || "") || item.mime === "application/x-bittorrent";
    const keep =
      !intercept ||
      !/^https?:/.test(url) || // blob:/data: restent au navigateur
      (!torrent && item.totalBytes > 0 && item.totalBytes < minMB * 1e6);
    if (keep) return suggest();
    const name = (item.filename || "").split(/[\\/]/).pop();
    const ok = await sendToRafale({ url, filename: name, size: item.totalBytes, referrer: item.referrer || "", kind: "http", ask: true });
    if (!ok) return suggest(); // Rafale injoignable : le navigateur continue normalement
    await chrome.downloads.cancel(item.id).catch(() => {});
    chrome.downloads.erase({ id: item.id }).catch(() => {});
  })();
  return true; // réponse asynchrone
});

// Détection des flux vidéo HLS par onglet (pour la popup)
chrome.webRequest.onBeforeRequest.addListener(
  (d) => {
    if (d.tabId < 0 || !isHLS(d.url)) return;
    const key = `s${d.tabId}`;
    chrome.storage.session.get(key).then((o) => {
      const list = o[key] || [];
      if (list.some((s) => s.url === d.url)) return;
      list.push({ url: d.url, referrer: d.initiator || "" });
      chrome.storage.session.set({ [key]: list });
      chrome.action.setBadgeText({ tabId: d.tabId, text: String(list.length) });
    });
  },
  { urls: ["<all_urls>"] }
);

chrome.tabs.onUpdated.addListener((tabId, info) => {
  if (info.status === "loading" && info.url) {
    chrome.storage.session.remove(`s${tabId}`);
    chrome.action.setBadgeText({ tabId, text: "" });
  }
});
chrome.tabs.onRemoved.addListener((tabId) => chrome.storage.session.remove(`s${tabId}`));

// Messages de la popup
chrome.runtime.onMessage.addListener((msg, _sender, reply) => {
  if (msg.type === "ping") native({ action: "ping" }).then(reply);
  else if (msg.type === "send") sendToRafale({ url: msg.url, referrer: msg.referrer, kind: "hls", filename: msg.filename }).then(reply);
  // .torrent enregistré par la page (showSaveFilePicker) : on transmet son contenu
  else if (msg.type === "torrentData") native({ torrentBase64: msg.data, filename: msg.filename, referrer: msg.referrer }).then(reply);
  return true;
});
