using System.Globalization;
using System.Text.Json.Nodes;
using WebFilter.Core.Engine;
using WebFilter.Core.Model;
using WebFilter.Core.Time;
using WebFilter.Core.Urls;
using WebFilter.Core.YouTube;

namespace AndroidCorpus;

/// <summary>The corpora of single classes: URL normalizer, YouTube parser, patterns, request names, time.</summary>
internal static class UnitCorpora
{
    public static List<string> AllUrls()
    {
        var urls = new List<string>();
        urls.AddRange(Inputs.ScenarioStrings("url"));
        urls.AddRange(Inputs.ScenarioStrings("target").Where(t => t.Contains("://") || t.Contains('.')));
        urls.AddRange(Inputs.ScenarioObjects("page").Select(p => p["url"]!.GetValue<string>()));
        urls.AddRange(Inputs.TestLiterals("tests/WebFilter.Core.Tests/Urls/UrlNormalizerTests.cs"));
        urls.AddRange(Inputs.TestLiterals("tests/WebFilter.Core.Tests/YouTube/YouTubeUrlParserTests.cs"));
        urls.AddRange(Inputs.Edge);
        return urls.Distinct(StringComparer.Ordinal).ToList();
    }

    public static string KindWire(HostKind k) => k switch { HostKind.IPv4 => "ipv4", HostKind.IPv6 => "ipv6", _ => "domain" };

    public static void UrlNormalizerCorpus(string outDir, List<string> urls)
    {
        var items = new List<JsonNode?>();
        foreach (var input in urls)
        {
            var item = new JsonObject { ["input"] = input, ["isWebUrl"] = UrlNormalizer.IsWebUrl(input) };
            if (UrlNormalizer.TryNormalize(input, out var u))
                item["url"] = new JsonObject
                {
                    ["scheme"] = u.Scheme, ["host"] = u.Host, ["hostKind"] = KindWire(u.HostKind), ["port"] = u.Port, ["path"] = u.Path, ["query"] = u.Query, ["href"] = u.Href,
                };
            else item["url"] = null;
            // Hosts as typed in a rule pattern: the same input, and a bare host taken from the URL when there is one.
            item["host"] = HostNode(input);
            items.Add(item);
        }
        foreach (var host in new[] { "Bücher.Example", "192.168.1.50", "[::1]", "::1", "2001:DB8::1", "example.com", " example.com ", "EXAMPLE.com.", "*.example.com", "", "a b", "1.2.3", "0x7f.1", "xn--bcher-kva.example", "faß.de", "a_b.com", "[1::2::3]", "::ffff:1.2.3.4" })
            items.Add(new JsonObject { ["input"] = "host:" + host, ["isWebUrl"] = false, ["url"] = null, ["host"] = HostNode(host) });
        Common.WriteLines(Path.Combine(outDir, "url-normalizer.json"),
            "tests/AndroidCorpus from WebFilter.Core UrlNormalizer: IsWebUrl, TryNormalize, TryNormalizeHost (input 'host:x' = TryNormalizeHost only)", "cases", items);
    }

    private static JsonNode? HostNode(string text)
    {
        var raw = text.StartsWith("host:", StringComparison.Ordinal) ? text[5..] : text;
        if (!UrlNormalizer.TryNormalizeHost(raw, out var host, out var kind)) return new JsonObject { ["ok"] = false };
        return new JsonObject { ["ok"] = true, ["value"] = host, ["kind"] = KindWire(kind) };
    }

    public static void YouTubeCorpus(string outDir, List<string> urls)
    {
        var items = new List<JsonNode?>();
        foreach (var url in urls.Concat(YouTubeExtras).Distinct(StringComparer.Ordinal))
        {
            var p = YouTubeUrlParser.Parse(url);
            items.Add(new JsonObject
            {
                ["url"] = url,
                ["kind"] = p.Kind == YouTubeUrlKind.NotYouTube ? "not_youtube" : p.Kind.ToString().ToLowerInvariant(),
                ["site"] = p.Site?.ToString().ToLowerInvariant(),
                ["channelId"] = p.ChannelId, ["handle"] = p.Handle, ["customName"] = p.CustomName, ["userName"] = p.UserName,
                ["videoId"] = p.VideoId, ["playlistId"] = p.PlaylistId, ["searchQuery"] = p.SearchQuery, ["channelsOnly"] = p.ChannelsOnly,
                ["isYouTubeHost"] = UrlNormalizer.TryNormalize(url, out var n) && YouTubeUrlParser.IsYouTubeHost(n.Host),
                ["isSignInHost"] = UrlNormalizer.TryNormalize(url, out var n2) && YouTubeUrlParser.IsSignInHost(n2.Host),
            });
        }
        Common.WriteLines(Path.Combine(outDir, "youtube-parse.json"), "tests/AndroidCorpus from WebFilter.Core YouTubeUrlParser.Parse", "cases", items);
    }

