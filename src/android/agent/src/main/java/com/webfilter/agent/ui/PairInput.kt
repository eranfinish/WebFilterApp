package com.webfilter.agent.ui

import com.webfilter.agent.R
import com.webfilter.hubclient.PairingFailure
import com.webfilter.hubclient.PairingTarget
import com.webfilter.hubclient.PairingUri

/** What the pairing screen accepts, turned into a [PairingTarget] with the hub client's own parsers (nothing is parsed twice). */
object PairInput {
    sealed interface Parsed {
        class Ok(val target: PairingTarget) : Parsed
        class Bad(val messageRes: Int) : Parsed
    }

    fun fromQr(text: String?): Parsed = try {
        Parsed.Ok(PairingUri.parse(text ?: ""))
    } catch (e: IllegalArgumentException) {
        Parsed.Bad(R.string.pair_scan_bad)
    }

    fun fromManual(address: String, code: String): Parsed = try {
        Parsed.Ok(PairingTarget.manual(address, code))
    } catch (e: IllegalArgumentException) {
        Parsed.Bad(R.string.pair_bad_input)
    }

    fun messageFor(reason: PairingFailure): Int = when (reason) {
        PairingFailure.Unreachable -> R.string.pair_failed_unreachable
        PairingFailure.CodeRefused -> R.string.pair_failed_code
        PairingFailure.HubCannotProveCode -> R.string.pair_failed_hub_proof
        PairingFailure.CertificateRejected -> R.string.pair_failed_cert
        PairingFailure.HubError -> R.string.pair_failed_other
    }
}
