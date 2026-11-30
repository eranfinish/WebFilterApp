package com.webfilter.agent.chrome

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.webfilter.agent.admin.TAG
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.child.ChromeSink

/** Sets Chrome's managed configuration for the current (child) user. The profile owner of the user is the only one allowed. */
class ChromeApplier(private val context: Context) : ChromeSink {
    override fun apply(policies: Map<String, Any>) {
        try {
            dpm(context).setApplicationRestrictions(adminComponent(context), CHROME, toBundle(policies))
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(LAST_KEYS, policies.keys.sorted().joinToString(",")).putLong(LAST_AT, System.currentTimeMillis()).apply()
            Log.i(TAG, "chrome policy applied: ${policies.keys.sorted()}")
        } catch (e: SecurityException) {
            // Not the profile owner of this user: nothing to enforce with. Reported by the policy report; never crash the service.
            Log.w(TAG, "chrome policy refused: $e")
        }
    }

    companion object {
        const val CHROME = "com.android.chrome"
        const val PREFS = "chrome-policy"
        const val LAST_KEYS = "lastKeys"
        const val LAST_AT = "lastAt"

        /** Lists go in as `String[]` (spike A0-3). The map must already be [ChromePolicies.normalize]d. */
        fun toBundle(policies: Map<String, Any>): Bundle = Bundle().also { b ->
            for ((name, v) in policies) when (v) {
                is Boolean -> b.putBoolean(name, v)
                is Int -> b.putInt(name, v)
                is String -> b.putString(name, v)
                is Array<*> -> b.putStringArray(name, Array(v.size) { v[it] as String })
                else -> throw IllegalArgumentException("$name: unsupported value")
            }
        }
    }
}
