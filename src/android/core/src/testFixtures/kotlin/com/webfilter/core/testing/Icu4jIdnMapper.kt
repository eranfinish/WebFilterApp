package com.webfilter.core.testing

import com.ibm.icu.text.IDNA
import com.webfilter.core.urls.IdnMapper

/**
 * UTS-46 ToASCII through ICU4J, with the flags and error filter that match the C# oracle (spikes/A0-7/REPORT.md):
 * NONTRANSITIONAL_TO_ASCII (the sharp s stays), CHECK_CONTEXTJ, and every error rejected except HYPHEN_3_4.
 * CHECK_BIDI, STD3 and CHECK_CONTEXTO are not set. On a device the same logic runs on `android.icu.text.IDNA`.
 */
class Icu4jIdnMapper : IdnMapper {
    private val idna = IDNA.getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII or IDNA.CHECK_CONTEXTJ)

    override fun toAscii(host: String): String? {
        val out = StringBuilder()
        val info = IDNA.Info()
        idna.nameToASCII(host, out, info)
        val errors = info.errors.toMutableSet().also { it.remove(IDNA.Error.HYPHEN_3_4) }
        return if (errors.isEmpty()) out.toString() else null
    }
}