    private static readonly string[] YouTubeExtras =
    [
        "https://www.youtube.com/results?search_query=cats&sp=EgIQAg%3D%3D", "https://www.youtube.com/results?search_query=cats&sp=EgIQAg==", "https://www.youtube.com/results?search_query=cats&sp=EgIQAg",
        "https://www.youtube.com/results?search_query=cats&sp=EgIQAQ%253D%253D", "https://www.youtube.com/results?search_query=cats&sp=EgIQAg&sp=EgIQAg", "https://www.youtube.com/results?search_query=%20&sp=EgIQAg",
        "https://www.youtube.com/results?search_query=a+b%20c", "https://www.youtube.com/results?q=a", "https://music.youtube.com/search?q=x", "https://www.youtube.com/results", "https://www.youtube.com/results?search_query=%FF",
        "https://www.youtube.com/watch?list=PL1", "https://www.youtube.com/watch?v=&list=PL1", "https://www.youtube.com/watch?v=a&v=b", "https://www.youtube.com/WATCH?v=a", "https://www.youtube.com/live/abc?list=x",
        "https://www.youtube.com/embed/videoseries?list=PL1", "https://www.youtube.com/embed/", "https://www.youtube.com/shorts/abc", "https://www.youtube.com/shorts", "https://www.youtube.com/channel/UCabc/videos",
        "https://www.youtube.com/c/SomeName", "https://www.youtube.com/user/SomeUser", "https://www.youtube.com/@", "https://www.youtube.com/@Some%20Name", "https://www.youtube.com/%40handle", "https://www.youtube.com/playlist?list=PL1",
        "https://www.youtube.com/playlist", "https://youtu.be/", "https://youtu.be/abc?list=PL2", "https://YOUTUBE.com./watch?v=a", "https://gaming.youtube.com/x", "https://studio.youtube.com/", "https://www.youtube.com/feed/subscriptions",
        "https://accounts.youtube.com/", "https://sub.accounts.youtube.com/x", "https://youtube.com/", "https://www.youtu.be/x", "https://youtube-nocookie.com/embed/abc", "https://www.youtube.com/watch?v=%E0%A4%A",
        "https://www.youtube.com/watch?v=%C3%A9&list=%zz", "https://www.youtube.com/channel/%55Cabc",
    ];

    // ---- patterns and regex ----

