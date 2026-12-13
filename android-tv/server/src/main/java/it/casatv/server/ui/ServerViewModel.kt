package it.casatv.server.ui

import it.casatv.server.core.ActivityLog

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import it.casatv.server.core.IptvChannel
import it.casatv.server.core.PlaylistEntry
import it.casatv.server.core.PlaylistError
import it.casatv.server.core.PlaylistException
import it.casatv.server.core.PlaylistManager
import it.casatv.server.core.PlaylistStatus
import it.casatv.server.core.Prefs
import it.casatv.server.core.ProfileRow
import it.casatv.server.core.PROFILE_AVATARS
import it.casatv.server.core.ServerDatabase
import it.casatv.server.core.ServerStatus
import it.casatv.server.core.ServerRuntime
import it.casatv.server.core.textOf
import it.casatv.server.service.ServerService
import it.casatv.server.update.AvailableUpdate
import it.casatv.server.update.GitHubUpdater
import it.casatv.server.update.UpdateFrequency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServerViewModel(application: Application) : AndroidViewModel(application) {
    private val context = application.applicationContext
    private val db = ServerDatabase.get(context)
    private val playlist = PlaylistManager(context)
    private val updater = GitHubUpdater(context)

    private val _language = MutableStateFlow(Prefs.language(context))
    val language: StateFlow<String?> = _language.asStateFlow()

    val status: StateFlow<ServerStatus> = ServerRuntime.status

    private val _profiles = MutableStateFlow<List<ProfileRow>>(emptyList())
    val profiles: StateFlow<List<ProfileRow>> = _profiles.asStateFlow()

    private val _clientCount = MutableStateFlow(0)
    val clientCount: StateFlow<Int> = _clientCount.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _serverName = MutableStateFlow(Prefs.serverName(context))
    val serverName: StateFlow<String> = _serverName.asStateFlow()

    private val _port = MutableStateFlow(Prefs.port(context))
    val port: StateFlow<Int> = _port.asStateFlow()

    private val _autoStart = MutableStateFlow(Prefs.autoStart(context))
    val autoStart: StateFlow<Boolean> = _autoStart.asStateFlow()

    private val _timeshiftMaxHours = MutableStateFlow(Prefs.timeshiftMaxHours(context))
    val timeshiftMaxHours: StateFlow<Int> = _timeshiftMaxHours.asStateFlow()

    private val _serverRelayEnabled = MutableStateFlow(Prefs.serverRelayEnabled(context))
    val serverRelayEnabled: StateFlow<Boolean> = _serverRelayEnabled.asStateFlow()

    private val _adminIsDefaultPin = MutableStateFlow(Prefs.isAdminPinDefault(context))
    val adminIsDefaultPin: StateFlow<Boolean> = _adminIsDefaultPin.asStateFlow()

    private val _playlistStatus = MutableStateFlow(PlaylistStatus())
    val playlistStatus: StateFlow<PlaylistStatus> = _playlistStatus.asStateFlow()

    private val _playlistsList = MutableStateFlow<List<PlaylistEntry>>(emptyList())
    val playlistsList: StateFlow<List<PlaylistEntry>> = _playlistsList.asStateFlow()

    private val _playlistBusy = MutableStateFlow(false)
    val playlistBusy: StateFlow<Boolean> = _playlistBusy.asStateFlow()

    private val _allChannels = MutableStateFlow<List<IptvChannel>>(emptyList())
    val allChannels: StateFlow<List<IptvChannel>> = _allChannels.asStateFlow()

    private val _updateFrequency = MutableStateFlow(updater.getFrequency())
    val updateFrequency: StateFlow<UpdateFrequency> = _updateFrequency.asStateFlow()

    private val _availableUpdate = MutableStateFlow<AvailableUpdate?>(null)
    val availableUpdate: StateFlow<AvailableUpdate?> = _availableUpdate.asStateFlow()

    private val _updateProgress = MutableStateFlow<Float?>(null)
    val updateProgress: StateFlow<Float?> = _updateProgress.asStateFlow()

    init {
        refresh()
        checkGitHubUpdates(force = false)
    }

    fun refresh() {
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                val profiles = db.listProfiles()
                val clients = db.listClients().size
                Snapshot(profiles, clients)
            }
            _profiles.value = snapshot.profiles
            _clientCount.value = snapshot.clients
            _playlistStatus.value = withContext(Dispatchers.IO) { playlist.status() }
            _playlistsList.value = withContext(Dispatchers.IO) { playlist.listPlaylists() }
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    fun setLanguage(code: String) {
        ActivityLog.event("Android","Lingua")
        Prefs.setLanguage(context, code)
        _language.value = code.take(2).lowercase()
        refresh()
    }

    fun importPlaylist(url: String) {
        ActivityLog.event("Android","Importazione URL")
        val clean = url.trim()
        if (clean.isBlank()) {
            _message.value = playlistStrings().t(
                "Inserisci l'indirizzo della playlist",
                "Enter the playlist address",
                "Introduce la dirección de la lista",
            )
            return
        }
        viewModelScope.launch {
            _playlistBusy.value = true
            try {
                val res = withContext(Dispatchers.IO) { playlist.addPlaylist("", clean) }
                _message.value = if (res.status == "error" || res.channelCount == 0) {
                    playlistStrings().t(
                        "${res.name}: non funziona (${res.lastError})",
                        "${res.name}: not working (${res.lastError})",
                        "${res.name}: no funciona (${res.lastError})",
                    )
                } else {
                    playlistStrings().t(
                        "Playlist importata: ${res.channelCount} canali",
                        "Playlist imported: ${res.channelCount} channels",
                        "Lista importada: ${res.channelCount} canales",
                    )
                }
            } catch (error: Exception) {
                ActivityLog.failure("Android","Importazione URL",error)
                _message.value = error.message ?: "Errore importazione"
            } finally {
                _playlistBusy.value = false
                refresh()
            }
        }
    }

    fun importPlaylistFile(uri: Uri) {
        ActivityLog.event("Android","Importazione file")
        viewModelScope.launch {
            _playlistBusy.value = true
            try {
                val res = withContext(Dispatchers.IO) { playlist.addPlaylistFromUri(uri) }
                _message.value = if (res.status == "error") {
                    playlistStrings().t(
                        "${res.name}: non funziona (${res.lastError})",
                        "${res.name}: not working (${res.lastError})",
                        "${res.name}: no funciona (${res.lastError})",
                    )
                } else {
                    playlistStrings().t(
                        "Playlist importata: ${res.channelCount} canali",
                        "Playlist imported: ${res.channelCount} channels",
                        "Lista importada: ${res.channelCount} canales",
                    )
                }
            } catch (error: Exception) {
                ActivityLog.failure("Android","Importazione file",error)
                _message.value = error.message ?: "Errore importazione"
            } finally {
                _playlistBusy.value = false
                refresh()
            }
        }
    }

    fun checkPlaylist(id: String) {
        viewModelScope.launch {
            _playlistBusy.value = true
            try {
                val updated = withContext(Dispatchers.IO) { playlist.checkPlaylist(id) }
                if (updated != null) {
                    _message.value = if (updated.status == "error") {
                        playlistStrings().t(
                            "${updated.name}: non funziona (${updated.lastError})",
                            "${updated.name}: not working (${updated.lastError})",
                            "${updated.name}: no funciona (${updated.lastError})",
                        )
                    } else {
                        playlistStrings().t(
                            "${updated.name}: attiva (${updated.channelCount} canali)",
                            "${updated.name}: working (${updated.channelCount} channels)",
                            "${updated.name}: activa (${updated.channelCount} canales)",
                        )
                    }
                }
            } finally {
                _playlistBusy.value = false
                refresh()
            }
        }
    }

    fun deletePlaylist(id: String) {
        viewModelScope.launch {
            _playlistBusy.value = true
            try {
                withContext(Dispatchers.IO) { playlist.deletePlaylist(id) }
                _message.value = playlistStrings().t("Playlist eliminata", "Playlist deleted", "Lista eliminada")
            } finally {
                _playlistBusy.value = false
                refresh()
            }
        }
    }

    fun refreshPlaylist() {
        ActivityLog.event("Android","Aggiornamento playlist")
        viewModelScope.launch {
            _playlistBusy.value = true
            try {
                val res = withContext(Dispatchers.IO) { playlist.refresh() }
                val count = res?.count ?: 0
                _message.value = playlistStrings().t(
                    "Aggiornato: $count canali",
                    "Refreshed: $count channels",
                    "Actualizado: $count canales",
                )
            } catch (error: Exception) {
                ActivityLog.failure("Android","Aggiornamento playlist",error)
                _message.value = error.message ?: "Errore aggiornamento"
            } finally {
                _playlistBusy.value = false
                refresh()
            }
        }
    }

    fun clearPlaylist() {
        viewModelScope.launch {
            _playlistBusy.value = true
            try {
                withContext(Dispatchers.IO) { playlist.clear() }
                _message.value = playlistStrings().t("Playlist rimossa", "Playlist cleared", "Lista eliminada")
            } finally {
                _playlistBusy.value = false
                refresh()
            }
        }
    }

    private fun playlistStrings() = textOf(_language.value ?: Prefs.activeLanguage(context))

    fun createProfile(name: String, avatar: String, language: String, country: String) {
        val clean = name.trim()
        if (clean.isBlank()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                db.createProfile(name = clean, avatar = avatar, language = language, country = country)
            }
            refresh()
        }
    }

    fun updateProfile(id: String, name: String, avatar: String, language: String, country: String) {
        val clean = name.trim()
        if (clean.isBlank()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                db.updateProfile(id = id, name = clean, avatar = avatar, language = language, country = country)
            }
            refresh()
        }
    }

    fun deleteProfile(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { db.deleteProfile(id) }
            refresh()
        }
    }

    fun saveSettings(serverName: String, port: Int, autoStart: Boolean) {
        ActivityLog.event("Android","Modifica configurazione")
        val cleanName = serverName.trim().ifBlank { "CasaTV" }
        val validPort = port.coerceIn(1024, 65535)
        Prefs.setServerName(context, cleanName)
        Prefs.setPort(context, validPort)
        Prefs.setAutoStart(context, autoStart)
        _serverName.value = cleanName
        _port.value = validPort
        _autoStart.value = autoStart
        _message.value = "Impostazioni salvate"
    }

    fun setTimeshiftMaxHours(hours: Int) {
        ActivityLog.event("Android","Durata timeshift")
        val valid = hours.coerceIn(1, 12)
        Prefs.setTimeshiftMaxHours(context, valid)
        _timeshiftMaxHours.value = valid
    }

    fun setServerRelayEnabled(enabled: Boolean) {
        ActivityLog.event("Android","Relay server")
        Prefs.setServerRelayEnabled(context, enabled)
        _serverRelayEnabled.value = enabled
    }

    fun changeAdminPin(oldPin: String, newPin: String): Boolean {
        val cleanOld = oldPin.trim()
        val cleanNew = newPin.trim()
        if (cleanOld != Prefs.adminPin(context)) {
            _message.value = "La password attuale non è corretta"
            return false
        }
        if (cleanNew.length !in 4..32) {
            _message.value = "La nuova password deve avere tra 4 e 32 caratteri"
            return false
        }
        if (cleanNew == Prefs.DEFAULT_ADMIN_PIN) {
            _message.value = "Scegli una password diversa da 0000"
            return false
        }
        Prefs.setAdminPin(context, cleanNew)
        _adminIsDefaultPin.value = false
        _message.value = "Password amministratore aggiornata"
        return true
    }

    fun startServer() {
        ServerService.start(context)
    }

    fun restartServer() {
        ServerService.restart(context)
    }

    fun stopServer() {
        ServerService.stop(context)
    }

    fun loadAllChannels() {
        viewModelScope.launch(Dispatchers.IO) {
            _allChannels.value = db.queryChannels(limit = 500).first
        }
    }

    fun setUpdateFrequency(freq: UpdateFrequency) {
        ActivityLog.event("Android","Frequenza aggiornamenti")
        updater.setFrequency(freq)
        _updateFrequency.value = freq
    }

    fun checkGitHubUpdates(force: Boolean) {
        viewModelScope.launch {
            updater.checkForUpdate(force = force)
                .onSuccess { update ->
                    _availableUpdate.value = update
                    if (force && update == null) {
                        _message.value = "Server aggiornato all'ultima versione"
                    }
                }
                .onFailure { err ->
                    if (force) {
                        _message.value = "Errore controllo aggiornamenti: ${err.message}"
                    }
                }
        }
    }

    fun installGitHubUpdate() {
        val update = _availableUpdate.value ?: return
        if (_updateProgress.value != null) return
        viewModelScope.launch {
            _updateProgress.value = 0f
            updater.downloadAndInstall(update.downloadUrl) { p ->
                _updateProgress.value = p
            }.onFailure { err ->
                _message.value = "Errore download aggiornamento: ${err.message}"
            }
            _updateProgress.value = null
        }
    }

    fun dismissUpdate() {
        _availableUpdate.value = null
    }

    private data class Snapshot(
        val profiles: List<ProfileRow>,
        val clients: Int,
    )
}
