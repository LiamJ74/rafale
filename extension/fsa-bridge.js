// Monde isolé : relaie les .torrent récupérés par fsa-main.js vers le service worker (puis Rafale).
chrome.storage.local.get("intercept").then(({ intercept = true }) => {
  document.documentElement.dataset.rafaleIntercept = intercept ? "on" : "off";
});

window.addEventListener("message", (e) => {
  if (e.source !== window || e.data?.__rafale !== "torrent") return;
  const bytes = new Uint8Array(e.data.data);
  let bin = "";
  for (let i = 0; i < bytes.length; i += 0x8000) bin += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  chrome.runtime.sendMessage(
    { type: "torrentData", filename: e.data.name, data: btoa(bin), referrer: location.href },
    (ok) => window.postMessage({ __rafale: "fallback", id: e.data.id, ok: !!ok && !chrome.runtime.lastError }, location.origin)
  );
});
