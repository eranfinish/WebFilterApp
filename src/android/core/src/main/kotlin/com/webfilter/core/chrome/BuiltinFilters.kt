package com.webfilter.core.chrome

import com.webfilter.core.model.BuiltinRules

/**
 * Concrete Chrome filters for the built-in blocks of [BuiltinRules]. Their patterns are regexes over every country code
 * (`google.<any ccTLD>`), which Chrome's filters cannot express; the filters below list the country domains of Google and
 * Yandex that matter, and a built-in block written this way is reported as [ChromeEnforcement.Partial]: the other country
 * domains are not blocked by Chrome (the tunnel's host veto does not reach a single page either).
 */
internal object BuiltinFilters {
    /** Google's country domains, as `google.<suffix>`. A subset of Google's list, not the whole of it. */
    val GOOGLE_SUFFIXES = listOf(
        "com", "co.il", "de", "co.uk", "fr", "es", "it", "ru", "com.br", "ca", "com.au", "co.in", "co.jp", "nl", "pl", "com.tr",
        "com.mx", "com.ar", "co.za", "se", "ch", "at", "be", "pt", "cz", "gr", "ie", "dk", "no", "fi", "hu", "ro", "co.kr",
        "com.sg", "com.hk", "com.tw", "co.nz", "com.ua", "com.eg", "com.sa", "ae", "co.th", "co.id", "com.vn", "com.ph",
        "com.my", "com.pk", "com.ng", "cl", "com.co", "com.pe", "bg", "sk", "hr", "lt", "lv", "ee", "si", "rs",
    )

    val YANDEX_SUFFIXES = listOf("ru", "com", "ua", "by", "kz", "uz", "com.tr")

    class Translation(val filters: List<String>, val coversEveryCountryDomain: Boolean)

    /** The translation of a built-in rule by its id, or null for a rule this version does not know (it is then translated by its pattern). */
    fun forRuleId(id: String): Translation? = when (id) {
        BuiltinRules.IMAGE_SEARCH_ID_PREFIX + "google" ->
            Translation(GOOGLE_SUFFIXES.flatMap { listOf("google.$it/search?udm=2", "google.$it/search?tbm=isch", "google.$it/imghp") }, false)
        BuiltinRules.IMAGE_SEARCH_ID_PREFIX + "google-images" -> Translation(GOOGLE_SUFFIXES.map { "images.google.$it" }, false)
        BuiltinRules.IMAGE_SEARCH_ID_PREFIX + "yandex" -> Translation(YANDEX_SUFFIXES.map { "yandex.$it/images" }, false)
        // duckduckgo.com and its subdomains, any path, the parameter ia=images or iax=images: a complete translation.
        BuiltinRules.IMAGE_SEARCH_ID_PREFIX + "duckduckgo" -> Translation(listOf("duckduckgo.com/?ia=images", "duckduckgo.com/?iax=images"), true)
        BuiltinRules.AI_MODE_ID_PREFIX + "google" -> Translation(GOOGLE_SUFFIXES.map { "google.$it/search?udm=50" }, false)
        else -> null
    }
}
