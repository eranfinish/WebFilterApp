package com.webfilter.agent.model

/**
 * Account identity reported to the Hub: `android-user:{UserManager.getSerialNumberForUser}`.
 * The serial number is never reused on a device, unlike the user id (hub protocol rule 6: accountId is an opaque string).
 */
@JvmInline
value class AccountId(val value: String) {
    companion object {
        const val PREFIX = "android-user:"
        fun forSerial(serial: Long): AccountId {
            require(serial >= 0) { "serial must be >= 0" }
            return AccountId("$PREFIX$serial")
        }
    }
}

/** What this app knows about one Android user, from the device owner's point of view (user 0). */
enum class UserKind {
    /** User 0: the parents. Device owner lives here. */
    PARENT,

    /** A child user our app created; our app is its profile owner and it is affiliated with the device owner. */
    OUR_CHILD,

    /** Created by us but affiliation is not (yet) visible from user 0: the child has not run its first policy pass. */
    OUR_CHILD_PENDING,

    /**
     * Any other secondary user (for example a Family Link user for a child under 13). From user 0 we can only tell that
     * we do not manage it; we cannot prove who its profile owner is, so the model says "unmanaged", not "Family Link".
     */
    UNMANAGED,
}

/** Raw facts gathered from the platform for one user. Pure data so the classification is testable on the JVM. */
data class UserFacts(
    val userId: Int,
    val serial: Long,
    val isSystemUser: Boolean,
    /** In `DevicePolicyManager.getBindDeviceAdminTargetUsers`: our profile owner there, affiliated with us. */
    val isAffiliatedTarget: Boolean,
    /** Name we stored when we created the user, or null for users we did not create. */
    val nameWeStored: String?,
    val isRunning: Boolean,
)

data class UserEntry(
    val userId: Int,
    val serial: Long,
    val kind: UserKind,
    val displayName: String?,
    val isRunning: Boolean,
) {
    val accountId: AccountId get() = AccountId.forSerial(serial)
}

object UserClassifier {
    fun classify(f: UserFacts): UserKind = when {
        f.isSystemUser -> UserKind.PARENT
        f.isAffiliatedTarget -> UserKind.OUR_CHILD
        // Affiliation is only visible while the child runs (getBindDeviceAdminTargetUsers lists running users only,
        // verified on API 31). A stopped child we created stays "ours"; a running one that is still not affiliated
        // has not completed its first policy pass.
        f.nameWeStored != null && !f.isRunning -> UserKind.OUR_CHILD
        f.nameWeStored != null -> UserKind.OUR_CHILD_PENDING
        else -> UserKind.UNMANAGED
    }

    /** User 0 first, then by serial number, so the list is stable. */
    fun entries(facts: List<UserFacts>): List<UserEntry> =
        facts.map { UserEntry(it.userId, it.serial, classify(it), it.nameWeStored, it.isRunning) }
            .sortedWith(compareByDescending<UserEntry> { it.kind == UserKind.PARENT }.thenBy { it.serial })
}

/**
 * One account as the Hub will see it. [memberLink] is always null for a new user: the parent links an account to a
 * family member later, in the Hub (A2). [isAdmin] is true only for the parent user.
 */
data class AccountReport(
    val accountId: AccountId,
    val isAdmin: Boolean,
    val memberLink: String?,
    val kind: UserKind,
)

object AccountModel {
    fun reports(entries: List<UserEntry>): List<AccountReport> = entries.map {
        AccountReport(
            accountId = it.accountId,
            isAdmin = it.kind == UserKind.PARENT,
            memberLink = null,
            kind = it.kind,
        )
    }
}

/** Interface only (A3 has no network). A2 implements it on top of the hub client. */
interface AccountReporter {
    fun report(accounts: List<AccountReport>)
}

/** Default until A2: keeps the last report so the UI and tests can read it. */
class InMemoryAccountReporter : AccountReporter {
    @Volatile
    var last: List<AccountReport> = emptyList()
        private set

    override fun report(accounts: List<AccountReport>) {
        last = accounts.toList()
    }
}
