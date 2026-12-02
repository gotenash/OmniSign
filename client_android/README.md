# OmniSign Client Android (TV & Tablettes)

Client d'affichage dynamique **OmniSign** compatible **Android TV / Google TV** et **Tablettes / Écrans Android** (Android 7.0+ / API 24+).

## Architecture

Le client reprend le même principe que `client_pi`, `client_linux` et `client_win` :
- **`LocalHttpServer.kt`** : mini serveur HTTP local (`NanoHTTPD` sur `http://127.0.0.1:8080`) avec support des *HTTP Range Requests* (`206 Partial Content`) pour la lecture vidéo fluide hors-ligne.
- **`SyncService.kt`** : service en arrière-plan (`ForegroundService`) gérant la connexion **Socket.IO**, le téléchargement et cache local des médias (`filesDir/media`), la synchro hors-ligne (`playlist.json`, `canteen.json`, `meetings.json`, `templates.json`, `alerts.json`) et la télémétrie.
- **`PlayerActivity.kt`** : `WebView` plein écran immersif chargeant `player.html` avec `mediaPlaybackRequiresUserGesture = false` et capture d'écran directe de la `WebView`.
- **`ConfigActivity.kt`** : configuration du serveur (compatible tactile + scan QR Code sur tablette, et télécommande D-Pad sur Android TV).
- **`BootReceiver.kt`** : lancement automatique au démarrage de l'appareil.

## Accéder aux paramètres en mode Kiosque

- **Tablette (tactile)** : effectuer **5 taps rapides** dans le coin supérieur gauche de l'écran.
- **Android TV (télécommande)** : appuyer sur la touche **Menu**, **Info** ou **Paramètres** (`Settings`).

## Format du QR Code (Tablettes)

Le bouton *Scanner un QR Code* accepte :
- Un JSON complet :
  ```json
  {
    "serverUrl": "http://192.168.1.50:3000",
    "deviceId": "tablette-salle-a",
    "apiKey": "ma_cle_secrete_123"
  }
  ```
- Ou une simple URL (`http://192.168.1.50:3000`).

## Compiler l'APK

1. Ouvrir le dossier `client_android` dans **Android Studio**.
2. Laisser Gradle synchroniser les dépendances.
3. Lancer **Build > Build Bundle(s) / APK(s) > Build APK(s)** (ou `./gradlew assembleDebug` si le wrapper Gradle est généré).

> **Note de maintenance** : `app/src/main/assets/player.html` est une copie de `client_pi/player.html`. Pensez à le recopier si vous mettez à jour le moteur de rendu HTML5.
