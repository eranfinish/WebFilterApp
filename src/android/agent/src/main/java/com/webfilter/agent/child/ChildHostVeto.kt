package com.webfilter.agent.child

import com.webfilter.agent.policy.PrivateDns
import com.webfilter.agent.vpn.HostVeto
import com.webfilter.core.urls.IdnMapper
import com.webfilter.core.urls.UrlNormalizer
import com.webfilter.core.veto.HostVetoOptions
import com.webfilter.core.veto.NoNamePolicy
import java.time.Clock
import java.time.Instant
import com.webfilter.core.veto.HostVeto as CoreHostVeto

/**
 * THE tunnel veto: [CoreHostVeto] (`:core`) compiled from the child's stored policy, as the tunnel's [HostVeto]. It runs in the
 * `:vpn` process, a different process from [ChildRuntime], so it reads the policy file itself ([load], the same
 * [ChildPolicyStore] file) and is told to [reload] when a new policy is stored (`TunnelVpnService.reloadVeto`).
 *
 * States:
 *  - no readable policy for this account: block every name (rule 4); retried every [RETRY_MS] so a policy that arrives while
 *    a reload message is lost is still picked up;
 *  - the member is paused: block no name (the tunnel itself still blocks a connection with no name);
 *  - otherwise: the core veto of the member (or of the unlinked policy), which also lets an unrestricted member through.
 * The adapter recompiles by itself when a rule expires or a pause ends ([HostVetoValidity]), so those do not depend on a message.
 */
class ChildHostVeto(
    private val load: () -> ChildPolicy?,
    private val ownAccountId: String,
    idn: IdnMapper,
    private val clock: Clock = Clock.systemUTC(),
    private val deviceDnsHost: String = PrivateDns.HOST,
    private val onChange: (String) -> Unit = {},
) : HostVeto {
    private val urls = UrlNormalizer(idn)
    private val idnMapper = idn

    private sealed interface State {
        data object FailClosed : State
        data object AllowNames : State
        class Compiled(val veto: CoreHostVeto) : State
    }

    @Volatile private var state: State = State.FailClosed
    @Volatile private var validUntilMs = 0L

    init { reload() }

    override fun blocks(host: String): Boolean {
        if (clock.millis() >= validUntilMs) reload()
        return when (val s = state) {
            State.FailClosed -> true
            State.AllowNames -> false
            is State.Compiled -> try { s.veto.check(host).block } catch (t: Throwable) { true }
        }
    }

    @Synchronized
    override fun reload() {
        val now = clock.instant()
        val policy = try { load() } catch (e: Exception) { null }?.takeIf { it.accountId == ownAccountId }
        val engine = policy?.let { runCatching { ChildPolicyEngine(it, idnMapper) }.getOrNull() }
        if (engine == null) {
            set(State.FailClosed, "no-policy", now.toEpochMilli() + RETRY_MS)
            return
        }
        val memberId = engine.memberId
        val options = HostVetoOptions(noName = NoNamePolicy.Block, deviceDnsHost = deviceDnsHost)
        val config = engine.snapshot.config
        val next = engine.nextChange(now)?.toEpochMilli()?.plus(HostVetoValidity.GRACE_MS) ?: Long.MAX_VALUE
        when {
            memberId == null -> set(State.Compiled(CoreHostVeto.compile(engine.unlinkedPolicy(now), options, urls)), "unlinked", next)
            engine.snapshot.runtime[memberId]?.isPaused(now) == true -> set(State.AllowNames, "paused", next)
            else -> set(State.Compiled(CoreHostVeto.compile(config, memberId, now, options, urls)), "member", next)
        }
    }

    private fun set(s: State, label: String, validUntil: Long) {
        state = s
        validUntilMs = validUntil
        onChange(label)
    }

    companion object {
        const val RETRY_MS = 5_000L
    }
}

object HostVetoValidity {
    /** Recompile this long after the boundary, so the clock is surely past a rule's expiry (which is exclusive). */
    const val GRACE_MS = 200L
}
