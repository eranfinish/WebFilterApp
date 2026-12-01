package com.webfilter.agent.bridge

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import android.util.Log
import com.webfilter.agent.admin.TAG
import com.webfilter.agent.admin.UserDirectory
import com.webfilter.agent.admin.adminComponent
import com.webfilter.agent.admin.dpm
import com.webfilter.agent.child.ChildRuntime
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.share.ShareOutcome
import com.webfilter.agent.sync.SyncHost

/**
 * Served in each child's user. Declared with `BIND_DEVICE_ADMIN`, so only the platform can bind it, and only for an affiliated
 * device owner. On top of that every transaction checks the Binder uid: the caller must be our own app in user 0.
 */
class ChildBridgeService : Service() {
    private val assembler = PolicyAssembler()

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            // Identity first, from the Binder; nothing in `data` is used for it.
            val caller = CallerInfo.current(applicationContext)
            if (!caller.isOurApp(applicationContext) || !CallerCheck.isParentUser(caller.uid, Process.myUid())) {
                Log.w(TAG, "child bridge: refused $caller")
                reply?.writeNoException()
                reply?.writeInt(BridgeStatus.REFUSED_CALLER)
                return true
            }
            data.enforceInterface(Bridge.DESCRIPTOR)
            when (code) {
                Bridge.CHILD_GET_VERSION -> {
                    reply?.writeNoException()
                    reply?.writeInt(BridgeStatus.OK)
                    reply?.writeInt(ChildRuntime.enforcer(applicationContext).storedVersion)
                }
                Bridge.CHILD_PUSH_POLICY -> {
                    val index = data.readInt()
                    val count = data.readInt()
                    val bytes = data.createByteArray() ?: ByteArray(0)
                    val sha = data.createByteArray() ?: ByteArray(0)
                    val status = synchronized(assembler) {
                        when (val r = assembler.accept(index, count, bytes, sha)) {
                            PolicyAssembler.Outcome.More -> BridgeStatus.OK
                            is PolicyAssembler.Outcome.Rejected -> r.status
                            is PolicyAssembler.Outcome.Done -> ChildRuntime.takePolicy(applicationContext, r.text)
                        }
                    }
                    reply?.writeNoException()
                    reply?.writeInt(status)
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
            return true
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "child bridge: created")
    }

    override fun onBind(intent: Intent?): IBinder = binder.also { Log.i(TAG, "child bridge: bound") }
}

/**
 * Served in user 0. Callers are the children's users. The child never says who it is: user 0 maps the Binder uid to the Android
 * user, the user to its account (`android-user:{serial}`), the account to the family member from the hub's last snapshot.
 */
class ParentBridgeService : Service() {
    private class PullSession(val accountId: String, val chunks: PolicyChunker.Chunks, val version: Int)

    @Volatile
    private var pull: PullSession? = null

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val caller = CallerInfo.current(applicationContext)
            val child = if (caller.isOurApp(applicationContext)) resolveChild(caller.uid) else null
            if (child == null) {
                Log.w(TAG, "parent bridge: refused $caller")
                reply?.writeNoException()
                reply?.writeInt(BridgeStatus.REFUSED_CALLER)
                return true
            }
            data.enforceInterface(Bridge.DESCRIPTOR)
            val host = SyncHost.get(applicationContext).also { it.ensureStarted() } // idempotent: the first pull after a process start loads the stored snapshot
            when (code) {
                Bridge.PARENT_GET_POLICY -> {
                    val index = data.readInt()
                    val session = if (index == 0) startPull(host, child.accountId.value) else pull?.takeIf { it.accountId == child.accountId.value }
                    reply?.writeNoException()
                    if (session == null || index >= session.chunks.parts.size) {
                        reply?.writeInt(if (index == 0) BridgeStatus.NO_POLICY else BridgeStatus.OUT_OF_ORDER)
                    } else {
                        reply?.writeInt(BridgeStatus.OK)
                        reply?.writeInt(session.version)
                        reply?.writeInt(session.chunks.parts.size)
                        reply?.writeByteArray(session.chunks.parts[index])
                        reply?.writeByteArray(session.chunks.sha256)
                    }
                }
                Bridge.PARENT_CREATE_REQUEST -> {
                    val url = data.readString() ?: ""
                    // Reading the caller above is done; the work may take seconds (a hub round trip), on this binder thread.
                    val outcome = host.createRequest(child.accountId.value, url)
                    reply?.writeNoException()
                    reply?.writeInt(BridgeStatus.OK)
                    reply?.writeString(outcome.name)
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
            return true
        }
    }

