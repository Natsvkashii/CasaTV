# CasaTV — Documento di Contesto per Istruzioni e Prompt AI

Questo documento descrive esattamente l'architettura, i moduli, le schermate, le scelte di design e l'infrastruttura di **CasaTV** (versione attuale **`26.12.040`**, commit `96dbd05`), pensato per essere letto da un'IA esterna così da formulare prompt precisi, coerenti e direttamente eseguibili in questa chat.

---

## 1. Cos'è CasaTV in sintesi

**CasaTV** è un ecosistema multimediale IPTV + VOD self-hosted in rete locale composto da:
1. **Server Android dedicato (`android-tv/server`)** installato su smartphone Samsung (`SM-N986B`) sempre acceso, che gestisce il database unificato, l'importazione autonoma delle playlist, la salute dei flussi, la Guida TV EPG, il relay HLS live, il remux VOD al volo e serve l'interfaccia Web completa sulla porta `8787`.
2. **Client Web responsivo (`android-tv/server/src/main/assets/web`)** utilizzabile su PC Desktop (Chromium, Firefox, Safari), Tablet e Smartphone con interfaccia unificata stile Android TV.
3. **Client Android TV (`android-tv/app`)** per Smart TV e TV Box (Jetpack Compose, navigazione telecomando/D-pad, interfaccia `DeckPreviewShellScreen` con `USE_DECK_UI = true`).
4. **Client Android Mobile (`android-tv/mobile`)** per smartphone/tablet Android (con supporto Chromecast e riproduzione in background).

---

## 2. Mappa reale del progetto (`android-tv/`)

Root workspace: `/Users/guaira/Documents/Default Project/CasaTV`

### 2.1 Modulo Server (`android-tv/server`)
Percorso sorgenti Java/Kotlin: `android-tv/server/src/main/java/it/casatv/server/`

