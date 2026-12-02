package com.webfilter.agent.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Binder protocol between the same app in two users (ANDROID-PLAN section 2). Transactions are synchronous. */
object Bridge {
    const val DESCRIPTOR = "com.webfilter.agent.bridge"

    // Served by the child's user (ChildBridgeService), called by user 0.
    const val CHILD_GET_VERSION = IBinder.FIRST_CALL_TRANSACTION
    const val CHILD_PUSH_POLICY = IBinder.FIRST_CALL_TRANSACTION + 1

    // Served by user 0 (ParentBridgeService), called by a child.
    const val PARENT_GET_POLICY = IBinder.FIRST_CALL_TRANSACTION + 10
    const val PARENT_CREATE_REQUEST = IBinder.FIRST_CALL_TRANSACTION + 11

    const val CONNECT_TIMEOUT_MS = 5_000L
}

/**
 * A short-lived binding to one of our services in another user, made through `bindDeviceAdminServiceAsUser`: it works only
 * between the device owner's user and an affiliated managed secondary user, and only for a user that is running (the target list
 * of `getBindDeviceAdminTargetUsers` holds running users only). Use on a worker thread; callbacks arrive on the main thread.
 */
class CrossUserConnection private constructor(private val context: Context, private val conn: ServiceConnection, val binder: IBinder) : AutoCloseable {
    override fun close() {
        try { context.unbindService(conn) } catch (_: IllegalArgumentException) { }
    }

    /** One synchronous call; [write] fills the request, [read] reads the reply (the first int of every reply is a [BridgeStatus]). */
    fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(Bridge.DESCRIPTOR)
            write(data)
            binder.transact(code, data, reply, 0)
            reply.readException()
            return read(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        /** Connects to [service] in [target]; null when that user is not a bind target now or the service does not answer in time. */
        fun open(context: Context, service: Class<*>, target: UserHandle): CrossUserConnection? {
            val latch = CountDownLatch(1)
            var bound: IBinder? = null
            val asked = System.currentTimeMillis()
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    android.util.Log.i(com.webfilter.agent.admin.TAG, "bridge: ${name.shortClassName} in $target connected ${System.currentTimeMillis() - asked} ms after the bind")
                    bound = service
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName) {}
                override fun onNullBinding(name: ComponentName) { latch.countDown() }
                override fun onBindingDied(name: ComponentName) { latch.countDown() }
            }
            val intent = Intent().setComponent(ComponentName(context, service))
            val ok = try {
                dpm(context).bindDeviceAdminServiceAsUser(adminComponent(context), intent, conn, Context.BIND_AUTO_CREATE, target)
            } catch (e: SecurityException) {
                false // not a bind target: not running, not affiliated, or not a managed secondary user
            }
            if (!ok) {
                try { context.unbindService(conn) } catch (_: IllegalArgumentException) { }
                return null
            }
            if (!latch.await(Bridge.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS) || bound == null) {
                try { context.unbindService(conn) } catch (_: IllegalArgumentException) { }
                return null
            }
            return CrossUserConnection(context, conn, bound!!)
        }
    }
}

/** The caller of the transaction being served, read from the Binder before anything else happens (and before any thread hop). */
class CallerInfo(val uid: Int, val packages: List<String>) {
    companion object {
        fun current(context: Context): CallerInfo {
            val uid = Binder.getCallingUid()
            // Across users the platform refuses this lookup without INTERACT_ACROSS_USERS (seen on API 31): the app id is the identity.
            val pkgs = try { context.packageManager.getPackagesForUid(uid)?.toList() ?: emptyList() } catch (e: SecurityException) { emptyList() }
            return CallerInfo(uid, pkgs)
        }
    }

    /**
     * Our own app, running under [uid]'s user. The app id of the Binder uid is the identity (our app has no shared uid, so the
     * app id belongs to our package alone). The package list is NOT required: across users it may come back empty when package
     * visibility filters it, and refusing on that would cut the bridge in both directions. It is kept for the log only.
     */
    fun isOurApp(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = CallerCheck.isSameApp(uid, Process.myUid())

    override fun toString() = "uid=$uid user=${CallerCheck.userIdOf(uid)} appId=${CallerCheck.appIdOf(uid)} packages=$packages (ours: appId ${CallerCheck.appIdOf(Process.myUid())})"
}
