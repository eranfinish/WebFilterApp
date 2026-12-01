package com.webfilter.agent.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.webfilter.agent.admin.TAG
import java.util.concurrent.Executors
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.webfilter.agent.R
import com.webfilter.agent.admin.AgentPrefs
import com.webfilter.agent.admin.ChildUserManager
import com.webfilter.agent.admin.CreateResult
import com.webfilter.agent.admin.PolicyApplier
import com.webfilter.agent.admin.AgentRuntime
import com.webfilter.agent.admin.UserDirectory
import com.webfilter.agent.sync.SyncHost
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.model.AccountModel
import com.webfilter.agent.model.InMemoryAccountReporter
import com.webfilter.agent.policy.ChildName

class MainActivity : ComponentActivity() {
    private var state by mutableStateOf(ParentUiState(Screen.NOT_DEVICE_OWNER))
    private val worker = Executors.newSingleThreadExecutor()
    private val reporter = InMemoryAccountReporter()
    private val handler = Handler(Looper.getMainLooper())
    private val hubPoll = object : Runnable {
        override fun run() {
            if (state.screen == Screen.PARENT) state = state.copy(hub = SyncHost.get(this@MainActivity).status())
            handler.postDelayed(this, 3_000)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        handler.post(hubPoll)
    }

    override fun onPause() {
        handler.removeCallbacks(hubPoll)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AgentApp(
                state,
                onCreate = ::createChild,
                onStart = { id -> act(if (ChildUserManager(this).start(id)) R.string.msg_started else R.string.msg_failed) },
                onSwitch = { id -> act(if (ChildUserManager(this).switchTo(id)) R.string.msg_switched else R.string.msg_failed) },
                onRefresh = ::refresh,
                onPair = { startActivity(Intent(this, PairingActivity::class.java)) },
            )
        }
    }

    private fun act(msg: Int) {
        refresh()
        state = state.copy(messageRes = msg)
    }

    private fun createChild(name: String) {
        if (ChildName.validate(name) !is ChildName.Result.Valid) return act(R.string.msg_bad_name)
        // createAndManageUser can take seconds: keep it off the main thread.
        worker.execute {
            val r = ChildUserManager(this).create(name)
            runOnUiThread {
                when (r) {
                    is CreateResult.Created -> act(R.string.msg_created)
                    is CreateResult.Failed -> {
                        Log.w(TAG, "create failed: ${r.reason}")
                        act(R.string.msg_failed)
                    }
                }
            }
        }
    }

    private fun refresh() {
        val d = dpm(this)
        state = when {
            d.isDeviceOwnerApp(packageName) -> {
                PolicyApplier.applyForCurrentUser(this)
                AgentRuntime.start(this)
                val host = SyncHost.get(this)
                host.refreshAccounts()
                val users = UserDirectory(this).list()
                reporter.report(AccountModel.reports(users))
                ParentUiState(Screen.PARENT, users, AgentPrefs(this).lastReport(), currentUserId = 0, hub = host.status())
            }
            d.isProfileOwnerApp(packageName) -> {
                // Self-heal: if the first pass (onEnabled / boot) was lost under memory pressure, opening the app repeats it.
                PolicyApplier.applyForCurrentUser(this)
                AgentRuntime.start(this)
                ParentUiState(Screen.CHILD_MANAGED)
            }
            else -> ParentUiState(Screen.NOT_DEVICE_OWNER)
        }
    }
}