    private static readonly (string Pattern, PatternType Type)[] PatternCases =
    [
        ("example.com", PatternType.Domain), ("EXAMPLE.com.", PatternType.Domain), (" example.com ", PatternType.Domain), ("*.example.com", PatternType.Domain), ("", PatternType.Domain),
        ("192.168.1.50", PatternType.Domain), ("[::1]", PatternType.Domain), ("::1", PatternType.Domain), ("0x7f.1", PatternType.Domain), ("bücher.example", PatternType.Domain), ("a b", PatternType.Domain),
        ("*.example.com", PatternType.Wildcard), ("*.EXAMPLE.com.", PatternType.Wildcard), ("example.com", PatternType.Wildcard), ("*.*.com", PatternType.Wildcard), ("*.192.168.1.1", PatternType.Wildcard), ("*.bücher.example", PatternType.Wildcard),
        ("*.", PatternType.Wildcard), ("*.a.b.c.d.e.f.g.h.i", PatternType.Wildcard),
        ("example.com/r/learn", PatternType.Prefix), ("https://example.com/r/learn", PatternType.Prefix), ("HTTP://Example.com/R/Learn?x=1#f", PatternType.Prefix), ("example.com/r/learn/", PatternType.Prefix), ("example.com", PatternType.Prefix),
        ("example.com/", PatternType.Prefix), ("example.com\\a\\b", PatternType.Prefix), ("example.com/a/../b", PatternType.Prefix), ("example.com/%41/ש", PatternType.Prefix), ("*.example.com/x", PatternType.Prefix), ("192.168.1.50/admin", PatternType.Prefix),
        ("[::1]/x", PatternType.Prefix), ("bing.com/images", PatternType.Prefix), ("example.com:8080/x", PatternType.Prefix),
        ("^https?://example\\.com/", PatternType.Regex), ("tracker", PatternType.Regex), ("(?i)TRACKER", PatternType.Regex), ("\\.evil\\.test/", PatternType.Regex), ("^https://[^/]*\\.cdn\\.example\\.net(?::[0-9]+)?/", PatternType.Regex),
        ("(?=a)b", PatternType.Regex), ("(?!a)", PatternType.Regex), ("(?<=a)b", PatternType.Regex), ("(?<!a)b", PatternType.Regex), ("(a)\\1", PatternType.Regex), ("(?>a+)b", PatternType.Regex), ("a++", PatternType.Regex), ("a*+", PatternType.Regex),
        ("a?+", PatternType.Regex), ("a{2}+", PatternType.Regex), ("(?P<n>a)", PatternType.Regex), ("(?<n>a)", PatternType.Regex), ("(?#comment)a", PatternType.Regex), ("[a-z-[aeiou]]", PatternType.Regex), ("\\p{L}+", PatternType.Regex),
        ("\\pL+", PatternType.Regex), ("[[:alpha:]]+", PatternType.Regex), ("a{,3}", PatternType.Regex), ("a{2,3}", PatternType.Regex), ("(", PatternType.Regex), ("[", PatternType.Regex), ("a)", PatternType.Regex), ("*a", PatternType.Regex),
        ("\\", PatternType.Regex), ("\\Z", PatternType.Regex), ("\\z", PatternType.Regex), ("\\A", PatternType.Regex), ("\\G", PatternType.Regex), ("\\k<n>", PatternType.Regex), ("(?i)a(?-i)b", PatternType.Regex), ("(?s).", PatternType.Regex),
        ("(?m)^a$", PatternType.Regex), ("(?x) a b", PatternType.Regex), ("(?n)(a)", PatternType.Regex), ("\\d+", PatternType.Regex), ("\\w+\\.test", PatternType.Regex), ("\\bfoo\\b", PatternType.Regex), ("[\\w-]+", PatternType.Regex),
        ("^\\s*$", PatternType.Regex), ("é", PatternType.Regex), ("É", PatternType.Regex), ("ß", PatternType.Regex), ("İ", PatternType.Regex), ("a.c", PatternType.Regex), ("a$", PatternType.Regex), ("(a|b)+c", PatternType.Regex),
        ("(?:a|b)*?c", PatternType.Regex), ("\\u0061", PatternType.Regex), ("\\x61", PatternType.Regex), ("\\e", PatternType.Regex), ("\\cA", PatternType.Regex), ("[^]a]", PatternType.Regex), ("[]a]", PatternType.Regex), ("a{99999}", PatternType.Regex),
        ("\\Qa.b\\E", PatternType.Regex), ("\\h", PatternType.Regex), ("\\R", PatternType.Regex), ("[a&&b]", PatternType.Regex), ("(?<n>a)\\k<n>", PatternType.Regex), ("(?'n'a)", PatternType.Regex),
        ("(?:a)(?:b)", PatternType.Regex), ("x*", PatternType.Regex), ("^", PatternType.Regex), ("", PatternType.Regex), ("  ", PatternType.Regex),
    ];

