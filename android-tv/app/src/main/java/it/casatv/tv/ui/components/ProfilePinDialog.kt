package it.casatv.tv.ui.components

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import it.casatv.tv.ui.LocalAppStrings
import it.casatv.tv.ui.theme.CasaBorder
import it.casatv.tv.ui.theme.CasaDim
import it.casatv.tv.ui.theme.CasaGreen
import it.casatv.tv.ui.theme.CasaIsLight
import it.casatv.tv.ui.theme.CasaMuted
import it.casatv.tv.ui.theme.CasaRed
import it.casatv.tv.ui.theme.CasaSurface
import it.casatv.tv.ui.theme.CasaSurfaceHigh
import it.casatv.tv.ui.theme.CasaText

@Composable
fun ProfilePinDialog(
    title: String,
    subtitle: String,
    errorMessage: String? = null,
    busy: Boolean = false,
    onPinComplete: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    var pin by remember(title) { mutableStateOf("") }
    val firstKeyFocus = remember { FocusRequester() }

    LaunchedEffect(errorMessage) {
        if (!errorMessage.isNullOrBlank()) {
            pin = ""
        }
    }

    LaunchedEffect(title) {
        runCatching { firstKeyFocus.requestFocus() }
    }

    fun appendDigit(d: Char) {
        if (busy || pin.length >= 4) return
        val next = pin + d
        pin = next
        if (next.length == 4) {
            onPinComplete(next)
        }
    }

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 340.dp, max = 380.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(CasaSurfaceHigh)
                .border(1.dp, CasaBorder, RoundedCornerShape(18.dp))
                .padding(horizontal = 26.dp, vertical = 22.dp)
                .onPreviewKeyEvent { keyEvent ->
                    if (keyEvent.type != KeyEventType.KeyDown || busy) return@onPreviewKeyEvent false
                    when (keyEvent.nativeKeyEvent.keyCode) {
                        AndroidKeyEvent.KEYCODE_0, AndroidKeyEvent.KEYCODE_NUMPAD_0 -> { appendDigit('0'); true }
                        AndroidKeyEvent.KEYCODE_1, AndroidKeyEvent.KEYCODE_NUMPAD_1 -> { appendDigit('1'); true }
                        AndroidKeyEvent.KEYCODE_2, AndroidKeyEvent.KEYCODE_NUMPAD_2 -> { appendDigit('2'); true }
                        AndroidKeyEvent.KEYCODE_3, AndroidKeyEvent.KEYCODE_NUMPAD_3 -> { appendDigit('3'); true }
                        AndroidKeyEvent.KEYCODE_4, AndroidKeyEvent.KEYCODE_NUMPAD_4 -> { appendDigit('4'); true }
                        AndroidKeyEvent.KEYCODE_5, AndroidKeyEvent.KEYCODE_NUMPAD_5 -> { appendDigit('5'); true }
                        AndroidKeyEvent.KEYCODE_6, AndroidKeyEvent.KEYCODE_NUMPAD_6 -> { appendDigit('6'); true }
                        AndroidKeyEvent.KEYCODE_7, AndroidKeyEvent.KEYCODE_NUMPAD_7 -> { appendDigit('7'); true }
                        AndroidKeyEvent.KEYCODE_8, AndroidKeyEvent.KEYCODE_NUMPAD_8 -> { appendDigit('8'); true }
                        AndroidKeyEvent.KEYCODE_9, AndroidKeyEvent.KEYCODE_NUMPAD_9 -> { appendDigit('9'); true }
                        AndroidKeyEvent.KEYCODE_DEL -> {
                            if (pin.isNotEmpty()) pin = pin.dropLast(1)
                            true
                        }
                        else -> false
                    }
                },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Filled.Lock,
                contentDescription = null,
                tint = CasaGreen,
                modifier = Modifier.size(26.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = title,
                color = CasaText,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = subtitle,
                color = CasaMuted,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (i in 0 until 4) {
                    val filled = i < pin.length
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(if (filled) CasaGreen else Color.Transparent)
                            .border(
                                width = 2.dp,
                                color = if (filled) CasaGreen else CasaDim,
                                shape = CircleShape,
                            ),
                    )
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = errorMessage,
                    color = CasaRed,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
            } else {
                Spacer(Modifier.height(16.dp))
            }

            Spacer(Modifier.height(8.dp))
            val rows = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("⌫", "0", "✕"),
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.forEachIndexed { rIdx, rowKeys ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        rowKeys.forEachIndexed { cIdx, label ->
                            PinKeypadButton(
                                label = label,
                                enabled = !busy,
                                isAction = label == "⌫" || label == "✕",
                                modifier = if (rIdx == 0 && cIdx == 0) Modifier.focusRequester(firstKeyFocus) else Modifier,
                                onClick = {
                                    when (label) {
                                        "⌫" -> if (pin.isNotEmpty()) pin = pin.dropLast(1)
                                        "✕" -> onDismiss()
                                        else -> appendDigit(label.first())
                                    }
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = strings.t(
                    "Usa il tastierino o i tasti numerici del telecomando",
                    "Use keypad or remote number keys",
                    "Usa el teclado o las teclas numéricas del mando",
                ),
                color = CasaDim,
                fontSize = 10.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun PinKeypadButton(
    label: String,
    enabled: Boolean,
    isAction: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val isLight = CasaIsLight
    val bg = when {
        focused -> if (isLight) Color(0xFF000000) else Color.White
        isAction -> CasaSurface
        else -> CasaSurfaceHigh
    }
    val textColor = when {
        focused -> if (isLight) Color.White else Color.Black
        isAction -> CasaMuted
        else -> CasaText
    }
    Box(
        modifier = modifier
            .width(82.dp)
            .height(48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) CasaGreen else CasaBorder,
                shape = RoundedCornerShape(10.dp),
            )
            .focusable(enabled = enabled, interactionSource = interaction)
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = if (isAction) 16.sp else 19.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
fun ProfilePinSetupPromptDialog(
    profileName: String,
    onSetupPin: () -> Unit,
    onSkip: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val setupFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { setupFocus.requestFocus() }
    }
    AlertDialog(
        onDismissRequest = onSkip,
        containerColor = CasaSurfaceHigh,
        titleContentColor = CasaText,
        textContentColor = CasaMuted,
        icon = {
            Icon(
                imageVector = Icons.Filled.Lock,
                contentDescription = null,
                tint = CasaGreen,
                modifier = Modifier.size(28.dp),
            )
        },
        title = {
            Text(
                text = strings.t(
                    "Proteggere il profilo con PIN?",
                    "Protect profile with PIN?",
                    "¿Proteger el perfil con PIN?",
                ),
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp,
            )
        },
        text = {
            Text(
                text = strings.t(
                    "Puoi impostare un PIN di 4 numeri per accedere a \"$profileName\". Se salti questo passaggio, potrai sempre configurarlo dalle Impostazioni.",
                    "You can set a 4-digit PIN to access \"$profileName\". If you skip this step, you can always set it up in Settings.",
                    "Puedes configurar un PIN de 4 números para acceder a \"$profileName\". Si omites este paso, podrás configurarlo en Ajustes.",
                ),
                fontSize = 13.sp,
            )
        },
        confirmButton = {
            TvButton(
                text = strings.t("Imposta PIN", "Set PIN", "Configurar PIN"),
                onClick = onSetupPin,
                primary = true,
                modifier = Modifier.focusRequester(setupFocus),
            )
        },
        dismissButton = {
            TvButton(
                text = strings.t("Salta", "Skip", "Omitir"),
                onClick = onSkip,
                primary = false,
            )
        },
    )
}
