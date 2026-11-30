<p align="center">
  <img src="docs/icon.png" width="112" alt="Icône de Rafale">
</p>

<h1 align="center">Rafale</h1>

<p align="center">
  Un gestionnaire de téléchargement rapide et soigné pour <b>macOS</b>, <b>Windows</b> et <b>Android</b>,<br>
  avec une extension qui récupère tes téléchargements avant la fenêtre « Enregistrer sous ».
</p>

<p align="center"><a href="README.md">Read in English</a></p>

---

## Thèmes

Six thèmes communs à toutes les apps et à l'extension — **Nuit**, **Aurore**, **Forêt**, **Graphite**, **Clair**, **Contraste élevé** — plus **Automatique** (suit le mode clair/sombre du système). Sur Android, **Material You** reprend les couleurs du fond d'écran. Chaque thème est vérifié pour le contraste (WCAG) ; la palette est dans [`docs/themes.json`](docs/themes.json).

<p align="center">
  <img src="docs/screenshots/themes/extension-themes.png" width="760" alt="Les six thèmes dans la popup de l'extension">
</p>

## Contenu du dépôt

| Partie | État |
| --- | --- |
| [`extension/`](extension) — extension navigateur (Chromium, Manifest V3) | ✅ Disponible |
| [`macos/`](macos) — app macOS (SwiftUI + aria2) | ✅ Disponible |
| [`android/`](android) — app Android (Kotlin, Compose) | ✅ Disponible |
| [`windows/`](windows) — app Windows (WPF, .NET 10) | ✅ Disponible |

## macOS

<p align="center">
  <img src="docs/screenshots/themes/macos-aurore.png" width="760" alt="Rafale sur macOS, thème Aurore">
</p>
<p align="center">
  <img src="docs/screenshots/themes/macos-foret-stats.png" width="760" alt="Statistiques sur macOS, thème Forêt">
</p>

- **Jusqu'à 16 connexions par fichier** grâce à [aria2](https://aria2.github.io/), pause / reprise, limite de vitesse, téléchargements simultanés, rangement automatique par type de fichier.
- **Les téléchargements capturés** arrivent dans un petit panneau flottant : télécharger tout de suite ou plus tard.
- **Torrents** (liens magnet et fichiers `.torrent`) avec des réglages façon µTorrent et le choix des fichiers ; Rafale peut ouvrir les liens magnet par défaut.
- **Flux vidéo** (HLS) enregistrés en MP4 via ffmpeg s'il est installé.
- **Stockage cloud** : S3 compatible, WebDAV, FTP/FTPS, SFTP et SCP — envoi automatique, téléchargement direct dans un stockage, envoi manuel vers plusieurs stockages, et une seule liste de tout ce qui a été envoyé. Secrets dans le Trousseau macOS.
- **Statistiques** par jour et par type, **recherche** (⌘F), notifications, SHA-256 des fichiers terminés.
- En français, anglais, espagnol et portugais.

### Compilation et installation

Il faut macOS 14 ou plus et les outils en ligne de commande de Xcode.

```sh
brew install aria2            # et ffmpeg pour les flux vidéo
cd macos
./make-app.sh                 # compile et installe ~/Applications/Rafale.app
./make-dmg.sh                 # ou : construit dist/Rafale-<version>.dmg (glisser Rafale dans Applications)
```

