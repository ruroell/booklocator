package de.ruroell.booklocator

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.material3.ExperimentalMaterial3Api
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * M1-Gerüst: Ordner wählen, DB anlegen/laden, Demo-Eintrag schreiben,
 * atomar speichern (tmp -> rename, Sidecar-Hash, Konflikterkennung).
 *
 * Die Scan-Flows (M2) bauen auf DbFileStore auf.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                MainScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen() {
    val context = LocalContext.current
    val store = remember { DbFileStore(context) }
    val scope = rememberCoroutineScope()

    var status by remember { mutableStateOf("Willkommen bei BookLocator (M1).") }
    var stats by remember { mutableStateOf<String?>(null) }
    var folderSet by remember { mutableStateOf(store.hasFolder()) }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            store.adoptFolder(uri)
            folderSet = true
            status = "Ordner gewählt und Berechtigung gespeichert. Jetzt 'DB öffnen/erstellen' drücken."
        }
    }

    /** Alle DB-Operationen laufen auf Dispatchers.IO (Netzwerk/Storage). */
    fun io(block: () -> String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    block()
                } catch (e: Exception) {
                    // Voller Stacktrace ins Logcat (adb logcat -s BookLocator)
                    android.util.Log.e(
                        "BookLocator",
                        "DB-Operation fehlgeschlagen: ${e::class.java.simpleName}",
                        e
                    )
                    "FEHLER: ${e::class.java.simpleName}" +
                        (e.message?.let { ": $it" } ?: " (keine Meldung — Details: logcat -s BookLocator)")
                }
            }
            status = result
            stats = withContext(Dispatchers.IO) {
                try { store.stats() } catch (_: Exception) { null }
            }
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("BookLocator") }) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                if (folderSet) "DB-Ordner: eingerichtet"
                else "Noch kein DB-Ordner gewählt (Nutzer-Ordner via SAF).",
                style = MaterialTheme.typography.bodyMedium
            )

            Button(onClick = { folderPicker.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                Text("1. DB-Ordner wählen")
            }
            Button(
                onClick = { io { store.loadDb() } },
                enabled = folderSet,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("2. DB öffnen / erstellen")
            }
            Button(
                onClick = { io { store.addDemoEntry() } },
                enabled = folderSet,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("3. Demo-Eintrag anlegen")
            }
            Button(
                onClick = { io { store.saveDb() } },
                enabled = folderSet,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("4. Atomar speichern (tmp → rename, Sidecar)")
            }
            Button(
                onClick = { io { store.loadDb() } },
                enabled = folderSet,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("5. Neu laden (Simuliert App-Start)")
            }

            Text("Status:", style = MaterialTheme.typography.titleSmall)
            Text(status, style = MaterialTheme.typography.bodyMedium)
            stats?.let {
                Text("DB: $it", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
