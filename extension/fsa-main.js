// Monde de la page : certains sites fabriquent le .torrent eux-mêmes au lieu d'un vrai téléchargement :
//  - fetch → Blob → <a download="x.torrent" href="blob:…">.click()  (ex. trackers privés)
//  - showSaveFilePicker (API d'accès aux fichiers, absente de Brave)
// Le navigateur n'y voit pas de lien que Rafale pourrait télécharger. On récupère donc le contenu ici
// et on l'envoie à Rafale (via fsa-bridge.js) ; si Rafale est injoignable, le navigateur reprend la main.
(() => {
  const on = () => document.documentElement.dataset.rafaleIntercept !== "off";
  const pending = new Map(); // id -> repli (fonction) si Rafale ne répond pas

  function sendTorrent(name, blob, fallback) {
    const id = Math.random().toString(36).slice(2);
    pending.set(id, fallback);
    blob.arrayBuffer().then((data) => window.postMessage({ __rafale: "torrent", id, name, data }, location.origin));
  }

  window.addEventListener("message", (e) => {
    if (e.source !== window || e.data?.__rafale !== "fallback") return;
    const fb = pending.get(e.data.id);
    pending.delete(e.data.id);
    if (!e.data.ok && fb) fb();
  });

  // 1) liens blob:/data: vers un .torrent
  const isTorrentLink = (a) =>
    a instanceof HTMLAnchorElement && a.hasAttribute("download") && /^(blob|data):/.test(a.href) &&
    (/\.torrent$/i.test(a.getAttribute("download") || "") || /x-bittorrent/i.test(a.type || ""));

  // les sites révoquent souvent le blob: juste après le clic : on garde le Blob dès sa création
  const blobs = new Map();
  const origCreate = URL.createObjectURL;
  URL.createObjectURL = function (obj) {
    const u = origCreate.apply(this, arguments);
    if (obj instanceof Blob && obj.size < 8e6) { blobs.set(u, obj); setTimeout(() => blobs.delete(u), 120_000); }
    return u;
  };

  const grab = (a, replay) => {
    const name = a.getAttribute("download") || "fichier.torrent";
    const known = blobs.get(a.href);
    (known ? Promise.resolve(known) : fetch(a.href).then((r) => r.blob()))
      .then((b) => sendTorrent(name, b, replay)).catch(replay);
  };

  const origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (!on() || !isTorrentLink(this)) return origClick.apply(this, arguments);
    grab(this, () => origClick.call(this));
  };
  // clic réel (ou dispatchEvent) sur un tel lien
  document.addEventListener("click", (e) => {
    const a = e.target?.closest?.("a");
    if (!on() || !isTorrentLink(a) || a.dataset.rafaleReplay) return;
    e.preventDefault();
    grab(a, () => { a.dataset.rafaleReplay = "1"; origClick.call(a); delete a.dataset.rafaleReplay; });
  }, true);

  // 2) showSaveFilePicker
  const orig = window.showSaveFilePicker;
  if (typeof orig === "function") {
    const isTorrent = (o) =>
      /\.torrent$/i.test(o?.suggestedName || "") ||
      (o?.types || []).some((t) => Object.keys(t?.accept || {}).includes("application/x-bittorrent"));
    window.showSaveFilePicker = async function (opts) {
      if (!on() || !isTorrent(opts)) return orig.apply(this, arguments);
      const name = opts.suggestedName || "fichier.torrent";
      const chunks = [];
      const push = (d) => {
        if (d && typeof d === "object" && d.type === "write") d = d.data;
        if (d != null) chunks.push(d instanceof Blob ? d : new Blob([d]));
      };
      const finish = () => {
        const blob = new Blob(chunks, { type: "application/x-bittorrent" });
        sendTorrent(name, blob, () => {
          const a = document.createElement("a");
          a.href = URL.createObjectURL(blob);
          a.download = name;
          a.dataset.rafaleReplay = "1";
          origClick.call(a);
          setTimeout(() => URL.revokeObjectURL(a.href), 60_000);
        });
      };
      const createWritable = async () => {
        const ws = new WritableStream({ write: push, close: finish });
        ws.write = async (d) => push(d);
        ws.seek = ws.truncate = async () => {};
        return ws;
      };
      return {
        kind: "file", name, createWritable,
        getFile: async () => new File(chunks, name),
        queryPermission: async () => "granted", requestPermission: async () => "granted",
        isSameEntry: async () => false,
      };
    };
  }
})();
