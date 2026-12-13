# CasaTV Server 26.12.019 · Diagnosi del 12 dicembre 2026

Samsung SM-N986B, ora locale Ecuador. Ispezione in sola lettura di logcat del processo 25007, dumpsys meminfo, /proc/meminfo, df e API amministrative. Codice di riferimento a649070. Nessuna installazione o modifica al database. Gli orari delle misure API e RAM sono approssimativi perché acquisiti in sequenza.

## 1. Picco di memoria Java confermato

Alle 18:47:31.892 Android ha segnalato OutOfMemoryError con limite 536870912 byte, meno dell'1% libero dopo GC e richiesta fallita di 168 byte. Alle 18:47:31.906 lo stesso thread 25023 ha registrato il fallimento di rebuildLiveCanonicalMapSync. Alle 18:47:33.774 il GC ha liberato 477 MB lasciando 34 MB occupati. Il processo è sopravvissuto. Questi dati indicano un picco temporaneo. Senza un profilo delle allocazioni non è possibile attribuire ogni byte a una struttura specifica.

ServerDatabase.kt, rebuildLiveCanonicalMapSync, mantiene una coppia di stringhe per ogni fonte live in entries e un oggetto per gruppo in groups. Le capacità iniziali 120.000 e 65.536 non impongono limiti. I blocchi da 10.000 iniziano dopo la lettura integrale. PlaylistImportEngine richiama la funzione all'avvio e dopo lo svuotamento della coda. Il controllo su versione e massimo rowid non evita una ricostruzione forzata. MirrorIndex interviene su un'altra routine.

Alle 19:04 circa il PSS era 425,5 MiB, alle 19:06 circa 428,6 MiB. RAM disponibile del sistema superiore a 6,7 GiB. Memoria SQLite riferita da dumpsys circa 8 MiB. Il PSS include componenti native e non misura il solo heap Java.

## 2. Registro SQLite e concorrenza

Alle 18:47:41.934 checkpoint TRUNCATE durato 10027 ms, busy=1, log=3374906, checkpointed=3284781. Con pagine da 4 KiB, 90.125 frame residui corrispondono a circa 352 MiB di pagine, senza intestazioni. Il 97,33% era già trasferito. Questo dato vale per quel checkpoint. Il file fisico può rimanere grande ed essere riutilizzato.

Dalle 19:03 alle 19:06 il WAL è passato da 14.873,94 a 14.988,57 MiB, il DB riportato è rimasto a 143,72 GiB e lo spazio libero è sceso da 27,82 a 27,71 GiB. Nel rapporto delle 15:29 il WAL era 38,74 MiB. La dimensione API del DB è il massimo tra dimensione fisica e pagine logiche per dimensione pagina. Non sommare ciecamente DB e WAL per stimare i blocchi fisici occupati.

Alle 19:05:13 SQLiteConnectionPool mostrava COMMIT attivo da 101.682 ms e SELECT * FROM channels WHERE url = ? LIMIT 1 da 101.192 ms. Lo schema del progetto non crea un indice su channels.url. StreamHealthManager.runSafeCleanup cerca l'URL, poi countActiveAlternativeSourcesForUrl lo cerca ancora. Anche la revoca può eseguire questa ricerca. Nessun piano di esecuzione dal telefono. La sovrapposizione è provata, il lettore responsabile del checkpoint precedente rimane ignoto.

Il log mostra contesa tra upsertChannelBatch, upsertXtreamAccountsBatch, insertDiagnosticLogs e il salvataggio del cursore. Alle 19:00 il controllo dello spazio bloccava i download autonomi. Alle 19:06 import-status non mostrava lavori, ma 9 playlist remote risultavano importing. Possono comprendere stati residui. ServerService.startPlaylistAutoRefresh controlla una soglia di sei ore e chiama PlaylistManager.refreshAllEnabled fuori dalla coda. preparePlaylistImport rimuove i vecchi collegamenti a blocchi di 5.000 prima del reinserimento. Questo percorso scrive anche con file invariati e può esporre falsi orfani. Non è possibile attribuire percentuali del WAL alle singole attività.

## 3. Dimensione del catalogo

