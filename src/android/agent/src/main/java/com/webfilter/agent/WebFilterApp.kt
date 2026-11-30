package com.webfilter.agent

import android.app.Application
import android.os.Process
import android.os.UserManager
import com.webfilter.agent.child.ChildHostVeto
import com.webfilter.agent.child.ChildPolicyStore
import com.webfilter.agent.engine.AndroidIcuIdnMapper
import com.webfilter.agent.model.AccountId
import com.webfilter.agent.vpn.DebugFileVeto
import com.webfilter.agent.vpn.VetoRegistry
import java.io.File

/**
 * Runs in every process of the app, the tunnel's `:vpn` included, so the tunnel's veto is installed where the tunnel is. It does
 * nothing else and stays cheap: the veto itself is built when the tunnel starts (the factory runs then).
 */
class WebFilterApp : Application() {
    override fun onCreate() {
        super.onCreate()
        VetoRegistry.install { ctx ->
            val debugFile = File(ctx.filesDir, DebugFileVeto.FILE_NAME)
            // Debug builds only: a device test can steer the tunnel with a plain list of names (see DebugFileVeto).
            if (BuildConfig.DEBUG && debugFile.isFile) {
                DebugFileVeto(debugFile)
            } else {
                val own = AccountId.forSerial(ctx.getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle())).value
                ChildHostVeto(
                    load = { ChildPolicyStore(File(ctx.filesDir, CHILD_POLICY_FILE)).load() },
                    ownAccountId = own,
                    idn = AndroidIcuIdnMapper(),
                )
            }
        }
    }

    companion object {
        const val CHILD_POLICY_FILE = "child-policy.json"
    }
}
