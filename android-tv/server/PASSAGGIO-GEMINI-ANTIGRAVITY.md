# CasaTV · Passaggio a Gemini Antigravity

12 dicembre 2026 · Guayaquil, UTC−5 · Progetto locale `/Users/guaira/Documents/Default Project/CasaTV`

## Messaggio da incollare in Antigravity

> Riprendi CasaTV dalla tua conversazione `03249eb0-051d-441f-b036-622f45fd9788`. Leggi prima `android-tv/server/PASSAGGIO-GEMINI-ANTIGRAVITY.md` e, se serve, la trascrizione nella stessa cartella. La release 26.12.021 è già installata sul Samsung. Il codice aggiornato è nel working tree, incluso materiale non tracciato. Preservalo. Verifica lo stato effettivo in sola lettura. Il mio obiettivo è mantenere la visione TV attiva mentre il Mac lavora su una copia completa e coerente del database, sospendendo soltanto le modifiche al catalogo. Sviluppa e prova prima il trasferimento e il ripristino su dati di test. Conserva playlist, collegamenti, credenziali alternative, profili, preferiti, cronologia e progressi, comprese le modifiche intervenute dopo la copia. Misura tempi e spazio prima di proporre la sostituzione finale. Non cancellare il database originale per fare spazio. Concorda con me la finestra di fermo prima di interrompere la visione o sostituire il database.

## Punto di ripresa

**Il database di produzione è ancora sul telefono.** Nessun backup completo, trasferimento, VACUUM manuale o ripristino sul Mac è stato eseguito. La modalità di manutenzione parziale e la sincronizzazione delle modifiche sono ancora da realizzare. Il Samsung stava recuperando playlist interrotte. Non dare per conclusa la deduplicazione.

