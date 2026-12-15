package it.casatv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.ui.AspectRatioFrameLayout
import it.casatv.tv.data.Channel
import it.casatv.tv.ui.LocalAppStrings
import it.casatv.tv.ui.currentTimeText
import it.casatv.tv.ui.programProgress

private val VlcGlassDark = Color(0xEB0C1217)
private val VlcGlassCard = Color(0xCC131C23)
private val VlcAccentCyan = Color(0xFF38D4F5)
private val VlcBorderSubtle = Color(0x30FFFFFF)
private val VlcTextMuted = Color(0xFF9EB0BD)

val VLC_SPEED_OPTIONS = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
val VLC_SLEEP_MINUTES = listOf(0, 15, 30, 60, 90)

enum class VlcBarAction {
    PREV_CHANNEL,
    SEEK_BACK,
    PLAY_PAUSE,
    SEEK_FWD,
    NEXT_CHANNEL,
    SPEED,
    AUDIO_SUB,
    FAVORITE,
    SETTINGS,
}

enum class VlcDrawerAction {
    SPEED,
    AUDIO,
    SUBTITLES,
    ASPECT,
    SOURCES_OR_RELATED,
    COUNTRY,
    SLEEP_TIMER,
    RECORD_LIVE,
    FAVORITE,
}

fun vlcBarActions(isVod: Boolean): List<VlcBarAction> = if (isVod) {
    listOf(
        VlcBarAction.SEEK_BACK,
        VlcBarAction.PLAY_PAUSE,
        VlcBarAction.SEEK_FWD,
        VlcBarAction.SPEED,
        VlcBarAction.AUDIO_SUB,
        VlcBarAction.FAVORITE,
        VlcBarAction.SETTINGS,
    )
} else {
    listOf(
        VlcBarAction.PREV_CHANNEL,
        VlcBarAction.PLAY_PAUSE,
        VlcBarAction.NEXT_CHANNEL,
        VlcBarAction.AUDIO_SUB,
        VlcBarAction.FAVORITE,
        VlcBarAction.SETTINGS,
    )
}

fun vlcDrawerActions(isVod: Boolean, hasSourcesOrRelated: Boolean): List<VlcDrawerAction> = buildList {
    if (isVod) add(VlcDrawerAction.SPEED)
    add(VlcDrawerAction.AUDIO)
    add(VlcDrawerAction.SUBTITLES)
    add(VlcDrawerAction.ASPECT)
    if (hasSourcesOrRelated) add(VlcDrawerAction.SOURCES_OR_RELATED)
    if (!isVod) add(VlcDrawerAction.COUNTRY)
    add(VlcDrawerAction.SLEEP_TIMER)
    if (!isVod) add(VlcDrawerAction.RECORD_LIVE)
    add(VlcDrawerAction.FAVORITE)
}

fun formatVlcDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

fun formatVlcSpeed(speed: Float): String {
    return if (speed == 1.0f) "1x" else "${speed}x".replace(".0x", "x")
}

@Composable
fun SourceHealthDot(healthColor: String, sizeDp: Int = 10) {
    val fill = when (healthColor.lowercase()) {
        "black" -> Color(0xFF0A0A0A)
        "red" -> Color(0xFFEF4444)
        "yellow" -> Color(0xFFFACC15)
        else -> Color(0xFF22C55E)
    }
    val ring = if (healthColor.equals("black", ignoreCase = true)) {
        Color(0xFF94A3B8)
    } else {
        Color(0x40FFFFFF)
    }
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(fill)
            .border(1.2.dp, ring, CircleShape),
    )
}

