using System.Text.Json.Nodes;
using WebFilter.Core.Decisions;
using WebFilter.Core.Engine;
using WebFilter.Core.Model;
using WebFilter.Core.Time;
using WebFilter.Core.Urls;

namespace AndroidCorpus;

/// <summary>
/// (settings state, member or account, input, instant) to the real engine's decision. The states are hub snapshots in the
/// wire format, so the Kotlin side loads them with its own DTOs and mappers.
/// </summary>
internal static class DecisionCorpus
{
    private sealed record State(string Name, FamilyConfig Config, Dictionary<string, MemberRuntime> Runtime, UsageLedger Usage, string Zone)
    {
        public PolicyView View() => new(Config, Runtime, Usage, new Dictionary<string, DateTimeOffset>());
    }

    private static readonly string[] Instants =
    [
        "2026-11-01T16:00:00+02:00", // Sunday, inside every window
        "2026-11-01T17:30:00+02:00", // Sunday, noa's limit is spent in the third state
        "2026-11-01T22:30:00+02:00", // Sunday, outside both windows
        "2026-11-06T09:30:00+02:00", // Friday morning: noa's first Friday window
        "2026-11-01T17:00:00+02:00", // a rule expires exactly now
    ];

    public static void Write(string outDir, List<string> allUrls)
    {
        var states = BuildStates();
        var urls = allUrls.Concat(RuleUrls).Distinct(StringComparer.Ordinal).ToList();
        var pages = Inputs.ScenarioObjects("page").Select(p => (Url: p["url"]!.GetValue<string>(), Channel: p["channelId"]?.GetValue<string>(), Handle: p["handle"]?.GetValue<string>()))
            .Concat(ExtraPages).Distinct().ToList();
        var apps = Inputs.ScenarioObjects("app").Select(a => (Path: a["path"]?.GetValue<string>(), Package: a["package"]?.GetValue<string>(), Publisher: a["publisher"]?.GetValue<string>()))
            .Concat(ExtraApps).Distinct().ToList();
        var members = new[] { "noa", "yoav", "dana", "savta" };

        var cases = new List<JsonNode?>();
        void Url(State s, string at, string member, string url) => cases.Add(Case(s, at, "url", member, new JsonObject { ["url"] = url }, UrlDecide(s, at, member, url)));

        // Every URL for the rich state at the first instant; a thinner slice for the rest.
        var rich = states["s1"];
        foreach (var url in urls) foreach (var m in members) Url(rich, Instants[0], m, url);
        var combos = new (string State, string At)[]
        {
            ("s0", Instants[0]), ("s0", Instants[2]), ("s1", Instants[2]), ("s1", Instants[3]), ("s1", Instants[4]), ("s2", Instants[0]), ("s2", Instants[1]), ("s2", Instants[2]), ("s2", Instants[3]),
        };
        foreach (var (stateName, at) in combos)
            foreach (var m in members)
                foreach (var url in urls.Where((_, i) => i % 5 == (stateName.Length + at.Length + m.Length) % 5)) Url(states[stateName], at, m, url);

        // The parents' baseline and unlinked accounts, on the rich and base states.
        foreach (var s in new[] { states["s0"], states["s1"] })
        {
            foreach (var url in urls.Where((_, i) => i % 2 == 0))
            {
                foreach (var m in new string?[] { null, "dana", "savta" })
                    cases.Add(Case(s, Instants[0], "baseline", m, new JsonObject { ["url"] = url }, Wire(Decider.Baseline(s.View(), m, url, Common.At(Instants[0])))));
                cases.Add(Case(s, Instants[0], "unlinked", null, new JsonObject { ["url"] = url }, Wire(Decider.UnlinkedUrl(s.View(), url, Common.At(Instants[0])))));
            }
        }
        var noAdult = states["s3"];
        foreach (var url in urls.Where((_, i) => i % 3 == 0))
            cases.Add(Case(noAdult, Instants[0], "baseline", "dana", new JsonObject { ["url"] = url }, Wire(Decider.Baseline(noAdult.View(), "dana", url, Common.At(Instants[0])))));

        // The native host's own answer when the service is down.
        foreach (var s in new[] { states["s1"], states["s0"] })
        {
            foreach (var (memberId, isAdmin) in new (string?, bool)[] { (null, true), (null, false), ("noa", false), ("yoav", false), ("dana", false), ("dana", true) })
            {
                var account = new DeviceAccount("acc", "acc", memberId, isAdmin);
                foreach (var present in new[] { true, false })
                    foreach (var url in urls.Where((_, i) => i % 4 == 1))
                    {
                        var now = Common.At(Instants[0]);
                        var cache = present ? Decider.ProfileFor(s.Config, account, now) : null;
                        cases.Add(Case(s, Instants[0], "failClosed", memberId, new JsonObject { ["url"] = url, ["isAdmin"] = isAdmin, ["cache"] = present }, Wire(Decider.FailClosed(account, cache, url))));
                    }
            }
        }

        foreach (var s in states.Values.Where(s => s.Name != "s3"))
            foreach (var at in Instants)
                foreach (var m in members)
                    foreach (var page in pages)
                        cases.Add(Case(s, at, "youtube", m,
                            new JsonObject { ["url"] = page.Url, ["channelId"] = page.Channel, ["handle"] = page.Handle },
                            Wire(Decider.YouTube(s.View(), m, new YouTubePage(page.Url, page.Channel, page.Handle), Common.At(at)))));

        foreach (var s in states.Values.Where(s => s.Name != "s3"))
            foreach (var at in Instants)
                foreach (var m in members)
                    foreach (var app in apps)
                        cases.Add(Case(s, at, "app", m,
                            new JsonObject { ["path"] = app.Path, ["package"] = app.Package, ["publisher"] = app.Publisher },
                            Wire(Decider.App(s.View(), m, new AppIdentity(app.Path, app.Package, app.Publisher), Common.At(at)))));

        // Time: the status and whether a heartbeat counts.
        foreach (var s in states.Values.Where(s => s.Name != "s3"))
            foreach (var at in Instants)
                foreach (var m in members)
                {
                    var now = Common.At(at);
                    var status = Decider.Time(s.View(), m, now);
                    var node = new JsonObject
                    {
                        ["state"] = status.State.ToString(), ["used"] = status.UsedMinutes, ["limit"] = status.LimitMinutes, ["remaining"] = status.RemainingMinutes,
                        ["windowEnds"] = status.WindowEndsAtMinute, ["inWindow"] = status.InWindow, ["counts"] = Decider.CountsTowardsTime(s.View(), m, now),
                    };
                    cases.Add(new JsonObject { ["b"] = s.Name, ["at"] = at, ["kind"] = "time", ["member"] = m, ["input"] = new JsonObject(), ["time"] = node });
                }

        var snapshots = new JsonObject();
        foreach (var (name, s) in states) snapshots[name] = Common.ToNode(Common.ToSnapshotDto(s.Config, s.Zone, s.Runtime, s.Usage, version: 7));
        Common.WriteLines(Path.Combine(outDir, "decisions.json"),
            "tests/AndroidCorpus from WebFilter.Core Decider.Url/Baseline/UnlinkedUrl/FailClosed/YouTube/App/Time. b = state in snapshots (hub snapshot DTO)",
            "cases", cases, new JsonObject { ["snapshots"] = snapshots });
    }