    private fun resolveChild(uid: Int): UserEntry? {
        // Calls in this service come from other users: read the user list with our own (user 0) identity.
        val token = Binder.clearCallingIdentity()
        try {
            return CallerCheck.childOf(uid, Process.myUid(), UserDirectory(applicationContext).list())
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun startPull(host: SyncHost, accountId: String): PullSession? {
        val policy = host.policyFor(accountId) ?: return null
        return PullSession(accountId, PolicyChunker.split(policy.toJson()), policy.version).also { pull = it }
    }

    override fun onBind(intent: Intent?): IBinder = binder
}

/** User 0 to a child: version probe and chunked push over [CrossUserConnection]. */
class AndroidChildChannel(private val context: Context) : ChildChannel {
    private fun handle(userId: Int): UserHandle? {
        val d = dpm(context)
        val directory = UserDirectory(context)
        return d.getBindDeviceAdminTargetUsers(adminComponent(context)).firstOrNull { directory.idOf(it) == userId }
    }

    override fun storedVersion(child: UserEntry): Int? {
        val target = handle(child.userId) ?: return null
        val conn = CrossUserConnection.open(context, ChildBridgeService::class.java, target) ?: return null
        return conn.use {
            it.call(Bridge.CHILD_GET_VERSION, {}) { r -> if (r.readInt() == BridgeStatus.OK) r.readInt() else null }
        }
    }

    override fun push(child: UserEntry, policyJson: String): Boolean {
        val started = System.currentTimeMillis()
        val target = handle(child.userId) ?: return false.also { Log.i(TAG, "push to child ${child.userId}: not a bind target") }
        val conn = CrossUserConnection.open(context, ChildBridgeService::class.java, target)
            ?: return false.also { Log.i(TAG, "push to child ${child.userId}: bind failed after ${System.currentTimeMillis() - started} ms") }
        Log.i(TAG, "push to child ${child.userId}: bound after ${System.currentTimeMillis() - started} ms")
        val chunks = PolicyChunker.split(policyJson)
        return conn.use {
            var status = BridgeStatus.OK
            for ((i, part) in chunks.parts.withIndex()) {
                status = it.call(Bridge.CHILD_PUSH_POLICY, { p ->
                    p.writeInt(i); p.writeInt(chunks.parts.size); p.writeByteArray(part); p.writeByteArray(chunks.sha256)
                }) { r -> r.readInt() }
                if (status < 0) break
            }
            status == BridgeStatus.COMMITTED
        }
    }
}

/** A child to user 0: pull its policy, create a site request. */
class ParentBridgeClient(private val context: Context) {
    private fun parentHandle(): UserHandle? {
        val directory = UserDirectory(context)
        return dpm(context).getBindDeviceAdminTargetUsers(adminComponent(context)).firstOrNull { directory.idOf(it) == 0 }
    }

    /** The policy JSON for this user, or null (user 0 unreachable, or it has nothing yet). */
    fun pullPolicy(): String? {
        val target = parentHandle() ?: return null
        val conn = CrossUserConnection.open(context, ParentBridgeService::class.java, target) ?: return null
        return conn.use {
            val parts = ArrayList<ByteArray>()
            var count = 1
            var sha = ByteArray(0)
            var index = 0
            while (index < count) {
                val got = it.call(Bridge.PARENT_GET_POLICY, { p -> p.writeInt(index) }) { r ->
                    if (r.readInt() != BridgeStatus.OK) null else {
                        r.readInt() // version
                        val c = r.readInt()
                        val bytes = r.createByteArray() ?: ByteArray(0)
                        Triple(c, bytes, r.createByteArray() ?: ByteArray(0))
                    }
                } ?: return@use null
                count = got.first
                parts += got.second
                sha = got.third
                index++
            }
            val assembler = PolicyAssembler()
            var text: String? = null
            for ((i, part) in parts.withIndex()) {
                val out = assembler.accept(i, parts.size, part, sha)
                if (out is PolicyAssembler.Outcome.Done) text = out.text
            }
            text
        }
    }

    fun createRequest(url: String): ShareOutcome {
        val target = parentHandle() ?: return ShareOutcome.Failed
        val conn = CrossUserConnection.open(context, ParentBridgeService::class.java, target) ?: return ShareOutcome.Failed
        return conn.use {
            it.call(Bridge.PARENT_CREATE_REQUEST, { p -> p.writeString(url) }) { r ->
                val status = r.readInt()
                if (status != BridgeStatus.OK) ShareOutcome.Failed
                else runCatching { ShareOutcome.valueOf(r.readString() ?: "") }.getOrDefault(ShareOutcome.Failed)
            }
        }
    }
}