945 playlist totali, 942 abilitate. Le 55 remote abilitate dichiarano 26.097.346 voci, le altre 887 ne dichiarano 122.660.091. La somma di 148.757.437 coincide con totalItems. Sottraendo 121.860 film e 8.732 serie si ottiene esattamente streams, 148.626.845. refreshCatalogStatsSync usa questa stima e fastCatalogStatsSummary può leggere la cache. Sono conteggi di associazioni dichiarate, insufficienti per stimare i duplicati fisici.

M3uParser.idFor deriva l'ID dall'URL completo. Credenziali differenti possono generare righe differenti. Nella versione installata cleanupDuplicateStreamsIncremental azzera la mappa dopo 250.000 chiavi e non la conserva al riavvio. Alle 19:06 aveva scandito 63.053.158 righe nel ciclo senza eliminare duplicati. Ciò non dimostra né l'assenza né la quantità dei duplicati. FULL con freelist zero recupera pagine interamente libere ma non ricompatta lo spazio interno alle pagine.

## 4. Ordine di intervento e verifica

1. Ricostruire la mappa live in tabelle di lavoro con letture limitate per rowid, aggregazione su disco, memoria limitata e pubblicazione atomica solo a fine lavoro. Mantenere la mappa precedente in caso di errore. Verificare vincitore, conteggi, pareggi, interruzioni e spazio disponibile.
2. Coordinare aggiornamenti, deduplicazione, pulizia e ricostruzione. Saltare file invariati verificando l'impronta prima di rimuovere collegamenti. Preparare le nuove associazioni prima di sostituire quelle esistenti. Escludere la pulizia degli orfani durante il cambio.
3. Cercare tramite ID derivato con verifica esatta dell'URL per le fonti M3U compatibili. Per altri ID usare una scansione cumulativa a blocchi. Evitare un indice integrale sugli URL senza stima dello spazio.
4. Misurare durata, busy, log e checkpointed per operazione, distinguendo file allocato da dati pendenti. Verificare il riuso del WAL in una finestra senza scritture concorrenti. Nessuna rimozione manuale dei file SQLite.
5. Prima del rilascio provare su copia rappresentativa con heap limitato a 512 MiB. Verificare associazioni, preferiti, credenziali e ripresa dopo interruzione. Dimensionare anche l'indice ausiliario. L'app di produzione non consente run-as. Non sono stati eseguiti integrity_check, dbstat o conteggi fisici integrali.

Riferimenti SQLite: [WAL](https://sqlite.org/wal.html), [checkpoint](https://sqlite.org/pragma.html#pragma_wal_checkpoint), [auto_vacuum](https://sqlite.org/pragma.html#pragma_auto_vacuum).

## 5. Aggiornamento sul Samsung alle 19:17

Release 26.12.020 (2612020), certificato verificato rispetto alla 26.12.019. Installazione ADB con mantenimento dei dati, nessuna migrazione di versione dello schema, nessun VACUUM manuale. SHA-256 dell'APK installato `9dc90e4a5d6ce9b26836db6f5669563add2e47deb414d9dc031fe2fe186969e7`.

Prima della sostituzione la 26.12.019 aveva già riportato il WAL a 2,79 MiB e gli account erano scesi a 896. La causa puntuale della variazione degli account non è verificabile dai soli conteggi. La 26.12.020 usa una sospensione di 24 ore per gli account giudicati scaduti. Non è stato possibile effettuare una copia completa del DB privato.

Alle 19:17:30 API e ADB wireless rispondevano. Invariati gli ID delle 945 playlist e i conteggi dei preferiti nei sei profili (25, 19, 0, 1, 4, 0), 896 account su 254 host. Il recupero da file temporanei locali è attivo. Le nove playlist in stato importing erano già presenti prima del rilascio. Il recupero richiede un file con impronta e orario corrispondenti. La deduplicazione resta in attesa durante il recupero e costruirà l'indice dalla prima riga perché il vecchio cursore non conserva le chiavi. Il conteggio delle righe esaminate nel ciclo precedente non è trasferibile.

Le misure iniziali (PSS 189 MiB, heap Java 33 MiB, WAL 58,63 MiB) non rappresentano un test a carico completo. Verificare dopo il recupero la crescita di mirrorIndexBytes, lastWalCheckpoint, lo spazio residuo e il completamento della ricostruzione live. I quattro test SQL sono eseguibili con `python3 android-tv/server/src/test/test_mirror_sql.py`.