    private static JsonObject UrlDecide(State s, string at, string member, string url) => Wire(Decider.Url(s.View(), member, url, Common.At(at)));

    private static JsonObject Wire(DecisionResult r) => new()
    {
        ["decision"] = r.Decision switch { Decision.Allow => "allow", Decision.Block => "block", Decision.Redirect => "redirect", _ => "not_applicable" },
        ["reason"] = r.Reason.ToWire(),
        ["ruleId"] = r.RuleId,
    };

    private static JsonObject Case(State s, string at, string kind, string? member, JsonObject input, JsonObject expected) => new()
    {
        ["b"] = s.Name, ["at"] = at, ["kind"] = kind, ["member"] = member, ["input"] = input, ["expected"] = expected,
    };

    // ---- states ----

    private static Dictionary<string, State> BuildStates()
    {
        var baseBundle = Common.LoadFixtureBundle("family-base");
        State Make(string name, Action<FamilyConfig>? edit = null, Action<Dictionary<string, MemberRuntime>, UsageLedger>? state = null, WebFilter.Contracts.Hub.FamilyBundle? bundle = null)
        {
            var config = Common.ToConfig(bundle ?? baseBundle);
            edit?.Invoke(config);
            var runtime = new Dictionary<string, MemberRuntime>();
            var usage = new UsageLedger();
            state?.Invoke(runtime, usage);
            return new State(name, config, runtime, usage, baseBundle.TimeZone);
        }

        void Rich(FamilyConfig c)
        {
            c.Categories["adult"] = ["adult-site.example", "xxx.example"];
            c.Categories["ai-chat"] = ["chat.example", "ai.example"];
            c.MemberCategories.Add(new MemberCategory("yoav", "ai-chat", RuleAction.Block));
            c.Members[c.Members.FindIndex(m => m.Id == "yoav")] = c.Member("yoav") with { BlockImageSearch = true, YouTubeChannelSearch = true };
            c.Members[c.Members.FindIndex(m => m.Id == "noa")] = c.Member("noa") with { BlockImageSearch = true, YouTubeChannelSearch = true };
            var expires = Common.At("2026-11-01T17:00:00+02:00");
            c.Rules.AddRange(
            [
                new Rule("g-wild", null, "*.cdn.example.net", PatternType.Wildcard, RuleAction.Allow),
                new Rule("g-docs", null, "example.org/docs", PatternType.Prefix, RuleAction.Allow, AlwaysAllowed: true),
                new Rule("g-evil", null, "\\.evil\\.test/", PatternType.Regex, RuleAction.Block),
                new Rule("g-blocked", null, "blocked.example", PatternType.Domain, RuleAction.Block),
                new Rule("g-temp", null, "temp.example", PatternType.Domain, RuleAction.Allow, ExpiresAt: expires),
                new Rule("g-adult-ok", null, "adult-site.example/safe", PatternType.Prefix, RuleAction.Allow),
                new Rule("g-ip", null, "192.168.1.1", PatternType.Domain, RuleAction.Allow),
                new Rule("y-news", "yoav", "news.example", PatternType.Domain, RuleAction.Allow),
                new Rule("y-ads", "yoav", "news.example/ads", PatternType.Prefix, RuleAction.Block),
                new Rule("y-ip", "yoav", "192.168.1.50", PatternType.Domain, RuleAction.Allow),
                new Rule("y-idn", "yoav", "bücher.example", PatternType.Domain, RuleAction.Allow),
                new Rule("y-tracker", "yoav", "(?i)tracker", PatternType.Regex, RuleAction.Block),
                new Rule("y-always", "yoav", "school.example", PatternType.Domain, RuleAction.Allow, AlwaysAllowed: true),
                new Rule("n-pbs", "noa", "pbskids.org", PatternType.Domain, RuleAction.Allow),
                new Rule("n-bad", "noa", "bad.pbskids.org", PatternType.Domain, RuleAction.Block),
                new Rule("n-math", "noa", "worksheets.example/math/grade2", PatternType.Prefix, RuleAction.Allow),
                new Rule("n-tie", "noa", "tie.example", PatternType.Domain, RuleAction.Allow),
                new Rule("n-tie2", "noa", "tie.example", PatternType.Domain, RuleAction.Block),
                new Rule("d-adult-ok", "dana", "adult-site.example/okay", PatternType.Prefix, RuleAction.Allow),
                new Rule("d-block", "dana", "dana-blocked.example", PatternType.Domain, RuleAction.Block),
                new Rule("d-expired", "dana", "old.example", PatternType.Domain, RuleAction.Allow, ExpiresAt: Common.At("2026-10-01T00:00:00+02:00")),
            ]);
            c.AppRules.AddRange(
            [
                new AppRule("a-pkg-game", "yoav", AppMatchType.Package, "com.example.game", RuleAction.Allow),
                new AppRule("a-pkg-school", null, AppMatchType.Package, "com.example.school", RuleAction.Allow, AlwaysAllowed: true),
                new AppRule("a-pkg-block", "noa", AppMatchType.Package, "com.example.chat", RuleAction.Block),
                new AppRule("a-pkg-allow-too", "noa", AppMatchType.Package, "com.example.chat", RuleAction.Allow),
                new AppRule("a-pub", null, AppMatchType.Publisher, "Example Publisher", RuleAction.Allow),
                new AppRule("a-temp", "noa", AppMatchType.Package, "com.example.temp", RuleAction.Allow, ExpiresAt: Common.At("2026-11-01T17:00:00+02:00")),
            ]);
            c.YouTubeChannels.Add(new YouTubeChannel("UCglobal000000000000001", "@globalchan", "Global", null, RuleAction.Allow));
            c.SupportedBrowsers.Add("com.android.chrome");
        }

        void Runtime(Dictionary<string, MemberRuntime> runtime, UsageLedger usage)
        {
            runtime["yoav"] = new MemberRuntime
            {
                HomeworkUntil = Common.At("2026-11-01T18:00:00+02:00"),
                Grants = [new TimeGrant(new DateOnly(2026, 11, 1), 30, 21 * 60 + 30, 23 * 60)],
            };
            runtime["noa"] = new MemberRuntime { PausedUntil = Common.At("2026-11-01T16:30:00+02:00") };
            var noon = Common.At("2026-11-01T15:00:00+02:00");
            for (var i = 0; i < 120; i++) usage.Mark("noa", "pc-kids", noon.AddMinutes(i));
            var yoav = Common.At("2026-11-01T14:00:00+02:00");
            for (var i = 0; i < 70; i++) { usage.Mark("yoav", "pc-kids", yoav.AddMinutes(i)); usage.Mark("yoav", "laptop-yoav", yoav.AddMinutes(i + 30)); }
        }

        var s0 = Make("s0");
        var s1 = Make("s1", Rich);
        var s2 = Make("s2", Rich, Runtime);
        var s3 = Make("s3", Rich, null, baseBundle with { Baseline = new WebFilter.Contracts.Hub.BaselineDto(BlockAdult: false) });
        return new Dictionary<string, State> { ["s0"] = s0, ["s1"] = s1, ["s2"] = s2, ["s3"] = s3 };
    }