    public static void PatternCorpus(string outDir, List<string> urls)
    {
        // A fixed set of URLs the patterns are matched against: a slice of the corpus plus URLs written for these patterns.
        var matchUrls = new List<string>
        {
            "https://example.com/", "https://www.example.com/r/learn", "https://example.com/r/learn/x?q=1", "https://example.com/r/learnmore", "https://example.com/R/LEARN", "https://example.com/r/learn?x", "https://notexample.com/",
            "https://example.com.other.net/", "https://a.b.example.com/", "http://example.com:8080/x", "https://sub.cdn.example.net/a", "https://cdn.example.net/a", "https://x.evil.test/a", "https://evil.test/a", "https://tracker.example/",
            "https://www.TRACKER.example/", "http://192.168.1.50/admin", "http://192.168.1.50/admin/x", "http://192.168.1.51/", "http://[::1]/x", "http://[::1]/", "https://bücher.example/a", "https://sub.bücher.example/", "https://bing.com/images/search",
            "https://www.bing.com/images", "https://bing.com/imagesx", "https://example.com/a/b", "https://example.com/b", "https://example.com/%41/%D7%A9", "https://example.com/A/ש", "https://example.com:8080/x", "https://example.com/x/y",
            "https://example.com/é", "https://example.com/É", "https://example.com/ß", "https://example.com/SS", "https://example.com/i", "https://example.com/abc", "https://example.com/a+b", "https://example.com/foo bar", "https://example.com/?q=foo",
            "https://example.com/a.b", "https://example.com/a\nb", "https://example.com/a%0Ab", "https://example.com/12", "https://example.com/١٢", "https://example.com/x_y", "https://example.com/é1", "https://example.com/aaaa", "https://example.com/aa",
        };
        matchUrls.AddRange(urls.Where((_, i) => i % 5 == 0).Take(80));
        matchUrls = matchUrls.Distinct(StringComparer.Ordinal).ToList();
        var parsed = matchUrls.Select(u => UrlNormalizer.TryNormalize(u, out var n) ? n : null).ToList();

        var items = new List<JsonNode?>();
        foreach (var (pattern, type) in PatternCases)
        {
            var ok = PatternMatcher.TryCompile(pattern, type, out var compiled, out _);
            var rule = new Rule("x", null, pattern, type, RuleAction.Block);
            var validation = RuleValidator.Validate(rule);
            var item = new JsonObject
            {
                ["pattern"] = pattern, ["type"] = type.ToString().ToLowerInvariant(), ["compiles"] = ok, ["validates"] = validation is null,
                ["canonical"] = ok ? compiled!.Canonical : null,
            };
            if (ok)
            {
                var matches = new JsonArray();
                for (var i = 0; i < parsed.Count; i++)
                {
                    if (parsed[i] is { } url && compiled!.Matches(url, out var spec))
                        matches.Add(new JsonArray(i, spec.Tier, spec.Labels, spec.PathLength));
                }
                item["matches"] = matches;
            }
            items.Add(item);
        }
        Common.WriteLines(Path.Combine(outDir, "patterns.json"),
            "tests/AndroidCorpus from WebFilter.Core PatternMatcher.TryCompile, RuleValidator.Validate and CompiledPattern.Matches. matches = [urlIndex, tier, labels, pathLength]",
            "cases", items, new JsonObject { ["urls"] = new JsonArray(matchUrls.Select(u => (JsonNode?)JsonValue.Create(u)).ToArray()) });
    }

    // ---- request names and target keys ----

    public static void NamesCorpus(string outDir)
    {
        var titles = new[]
        {
            null, "", "  ", "NASA", "  NASA  Kids \t TV ", "a\u200Eb\u202Ec", "a\u200Db\u200Cc", "line\nbreak\u0007bell", new string('x', 100), new string('x', 101), new string('y', 99) + " z", new string('é', 150),
            "שלום עולם", "a\u00A0b", "a\u2003b", "\u0085", "a\uFEFFb", "emoji 👍🏽 ok", "a\u00ADb",
        };
        var handles = new[]
        {
            null, "", " ", "@", "@a", "a", "@Name", "Name", "@na me", "@na.me_1-x", "@na·me", "@שלום", "@a!", "@" + new string('a', 100), "@" + new string('a', 101), " @Trim ", "@İstanbul", "@ΑΒΓ", "@a\u0301", "@a‿b", "@１２３", "@a+b", "@a/b", "@a@b",
        };
        var items = new List<JsonNode?>();
        foreach (var t in titles) items.Add(new JsonObject { ["fn"] = "title", ["input"] = t, ["output"] = RequestNames.Title(t) });
        foreach (var t in titles) items.Add(new JsonObject { ["fn"] = "searchQuery", ["input"] = t, ["output"] = RequestNames.SearchQuery(t) });
        foreach (var h in handles) items.Add(new JsonObject { ["fn"] = "handle", ["input"] = h, ["output"] = RequestNames.Handle(h) });
        var date = new DateOnly(2026, 11, 1);
        var targets = new (RequestKind, string)[]
        {
            (RequestKind.Url, "https://www.Example.com/a"), (RequestKind.Url, "https://example.com"), (RequestKind.Url, "https://www.www.example.com/"), (RequestKind.Url, "http://[::1]/"), (RequestKind.Url, "not a url"), (RequestKind.Url, "Not.A.URL"),
            (RequestKind.Url, "https://bücher.example/x"), (RequestKind.Url, "http://192.168.1.50/"), (RequestKind.YouTube, "UCabcDEF"), (RequestKind.App, "C:\\Games\\Minecraft\\MINECRAFT.exe"), (RequestKind.App, "Com.Example.Reader"),
            (RequestKind.Time, ""), (RequestKind.Time, "ignored"),
        };
        foreach (var (kind, target) in targets)
            items.Add(new JsonObject { ["fn"] = "targetKey", ["kind"] = kind.ToString().ToLowerInvariant(), ["input"] = target, ["date"] = "2026-11-01", ["output"] = HubCore.TargetKeyFor(kind, target, date) });
        Common.WriteLines(Path.Combine(outDir, "request-names.json"), "tests/AndroidCorpus from WebFilter.Core RequestNames and HubCore.TargetKeyFor", "cases", items);
    }

