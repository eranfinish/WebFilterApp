package com.webfilter.core.youtube

import com.webfilter.core.text.Net
import com.webfilter.core.urls.UrlNormalizer

enum class YouTubeUrlKind { Channel, Handle, Custom, User, Video, Shorts, Embed, Playlist, Home, Search, Other, NotYouTube }

/** Www covers youtube.com with or without www; Short is youtu.be. */
enum class YouTubeSite { Www, M, Music, NoCookie, Short }

/** A parsed YouTube URL. Handles keep the leading '@' in lowercase; custom and user names are lowercase. */
data class YouTubeUrl(
    val kind: YouTubeUrlKind,
    val site: YouTubeSite? = null,
    val channelId: String? = null,
    val handle: String? = null,
    val customName: String? = null,
    val userName: String? = null,
    val videoId: String? = null,
    val playlistId: String? = null,
    val searchQuery: String? = null,
    val channelsOnly: Boolean = false,
) {
    companion object { val NotYouTube = YouTubeUrl(YouTubeUrlKind.NotYouTube) }
}

/** Parses YouTube URLs (youtube-parse.json). Port of the C# `YouTubeUrlParser`. */
class YouTubeUrlParser(private val urls: UrlNormalizer) {

    fun parse(url: String): YouTubeUrl {
        val normalized = urls.tryNormalize(url) ?: return YouTubeUrl.NotYouTube
        val site = siteOf(normalized.host) ?: return YouTubeUrl.NotYouTube

        val segments = normalized.path.split('/').filter { it.isNotEmpty() }
        val query = normalized.query
        val playlistId = queryValue(query, "list")

        if (site == YouTubeSite.Short) {
            return if (segments.isEmpty()) YouTubeUrl(YouTubeUrlKind.Home, site)
            else YouTubeUrl(YouTubeUrlKind.Video, site, videoId = unescape(segments[0]), playlistId = playlistId)
        }
        if (segments.isEmpty()) return YouTubeUrl(YouTubeUrlKind.Home, site)

        val first = unescape(segments[0])
        val second = if (segments.size > 1) unescape(segments[1]) else null

        if (first.length > 1 && first[0] == '@') return YouTubeUrl(YouTubeUrlKind.Handle, site, handle = Net.lowerInvariant(first))

        when (Net.lowerInvariant(first)) {
            "watch" -> {
                val videoId = queryValue(query, "v")
                if (videoId != null) return YouTubeUrl(YouTubeUrlKind.Video, site, videoId = videoId, playlistId = playlistId)
                return if (playlistId != null) YouTubeUrl(YouTubeUrlKind.Playlist, site, playlistId = playlistId) else YouTubeUrl(YouTubeUrlKind.Other, site)
            }
            "live" -> if (second != null) return YouTubeUrl(YouTubeUrlKind.Video, site, videoId = second, playlistId = playlistId)
            "shorts" -> if (second != null) return YouTubeUrl(YouTubeUrlKind.Shorts, site, videoId = second)
            "embed" -> {
                val embedded = if (second == null || second.equals("videoseries", ignoreCase = true)) null else second
                return YouTubeUrl(YouTubeUrlKind.Embed, site, videoId = embedded, playlistId = playlistId)
            }
            "playlist" -> if (playlistId != null) return YouTubeUrl(YouTubeUrlKind.Playlist, site, playlistId = playlistId)
            "results", "search" -> {
                val terms = (queryValue(query, "search_query") ?: queryValue(query, "q"))?.let { Net.trim(it) }
                return YouTubeUrl(YouTubeUrlKind.Search, site, searchQuery = if (terms.isNullOrEmpty()) null else terms, channelsOnly = isChannelFilter(query))
            }
            "channel" -> if (second != null) return YouTubeUrl(YouTubeUrlKind.Channel, site, channelId = second)
            "c" -> if (second != null) return YouTubeUrl(YouTubeUrlKind.Custom, site, customName = Net.lowerInvariant(second))
            "user" -> if (second != null) return YouTubeUrl(YouTubeUrlKind.User, site, userName = Net.lowerInvariant(second))
        }
        return YouTubeUrl(YouTubeUrlKind.Other, site)
    }

    /** True for every host whose access is governed by the member's YouTube mode rather than URL rules. */
    fun isYouTubeHost(normalizedHost: String): Boolean = siteOf(normalizedHost) != null

    /** True for [SIGN_IN_HOST] and its subdomains: Google's sign-in passes through it; no YouTube mode blocks it. */
    fun isSignInHost(normalizedHost: String): Boolean {
        val h = if (normalizedHost.endsWith(".")) normalizedHost.dropLast(1) else normalizedHost
        return isDomainOrSubdomain(h, SIGN_IN_HOST)
    }

    private fun siteOf(host: String): YouTubeSite? {
        val h = if (host.endsWith(".")) host.dropLast(1) else host
        if (isDomainOrSubdomain(h, "youtube.com")) {
            if (h.equals("m.youtube.com", ignoreCase = true)) return YouTubeSite.M
            if (h.equals("music.youtube.com", ignoreCase = true)) return YouTubeSite.Music
            return YouTubeSite.Www
        }
        if (isDomainOrSubdomain(h, "youtube-nocookie.com")) return YouTubeSite.NoCookie
        if (isDomainOrSubdomain(h, "youtu.be")) return YouTubeSite.Short
        return null
    }

    private fun isDomainOrSubdomain(host: String, domain: String): Boolean =
        host.equals(domain, ignoreCase = true) ||
            (host.length > domain.length + 1 && host[host.length - domain.length - 1] == '.' && host.endsWith(domain, ignoreCase = true))

    /** The first non-empty value of a query parameter, form-decoded. */
    private fun queryValue(query: String, name: String): String? {
        for (pair in query.split('&').filter { it.isNotEmpty() }) {
            val eq = pair.indexOf('=')
            val key = if (eq < 0) pair else pair.substring(0, eq)
            if (formDecode(key) != name) continue
            val value = if (eq < 0) "" else formDecode(pair.substring(eq + 1))
            if (value.isNotEmpty()) return value
        }
        return null
    }

    /** Whether the only `sp` parameter is the channel filter, encoded once or twice, with or without padding. */
    private fun isChannelFilter(query: String): Boolean {
        val values = query.split('&').filter { it.isNotEmpty() }
            .map { it.split('=', limit = 2) }
            .filter { formDecode(it[0]) == "sp" }
            .map { if (it.size > 1) formDecode(it[1]) else "" }
        if (values.size != 1) return false
        var value = values[0]
        for (i in 0 until 2) {
            if (value == CHANNEL_FILTER || value == "EgIQAg") return true
            val decoded = unescape(value)
            if (decoded == value) return false
            value = decoded
        }
        return false
    }

    private fun formDecode(s: String) = unescape(s.replace('+', ' '))

    private fun unescape(s: String) = if (s.contains('%')) Net.unescapeDataString(s) else s

    companion object {
        const val SIGN_IN_HOST = "accounts.youtube.com"

        /** YouTube's search filter "Type: Channels" (the `sp` parameter). */
        const val CHANNEL_FILTER = "EgIQAg=="
        const val CHANNEL_FILTER_PARAMETER = "EgIQAg%253D%253D"
        const val DEFAULT_ORIGIN = "https://www.youtube.com"
    }
}
