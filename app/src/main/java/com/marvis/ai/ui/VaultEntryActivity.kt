package com.marvis.ai.ui

import android.content.ClipboardManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marvis.ai.MarvisApp
import com.marvis.ai.security.VaultEntry

/**
 * Secure entry screen for a vault login. Android deliberately hides password text from accessibility services, so the
 * password is typed (or pasted) HERE: never spoken, never sent to a speech service or to the AI. The window is
 * FLAG_SECURE (no screenshots, no screen recording, hidden in the app switcher).
 */
class VaultEntryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val label0 = intent.getStringExtra("label").orEmpty()
        val user0 = intent.getStringExtra("username").orEmpty()
        val pass0 = intent.getStringExtra("password").orEmpty()
        val pkg = intent.getStringExtra("pkg").orEmpty()
        val host = intent.getStringExtra("host").orEmpty()
        val app = application as MarvisApp

        setContent {
            MarvisTheme {
                VaultForm(label0, user0, pass0,
                    onPasteClipboard = {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                    },
                    onSave = { label, user, pass ->
                        val ok = app.vault.save(VaultEntry(label.trim(), user.trim(), pass, pkg, host))
                        app.brain.say(if (ok) "Saved your ${label.trim()} login." else "I couldn't save that login.")
                        finish()
                    },
                    onCancel = { finish() })
            }
        }
    }
}

@Composable
private fun VaultForm(
    label0: String, user0: String, pass0: String,
    onPasteClipboard: () -> String, onSave: (String, String, String) -> Unit, onCancel: () -> Unit,
) {
    var label by remember { mutableStateOf(label0) }
    var user by remember { mutableStateOf(user0) }
    var pass by remember { mutableStateOf(pass0) }
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("SAVE LOGIN", fontSize = 13.sp, color = MarvisAccent, letterSpacing = 3.sp)
        Text("Stored encrypted on this phone only. Marvis asks for your secret code before it ever fills it in.",
            fontSize = 12.sp, color = Color(0xFF9FB0BC))
        OutlinedTextField(label, { label = it }, singleLine = true, label = { Text("Service name (e.g. Facebook)") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(user, { user = it }, singleLine = true, label = { Text("Email or username") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(pass, { pass = it }, singleLine = true, label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { val c = onPasteClipboard(); if (c.isNotEmpty()) pass = c }) { Text("Paste password from clipboard") }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = { onSave(label, user, pass) }, enabled = label.isNotBlank() && pass.isNotEmpty()) { Text("Save") }
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}
