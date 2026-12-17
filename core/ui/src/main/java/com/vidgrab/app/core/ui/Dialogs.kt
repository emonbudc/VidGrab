package com.vidgrab.app.core.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirm: String = "OK",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = { onConfirm(); onDismiss() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun TextInputDialog(
    title: String,
    initial: String = "",
    label: String = "",
    confirm: String = "OK",
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    /** Returns an error message for the trimmed value, or null when it is valid (UX-010). */
    validator: ((String) -> String?)? = null,
    /** Helper text shown under the field while there is no error. */
    supportingText: String? = null,
) {
    var text by remember { mutableStateOf(initial) }
    // Only flag the value once the user has changed it, so the dialog never opens already in error.
    var touched by remember { mutableStateOf(false) }
    val error = validator?.invoke(text.trim()) ?: if (text.isBlank()) "This can't be empty" else null
    val showError = touched && error != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                text,
                { text = it; touched = true },
                label = { Text(label) },
                singleLine = true,
                isError = showError,
                supportingText = {
                    when {
                        showError -> Text(error!!)
                        supportingText != null -> Text(supportingText)
                    }
                },
            )
        },
        confirmButton = {
            TextButton(enabled = error == null, onClick = { onConfirm(text.trim()); onDismiss() }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
