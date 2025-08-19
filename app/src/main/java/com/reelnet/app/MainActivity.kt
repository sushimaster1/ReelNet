package com.reelnet.app

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.reelnet.app.net.TrafficVpnService
import com.reelnet.app.util.UiBus
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            // If permission is granted, start the service
            if (result.resultCode == RESULT_OK) {
                startService(Intent(this, TrafficVpnService::class.java))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    ReelNetScreen(
                        onStart = {
                            // Request VPN permission if needed; null means it's already granted
                            val intent = VpnService.prepare(this)
                            if (intent != null) {
                                vpnPermissionLauncher.launch(intent)
                            } else {
                                startService(Intent(this, TrafficVpnService::class.java))
                            }
                        },
                        onStop = {
                            stopService(Intent(this, TrafficVpnService::class.java))
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ReelNetScreen(
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val scope = rememberCoroutineScope()

    var prob by remember { mutableStateOf(0f) }
    var label by remember { mutableStateOf("-") }
    var running by remember { mutableStateOf(false) }
    var stressed by remember { mutableStateOf(false) }
    // inside ReelNetScreen()
    var userVideoLabel by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        scope.launch {
            UiBus.stream.collectLatest { s ->
                prob = s.probability
                label = s.label
                running = s.running
                stressed = s.stressed
                userVideoLabel = s.videoGroundTruth
            }
        }
    }

// ... in the Column, add below the Start/Stop buttons:
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Button(onClick = { UiBus.toggleVideoGroundTruth() }) {
            Text(if (userVideoLabel) "Label: VIDEO (tap to switch)" else "Label: NON-VIDEO (tap to switch)")
        }
    }


    // Collect UI state from the service via UiBus
    LaunchedEffect(Unit) {
        scope.launch {
            UiBus.stream.collectLatest { s ->
                prob = s.probability
                label = s.label
                running = s.running
                stressed = s.stressed
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "ReelNet — Real-time Reel/Video Detector",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold
        )

        Text("Status: ${if (running) "Running" else "Stopped"}")
        Text("Stress: ${if (stressed) "ON" else "OFF"}")

        Text(
            "p(video) = ${"%.3f".format(prob)} | Label = $label",
            fontWeight = FontWeight.Bold
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onStart, enabled = !running) { Text("Start Capture") }
            Button(onClick = onStop, enabled = running) { Text("Stop") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { UiBus.toggleStress() }) { Text("Toggle Stress") }
            Button(onClick = { UiBus.reset() }) { Text("Reset") }
        }

        Divider()

    }
}