@Composable
fun VlcPreviewBottomBar(
    channel: Channel,
    countryCode: String,
    isVod: Boolean,
    isPlaying: Boolean,
    inTimeshift: Boolean,
    posMs: Long,
    durMs: Long,
    clockTick: Int,
    vlcSpeed: Float,
    sleepMinutesRemaining: Int,
    streamInfo: String,
    barFocused: Boolean,
    selectedIndex: Int,
) {
    val strings = LocalAppStrings.current
    val actions = vlcBarActions(isVod)
    val clampedIndex = selectedIndex.coerceIn(0, actions.lastIndex)
    val liveProgram = channel.now?.title?.takeIf { !isVod && it.isNotBlank() }
    val timeLabel = clockTick.let { currentTimeText() }

    val progressFraction = when {
        isVod || inTimeshift -> {
            val effDur = durMs.coerceAtLeast(posMs).coerceAtLeast(1000L)
            (posMs.toFloat() / effDur.toFloat()).coerceIn(0f, 1f)
        }
        channel.now != null && channel.now.stop > channel.now.start -> {
            programProgress(channel.now) ?: 1f
        }
        else -> 1f
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color(0xB8080D12), Color(0xF2080D12)),
                ),
            )
            .padding(start = 28.dp, end = 28.dp, top = 26.dp, bottom = 16.dp),
    ) {
        // Header row: flag + title + program / quality + speed + sleep + clock
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CountryFlagIcon(countryCode = countryCode, width = 24.dp, height = 16.dp)
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = channel.name,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when {
                        liveProgram != null -> liveProgram
                        isVod -> channel.categoryNames.firstOrNull() ?: channel.categories.firstOrNull()
                        else -> null
                    }
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            color = VlcTextMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (streamInfo.isNotBlank()) {
                    VlcStatusPill(text = streamInfo, accent = false)
                }
                if (isVod && vlcSpeed != 1.0f) {
                    VlcStatusPill(text = formatVlcSpeed(vlcSpeed), accent = true)
                }
                if (sleepMinutesRemaining > 0) {
                    VlcStatusPill(text = "${sleepMinutesRemaining}m", accent = true)
                }
                Text(
                    text = timeLabel,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // Seek / EPG Progress Strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0x3DFFFFFF)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progressFraction)
                        .clip(RoundedCornerShape(999.dp))
                        .background(VlcAccentCyan),
                )
            }
            if (!isVod && !inTimeshift) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFE50914)),
                    )
                    Text(
                        text = "LIVE",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            } else {
                Text(
                    text = if (durMs > 0L) {
                        "${formatVlcDuration(posMs)} / ${formatVlcDuration(durMs)}"
                    } else {
                        formatVlcDuration(posMs)
                    },
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // VLC Horizontal 5-Button D-pad Bar + Hint
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions.forEachIndexed { idx, action ->
                    val isFocused = barFocused && idx == clampedIndex
                    val label = when (action) {
                        VlcBarAction.PREV_CHANNEL -> "Ch -"
                        VlcBarAction.SEEK_BACK -> "-10s"
                        VlcBarAction.PLAY_PAUSE -> if (isPlaying) strings.t("Pausa", "Pause", "Pausa") else "Play"
                        VlcBarAction.SEEK_FWD -> "+10s"
                        VlcBarAction.NEXT_CHANNEL -> "Ch +"
                        VlcBarAction.SPEED -> formatVlcSpeed(vlcSpeed)
                        VlcBarAction.AUDIO_SUB -> "Audio/Sub"
                        VlcBarAction.FAVORITE -> if (channel.favorite) strings.t("Preferito", "Favorite", "Favorito") else strings.t("Salva", "Save", "Guardar")
                        VlcBarAction.SETTINGS -> strings.t("Menu", "Settings", "Ajustes")
                    }
                    val icon = when (action) {
                        VlcBarAction.PLAY_PAUSE -> if (isPlaying) CasaIcons.Pause else Icons.Filled.PlayArrow
                        VlcBarAction.AUDIO_SUB -> CasaIcons.Subtitles
                        VlcBarAction.FAVORITE -> Icons.Filled.Star
                        VlcBarAction.SETTINGS -> Icons.Filled.Settings
                        else -> null
                    }
                    VlcBarButton(
                        label = label,
                        icon = icon,
                        focused = isFocused,
                        active = (action == VlcBarAction.FAVORITE && channel.favorite) ||
                            (action == VlcBarAction.SPEED && vlcSpeed != 1.0f),
                    )
                }
            }

            Text(
                text = if (barFocused) {
                    strings.t("◀▶ Sposta  •  OK Conferma  •  ▲ Chiudi", "◀▶ Move  •  OK Select  •  ▲ Close")
                } else {
                    strings.t("▼ Controlli VLC  •  OK Pausa/Mostra", "▼ VLC Controls  •  OK Pause/Show")
                },
                color = VlcTextMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun VlcStatusPill(text: String, accent: Boolean) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (accent) VlcAccentCyan.copy(alpha = 0.2f) else Color(0x24FFFFFF))
            .border(
                width = 1.dp,
                color = if (accent) VlcAccentCyan.copy(alpha = 0.65f) else VlcBorderSubtle,
                shape = RoundedCornerShape(6.dp),
            )
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = if (accent) VlcAccentCyan else Color(0xFFD7E2EA),
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun VlcBarButton(
    label: String,
    icon: ImageVector?,
    focused: Boolean,
    active: Boolean,
) {
    val bg = when {
        focused -> VlcAccentCyan
        active -> VlcAccentCyan.copy(alpha = 0.16f)
        else -> VlcGlassCard
    }
    val border = when {
        focused -> VlcAccentCyan
        active -> VlcAccentCyan.copy(alpha = 0.5f)
        else -> VlcBorderSubtle
    }
    val fg = if (focused) Color(0xFF071117) else Color.White

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .padding(horizontal = 11.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (!focused && active) VlcAccentCyan else fg,
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
fun VlcPlayerSettingsDrawer(
    isVod: Boolean,
    hasSourcesOrRelated: Boolean,
    selectedIndex: Int,
    vlcSpeed: Float,
    audioTracks: List<OsdAudioTrack>,
    subtitleTracks: List<OsdSubtitleTrack>,
    subtitlesDisabled: Boolean,
    aspectMode: Int,
    sourcesCount: Int,
    activeSourceIndex: Int,
    activeSourceColor: String = "green",
    relatedCount: Int,
    countryLabel: String,
    sleepMinutesRemaining: Int,
    isRecordingLive: Boolean,
    isFavorite: Boolean,
) {
    val strings = LocalAppStrings.current
    val rows = vlcDrawerActions(isVod, hasSourcesOrRelated)
    val clampedIndex = selectedIndex.coerceIn(0, rows.lastIndex)

    val activeAudioLabel = audioTracks.firstOrNull { it.isSelected }?.label
        ?: if (audioTracks.isEmpty()) strings.t("Predefinito", "Default") else "${audioTracks.size} tracce"
    val activeSubLabel = when {
        subtitlesDisabled -> strings.t("Disattivati", "Off")
        subtitleTracks.isEmpty() -> strings.t("Nessuno", "None")
        else -> subtitleTracks.firstOrNull { it.isSelected }?.label ?: strings.t("Predefinito", "Default")
    }
    val aspectLabel = when (aspectMode) {
        AspectRatioFrameLayout.RESIZE_MODE_FILL -> strings.t("Riempi schermo", "Fill", "Rellenar")
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom"
        else -> strings.t("Adatta (Originale)", "Fit", "Ajustar")
    }

    Column(
        modifier = Modifier
            .width(305.dp)
            .padding(end = 18.dp, top = 24.dp, bottom = 24.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(VlcGlassDark)
            .border(1.dp, Color(0x3838D4F5), RoundedCornerShape(14.dp))
            .padding(vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = strings.t("Opzioni Player", "Player Options", "Opciones"),
                color = VlcAccentCyan,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "▲▼ • ◀▶ • OK",
                color = VlcTextMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        Spacer(Modifier.height(4.dp))

        rows.forEachIndexed { idx, action ->
            val focused = idx == clampedIndex
            val (title, value, accentIcon) = when (action) {
                VlcDrawerAction.SPEED -> Triple(
                    strings.t("Velocità riproduzione", "Playback speed", "Velocidad"),
                    formatVlcSpeed(vlcSpeed),
                    CasaIcons.Tune,
                )
                VlcDrawerAction.AUDIO -> Triple(
                    strings.t("Traccia audio", "Audio track", "Audio"),
                    activeAudioLabel,
                    CasaIcons.VolumeUp,
                )
                VlcDrawerAction.SUBTITLES -> Triple(
                    strings.t("Sottotitoli", "Subtitles", "Subtítulos"),
                    activeSubLabel,
                    CasaIcons.Subtitles,
                )
                VlcDrawerAction.ASPECT -> Triple(
                    strings.t("Formato video", "Aspect ratio", "Formato"),
                    aspectLabel,
                    CasaIcons.Tv,
                )
                VlcDrawerAction.SOURCES_OR_RELATED -> if (isVod) {
                    Triple(
                        strings.t("Episodi / Correlati", "Episodes / Related", "Episodios"),
                        "$relatedCount",
                        Icons.Filled.PlayArrow,
                    )
                } else {
                    Triple(
                        strings.t("Sorgente stream", "Stream source", "Fuente"),
                        "${activeSourceIndex + 1}/$sourcesCount",
                        CasaIcons.Tv,
                    )
                }
                VlcDrawerAction.COUNTRY -> Triple(
                    strings.t("Paese / Lista canali", "Country / List", "País"),
                    countryLabel,
                    CasaIcons.Public,
                )
                VlcDrawerAction.SLEEP_TIMER -> Triple(
                    strings.t("Timer spegnimento", "Sleep timer", "Temporizador"),
                    if (sleepMinutesRemaining > 0) "${sleepMinutesRemaining} min" else "Off",
                    Icons.Filled.Settings,
                )
                VlcDrawerAction.RECORD_LIVE -> Triple(
                    if (isRecordingLive) strings.t("Ferma registrazione", "Stop recording", "Detener") else strings.t("Registra canale (7g)", "Record (7d)", "Grabar (7d)"),
                    if (isRecordingLive) "REC ●" else "Off",
                    Icons.Filled.PlayArrow,
                )
                VlcDrawerAction.FAVORITE -> Triple(
                    strings.t("Preferiti", "Favorites", "Favoritos"),
                    if (isFavorite) strings.t("Salvato", "Saved", "Guardado") else strings.t("Aggiungi", "Add", "Añadir"),
                    Icons.Filled.Star,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (focused) VlcAccentCyan else Color.Transparent)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = accentIcon,
                    contentDescription = null,
                    tint = if (focused) Color(0xFF071117) else VlcTextMuted,
                    modifier = Modifier.size(17.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = if (focused) Color(0xFF071117) else Color.White,
                        fontSize = 13.sp,
                        fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (action == VlcDrawerAction.SOURCES_OR_RELATED && !isVod) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SourceHealthDot(healthColor = activeSourceColor, sizeDp = 9)
                        Text(
                            text = value,
                            color = if (focused) Color(0xFF071117) else VlcAccentCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        text = value,
                        color = if (focused) Color(0xFF071117) else VlcAccentCyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 105.dp),
                    )
                }
            }
        }
    }
}
