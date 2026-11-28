package com.liam.rafale.hook

import android.app.AndroidAppHelper
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Envoie les téléchargements des navigateurs vers Rafale.
 *
 * Chromium (Brave, Chrome, Edge, Vivaldi…) :
 *  - `DownloadInfo.createDownloadInfo` (appelée par le natif, nom stable) : nouveau téléchargement → lien connu
 *    → popup Rafale, puis arrêt côté navigateur via `OfflineContentAggregatorBridge` (le pont du gestionnaire de téléchargements).
 *  - `DownloadDialogBridge.showDialog` (« Choisir l'emplacement ») : validé en silence pour que le lien arrive.
 * Samsung Internet :
 *  - `TinDownloadController.onPreDownloadRequest` : appelé AVANT le téléchargement ; on répond « non » à Samsung.
 *
 * Rien n'est créé à la construction : la classe est instanciée par Vector avant que l'app soit prête.
 */
class BraveHook : IXposedHookLoadPackage {
    private val tag = "RafaleHook"
    private val rafalePkg = "com.LiamJ74.rafale"
    @Volatile private var installed = false
    @Volatile private var aggregator: Any? = null

    private val seen = ConcurrentHashMap.newKeySet<String>()           // guid déjà vus
    private val recentUrls = ConcurrentHashMap<String, Long>()          // anti-doublon (sites qui relancent)
    private val stoppedNames = ConcurrentHashMap<String, Long>()        // fichiers envoyés à Rafale (pour fermer leur dialogue)
    private val main by lazy { Handler(Looper.getMainLooper()) }

    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        if (lp.packageName == rafalePkg) {                               // mode root détecté dans l'app
            runCatching {
                XposedHelpers.findAndHookMethod("com.liam.rafale.ModuleStatus", lp.classLoader, "isActive",
                    XC_MethodReplacement.returnConstant(true))
            }
            return
        }
        if (lp.packageName == "android") return

        // Samsung Internet (code Terrace non obfusqué)
        runCatching { hookSamsung(lp.classLoader) }
        // Opera (pont JNI DownloadManagerObserver, nom conservé)
        runCatching { hookOpera(lp.classLoader) }
        // Firefox (Android Components, noms conservés)
        runCatching { hookFirefox(lp.classLoader) }

        // Chromium : le pont d'agrégation vit dans le dex principal…
        runCatching {
            XposedBridge.hookAllMethods(
                lp.classLoader.loadClass("org.chromium.components.offline_items_collection.OfflineContentAggregatorBridge"),
                "create", object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) { aggregator = p.result }
                })
        }
        // … le reste dans le split isolé « chrome » (Chrome, Brave) ou le dex principal (autres)
        XposedHelpers.findAndHookMethod("android.app.ContextImpl", lp.classLoader,
            "createContextForSplit", String::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (p.args[0] == "chrome") (p.result as? Context)?.classLoader?.let { runCatching { install(it) } }
                }
            })
        runCatching { install(lp.classLoader) }
    }

    // MARK: Chromium

    private fun install(cl: ClassLoader) {
        if (installed) return
        val info = runCatching { cl.loadClass("org.chromium.chrome.browser.download.DownloadInfo") }.getOrNull() ?: return
        installed = true
        log("hooks Chromium posés")

        // (guid, fileName, filePath, url, mime, recv, total, otr, state, percent, isPaused, gesture, …, originalUrl, referrer, …)
        XposedBridge.hookAllMethods(info, "createDownloadInfo", object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                val a = p.args
                val guid = a.getOrNull(0) as? String ?: return
                if ((a.getOrNull(8) as? Int) != 0 || a.getOrNull(10) == true) return   // seulement « en cours », pas en pause
                if (!seen.add(guid)) return                                            // première apparition uniquement
                val total = (a.getOrNull(6) as? Long) ?: -1
                val recv = (a.getOrNull(5) as? Long) ?: 0
                // un téléchargement repris au démarrage du navigateur a déjà bien avancé : on n'y touche pas
                if (recv > 4L shl 20 && (total <= 0 || recv * 10 > total)) return
                val url = spec(a.getOrNull(3)) ?: return
                if (!url.startsWith("http")) return                                     // blob:/data: restent au navigateur
                val name = (a.getOrNull(1) as? String).orEmpty().ifEmpty { url.substringBefore('?').substringAfterLast('/') }
                val otr = a.getOrNull(7)
                val referrer = spec(a.getOrNull(15))
                main.post { capture(guid, otr, url, name, total, referrer) }
            }
        })

        runCatching {
            val bridge = cl.loadClass("org.chromium.chrome.browser.download.DownloadDialogBridge")
            XposedBridge.hookAllMethods(bridge, "showDialog", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val path = p.args.getOrNull(4) as? String ?: return
                    val name = stripCopy(path.substringAfterLast('/'))
                    p.result = null
                    val sent = stoppedNames[name]?.let { System.currentTimeMillis() - it < 30_000 } == true
                    // déjà parti chez Rafale → annuler ; sinon valider en silence pour que le lien arrive
                    dialogCallback(p.thisObject, cancel = sent, path = path)
                }
            })
        }
    }

    private fun capture(guid: String, otr: Any?, url: String, name: String, total: Long, referrer: String?) {
        val now = System.currentTimeMillis()
        recentUrls.entries.removeIf { now - it.value > 15_000 }
        val duplicate = recentUrls.putIfAbsent(url, now) != null
        if (!duplicate && !sendToRafale(url, stripCopy(name), total, referrer)) {
            recentUrls.remove(url); return                                 // Rafale injoignable : le navigateur continue
        }
        stoppedNames[stripCopy(name)] = now
        stop(guid, otr)
        log(if (duplicate) "doublon arrêté : $url" else "envoyé à Rafale : $url")
    }

    /** Arrête et retire le téléchargement du navigateur via le pont d'agrégation (méthodes à 1 argument ContentId). */
    private fun stop(guid: String, otr: Any?) {
        val agg = aggregator ?: run { log("pont d'agrégation absent : arrêt impossible"); return }
        val methods = agg.javaClass.declaredMethods.filter { m ->
            m.parameterCount == 1 && m.returnType == Void.TYPE &&
                runCatching { m.parameterTypes[0].getConstructor(String::class.java, String::class.java) }.isSuccess
        }
        if (methods.isEmpty()) { log("méthodes d'arrêt introuvables"); return }
        val ns = if (otr == null) "LEGACY_DOWNLOAD" else "LEGACY_OFF_THE_RECORD_DOWNLOAD"
        for (m in methods.sortedBy { it.name }) {
            runCatching {
                val id = m.parameterTypes[0].getConstructor(String::class.java, String::class.java).newInstance(ns, guid)
                m.isAccessible = true
                m.invoke(agg, id)
            }.onFailure { log("arrêt ${m.name} : $it") }
        }
    }

    /** Callbacks du dialogue (interface au nom obfusqué) : ()V = annuler, (String, boolean)V = valider. */
    private fun dialogCallback(bridge: Any, cancel: Boolean, path: String) {
        val ms: List<Method> = bridge.javaClass.interfaces.flatMap { it.declaredMethods.toList() }
        val m = if (cancel) ms.firstOrNull { it.parameterCount == 0 && it.returnType == Void.TYPE }
        else ms.firstOrNull { it.parameterCount == 2 && it.parameterTypes[0] == String::class.java && it.parameterTypes[1] == java.lang.Boolean.TYPE }
        if (m == null) { log("callback du dialogue introuvable"); return }
        runCatching {
            val impl = bridge.javaClass.getMethod(m.name, *m.parameterTypes)
            if (cancel) impl.invoke(bridge) else impl.invoke(bridge, path, false)
        }.onFailure { log("dialogue : $it") }
    }

    // MARK: Samsung Internet

    private fun hookSamsung(cl: ClassLoader) {
        val ctl = cl.loadClass("com.sec.terrace.browser.download.TinDownloadController")
        // onPreDownloadRequest(guid, GURL url, String[] chain, filePath, fileName, mime, gesture, long j, long total, cd, featureId, referrer)
        XposedBridge.hookAllMethods(ctl, "onPreDownloadRequest", object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                val a = p.args
                if (a.size < 12) return
                val guid = a[0] as? String ?: return
                val url = spec(a[1]) ?: (a[2] as? Array<*>)?.lastOrNull() as? String ?: return
                if (!url.startsWith("http")) return
                val filePath = a[3] as? String
                val name = (a[4] as? String).orEmpty().ifEmpty { url.substringBefore('?').substringAfterLast('/') }
                val now = System.currentTimeMillis()
                recentUrls.entries.removeIf { now - it.value > 15_000 }
                val duplicate = recentUrls.putIfAbsent(url, now) != null
                if (!duplicate && !sendToRafale(url, name, (a[8] as? Long) ?: -1, a[11] as? String)) {
                    recentUrls.remove(url); return                          // Samsung garde la main
                }
                // réponse « refusé » au pré-téléchargement : Samsung ne télécharge rien
                runCatching { XposedHelpers.callStaticMethod(ctl, "onPreDownloadResult", guid, filePath, a[7], false) }
                    .onFailure { log("Samsung : refus impossible : $it") }
                p.result = null
                log("Samsung → Rafale : $url")
            }
        })
        log("hook Samsung Internet posé")
    }

    // MARK: Opera

    private val operaHooked = ConcurrentHashMap.newKeySet<Class<*>>()

    /** onDownloadCreated(DownloadItem, String, int, int) est abstraite : on accroche chaque sous-classe à sa construction. */
    private fun hookOpera(cl: ClassLoader) {
        val obs = cl.loadClass("com.opera.android.downloads.DownloadManagerObserver")
        XposedBridge.hookAllConstructors(obs, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                val c = p.thisObject.javaClass
                if (!operaHooked.add(c)) return
                XposedBridge.hookAllMethods(c, "onDownloadCreated", object : XC_MethodHook() {
                    override fun beforeHookedMethod(q: MethodHookParam) { operaCreated(q) }
                })
                log("hook Opera posé sur ${c.name}")
            }
        })
    }

    private fun operaCreated(q: XC_MethodHook.MethodHookParam) {
        val item = q.args.getOrNull(0) ?: return
        fun <T> call(name: String): T? = runCatching {
            @Suppress("UNCHECKED_CAST") (item.javaClass.getMethod(name).invoke(item) as T)
        }.getOrNull()
        if (call<Int>("getState") != 0) return                              // seulement « en cours »
        val id = call<Long>("getId") ?: return
        if (!seen.add("opera:$id")) return
        val url = call<String>("getUrl") ?: return
        if (!url.startsWith("http")) return
        val name = url.substringBefore('?').substringAfterLast('/')
        val now = System.currentTimeMillis()
        recentUrls.entries.removeIf { now - it.value > 15_000 }
        val duplicate = recentUrls.putIfAbsent(url, now) != null
        if (!duplicate && !sendToRafale(url, name, -1, null)) { recentUrls.remove(url); return }
        call<Any>("cancel"); call<Any>("remove")
        q.result = null                                                     // Opera n'affiche rien
        log(if (duplicate) "Opera doublon arrêté : $url" else "Opera → Rafale : $url")
    }

    // MARK: Firefox

    /** processDownload(SessionState, DownloadState) : avant le dialogue de Firefox ; on « consomme » comme Firefox le fait. */
    private fun hookFirefox(cl: ClassLoader) {
        val feature = cl.loadClass("mozilla.components.feature.downloads.DownloadsFeature")
        XposedBridge.hookAllMethods(feature, "processDownload\$feature_downloads", object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                val session = p.args[0]; val dl = p.args[1]
                fun f(n: String) = XposedHelpers.getObjectField(dl, n)
                val url = f("url") as? String ?: return
                if (!url.startsWith("http")) return
                val name = (f("fileName") as? String).orEmpty().ifEmpty { url.substringBefore('?').substringAfterLast('/') }
                val now = System.currentTimeMillis()
                recentUrls.entries.removeIf { now - it.value > 15_000 }
                val duplicate = recentUrls.putIfAbsent(url, now) != null
                if (!duplicate && !sendToRafale(url, name, (f("contentLength") as? Long) ?: -1, f("referrerUrl") as? String)) {
                    recentUrls.remove(url); return
                }
                runCatching {
                    val consume = XposedHelpers.getObjectField(XposedHelpers.getObjectField(p.thisObject, "useCases"), "consumeDownload")
                    XposedHelpers.callMethod(consume, "invoke", XposedHelpers.callMethod(session, "getId"), f("id"))
                }.onFailure { log("Firefox : consume impossible : $it") }
                p.result = null
                log("Firefox → Rafale : $url")
            }
        })
        log("hook Firefox posé")
    }

    // MARK: utilitaires

    private fun sendToRafale(url: String, name: String, total: Long, referrer: String?): Boolean = runCatching {
        AndroidAppHelper.currentApplication()!!.startActivity(Intent("com.liam.rafale.CAPTURE")
            .setComponent(ComponentName(rafalePkg, "com.liam.rafale.CaptureActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("url", url).putExtra("filename", name)
            .putExtra("size", total).putExtra("referrer", referrer?.ifEmpty { null }))
    }.onFailure { log("Rafale injoignable : $it") }.isSuccess

    /** « fichier (2).zip » → « fichier.zip » (le navigateur numérote quand le nom existe déjà). */
    private fun stripCopy(n: String) = n.replace(Regex(" \\(\\d+\\)(?=\\.[^.]+$|$)"), "")

    /** GURL → texte de l'URL (getSpec si présent, sinon premier champ String au nom obfusqué). */
    private fun spec(gurl: Any?): String? = when (gurl) {
        null -> null
        is String -> gurl
        else -> runCatching { gurl.javaClass.getMethod("getSpec").invoke(gurl) as? String }.getOrNull()
            ?: gurl.javaClass.declaredFields.firstOrNull { it.type == String::class.java }
                ?.apply { isAccessible = true }?.get(gurl) as? String
    }

    private fun log(m: String) {
        Log.i(tag, m)
        XposedBridge.log("$tag: $m")
    }
}
