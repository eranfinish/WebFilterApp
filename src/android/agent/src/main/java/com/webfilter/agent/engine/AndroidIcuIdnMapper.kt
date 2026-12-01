package com.webfilter.agent.engine

import android.icu.text.IDNA
import com.webfilter.core.urls.IdnMapper

/**
 * UTS-46 ToASCII through the platform's ICU, with the flags the engine's corpus was checked with (the same as the test
 * fixture's `Icu4jIdnMapper`: NONTRANSITIONAL_TO_ASCII, CHECK_CONTEXTJ, every error rejected except HYPHEN_3_4; ANDROID-PLAN
 * section 1: ICU's IDNA, not `java.net.IDN`).
 */
class AndroidIcuIdnMapper : IdnMapper {
    private val idna = IDNA.getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII or IDNA.CHECK_CONTEXTJ)

    override fun toAscii(host: String): String? {
        val out = StringBuilder()
        val info = IDNA.Info()
        idna.nameToASCII(host, out, info)
        val errors = info.errors.toMutableSet().also { it.remove(IDNA.Error.HYPHEN_3_4) }
        return if (errors.isEmpty()) out.toString() else null
    }
}