| Verifica del 12 dicembre, ore 19:37:45 | Risultato |
|---|---|
| Dispositivo | Samsung SM-N986B, USB e ADB wireless collegati |
| Server | [CasaTV](http://192.168.10.8:8787) · 26.12.021, codice 2612021 · pacchetto `it.casatv.server` |
| Database | `casatv-server.db` · 143,72 GiB riportati · SQLite auto_vacuum FULL (1) · freelist 0 |
| Disco telefono | 42,06 GiB liberi · WAL 316,17 MiB, variabile |
| Playlist | 945 totali, 942 abilitate. 928 OK, 9 in importazione, 6 in errore e 2 con avviso |
| Profili | 6 profili, 49 preferiti. Conteggi letti per profilo 25, 19, 0, 1, 4, 0 |
| Credenziali | 896 account Xtream su 254 host. Erano 918 prima della manutenzione della 26.12.019. La differenza non è stata recuperata |
| Ultimo evento osservato | 19:37:37 · recupero locale `#ac1eb4fedc` · 507.500 canali in preparazione. Il conteggio è provvisorio |
| Ottimizzazione | `directImport=true`, `catalogBusy=false`, deduplicazione `idle`, indice mirror 0 byte |
| Mac | Apple M5 Pro, 18 CPU, 24 GiB RAM, circa 500 GiB SSD liberi |

L’IP precedente `192.168.10.15` è cambiato via DHCP. Il vecchio [rapporto delle 15:29](build/stato-casatv.json) documenta la 26.12.019 e può essere eliminato da Gradle. Il valore `streams=148626845` di healthz deriva anche dalla somma dei conteggi delle playlist e da cache. Non convertirlo in un conteggio di righe uniche o in una previsione del risparmio.

## Controlli iniziali

Dalla radice del progetto, con il cavo USB collegato, si può evitare di dipendere dall’IP. La porta locale 51941 deve essere libera. Se è occupata, usare `tcp:0` e la porta restituita da ADB.

```sh
git status --short --untracked-files=all
git diff --stat
adb_bin=.toolchain/platform-tools/adb
"$adb_bin" devices -l
"$adb_bin" -d shell 'getprop ro.product.model; df -h /data; pidof it.casatv.server'
"$adb_bin" -d forward --no-rebind tcp:51941 tcp:8787
curl -fsS --max-time 10 http://127.0.0.1:51941/healthz
# Dopo le verifiche, rimuovere solo il proprio inoltro.
"$adb_bin" -d forward --remove tcp:51941
```

In Impostazioni aprire il terminale Android o, sul web, **Server & Sistema** o **Log & Errori**. Le API amministrative usano l’intestazione `X-Admin-Pin`. Acquisire il PIN in modo sicuro senza stamparlo. Non copiare URL delle playlist, password o chiavi di firma nel passaggio di consegne.

| Endpoint GET | Controllo |
|---|---|
| `/api/system/activity` | Ultimi 100 eventi. Parametri `errors=1`, `q`, `before`. Confrontare due letture a distanza di almeno 15 secondi |
| `/api/system/storage` | WAL, spazio, account, ultimo checkpoint, `directImport`, `catalogBusy`, `mirrorIndexBytes` |
| `/api/sources/status?limit=1` | Leggere `dedupe`, fase, avanzamento ed errori. Non esportare gli URL contenuti nella risposta |
| `/api/playlists/import-status`, `/api/playlists` | Coda gestita e stati delle liste. Coda vuota non esclude un import diretto |
| `/api/diagnostics/summary?hours=24`, `/api/diagnostics/logs?hours=24&severity=error` | Diagnostica storica separata dal terminale |
| `/api/clients`, `/api/profiles`, `/api/config` | Verificare riproduzioni attive e preferiti per profilo tramite `X-Profile-Id` |

## Codice già applicato al Samsung

La base Git è `a649070` (26.12.019). Al controllo c’erano 17 file tracciati modificati, oltre ai nuovi file. Nessun commit delle release 020 e 021. Un checkout del solo HEAD perderebbe il lavoro. Prima di intervenire salvare le modifiche, includendo i file non tracciati. Non pubblicare i dati privati sotto `backups/`.

- **26.12.020** · [ServerDatabase.kt](src/main/java/it/casatv/server/core/ServerDatabase.kt) ricostruisce la mappa live a lotti di 5.000 con vincitori su disco. [MirrorIndex.kt](src/main/java/it/casatv/server/core/MirrorIndex.kt) sostituisce il limite di 250.000 chiavi con un indice SQLite ausiliario persistente e un cursore. I trasferimenti dei collegamenti sono transazionali, con ricontrollo di preferiti e credenziali. La pulizia degli orfani viene rinviata se ci sono importazioni incomplete.
- [PlaylistManager.kt](src/main/java/it/casatv/server/core/PlaylistManager.kt) prepara i collegamenti dei refresh diretti in una tabella di lavoro. [PlaylistImportEngine.kt](src/main/java/it/casatv/server/core/PlaylistImportEngine.kt) cerca i file temporanei compatibili all’avvio. Ulteriori attività sono in `AutonomousSourceManager.kt`, `StreamHealthManager.kt` e `service/ServerService.kt`. Controllare tutti i percorsi di scrittura. Il blocco dei download per spazio disco non ferma ogni importazione. Le credenziali ritenute scadute vengono sospese per 24 ore.
- **26.12.021** · [ActivityLog.kt](src/main/java/it/casatv/server/core/ActivityLog.kt) scrive nel DB privato separato `server-activity.db`. Conservazione di sette giorni, avanzamenti campionati ogni cinque secondi. Interfacce in [ActivityTerminal.kt](src/main/java/it/casatv/server/ui/ActivityTerminal.kt), [app.js](src/main/assets/web/app.js) e [CasaHttpServer.kt](src/main/java/it/casatv/server/server/CasaHttpServer.kt). Verificati aggiornamento in diretta, filtri, paginazione e HTTP 401 senza autorizzazione.
- **Diagnosi** · [Rapporto tecnico](diagnosi-memoria-2026-12-12.md). La 019 aveva esaurito l’heap Java di 512 MiB durante la mappatura live. Il WAL era arrivato a circa 15 GiB ed era ridisceso prima della 020. Nella 021 restano avvisi `SRV_LOCK_WAIT`. La mappatura e deduplicazione complete non sono ancora state validate sui dati reali.

## Prossimo lavoro sul Mac

1. **Preparare la pausa selettiva.** Registrare gli import in corso e raggiungere un confine transazionale sicuro. Bloccare nuovi lavori di catalogo, aggiornamenti periodici, pulizia e mutazioni manuali. Lasciare operativi streaming e letture. Verificare che la pausa sopravviva a un riavvio e sia reversibile.
2. **Creare un’istantanea coerente e protetta.** La release non è debuggable. `run-as` è stato negato. L’export M3U esistente ricrea una lista e non costituisce un backup. Progettare un canale autenticato USB con manifest, controlli di integrità e ripresa. Studiare la [Backup API di SQLite](https://www.sqlite.org/backup.html) e le condizioni del [WAL](https://www.sqlite.org/wal.html). Verificare la fattibilità su Android senza presumere di poter creare un secondo DB da 144 GiB sul telefono. Evitare una copia a caldo del solo file principale e non eliminare manualmente WAL o SHM.
3. **Lavorare soltanto su una seconda copia sul Mac.** Conservare l’originale verificato, limitare i permessi e calcolare prima lo spazio di picco per copie, indici, WAL e temporanei. Con 500 GiB liberi il margine non è garantito. Eseguire prove su campione reale, conteggi fisici, controlli SQLite e un piano di deduplicazione verificabile prima delle cancellazioni. Non unire varianti con formati o token diversi.
4. **Preservare le modifiche intervenute.** Predisporre prima della copia un meccanismo per sincronizzare profili, preferiti, cronologia, posizioni VOD, account e altre scritture consentite. Conservare la corrispondenza tra vecchi e nuovi ID anche per `profile_library`, `watch_history`, `playlist_channels`, preferenze, indici e mappe. Verificare i riferimenti e confrontare gli insiemi dei dati, oltre ai totali.
5. **Collaudare il ritorno prima dello scambio.** Con 42 GiB liberi, un nuovo DB più grande non può affiancare l’originale. Misurare dimensione finale e margine necessario, predisporre una prova di rollback e di interruzione USB. Se manca spazio scegliere una strategia diversa e concordarla. Solo nella finestra finale fermare gli scrittori, sincronizzare le ultime modifiche e verificare `integrity_check`, `foreign_key_check`, schema, firme, riproduzione e dati utente. Nessuna finestra di fermo prolungato è stata concordata.

## Benchmark e test riproducibili

Il test USB di 128 MiB dal telefono al Mac ha richiesto 4,77 s, circa 26,8 MiB/s. La proiezione di circa 92 minuti è per un solo trasferimento non compresso in quelle condizioni, senza lettura del DB reale. La velocità inversa non è stata misurata. Due richieste di campioni Android sono andate in timeout a 50 secondi. Evitare di insistere sul catalogo attivo con query onerose.

[Benchmark locale](../../tools/catalog/benchmark.py) usa un database temporaneo e flussi simulati. Per la prova da 3 milioni di righe sono stati usati 10.286 metadati del vecchio `server/data/casatv.db` sul Mac, salvati in `backups/catalog/sample.json`. Quelle righe non provengono dal Samsung. Senza il campione lo script genera dati sintetici. Sono stati verificati 749.999 accorpamenti, 3 milioni di associazioni, due account e un preferito di prova. Scansione 8,43 s, unione 7,08 s, VACUUM 3,30 s, verifica 9,84 s. La stima precedente di 4–12 ore resta indicativa. Lo script non è un ottimizzatore di produzione.

Dalla radice di CasaTV, per rieseguire i sei test SQL, il benchmark e la sola build locale:

```sh
python3 android-tv/server/src/test/test_activity_log.py
python3 android-tv/server/src/test/test_mirror_sql.py
python3 tools/catalog/benchmark.py --rows 3000000
export JAVA_HOME="$PWD/.toolchain/jdk/Contents/Home"
.toolchain/gradle/gradle-8.9/bin/gradle -p android-tv :server:assembleRelease --offline
```

[Conversazione Codex completa, messaggi e aggiornamenti](CONVERSAZIONE-CASATV-2026-12-12.md) · Sessione `01a26cb1-4548-76b2-ac31-3c1b25a4b599`.