- **Core catalogo & database (`core/`)**
  - `UnifiedBookStore.kt`: architettura "Libro Unico" SQLite che unifica flussi e credenziali evitando duplicati; gestisce `queryChannels`, `source_count`, indici veloci (`idx_entities_type_country_sources`) e ordinamento per popolarità.
  - `ServerDatabase.kt`: database principale server (canali, film, serie TV, sorgenti alternative, profili utente, cronologia visioni, preferiti, impostazioni, diagnostica).
  - `ChannelPopularityManager.kt`: classifica i canali per `famous` (diffusione reale nelle playlist via `sourceCount` + boost Wikidata + esclusione automatica di canali segnaposto come `NO MATCH`, `OFFLINE`, `EVENTO TERMINATO`) e `most_watched` (durata visione dell'utente + diffusione).
  - `EpgManager.kt`: Guida TV EPG multi-paese (`44` paesi supportati in `SUPPORTED_COUNTRIES`, fino a `200` canali per paese da un pool di `1800`, `50` slot di fallback, normalizzazione rumore nomi IPTV).
- **Ingestione playlist & salute flussi (`core/`)**
  - `AutonomousSourceManager.kt`, `PlaylistImportEngine.kt`, `PlaylistManager.kt`, `M3uParser.kt`: acquisizione autonoma in background di link M3U / Xtream e deduplica incrementale. *(La vecchia sezione "Scoperte" / scraping esterno non esiste più: è stata rimossa.)*
  - `StreamHealthManager.kt`, `MirrorIndex.kt`: monitoraggio errori/stalli e classificazione delle sorgenti (pallino verde, giallo, rosso, nero).
  - `LiveRelayManager.kt`: relay HTTP/HLS (`/api/relay/tune`, `/api/relay/release`) con cambio automatico sorgente su errore/buffering e remux live per client Web/iOS/Safari/Firefox.
  - `VodHlsRemuxer.kt`, `VodMetadataResolver.kt`, `VodPosterResolver.kt`, `VodTaxonomy.kt`: remux HLS al volo (`/api/vod/hls/...`) per container non supportati direttamente dal browser (`.mkv`, `.avi`, `.mov`, `.flv`, `.wmv`, `.ts`, `.webm`), risoluzione poster, metadati e categorie VOD.
  - `TimeshiftManager.kt`, `MixBackgroundPool.kt`, `LogoCache.kt`, `ActivityLog.kt`, `Diagnostics.kt`, `Prefs.kt`.
- **HTTP & API (`server/`)**
  - `CasaHttpServer.kt`, `ApiSupport.kt`: server HTTP/REST (`8787`) per API (`/healthz`, `/api/config`, `/api/channels`, `/api/epg/...`, `/api/relay/...`, `/api/vod/...`, `/api/profiles`, `/api/favorites`, `/api/history/...`, `/api/sources/...`, `/api/recordings/...`, `/api/mix/...`) e distribuzione degli asset statici `web/`.

### 2.2 Client Web (`android-tv/server/src/main/assets/web/`)
- `index.html`, `styles.css`, `app.js`, `tv-animations.js`, `world-map-data.js`, `vendor/` (`hls.min.js`, `mpegts.min.js`, `dash.mediaplayer.min.js`).
- **Struttura UI unificata stile Android TV**:
  - **Barra laterale sinistra (`#nav-drawer`)**:
    - Su desktop (`>= 1025px`): rail laterale persistente (`232px`) e collassabile a icone (`72px`, classe `html.is-rail-collapsed`) dal pulsante menu `#topbar-menu-btn`.
    - Su tablet e smartphone (`<= 1024px`): drawer a comparsa da sinistra con swipe o pulsante menu.
    - Voci principali separate e coerenti con la TV: **Canali** (`channels`), **Guida TV** (`guide`), **Film** (`movies`), **Serie TV** (`series`), **Preferiti** (`favorites`), **Mix Mappamondo** (`#drawer-nav-mix`), **Registrazioni**, **Cronologia** (`history`), **Impostazioni** (`settings`).
  - **Topbar essenziale (`#topbar`)**: nessuna ridondanza con il menu laterale — contiene solo pulsante menu, barra di ricerca globale, selettore paese (visibile su `Canali`), pillola stato/conteggio, badge aggiornamenti e profilo utente.
  - **Griglie adattive (`.channels-grid`)**: densità proporzionata allo schermo (`174px` >=1500px, `156px` 1100–1499px, `144px` 641–1099px, `116px` <=640px).
  - **Player Web cross-browser**:
    - Impostabile in **Impostazioni → Player Web & Motore Browser** e dal pulsante rapido `#player-engine-mode-btn` dentro il player.
    - Modalità interfaccia (`webPlayerMode`): `Auto`, `Browser nativo` (`native`, abilita `<video controls>` e `.player-stage.is-native-controls`), `CasaTV` (`casatv`).
    - Profilo motore (`webEngineProfile`): `Auto` (rilevato da User-Agent), `Chromium`, `Firefox`, `Safari`.
    - Compatibilità flussi:
      - **Safari / WebKit**: HLS nativo (`application/vnd.apple.mpegurl`) con relay server automatico (`/api/relay/tune`) per live non-HLS e remux `/api/vod/hls/...` per VOD non MP4.
      - **Firefox (Gecko) e Chromium**: MSE `Hls.js` attivo anche con controlli nativi `<video controls>`, `mpegts.js` per MPEG-TS, relay live automatico per MPEG-TS su Firefox o su errore player, e fallback automatico `/api/vod/hls/...` per errori codec VOD.

### 2.3 Client Android TV (`android-tv/app`)
Percorso sorgenti: `android-tv/app/src/main/java/it/casatv/tv/`
- **UI & Schermate (`ui/screens/`, `ui/components/`)**:
  - `DeckPreviewShellScreen.kt` (shell principale TV Deck con rail laterale sinistra a comparsa/espansione), `TvModeScreen.kt` (lista canali con anteprima live `ChannelLivePreviewBox.kt`, barra 4 paesi frequenti + modale alfabetica, ordinamento `Più famosi` / `Più visti` / `A-Z`), `PlayerScreen.kt` + `VlcPlayerOverlay.kt` (controlli navigabili con frecce direzionali stile VLC, cambio sorgente automatico/manuale, speed/lingua/sottotitoli/sleep/EPG), `TvGuideScreen.kt` (Guida TV per paesi selezionati dall'utente con doppio orario paese d'origine + ora locale), `FavoritesScreen.kt` (tab separati Live / Film / Serie TV), `RecordingsAndSeriesScreens.kt` (serie TV raggruppate per titolo -> stagioni -> episodi), `SettingsScreen.kt`, `ProfileGateScreen.kt`, `StartupSplashScreen.kt`.
- **Dati & Rete (`data/`, `discovery/`, `update/`)**:
  - `CasaApi.kt`, `MainViewModel.kt`, `OfflineCache.kt`, `MdnsDiscovery.kt`, `Presence.kt`, `DiagnosticReporter.kt`, `GitHubUpdater.kt`, `CasaTvService.kt`.

### 2.4 Client Android Mobile (`android-tv/mobile`)
Percorso sorgenti: `android-tv/mobile/src/main/java/it/casatv/mobile/`
- `MainMobileScreen.kt`, `PlayerScreen.kt`, `PlaylistsScreen.kt`, `SettingsScreen.kt`, `MobileViewModel.kt`, `CasaServerClient.kt`, `MobilePlaybackService.kt`, `CastOptionsProvider.kt`, `MdnsDiscovery.kt`, `GitHubUpdater.kt`.

---

## 3. Funzionalità e comportamenti chiave da preservare

1. **Serie TV raggruppate**: le serie devono apparire come titolo unico con dettaglio stagioni ed episodi, mai espanse episodio per episodio nella griglia principale.
2. **Preferiti separati**: Live TV, Film e Serie TV devono restare in categorie separate.
3. **Guida TV con doppio orario**: mostrare sempre sia l'orario del paese d'origine del canale sia l'orario locale dell'utente, limitando la visualizzazione ai paesi selezionati dall'utente (tra i `44` supportati dal server).
4. **Salute sorgenti & cambio automatico**: mantenere il failover automatico quando una sorgente va in buffering/errore e i pallini stato (verde / giallo / rosso / nero) nella lista sorgenti.
5. **Conservazione stato navigazione**: premendo Indietro dal player su Android TV o Web si torna esattamente al punto/scheda precedente senza resettare alla Home o in cima alla lista.
6. **Nessuna sezione Scoperte / Scraping esterno**: rimossa su richiesta esplicita dell'utente.

---

## 4. Infrastruttura di rete, Build e Deploy

### Dispositivi in LAN
- **Server Samsung (`SM-N986B`)**: ADB `192.168.10.11:5555` · Web/API `http://192.168.10.11:8787/` · APK `android-tv/server/build/outputs/apk/release/server-release.apk` (`it.casatv.server/.MainActivity`)
- **Xiaomi TV (`MiTV-MOOQ2`)**: ADB `192.168.10.14:5555` · APK `android-tv/app/build/outputs/apk/release/app-release.apk` (`it.casatv.tv/.MainActivity`)
- **onn. 4K Streaming Box**: ADB `192.168.10.4:5555` · APK `android-tv/app/build/outputs/apk/release/app-release.apk` (`it.casatv.tv/.MainActivity`)

### Toolchain & Comandi standard
- **JDK**: `/Users/guaira/Documents/Default Project/CasaTV/.toolchain/jdk/Contents/Home`
- **ADB**: `/Users/guaira/Library/Android/sdk/platform-tools/adb`
- **Verifica sintassi Web**: `node --check android-tv/server/src/main/assets/web/app.js`
- **Build Release**: `JAVA_HOME="..." ./gradlew :app:assembleRelease :server:assembleRelease --offline` (in `android-tv/`)
- **Versionamento**: schema `YY.MM.NNN` (es. `26.12.040`, `versionCode = 2612040`) sincronizzato in `app/build.gradle.kts`, `server/build.gradle.kts`, `mobile/build.gradle.kts`, `index.html`, `styles.css?v=...`, `app.js` (`WEB_APP_VERSION`) + commit & tag Git su `origin`.

---

## 5. Vincoli operativi permanenti per questa chat

- **MAI toccare o modificare il volume** su Xiaomi TV, onn. 4K o Samsung durante test/deploy ADB.
- **Preservare sempre i dati** sul database del Samsung (non cancellare o sovrascrivere il DB in produzione).
- Risposte in **italiano**, concise, con link cliccabili `file://`.
- Verificare sempre i risultati live (`/healthz`, API interessate o installazione/test reali) prima di dichiarare completato un intervento.

---

## 6. Guida rapida per generare prompt efficaci per questa chat

Quando chiedi un nuovo intervento in questa chat, usa questa struttura in 5 punti così l'agente va dritto sui file e dispositivi giusti:

```markdown
**Obiettivo:** [Cosa vuoi ottenere in 1-2 frasi]
**Piattaforma:** [Server / Web (PC-Tablet-Smartphone) / Android TV / Android Mobile]
**Schermata / Funzione coinvolta:** [es. Canali → ordinamento / Guida TV / Player Web Firefox / Impostazioni]
**Comportamento attuale vs desiderato:**
- Attuale: [cosa succede oggi / bug o limite riscontrato]
- Desiderato: [come deve funzionare esattamente]
**Vincoli & Azioni finali:**
- [eventuali file o dispositivi da NON toccare]
- Compila release, installa su [Samsung / Xiaomi TV / onn. 4K / tutti], verifica live e fai commit/tag Git? [Sì / No / Solo codice]
```

### Esempio di prompt ben formulato
> **Obiettivo:** Aggiungere la barra di ricerca rapida dentro la sezione Guida TV per filtrare subito i programmi in onda.
> **Piattaforma:** Android TV (`TvGuideScreen.kt`) e Web (`app.js`).
> **Comportamento attuale vs desiderato:**
> - Attuale: nella Guida TV bisogna scorrere manualmente tutti i canali dei paesi selezionati.
> - Desiderato: un campo filtro testuale in alto nella Guida TV filtra in tempo reale per nome canale o titolo programma in onda/successivo.
> **Vincoli & Azioni finali:** Mantieni invariato il doppio orario origine/locale. Compila, aggiorna Samsung + TV via ADB (senza toccare il volume), verifica `/healthz` e fai commit/tag su Git.
