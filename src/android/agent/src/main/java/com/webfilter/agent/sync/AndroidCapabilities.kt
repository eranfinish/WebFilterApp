package com.webfilter.agent.sync

/**
 * What this Android build really enforces, in the hub's closed vocabulary (`DeviceCapabilities.cs`, ANDROID-PLAN section 5).
 * A name is here only when something shows it is enforced; when in doubt it is left out (over-reporting misleads the parents).
 *
 *  - `urlDomain`: a domain rule, a category, a baseline block reaches Chrome as `URLBlocklist`/`URLAllowlist` and every other app
 *    as the tunnel's SNI/Host veto. Shown by `ChromePolicyCompilerTest`/`HostVetoTest` (:core) and the A4 device runs.
 *  - `urlPath`: a rule on `host/path` is a Chrome URL filter. CHROME ONLY (a name in the tunnel has no path). Chrome reads a
 *    block `host/path` as a plain prefix (`PathBlockIsAPrefixInChrome`, stricter than the engine, never looser).
 *  - `youtubeRestricted`: `ForceYouTubeRestrict` in Chrome. CHROME ONLY: the YouTube app is not covered.
 *  - `imageSearch`: the built-in image-search blocks as Chrome filters. PARTIAL: Google and Yandex country domains are a listed
 *    set (`BuiltinOnlyListedCountryDomains`); the tunnel does not see a query string. Chrome only.
 *  - `aiMode`: Google's AI Mode (`udm=50`) as a Chrome filter, when the member's `ai-chat` category is blocked. Chrome only.
 *
 * Not reported although a part exists: `urlRegex` (Chrome has no regex), `youtubeChannels`/`youtubeChannelSearch` (A6 player),
 * `appAllowlist`/`appNetwork`/`screenTime`/`browsingTime` (A5), `jumpGuard`, `ads`, `searchLog`.
 */
object AndroidCapabilities {
    val REPORTED: List<String> = listOf("urlDomain", "urlPath", "youtubeRestricted", "imageSearch", "aiMode")
}
