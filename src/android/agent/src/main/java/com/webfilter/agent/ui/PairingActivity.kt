package com.webfilter.agent.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.webfilter.agent.R
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.sync.SyncHost
import com.webfilter.hubclient.PairingResult
import com.webfilter.hubclient.PairingTarget
import java.util.concurrent.Executors

/** Pairing with the parents' computer: scan the QR it shows (ZXing, no Play Services) or type its address and code. */
class PairingActivity : ComponentActivity() {
    private var working by mutableStateOf(false)
    private var messageRes by mutableStateOf<Int?>(null)
    private var done by mutableStateOf(false)
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val allowed = dpm(this).isDeviceOwnerApp(packageName)
        setContent {
            HebrewRtl {
                val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
                    // A cancelled scan has no contents: nothing to do.
                    result.contents?.let { handle(PairInput.fromQr(it)) }
                }
                PairingScreen(
                    allowed = allowed, working = working, done = done, messageRes = messageRes,
                    onScan = {
                        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setOrientationLocked(false).setPrompt(""))
                    },
                    onManual = { address, code -> handle(PairInput.fromManual(address, code)) },
                    onBack = { finish() },
                )
            }
        }
    }

    private fun handle(parsed: PairInput.Parsed) {
        when (parsed) {
            is PairInput.Parsed.Bad -> messageRes = parsed.messageRes
            is PairInput.Parsed.Ok -> pair(parsed.target)
        }
    }

    private fun pair(target: PairingTarget) {
        if (working) return
        working = true
        messageRes = R.string.pair_working
        worker.execute {
            val result = try { SyncHost.get(this).pair(target) } catch (e: Exception) { null }
            runOnUiThread {
                working = false
                when (result) {
                    is PairingResult.Paired -> { done = true; messageRes = R.string.pair_done }
                    is PairingResult.Failed -> messageRes = PairInput.messageFor(result.reason)
                    null -> messageRes = R.string.pair_failed_other
                }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun PairingScreen(
    allowed: Boolean, working: Boolean, done: Boolean, messageRes: Int?,
    onScan: () -> Unit, onManual: (String, String) -> Unit, onBack: () -> Unit,
) {
    var address by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.pair_title), style = MaterialTheme.typography.headlineMedium)
        if (!allowed) {
            Text(stringResource(R.string.pair_not_device_owner))
        } else {
            Text(stringResource(R.string.pair_intro))
            Button(onClick = onScan, enabled = !working && !done) { Text(stringResource(R.string.pair_scan)) }
            OutlinedTextField(
                value = address, onValueChange = { address = it }, singleLine = true, enabled = !working && !done,
                label = { Text(stringResource(R.string.pair_address_label)) }, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = code, onValueChange = { code = it }, singleLine = true, enabled = !working && !done,
                label = { Text(stringResource(R.string.pair_code_label)) }, modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = { onManual(address, code) }, enabled = !working && !done) { Text(stringResource(R.string.pair_connect)) }
        }
        messageRes?.let { Text(stringResource(it)) }
        OutlinedButton(onClick = onBack) { Text(stringResource(R.string.back)) }
    }
}
