package com.webfilter.agent.ui

import android.os.Bundle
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
import com.webfilter.agent.admin.UserDirectory
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.model.AccountModel
import com.webfilter.agent.model.InMemoryAccountReporter
import com.webfilter.agent.policy.ChildName

class MainActivity : ComponentActivity() {
    private var state by mutableStateOf(ParentUiState(Screen.NOT_DEVICE_OWNER))
    private val reporter = InMemoryAccountReporter() // replaced by the hub-backed reporter in A2

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refresh()
        setContent {
            AgentApp(
                state,
                onCreate = ::createChild,
                onStart = { id -> act(if (ChildUserManager(this).start(id)) R.string.msg_started else R.string.msg_failed) },
                onSwitch = { id -> act(if (ChildUserManager(this).switchTo(id)) R.string.msg_switched else R.string.msg_failed) },
                onRefresh = ::refresh,
            )
        }
    }

    private fun act(msg: Int, detail: String? = null) {
        refresh()
        state = state.copy(messageRes = msg, messageDetail = detail)
    }

    private fun createChild(name: String) {
        if (ChildName.validate(name) !is ChildName.Result.Valid) return act(R.string.msg_bad_name)
        when (val r = ChildUserManager(this).create(name)) {
            is CreateResult.Created -> act(R.string.msg_created)
            is CreateResult.Failed -> act(R.string.msg_failed, r.reason)
        }
    }

    private fun refresh() {
        val d = dpm(this)
        state = when {
            d.isDeviceOwnerApp(packageName) -> {
                PolicyApplier.applyForCurrentUser(this)
                val users = UserDirectory(this).list()
                reporter.report(AccountModel.reports(users))
                ParentUiState(Screen.PARENT, users, AgentPrefs(this).lastReport(), currentUserId = 0)
            }
            d.isProfileOwnerApp(packageName) -> ParentUiState(Screen.CHILD_MANAGED)
            else -> ParentUiState(Screen.NOT_DEVICE_OWNER)
        }
    }
}
