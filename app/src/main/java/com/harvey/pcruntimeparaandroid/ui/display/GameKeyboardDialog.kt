package com.harvey.pcruntimeparaandroid.ui.display

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import com.harvey.pcruntimeparaandroid.data.display.X11Input
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Actual Android IME input for games running inside Wine/Xvfb.
 * Text is sent only after an explicit tap. It is never logged or persisted.
 */
@Composable
internal fun GameKeyboardDialog(
    input: X11Input,
    onDismiss: () -> Unit,
) {
    var draft by remember(input) { mutableStateOf("") }
    var status by remember(input) { mutableStateOf<String?>(null) }
    var sending by remember(input) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val ime = LocalSoftwareKeyboardController.current

    LaunchedEffect(input) {
        delay(150)
        focus.requestFocus()
        ime?.show()
    }

    fun tapKey(code: Int) {
        if (sending) return
        sending = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    if (!input.ready && !input.connect()) false
                    else if (!input.focusGameWindow()) false
                    else {
                        input.key(code, true)
                        input.key(code, false)
                        input.ready
                    }
                }
                status = if (ok) "Tecla enviada." else "No hay conexión con el juego."
            } finally {
                sending = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = {
            if (!sending) {
                ime?.hide()
                onDismiss()
            }
        },
        title = { Text("Teclado para Wine") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Escribe con el teclado de Android y pulsa Enviar para introducir " +
                        "el texto en el juego. El campo de Windows debe estar seleccionado.",
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(160); status = null },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    label = { Text("Texto para el juego") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Done,
                    ),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { tapKey(0x0d) },
                        enabled = !sending,
                    ) { Text("Enter") }
                    OutlinedButton(
                        onClick = { tapKey(0x08) },
                        enabled = !sending,
                    ) { Text("Borrar") }
                    OutlinedButton(
                        onClick = { tapKey(0x09) },
                        enabled = !sending,
                    ) { Text("Tab") }
                }
                status?.let { Text(it) }
                Text(
                    "Algunos símbolos, emojis o acentos pueden no estar en el mapa " +
                        "de teclas X11 del juego; se notificará si no se enviaron.",
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = draft.isNotEmpty() && !sending,
                onClick = {
                    val value = draft
                    sending = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                input.typeText(value)
                            }
                            status = when {
                                !result.connected ->
                                    "No se pudo conectar al teclado de Wine. Inténtalo de nuevo."
                                result.unsupported > 0 ->
                                    "Enviados ${result.sent} caracteres; " +
                                        "${result.unsupported} no admitidos por X11. " +
                                        "Vuelve a escribir solo los caracteres que falten."
                                else -> "${result.sent} caracteres enviados a Wine."
                            }
                            // Evitar duplicar caracteres que ya llegaron al juego.
                            if (result.sent > 0) draft = ""
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            status = "Error al enviar texto al juego; verifica la conexión."
                        } finally {
                            sending = false
                        }
                    }
                },
            ) { Text(if (sending) "Enviando…" else "Enviar a Wine") }
        },
        dismissButton = {
            TextButton(
                enabled = !sending,
                onClick = {
                    ime?.hide()
                    onDismiss()
                },
            ) { Text("Cerrar") }
        },
    )
}
