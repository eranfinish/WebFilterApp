package com.webfilter.agent.sync

import android.content.Context
import android.os.Build
import android.util.Log
import com.webfilter.agent.R
import com.webfilter.agent.admin.TAG
import com.webfilter.agent.admin.UserDirectory
import com.webfilter.agent.bridge.AndroidChildChannel
import com.webfilter.agent.bridge.PolicyDistributor
import com.webfilter.agent.child.ChildPolicy
import com.webfilter.agent.engine.AndroidIcuIdnMapper
import com.webfilter.agent.link.AndroidKeyStoreBackend
import com.webfilter.agent.link.FileCredentialStore
import com.webfilter.agent.link.LinkMetaStore
import com.webfilter.agent.link.SlotKeyStore
import com.webfilter.agent.link.SnapshotStore
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserKind
import com.webfilter.agent.share.DraftResult
import com.webfilter.agent.share.ShareOutcome
import com.webfilter.agent.share.SiteRequestFactory
import com.webfilter.core.engine.AgentCore
import com.webfilter.core.engine.Decider
import com.webfilter.core.urls.UrlNormalizer
import com.webfilter.hubclient.FileRequestQueueStore
import com.webfilter.hubclient.HubSession
import com.webfilter.hubclient.HubState
import com.webfilter.hubclient.PairingResult
import com.webfilter.hubclient.PairingTarget
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What the parents' screen shows of the link. */
data class SyncStatus(
    val paired: Boolean,
    val revoked: Boolean,
    val hubName: String?,
    val hubAddress: String?,
    val state: HubState?,
    val lastSnapshotAtMillis: Long?,
    val snapshotVersion: Int?,
)

/**
 * User 0's link to the parents' computer (ANDROID-PLAN section 2: sync runs only here). One per process.
 *
 * Why not a foreground service or WorkManager: WorkManager's 15-minute floor cannot carry the change stream (a parent's change
 * must arrive in seconds), and a `dataSync` foreground service is capped at 6 hours a day on Android 15 and later (the app
 * targets 36). The platform already keeps a device owner's `DeviceAdminService` bound, restarts it after a crash and keeps its
 * process in the foreground priority class, so [com.webfilter.agent.admin.AgentAdminService] starts this host and no
 * notification is needed. Boot and the app's screen start it too ([ensureStarted] is idempotent).
 */