Au premier lancement, Rafale installe le connecteur des navigateurs ; il reste à charger l'extension (voir plus bas). L'app est signée ad hoc, ou avec une identité de signature locale nommée **Rafale Dev** si elle existe dans ton trousseau (recommandé : l'accès au Trousseau survit alors aux recompilations).

## Windows

<p align="center">
  <img src="docs/screenshots/themes/windows-foret.png" width="760" alt="Rafale sous Windows, thème Forêt">
</p>
<p align="center">
  <img src="docs/screenshots/themes/windows-stats-clair.png" width="760" alt="Statistiques sous Windows, thème Clair">
</p>

La même app que sur macOS — moteur aria2, panneau de capture, torrents, stockage cloud (secrets protégés par DPAPI), statistiques, recherche (Ctrl+F) — en app WPF native pour Windows 10/11 (x64 et ARM64). Fermer la fenêtre laisse Rafale tourner dans la zone de notification. Elle s'installe pour l'utilisateur, sans droits administrateur, et enregistre `rafale://`, `magnet:`, `.torrent` et le connecteur des navigateurs dans HKCU.

### Compilation et installation

Il faut le SDK .NET 10 (compile depuis Windows, macOS ou Linux).

```sh
cd windows
vendor/get-aria2.sh   # build officiel d'aria2 1.37.0, empreinte vérifiée
cd src
dotnet publish -c Release -r win-arm64 --self-contained -p:PublishSingleFile=true -o ../dist   # ou -r win-x64
```

Puis sous Windows : `powershell -ExecutionPolicy Bypass -File dist\install.ps1` installe dans `%LOCALAPPDATA%\Programs\Rafale` et ajoute un raccourci au menu Démarrer. Ou construire un installateur avec `setup/make-setup.sh` → `dist/RafaleSetup-<version>.exe` (par utilisateur, sans admin, désinstallable depuis Applications installées ; `/S` pour silencieux).

## Android

<p align="center">
  <img src="docs/screenshots/android-fold-home.png" width="720" alt="Rafale sur un pliable ouvert">
</p>

- **Téléchargements segmentés** avec pause, reprise, nouvelles tentatives et limite de vitesse ; progression dans les notifications avec Pause / Reprendre / Annuler.
- **Torrents** (liens magnet et fichiers `.torrent`) avec des réglages façon µTorrent : ratio et durée de partage, port, DHT, LSD, chiffrement, limites de connexions et d'envoi, choix des fichiers, téléchargement séquentiel.
- **S'ouvre de partout** : partage d'un lien vers Rafale, `.torrent` ouvert depuis un gestionnaire de fichiers, lien magnet.
- **Stockage cloud** : S3 compatible (AWS, Cloudflare R2, Backblaze B2, MinIO), WebDAV, FTP/FTPS, SFTP et SCP. Envoi automatique des téléchargements terminés, téléchargement direct dans un stockage, ou envoi manuel vers plusieurs stockages à la fois, et tous les fichiers envoyés gérés au même endroit. Secrets chiffrés par le Keystore Android.
- **Statistiques** par jour et par type de fichier, **recherche** sur les noms et les liens, disposition en deux colonnes sur pliables et tablettes.
- En français, anglais, espagnol et portugais.

### Récupérer les téléchargements des navigateurs

| Mode | Navigateurs | Comment |
| --- | --- | --- |
| Sans root | Firefox | Paramètres → Téléchargements → *Gestionnaire de téléchargement externe* → Rafale |
| Sans root | tous | Partager le lien vers Rafale |
| Root (module Xposed / LSPosed / Vector) | Brave, Chrome, Edge, Vivaldi, Opera, Samsung Internet, Firefox | Activer le module Rafale, cocher les navigateurs dans sa portée, forcer leur arrêt. Les téléchargements partent directement dans Rafale, le navigateur n'affiche rien. |

### Compilation

Il faut le SDK Android (minSdk 31) et un JDK 17 ou plus.

```sh
cd android
./gradlew assembleDebug      # → app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest  # vecteurs de test de la signature S3 ; RAFALE_IT=1 lance aussi les tests réels de stockage
```

## L'extension

<p align="center">
  <img src="docs/screenshots/popup-fr.png" width="320" alt="Popup de l'extension">
</p>

- **Récupère les téléchargements avant la fenêtre « Enregistrer sous ».** Le navigateur n'affiche rien, c'est Rafale qui ouvre sa propre confirmation.
- **Taille minimale.** Les petits fichiers (moins de 1 Mo par défaut) restent au navigateur, sauf les `.torrent`, toujours envoyés à Rafale.
- **Clic droit → Télécharger avec Rafale** sur un lien, une image, une vidéo ou un son.
- **Flux vidéo.** Les flux HLS (`.m3u8`) lus sur la page apparaissent dans la popup, un clic pour les enregistrer.
- **Les téléchargements qui demandent une connexion marchent.** Les cookies, le référent et l'agent utilisateur du téléchargement sont transmis.
- **Si Rafale n'est pas lancé, rien ne casse.** Le navigateur télécharge le fichier lui-même.
- En français, anglais, espagnol et portugais, selon la langue du navigateur.

### Installation (mode développeur, en attendant les stores)

1. Télécharge ou clone ce dépôt.
2. Ouvre `chrome://extensions` (Brave : `brave://extensions`, Edge : `edge://extensions`, Opera : `opera://extensions`).
3. Active le **mode développeur**, clique sur **Charger l'extension non empaquetée** et choisis le dossier `extension`.
4. Lance l'app Rafale une fois : elle installe le connecteur utilisé par l'extension. La popup doit alors afficher **Connectée à Rafale**.

### Fonctionnement

```
téléchargement ──► extension ──(native messaging : com.liamj74.rafale)──► app Rafale ──► télécharge le fichier
```

L'extension passe par le [native messaging](https://developer.chrome.com/docs/extensions/develop/concepts/native-messaging) du navigateur pour joindre l'app installée sur le même ordinateur, sans aucun serveur. Le détail de ce qui est transmis et de chaque permission est dans [PRIVACY.md](PRIVACY.md).

### Paquet pour les stores

```sh
./scripts/pack-extension.sh   # → dist/rafale-extension-<version>.zip
```

## Licence

[MIT](LICENSE)
