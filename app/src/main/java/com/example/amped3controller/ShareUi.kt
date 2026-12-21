package com.example.amped3controller

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A profile as a link: sent as text, or shown as a QR code another phone's camera opens in Surveyor. */
@Composable internal fun ShareDialog(c: AmpedMidiController, p: CustomProfile, actions: UiActions, onClose: () -> Unit) {
    val link = remember(p.id) { c.shareLink(p) }
    AlertDialog(onDismissRequest = onClose, title = { Text(p.name) },
        text = {
            Column {
                ShareCode(link)
                Text(T("Inquadra il codice con la fotocamera di un altro telefono che ha Surveyor, oppure manda il link. Contiene solo i 65 coefficienti e la provenienza, non il file WAV.",
                    "Point another phone's camera with Surveyor at the code, or send the link. It carries only the 65 coefficients and where they came from, not the WAV."),
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                Text(T("${link.length} caratteri", "${link.length} characters"), color = Muted, fontSize = 11.sp)
            }
        },
        confirmButton = { TextButton(onClick = { actions.share(link, "Surveyor · ${p.name}") }) { Text(T("Invia link", "Send link")) } },
        dismissButton = { TextButton(onClick = onClose) { Text(T("Chiudi", "Close")) } })
}

/** The link as a QR code, dark modules on white with the four-module quiet zone scanners expect. */
@Composable internal fun ShareCode(text: String) {
    val matrix = remember(text) { runCatching { QrCode.encode(text, QrCode.Ecc.M) }.getOrNull() } ?: return
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f).background(Color.White)) {
        val modules = matrix.size + 8
        val cell = size.minDimension / modules
        for (y in matrix.indices) for (x in matrix.indices) if (matrix[y][x])
            drawRect(Color.Black, Offset((x + 4) * cell, (y + 4) * cell), Size(cell + 0.5f, cell + 0.5f))
    }
}
