package it.casatv.server.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import it.casatv.server.core.ActivityLog
import it.casatv.server.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Date

@Composable
internal fun ActivityTerminal() {
    var errors by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var before by remember { mutableLongStateOf(0L) }
    var rows by remember { mutableStateOf(emptyList<ActivityLog.Event>()) }
    var failed by remember { mutableStateOf(false) }
    val clock = remember { SimpleDateFormat("dd/MM HH:mm:ss", Locale.ITALY) }
    val list = rememberLazyListState()
    LaunchedEffect(errors, query, before, paused) {
        if (paused && before == 0L) return@LaunchedEffect
        if (query.isNotBlank()) delay(300)
        do {
            val result = withContext(Dispatchers.IO) { runCatching { ActivityLog.page(before,errors,query) } }
            failed = result.isFailure || ActivityLog.storageError
            result.getOrNull()?.let {
                if (rows != it) {
                    rows = it
                    if (rows.isNotEmpty()) list.scrollToItem(0)
                }
            }
            delay(1000)
        } while (!paused && before == 0L)
    }
    Panel {
        SectionTitle("Terminale del server")
        Text(when {
            failed -> "Registro non disponibile"
            before > 0 -> "Cronologia · ultimi 7 giorni"
            paused -> "Vista in pausa · registrazione attiva"
            else -> "● In diretta · ultimi 7 giorni"
        }, color = if (failed) Color(0xFFFF9186) else CasaGreen, fontSize = 12.sp)
        Row(Modifier.padding(vertical = 8.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(if (before > 0 || paused) "In diretta" else "Pausa", paused || before > 0, {
                paused = !paused && before == 0L
                before = 0
            })
            Chip("Solo errori", errors, { errors = !errors; before = 0; paused = false })
            if (rows.size == 100) Chip("Precedenti",false,{ before = rows.last().id; paused = true })
        }
        CasaTextField(query,{ query = it.take(80); before = 0; paused = false },"Cerca operazione o codice")
        LazyColumn(Modifier.padding(top = 8.dp).fillMaxWidth().height(290.dp)
            .background(Color(0xFF09131C)), state = list, contentPadding = PaddingValues(10.dp)) {
            if (rows.isEmpty()) item { Text("Nessun evento",color = CasaMuted) }
            items(rows,key = { it.id }) { e ->
                val tint = when(e.level) {
                    "ERROR" -> Color(0xFFFF9186)
                    "WARN" -> Color(0xFFFFCD76)
                    "OK" -> CasaGreen
                    else -> Color(0xFF94CFFF)
                }
                Text("${clock.format(Date(e.time))}  ${e.level}  ${e.area}",color = tint,
                    fontFamily = FontFamily.Monospace,fontSize = 11.sp)
                Text(e.text,color = CasaText,fontFamily = FontFamily.Monospace,fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 9.dp))
            }
        }
    }
}
