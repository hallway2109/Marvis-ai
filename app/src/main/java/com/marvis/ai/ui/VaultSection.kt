package com.marvis.ai.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.marvis.ai.MarvisApp

/** Settings: the saved service names (never the passwords), add and delete. Passwords are only typed on the secure screen. */
@Composable
fun VaultSection() {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as MarvisApp
    val vault = app.vault
    val labels by vault.labels.collectAsStateWithLifecycle()
    val hasSecret by app.security.hasSecret.collectAsStateWithLifecycle()
    val offerSave by app.settings.offerSaveLogin.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<String?>(null) }

    Section("Password vault") {
        if (!vault.available) {
            Text("Secure storage isn't available on this phone, so the vault is switched off.", color = Color(0xFFFFB74D), fontSize = 13.sp)
            return@Section
        }
        Text("Logins are encrypted with a key in the Android Keystore and never leave this phone. Say \"save password as Facebook password\" on a login page, then \"enter email and password of Facebook\" to fill it. Marvis ALWAYS asks for your secret voice code first, and only types into the app or website the login was saved from.",
            fontSize = 11.sp, color = MarvisTextDim)
        if (!hasSecret) {
            Text("Set your secret voice code under Security first: without it Marvis refuses to fill or delete logins.",
                fontSize = 12.sp, color = Color(0xFFFFB74D))
        }
        SwitchRow("Offer to save a login when I tap Log in", offerSave) { app.settings.setOfferSaveLogin(it) }
        if (labels.isEmpty()) Text("No saved logins yet.", fontSize = 12.sp, color = MarvisTextDim)
        labels.forEach { l ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(l, modifier = Modifier.padding(vertical = 4.dp))
                IconButton(onClick = { deleting = l }) { Icon(Icons.Rounded.Delete, "Delete $l", tint = MarvisTextDim) }
            }
        }
        Button(onClick = {
            ctx.startActivity(Intent(ctx, VaultEntryActivity::class.java))
        }) { Text("Add a login") }
    }

    deleting?.let { l ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete $l?") },
            text = { Text("The saved email and password for $l will be erased from this phone.") },
            confirmButton = { TextButton(onClick = { vault.delete(l); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}