    // ---- time ----

    private static MemberTimeRules Rules(string zoneId, params (int[] Days, int Start, int End)[] schedules) =>
        new(schedules.Select(s => new Schedule("m", s.Days.Select(d => (DayOfWeek)d).ToHashSet(), s.Start, s.End)).ToList(),
            [new DailyLimit("m", new HashSet<DayOfWeek> { DayOfWeek.Sunday, DayOfWeek.Monday, DayOfWeek.Tuesday, DayOfWeek.Wednesday, DayOfWeek.Thursday }, 120),
             new DailyLimit("m", new HashSet<DayOfWeek> { DayOfWeek.Friday, DayOfWeek.Saturday }, 90)]);

    public static void TimeCorpus(string outDir)
    {
        var items = new List<JsonNode?>();
        var allDays = new[] { 0, 1, 2, 3, 4, 5, 6 };
        var ruleSets = new Dictionary<string, MemberTimeRules>
        {
            ["windows"] = Rules("", (new[] { 0, 1, 2, 3, 4 }, 15 * 60, 19 * 60), (new[] { 5 }, 9 * 60, 13 * 60), (new[] { 5 }, 16 * 60, 20 * 60), (new[] { 6 }, 9 * 60, 20 * 60)),
            ["all-day"] = Rules("", (allDays, 0, 1440)),
            ["night"] = Rules("", (allDays, 0, 180), (allDays, 1380, 1440)),
            ["none"] = new MemberTimeRules([], [new DailyLimit("m", allDays.Select(d => (DayOfWeek)d).ToHashSet(), 60)]),
            ["unlimited"] = new MemberTimeRules([new Schedule("m", allDays.Select(d => (DayOfWeek)d).ToHashSet(), 600, 700)], []),
            ["touching"] = Rules("", (allDays, 600, 700), (allDays, 700, 800), (allDays, 790, 900)),
        };
        var rulesNode = new JsonObject();
        foreach (var (name, r) in ruleSets)
            rulesNode[name] = new JsonObject
            {
                ["schedules"] = new JsonArray(r.Schedules.Select(s => (JsonNode?)new JsonObject { ["days"] = new JsonArray(s.Days.Select(d => (JsonNode?)JsonValue.Create((int)d)).Order(new NodeInt()).ToArray()), ["start"] = s.StartMinute, ["end"] = s.EndMinute }).ToArray()),
                ["limits"] = new JsonArray(r.Limits.Select(l => (JsonNode?)new JsonObject { ["days"] = new JsonArray(l.Days.Select(d => (JsonNode?)JsonValue.Create((int)d)).Order(new NodeInt()).ToArray()), ["minutes"] = l.Minutes }).ToArray()),
            };

        // Instants around the transitions of three zones, and ordinary days.
        var instants = new (string Zone, string Local)[]
        {
            ("Asia/Jerusalem", "2026-10-24T23:30"), ("Asia/Jerusalem", "2026-10-25T00:00"), ("Asia/Jerusalem", "2026-10-25T00:59"), ("Asia/Jerusalem", "2026-10-25T14:00"), ("Asia/Jerusalem", "2026-10-25T16:30"), ("Asia/Jerusalem", "2026-10-25T23:59"),
            ("Asia/Jerusalem", "2026-03-27T00:30"), ("Asia/Jerusalem", "2026-03-27T09:30"), ("Asia/Jerusalem", "2026-03-27T16:30"), ("Asia/Jerusalem", "2026-03-28T10:00"), ("Asia/Jerusalem", "2026-11-01T14:59"), ("Asia/Jerusalem", "2026-11-01T15:00"),
            ("Asia/Jerusalem", "2026-11-01T18:59"), ("Asia/Jerusalem", "2026-11-01T19:00"), ("Asia/Jerusalem", "2026-11-06T12:59"), ("Asia/Jerusalem", "2026-11-06T13:00"), ("Asia/Jerusalem", "2026-11-06T16:00"), ("Asia/Jerusalem", "2026-11-07T10:00"),
            ("America/New_York", "2026-11-01T00:30"), ("America/New_York", "2026-11-01T03:00"), ("America/New_York", "2026-03-08T12:00"), ("America/New_York", "2026-03-08T23:30"), ("America/New_York", "2026-11-02T15:30"),
            ("Pacific/Auckland", "2026-09-27T12:00"), ("Pacific/Auckland", "2026-04-05T12:00"), ("Pacific/Auckland", "2026-11-02T15:30"), ("UTC", "2026-11-01T15:30"), ("Asia/Kolkata", "2026-11-01T15:30"), ("Australia/Lord_Howe", "2026-04-05T12:00"),
        };
        var usedValues = new[] { 0, 60, 89, 90, 110, 119, 120, 200 };
        var grantSets = new (string Name, int Extra, int? Start, int? End)?[] { null, ("extra", 30, null, null), ("window", 30, 20 * 60, 20 * 60 + 30) };
        foreach (var (zoneId, local) in instants)
        {
            var zone = TimeZoneInfo.FindSystemTimeZoneById(zoneId);
            var now = ToInstant(DateTime.Parse(local, CultureInfo.InvariantCulture), zone);
            var date = TimeCalculator.LocalDate(now, zone);
            foreach (var (rname, rules) in ruleSets)
            {
                foreach (var used in usedValues)
                {
                    foreach (var g in grantSets)
                    {
                        var grants = g is { } gg ? new List<TimeGrant> { new(date, gg.Extra, gg.Start, gg.End), new(date.AddDays(-1), 500, 0, 1440) } : [];
                        var s = TimeCalculator.Evaluate(new TimeQuery(rules, zone, now, used, grants));
                        items.Add(new JsonObject
                        {
                            ["fn"] = "evaluate", ["zone"] = zoneId, ["now"] = Common.Iso(now), ["rules"] = rname, ["used"] = used,
                            ["grants"] = new JsonArray(grants.Select(x => (JsonNode?)new JsonObject { ["localDate"] = x.LocalDate.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), ["extra"] = x.ExtraMinutes, ["tempStart"] = x.TempWindowStart, ["tempEnd"] = x.TempWindowEnd }).ToArray()),
                            ["state"] = s.State.ToString(), ["limit"] = s.LimitMinutes, ["remaining"] = s.RemainingMinutes, ["windowEnds"] = s.WindowEndsAtMinute, ["inWindow"] = s.InWindow,
                        });
                    }
                }
                foreach (var minutes in new[] { 1, 15, 30, 120, 600 })
                {
                    var existing = new List<TimeGrant> { new(date, 10, 22 * 60, 22 * 60 + 20) };
                    var grant = TimeCalculator.CreateExtension(rules, zone, now, minutes, existing);
                    items.Add(new JsonObject
                    {
                        ["fn"] = "extension", ["zone"] = zoneId, ["now"] = Common.Iso(now), ["rules"] = rname, ["minutes"] = minutes,
                        ["existing"] = new JsonArray(existing.Select(x => (JsonNode?)new JsonObject { ["localDate"] = x.LocalDate.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), ["extra"] = x.ExtraMinutes, ["tempStart"] = x.TempWindowStart, ["tempEnd"] = x.TempWindowEnd }).ToArray()),
                        ["localDate"] = grant.LocalDate.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), ["extra"] = grant.ExtraMinutes, ["tempStart"] = grant.TempWindowStart, ["tempEnd"] = grant.TempWindowEnd,
                    });
                }
            }
            items.Add(new JsonObject
            {
                ["fn"] = "day", ["zone"] = zoneId, ["now"] = Common.Iso(now),
                ["localDate"] = date.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), ["minuteOfDay"] = TimeCalculator.LocalMinuteOfDay(now, zone),
                ["nextMidnight"] = TimeCalculator.NextLocalMidnight(now, zone).ToUnixTimeSeconds(),
            });
        }
        // Ledger: minutes across a day, two devices, an end-of-minute credit boundary, and a transition day.
        foreach (var (zoneId, local) in new[] { ("Asia/Jerusalem", "2026-10-25T12:00"), ("Asia/Jerusalem", "2026-03-27T12:00"), ("Asia/Jerusalem", "2026-11-01T12:00"), ("America/New_York", "2026-11-01T12:00") })
        {
            var zone = TimeZoneInfo.FindSystemTimeZoneById(zoneId);
            var noon = ToInstant(DateTime.Parse(local, CultureInfo.InvariantCulture), zone);
            var date = TimeCalculator.LocalDate(noon, zone);
            var dayStart = Days.StartOfLocalDay(date, zone);
            var next = Days.StartOfLocalDay(date.AddDays(1), zone);
            var marks = new List<(string Device, DateTimeOffset At)>();
            foreach (var offset in new[] { -61, -60, -1, 0, 1, 30, 59, 60, 61, 120, 600, 1380, 1439 })
            {
                marks.Add(("a", dayStart.AddMinutes(offset).AddSeconds(offset % 7)));
                if (offset % 2 == 0) marks.Add(("b", dayStart.AddMinutes(offset).AddSeconds(5)));
            }
            marks.Add(("a", next.AddMinutes(-1))); marks.Add(("b", next)); marks.Add(("a", next.AddSeconds(-30)));
            var ledger = new UsageLedger();
            foreach (var (device, at) in marks) ledger.Mark("m", device, at);
            foreach (var asOfOffset in new[] { 0, 1, 59, 60, 61, 700, 1440, 1500, 2000, -10 })
            {
                var asOf = dayStart.AddMinutes(asOfOffset).AddSeconds(asOfOffset == 59 ? 30 : 0);
                items.Add(new JsonObject
                {
                    ["fn"] = "ledger", ["zone"] = zoneId, ["date"] = date.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), ["asOf"] = Common.Iso(asOf),
                    ["marks"] = new JsonArray(marks.Select(m => (JsonNode?)new JsonArray(m.Device, Common.Iso(m.At))).ToArray()),
                    ["credited"] = ledger.CreditedMinutes("m", date, zone, asOf),
                });
            }
        }
        Common.WriteLines(Path.Combine(outDir, "time.json"),
            "tests/AndroidCorpus from WebFilter.Core TimeCalculator.Evaluate/CreateExtension/NextLocalMidnight and UsageLedger.CreditedMinutes. Days: 0 = Sunday",
            "cases", items, new JsonObject { ["rules"] = rulesNode });
    }

    private sealed class NodeInt : IComparer<JsonNode?>
    {
        public int Compare(JsonNode? x, JsonNode? y) => x!.GetValue<int>().CompareTo(y!.GetValue<int>());
    }

    /// <summary>A local time as the scenario runner reads it (.NET's GetUtcOffset of an unspecified time).</summary>
    public static DateTimeOffset ToInstant(DateTime local, TimeZoneInfo zone) =>
        new(DateTime.SpecifyKind(local, DateTimeKind.Unspecified), zone.GetUtcOffset(DateTime.SpecifyKind(local, DateTimeKind.Unspecified)));
}

/// <summary>TimeCalculator.StartOfLocalDay is internal to Core; the corpus tool needs the same rule for ledger days.</summary>
internal static class Days
{
    public static DateTimeOffset StartOfLocalDay(DateOnly date, TimeZoneInfo zone)
    {
        var midnight = date.ToDateTime(TimeOnly.MinValue);
        if (zone.IsAmbiguousTime(midnight)) return new DateTimeOffset(midnight, zone.GetAmbiguousTimeOffsets(midnight).Max());
        while (zone.IsInvalidTime(midnight)) midnight = midnight.AddMinutes(1);
        return new DateTimeOffset(midnight, zone.GetUtcOffset(midnight));
    }
}
