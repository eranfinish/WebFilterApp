package com.webfilter.agent.share

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.webfilter.agent.R
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.bridge.ParentBridgeClient
import com.webfilter.agent.child.ChildRuntime
import com.webfilter.agent.ui.HebrewRtl
import java.time.Instant
import java.util.concurrent.Executors

/**
 * The target of Chrome's Share menu (`ACTION_SEND`, text/plain): the child shares a page, and the request goes to the parents
 * through user 0's hub session. The child's user is not named by this screen or by the text: user 0 reads it from the Binder.
 * A share from any other app in the child's user is treated the same way (see the open questions in the A4 report).
 */
class ShareActivity : ComponentActivity() {
    private var outcome by mutableStateOf<ShareOutcome?>(null)
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            HebrewRtl {
                AlertDialog(
                    onDismissRequest = { finish() },
                    title = { Text(stringResource(R.string.share_title), style = MaterialTheme.typography.titleLarge) },
                    text = { Text(stringResource(outcome?.let { ShareTexts.of(it) } ?: R.string.share_sending)) },
                    confirmButton = { TextButton(onClick = { finish() }) { Text(stringResource(R.string.share_close)) } },
                )
            }
        }
        if (savedInstanceState == null) send(intent)
    }

    /**
     * A second share while this screen is still open is delivered here (`singleTask` in the manifest; without it Android only
     * brings the open task to the front and drops the new intent): it is a new request, so it
     * is sent and its own outcome shown. Without this the new share was dropped and the previous outcome stayed on screen.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        send(intent)
    }

    /** Which share the screen shows; a result of an earlier share that arrives late is not shown over a newer one. */
    private var generation = 0

    private fun send(intent: Intent) {
        val gen = ++generation
        outcome = null
        if (dpm(this).isDeviceOwnerApp(packageName)) return show(gen, ShareOutcome.NotChild)
        val url = if (intent.action == Intent.ACTION_SEND) SharedUrl.extract(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)) else null
        if (url == null) return show(gen, ShareOutcome.NoAddress)
        // The call can take seconds (the hub is asked, with a short timeout, before the request is queued).
        worker.execute {
            val result = try { ParentBridgeClient(this).createRequest(url) } catch (_: Exception) { ShareOutcome.Failed }
            // A request on its way to the parents: the page is remembered so that its approval can be announced (Chrome does
            // not reload its block page by itself). A page the policy already opens is not waited for.
            if (result == ShareOutcome.Sent || result == ShareOutcome.Merged || result == ShareOutcome.Queued) try {
                val open = ChildRuntime.enforcer(this).engine?.explainUrl(url, Instant.now())?.isAllowed == true
                if (!open) ApprovalNotifier.remember(this, url)
            } catch (_: Exception) { }
            runOnUiThread { show(gen, result) }
        }
    }

    private fun show(gen: Int, result: ShareOutcome) {
        if (gen == generation) outcome = result
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}

/** String resource of what the child is told, by outcome (Hebrew, from the extension's wording). */
object ShareTexts {
    fun of(o: ShareOutcome): Int = when (o) {
        ShareOutcome.Sent -> R.string.share_sent
        ShareOutcome.Merged -> R.string.share_merged
        ShareOutcome.RateLimited -> R.string.share_rate_limited
        ShareOutcome.Cooldown -> R.string.share_cooldown
        ShareOutcome.Queued -> R.string.share_queued
        ShareOutcome.NoAddress -> R.string.share_no_address
        ShareOutcome.NotPaired -> R.string.share_not_paired
        ShareOutcome.NotLinked -> R.string.share_not_linked
        ShareOutcome.NotChild -> R.string.share_not_child
        ShareOutcome.Failed -> R.string.share_failed
    }
}