    private static readonly string[] RuleUrls =
    [
        "https://a.cdn.example.net/x", "https://cdn.example.net/x", "https://example.org/docs", "https://example.org/docs/a", "https://example.org/docsx", "https://x.evil.test/a", "https://evil.test/a", "https://blocked.example/",
        "https://www.blocked.example/a", "https://temp.example/", "https://adult-site.example/", "https://adult-site.example/safe/a", "https://adult-site.example/okay", "https://sub.xxx.example/", "http://192.168.1.1/", "http://192.168.1.2/",
        "http://192.168.1.50/", "http://192.168.1.50:8080/x", "http://[::1]/", "https://news.example/", "https://news.example/ads", "https://news.example/ads/x", "https://news.example/adsx", "https://xn--bcher-kva.example/",
        "https://bücher.example/", "https://Tracker.example/", "https://x.example/trackers", "https://school.example/", "https://pbskids.org/", "https://bad.pbskids.org/x", "https://www.pbskids.org/", "https://worksheets.example/math/grade2",
        "https://worksheets.example/math/grade2/p", "https://worksheets.example/math/grade2b", "https://tie.example/", "https://dana-blocked.example/", "https://old.example/", "https://chat.example/", "https://sub.ai.example/",
        "https://www.google.com/search?q=cats&udm=2", "https://www.google.com/search?udm=50", "https://www.google.com/search?q=a&udm=50&x=1", "https://www.google.co.il/imghp", "https://google.com/search?tbm=isch", "https://www.google.com/search?q=cats",
        "https://www.google.com/search?q=udm%3D2", "https://lens.google.com/x", "https://www.bing.com/images/search?q=a", "https://duckduckgo.com/?q=a&iax=images", "https://yandex.ru/images/", "https://www.youtube.com/watch?v=x",
        "https://accounts.youtube.com/x", "https://www.youtube.com/", "https://youtu.be/abc", "https://mashov.info/", "https://www.mashov.info/a", "https://khanacademy.org/", "https://www.instagram.com/", "https://roblox.com/",
        "https://scratch.mit.edu/projects/1", "https://example.com/", "https://unknown.example/", "https://xn--a.example/", "https://exa mple.com/", "chrome://settings", "about:blank", "ftp://example.com/", "https://",
    ];