class SyncHost private constructor(private val context: Context) {
    private val dir = File(context.filesDir, "hub").apply { mkdirs() }
    private val credentials = FileCredentialStore(File(dir, "credentials.json"))
    private val keys = SlotKeyStore(AndroidKeyStoreBackend(), File(dir, "key-slots.json"))
    private val queue = FileRequestQueueStore(File(dir, "request-queue.json"))
    private val meta = LinkMetaStore(File(dir, "link.json"))
    private val snapshots = SnapshotStore(File(dir, "snapshot.json"))
    private val urls = UrlNormalizer(AndroidIcuIdnMapper())
    private val requests = SiteRequestFactory(urls)
    val deviceId: String = meta.load().deviceId
    private val core = AgentCore(deviceId, Decider(urls))
    private val distributor = PolicyDistributor(AndroidChildChannel(context), deviceId)
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "wf-sync-host").apply { isDaemon = true } }
    private val delegate = AgentSyncDelegate(
        snapshots, meta, core,
        onSnapshotApplied = { dto -> Log.i(TAG, "snapshot ${dto.version} received"); latestReceived = dto.version; worker.execute { fanOut(dto) } },
        onProblem = { what, t -> Log.w(TAG, what, t) },
    )

    @Volatile
    private var session: HubSession? = null
    private var started = false

    /** Idempotent, returns at once. */
    fun ensureStarted() {
        synchronized(this) {
            if (started) return
            started = true
        }
        worker.execute {
            try {
                // The last snapshot first: the children get their policy from it even with the hub away (rule 3).
                snapshots.load()?.let {
                    val dto = SnapshotBridge.parse(it)
                    core.apply(SnapshotBridge.toEngine(dto))
                    distributor.update(dto, users(), Instant.now())
                }
                refreshAccounts()
                openSession()
                worker.scheduleWithFixedDelay({ tick() }, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS)
            } catch (t: Throwable) {
                Log.w(TAG, "sync host start failed", t)
                synchronized(this) { started = false }
            }
        }
    }

    private fun openSession() {
        val s = HubSession.open(credentials, keys, queue, delegate)
        session = s
        s?.start()
    }

    /** Pairs with the hub (blocking: call off the main thread). A failed attempt leaves a working pairing as it was. */
    fun pair(target: PairingTarget): PairingResult {
        val result = com.webfilter.hubclient.HubPairer(keys, credentials).pair(target, deviceId, deviceName())
        if (result is PairingResult.Paired) {
            meta.update { it.copy(hubName = target.hubName, revoked = false) }
            delegate.resendAccounts()
            val running = synchronized(this) { started }
            if (running) {
                session?.close()
                refreshAccounts()
                openSession()
            } else {
                ensureStarted() // opens the session itself
            }
        }
        return result
    }

    fun status(): SyncStatus {
        val m = meta.load()
        val s = session
        val live = s != null && s.state != HubState.Revoked && s.state != HubState.Unregistered
        return SyncStatus(
            paired = live,
            revoked = m.revoked && !live,
            hubName = m.hubName,
            hubAddress = if (live) credentials.load()?.hubAddresses?.firstOrNull() else null,
            state = s?.state,
            lastSnapshotAtMillis = m.lastSnapshotAtMillis,
            snapshotVersion = m.lastSnapshotVersion,
        )
    }

    /**
     * Takes a snapshot document as if the hub had sent it: stored, applied, delivered to the children. For the instrumented tests
     * (no hub needed) and diagnostics; the hub's own snapshots arrive through the session.
     */
    fun acceptSnapshot(json: String) {
        delegate.onSnapshot(com.webfilter.hubclient.HubJson.decodeFromString(com.webfilter.hubclient.SnapshotDto.serializer(), json))
    }

    /** The policy slice of the Android user with [accountId], from the last snapshot (the hub's, or the stored copy). */
    fun policyFor(accountId: String): ChildPolicy? = distributor.policyFor(accountId)

    /**
     * A site request from the child with [accountId] (already resolved from the Binder by the service). The member comes from
     * the hub's settings, never from the caller.
     */
    fun createRequest(accountId: String, url: String): ShareOutcome {
        val s = session
        if (s == null || s.state == HubState.Revoked) return ShareOutcome.NotPaired
        val member = distributor.policyFor(accountId)?.memberId ?: return ShareOutcome.NotLinked
        return when (val d = requests.create(member, url, LocalDate.now())) {
            DraftResult.NotAWebAddress -> ShareOutcome.NoAddress
            is DraftResult.Ready -> ShareOutcome.of(s.submitRequest(d.draft).outcome)
        }
    }

    /** Rescans the Android users and queues the account list for the next upload when it changed. */
    fun refreshAccounts() {
        delegate.setAccounts(AccountUpload.toDtos(users(), ::nameOf))
    }

    private fun tick() {
        try {
            val users = users()
            delegate.setAccounts(AccountUpload.toDtos(users, ::nameOf))
            // Children that were stopped or not yet managed get their policy as soon as they run (the heal path).
            distributor.tick(users, Instant.now())
        } catch (t: Throwable) {
            Log.w(TAG, "sync tick failed", t)
        }
    }

    @Volatile
    private var latestReceived = 0

    private fun fanOut(dto: com.webfilter.core.dto.SnapshotDto) {
        // A newer snapshot is already here (this one waited behind a slow push): the newer one carries everything.
        if (dto.version < latestReceived) { Log.i(TAG, "policy ${dto.version}: superseded by $latestReceived"); return }
        val report = distributor.update(dto, users(), Instant.now())
        Log.i(TAG, "policy ${dto.version}: delivered=${report.delivered} skipped=${report.skipped} pending=${report.failed}")
    }

    private fun users(): List<UserEntry> = try {
        UserDirectory(context).list()
    } catch (e: SecurityException) {
        emptyList() // not the device owner (yet)
    }

    private fun nameOf(u: UserEntry): String = when (u.kind) {
        UserKind.PARENT -> context.getString(R.string.account_name_parent)
        else -> u.displayName ?: context.getString(R.string.account_name_user, u.serial)
    }

    private fun deviceName(): String = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ")

    companion object {
        private const val TICK_SECONDS = 15L

        @Volatile
        private var instance: SyncHost? = null

        fun get(context: Context): SyncHost = instance ?: synchronized(this) {
            instance ?: SyncHost(context.applicationContext).also { instance = it }
        }
    }
}
