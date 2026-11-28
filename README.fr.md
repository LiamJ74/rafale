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

## Contenu du dépôt

| Partie | État |
| --- | --- |
| [`extension/`](extension) — extension navigateur (Chromium, Manifest V3) | ✅ Disponible |
| App macOS (SwiftUI + aria2) | 🚧 En finition, arrive dans ce dépôt |
| App Windows (WPF, .NET) | 🚧 En finition, arrive dans ce dépôt |
| App Android (Kotlin, Compose) | 🚧 En finition, arrive dans ce dépôt |

## L'extension

<p align="center">
  <img src="docs/screenshots/popup-fr.png" width="320" alt="Popup de l'extension">
</p>

- **Récupère les téléchargements avant la fenêtre « Enregistrer sous ».** Le navigateur n'affiche rien, c'est Rafale qui ouvre sa propre confirmation.
- **Taille minimale.** Les petits fichiers (moins de 1 Mo par défaut) restent au navigateur.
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