    private static readonly (string Url, string? Channel, string? Handle)[] ExtraPages =
    [
        ("https://www.youtube.com/watch?v=v1", "UCkhanKids00000000000001", null), ("https://www.youtube.com/watch?v=v1", "UCgamerX0000000000000003", null), ("https://www.youtube.com/watch?v=v1", null, "@khankids-sim"),
        ("https://www.youtube.com/watch?v=v1", null, "@KHANKIDS-SIM"), ("https://www.youtube.com/@khankids-sim", null, null), ("https://www.youtube.com/@globalchan", null, null), ("https://www.youtube.com/channel/UCglobal000000000000001", null, null),
        ("https://www.youtube.com/channel/UCkhanKids00000000000001/videos", null, null), ("https://www.youtube.com/", null, null), ("https://www.youtube.com/results?search_query=cats", null, null),
        ("https://www.youtube.com/results?search_query=cats&sp=EgIQAg%253D%253D", null, null), ("https://m.youtube.com/results?search_query=cats&sp=EgIQAg%253D%253D", null, null), ("https://music.youtube.com/search?q=cats", null, null),
        ("https://www.youtube.com/results", null, null), ("https://www.youtube.com/playlist?list=PL1", null, null), ("https://www.youtube.com/feed/subscriptions", null, null), ("https://www.youtube.com/watch?v=v2", null, null),
        ("https://www.youtube.com/shorts/abc", null, null), ("https://www.youtube.com/embed/abc", "UCsesame0000000000000002", null), ("https://example.com/", null, null), ("https://accounts.youtube.com/x", null, null),
    ];

    private static readonly (string? Path, string? Package, string? Publisher)[] ExtraApps =
    [
        (null, "com.example.game", null), (null, "COM.EXAMPLE.GAME", null), (null, "com.example.school", null), (null, "com.example.chat", null), (null, "com.example.temp", null), (null, "com.example.unknown", null),
        (null, null, "Example Publisher"), (null, null, "example publisher"), (null, "com.android.chrome", null), ("com.android.chrome", null, null), ("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe", null, null),
        ("C:\\Games\\Minecraft\\minecraft.exe", null, null), ("c:\\games\\minecraft\\MINECRAFT.EXE", null, null), (null, "Microsoft.MinecraftUWP_8wekyb3d8bbwe", null), (null, "microsoft.minecraftuwp_8wekyb3d8bbwe", null),
        ("C:\\Program Files\\SchoolApp\\schoolapp.exe", "com.example.game", "Example Publisher"),
    ];
}
