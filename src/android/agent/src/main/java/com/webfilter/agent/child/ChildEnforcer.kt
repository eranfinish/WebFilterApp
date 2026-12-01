package com.webfilter.agent.child

import com.webfilter.agent.chrome.ChromePolicies
import com.webfilter.agent.chrome.ChromePolicySource
import com.webfilter.agent.chrome.FailClosedChromePolicy
import com.webfilter.agent.chrome.UnenforcedBlock
import com.webfilter.core.chrome.ChromeEnforcement
import com.webfilter.agent.link.DurableFile
import com.webfilter.core.urls.IdnMapper
import java.io.File
import java.time.Clock
import java.time.Instant

/** The child's last policy, on its own private storage: the child enforces from this copy whenever the parents are away (rule 3). */
class ChildPolicyStore(private val file: File) {
    @Synchronized
    fun save(json: String) = DurableFile.write(file, json)

    /** The stored policy. Null when there is none or it cannot be read (the child then fails closed, rule 4). */
    @Synchronized
    fun load(): ChildPolicy? = try {
        DurableFile.read(file)?.let { ChildPolicy.fromJson(it) }
    } catch (e: Exception) {
        null
    }
}

/** Where a Chrome policy map goes: `setApplicationRestrictions` in production. */
fun interface ChromeSink {
    fun apply(policies: Map<String, Any>)
}

/**
 * The child user's side of the policy (ANDROID-PLAN sections 2 and 3): keeps the last policy user 0 delivered, and turns it into
 * Chrome's managed configuration. Without a readable policy it applies [FailClosedChromePolicy]. Identity: a policy is taken
 * only when it is addressed to this user's own account; who may send it is checked by the service (Binder uid), not here.
 */
class ChildEnforcer(
    private val ownAccountId: String,
    private val store: ChildPolicyStore,
    private val sink: ChromeSink,
    private val source: ChromePolicySource,
    private val idn: IdnMapper,
    private val clock: Clock = Clock.systemUTC(),
    /** Told when the set of blocks Chrome cannot enforce changes: a summary line with counts and rule ids only, never a URL. */
    private val onUnenforced: (String) -> Unit = {},
) {
    @Volatile
    var engine: ChildPolicyEngine? = null
        private set

    private var lastApplied: Map<String, Any>? = null

    sealed interface Taken {
        class Stored(val version: Int, val changed: Boolean) : Taken
        data object WrongAccount : Taken
        data object Unreadable : Taken
    }

    /** The process started (or the user did): load the stored policy and apply it, always (a cleared setting heals here). */
    @Synchronized
    fun start(): Instant? {
        engine = store.load()?.let { runCatching { ChildPolicyEngine(it, idn) }.getOrNull() }?.takeIf { it.policy.accountId == ownAccountId }
        return applyNow(force = true)
    }

    /** Re-evaluates the policy at the current time (a rule expired, a pause ended). Returns when to look again. */
    @Synchronized
    fun refresh(): Instant? = applyNow(force = false)

    @Synchronized
    fun take(json: String): Taken {
        val policy = try { ChildPolicy.fromJson(json) } catch (e: Exception) { return Taken.Unreadable }
        if (policy.accountId != ownAccountId) return Taken.WrongAccount
        val next = try { ChildPolicyEngine(policy, idn) } catch (e: Exception) { return Taken.Unreadable }
        val changed = engine?.policy != policy
        store.save(json)
        engine = next
        applyNow(force = false)
        return Taken.Stored(policy.version, changed)
    }

    val storedVersion: Int get() = engine?.version ?: -1

    private fun applyNow(force: Boolean): Instant? {
        val now = clock.instant()
        val e = engine
        val out = if (e == null) null else source.compile(e, now)
        report(out?.unenforced.orEmpty())
        val map = ChromePolicies.normalize(out?.policies ?: FailClosedChromePolicy.map())
        if (force || !sameMap(map, lastApplied)) {
            sink.apply(map)
            lastApplied = map
        }
        return e?.nextChange(now)
    }

    private var lastReport: String? = null

    private fun report(list: List<UnenforcedBlock>) {
        val text = if (list.isEmpty()) "" else {
            val none = list.filter { it.enforcement == ChromeEnforcement.NotEnforceable }.map { it.id }.sorted()
            val part = list.filter { it.enforcement == ChromeEnforcement.Partial }.map { it.id }.sorted()
            "chrome cannot enforce ${none.size} block(s) [${none.joinToString(",")}], partly ${part.size} [${part.joinToString(",")}]"
        }
        if (text == lastReport) return
        lastReport = text
        if (text.isNotEmpty()) onUnenforced(text)
    }

    private fun sameMap(a: Map<String, Any>, b: Map<String, Any>?): Boolean {
        if (b == null || a.keys != b.keys) return false
        return a.all { (k, v) ->
            val w = b.getValue(k)
            if (v is Array<*> && w is Array<*>) v.contentEquals(w) else v == w
        }
    }
}
