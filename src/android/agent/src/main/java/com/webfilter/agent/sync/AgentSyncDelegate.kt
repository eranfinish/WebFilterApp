package com.webfilter.agent.sync

import com.webfilter.agent.link.LinkMetaStore
import com.webfilter.agent.link.SnapshotStore
import com.webfilter.agent.model.UserEntry
import com.webfilter.agent.model.UserKind
import com.webfilter.core.dto.SnapshotDto as CoreSnapshotDto
import com.webfilter.core.engine.AgentCore
import com.webfilter.hubclient.AccountDto
import com.webfilter.hubclient.HubState
import com.webfilter.hubclient.HubSyncDelegate
import com.webfilter.hubclient.PendingUpload
import com.webfilter.hubclient.SnapshotDto
import java.time.Clock
import java.util.concurrent.atomic.AtomicBoolean

/** The accounts of this device as the hub should see them (ANDROID-PLAN section 4). */
object AccountUpload {
    /**
     * Every Android user: the parents' user as an administrator, our children and the users we do not manage (Family Link
     * children, guests) as standard accounts. [member] stays null: only a parent links an account, in the hub.
     */
    fun toDtos(users: List<UserEntry>, nameOf: (UserEntry) -> String): List<AccountDto> =
        users.sortedBy { it.serial }.map { AccountDto(it.accountId.value, nameOf(it), null, it.kind == UserKind.PARENT) }
}

/**
 * The hub-facing side of user 0's sync: it stores each snapshot before anything else uses it, tells the host, and uploads the
 * device's accounts when they changed. Runs on the session's threads, so it never blocks on the children: [onSnapshotApplied]
 * is expected to hand work to another thread, and an exception from it is swallowed after being reported (a child that cannot
 * be reached must not make the hub resend the same snapshot).
 */
class AgentSyncDelegate(
    private val snapshots: SnapshotStore,
    private val meta: LinkMetaStore,
    private val core: AgentCore,
    private val clock: Clock = Clock.systemUTC(),
    private val onSnapshotApplied: (CoreSnapshotDto) -> Unit,
    private val onProblem: (String, Throwable) -> Unit = { _, _ -> },
    private val onState: (HubState) -> Unit = {},
    private val capabilities: List<String>? = AndroidCapabilities.REPORTED,
) : HubSyncDelegate {
    private val accountsDirty = AtomicBoolean(true)

    @Volatile
    private var accounts: List<AccountDto> = emptyList()

    @Volatile
    var lastState: HubState = HubState.Connecting
        private set

    /** The accounts changed (or are known for the first time): the next upload carries them. */
    fun setAccounts(list: List<AccountDto>) {
        if (list != accounts) {
            accounts = list
            accountsDirty.set(true)
        }
    }

    /** The full list goes out again with the next upload (after a re-pair, or when a hub forgot it). */
    fun resendAccounts() = accountsDirty.set(true)

    override fun takeUpload(): PendingUpload =
        if (accounts.isNotEmpty() && accountsDirty.compareAndSet(true, false)) PendingUpload(accounts = accounts) else PendingUpload()

    override fun requeue(upload: PendingUpload) {
        if (upload.accounts != null) accountsDirty.set(true)
    }

    override fun onSnapshot(snapshot: SnapshotDto) {
        // Reading comes first: a bundle this version cannot read throws, the session keeps the previous version and retries.
        val coreDto = SnapshotBridge.toCore(snapshot)
        val engine = SnapshotBridge.toEngine(coreDto)
        snapshots.save(SnapshotBridge.toJson(snapshot))
        val now = clock.millis()
        meta.update { it.copy(lastSnapshotAtMillis = now, lastSnapshotVersion = snapshot.version) }
        core.apply(engine)
        try {
            onSnapshotApplied(coreDto)
        } catch (e: Exception) {
            onProblem("snapshot ${snapshot.version}: fan-out failed", e)
        }
    }

    override fun capabilities(): List<String>? = capabilities

    override fun onStateChanged(state: HubState) {
        lastState = state
        if (state == HubState.Revoked || state == HubState.Unregistered) meta.update { it.copy(revoked = state == HubState.Revoked) }
        onState(state)
    }
}
