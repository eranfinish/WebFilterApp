using System.Text.Json;
using System.Text.Json.Nodes;
using AndroidCorpus;
using WebFilter.Contracts.Hub;

// Writes the differential corpus and the golden DTO files for the Kotlin engine from the real C# Core.
// dotnet run --project tests/AndroidCorpus [outputRoot]   (default: src/android/core/src/test/resources)
var corpus = args.Length > 0 ? Path.Combine(args[0], "corpus") : Common.OutCorpus;
var golden = args.Length > 0 ? Path.Combine(args[0], "golden") : Common.OutGolden;

var urls = UnitCorpora.AllUrls();
UnitCorpora.UrlNormalizerCorpus(corpus, urls);
UnitCorpora.YouTubeCorpus(corpus, urls);
UnitCorpora.PatternCorpus(corpus, urls);
UnitCorpora.NamesCorpus(corpus);
UnitCorpora.TimeCorpus(corpus);
DecisionCorpus.Write(corpus, urls);
Golden.Write(golden);

foreach (var file in Directory.GetFiles(corpus, "*.json").Concat(Directory.GetFiles(golden, "*.json")).Order())
    Console.WriteLine($"{Path.GetFileName(file),-28} {new FileInfo(file).Length / 1024,6} KB");
Console.WriteLine($"{urls.Count} distinct URL inputs");

namespace AndroidCorpus
{
    /// <summary>Golden JSON for the model DTOs: what the C# contracts write, for the Kotlin round-trip tests.</summary>
    internal static class Golden
    {
        public static void Write(string dir)
        {
            Directory.CreateDirectory(dir);
            foreach (var name in new[] { "family-base", "family-android" })
                File.WriteAllText(Path.Combine(dir, $"bundle-{name}.json"), FamilyBundleJson.Serialize(Common.LoadFixtureBundle(name) with { Version = 12 }) + "\n");

            // A bundle that uses every field: flags, features, baseline, guests, expiries, every rule type.
            var rich = Common.LoadFixtureBundle("family-base") with
            {
                Version = 31,
                Members = [new MemberDto("m1", "Member One", "teen", 14, "blocklist", "restricted", true, true, true, true, true, true), new MemberDto("m2", "Two", "adult", null, "unrestricted", "unrestricted")],
                Devices = [new DeviceDto("d1", "android", "agent", [new AccountDto("android-user-10", "kid", "m1", false), new AccountDto("android-user-11", "guest", null, false, Guest: true), new AccountDto("android-user-0", "parents", "m2", true)])],
                MemberCategories = [new MemberCategoryDto("m1", "social", "block")],
                Rules =
                [
                    new RuleDto("r1", null, "example.com", "domain", "allow", true, DateTimeOffset.Parse("2026-11-01T16:15:00+02:00")),
                    new RuleDto("r2", "m1", "*.example.org", "wildcard", "block"),
                    new RuleDto("r3", "m1", "example.net/a", "prefix", "allow", ExpiresAt: DateTimeOffset.Parse("2026-11-01T14:15:30.5+00:00")),
                    new RuleDto("r4", null, "^https://x\\.", "regex", "block"),
                ],
                Schedules = [new ScheduleDto("m1", [0, 1, 2], "09:00", "13:30"), new ScheduleDto("m1", [5], "16:00", "24:00")],
                DailyLimits = [new DailyLimitDto("m1", [0, 1, 2, 3, 4], 90)],
                YouTubeChannels = [new YouTubeChannelDto("UC1", "@one", "One", "m1", "allow"), new YouTubeChannelDto("UC2", null, null, null, "block")],
                SupportedBrowsers = ["com.android.chrome"],
                AppRules = [new AppRuleDto("a1", "m1", "package", "com.example.game", "allow", false, DateTimeOffset.Parse("2026-11-01T16:15:00+02:00")), new AppRuleDto("a2", null, "path", "C:\\x.exe", "block", true)],
                WindowsFeatures = new WindowsFeaturesDto(false, true, true),
                Baseline = new BaselineDto(false, true, false, true),
            };
            File.WriteAllText(Path.Combine(dir, "bundle-rich.json"), FamilyBundleJson.Serialize(rich) + "\n");

            var snapshot = new SnapshotDto(7, rich,
                new Dictionary<string, RuntimeDto>
                {
                    ["m1"] = new RuntimeDto(DateTimeOffset.Parse("2026-11-01T17:00:00+02:00"), null, [new GrantDto("2026-11-01", 30, 1260, 1290), new GrantDto("2026-10-31", 10, null, null)]),
                    ["m2"] = new RuntimeDto(null, DateTimeOffset.Parse("2026-11-01T18:00:00+02:00"), []),
                },
                [new UsageDto("m1", "d1", [29_700_000, 29_700_001, 29_700_005]), new UsageDto("m1", "d2", [])],
                [new DecisionDto("ar-1", "m1", "d1", "url", "example.com", "approved", DateTimeOffset.Parse("2026-11-01T16:05:00+02:00"), DateTimeOffset.Parse("2026-11-01T16:20:00+02:00")),
                 new DecisionDto("ar-2", "m1", "d1", "app", "com.example.game", "denied", DateTimeOffset.Parse("2026-11-01T16:06:00+02:00"))]);
            File.WriteAllText(Path.Combine(dir, "snapshot.json"), JsonSerializer.Serialize(snapshot, HubApi.Options) + "\n");

            var upload = new UploadDto("d1",
                [new UsageDto("m1", "d1", [29_700_000, 29_700_001])],
                [new UploadEventDto("EV1", new WebFilter.Contracts.Admin.EventDto("blocked", DateTimeOffset.Parse("2026-11-01T16:00:12+02:00"), "m1", "d1", "blocked_rule", "https://x.test/", null, null, null)),
                 new UploadEventDto("EV2", new WebFilter.Contracts.Admin.EventDto("time_warning", DateTimeOffset.Parse("2026-11-01T16:50:00+02:00"), "m1", "d1", null, null, null, 10, null))],
                [new WebFilter.Contracts.Admin.RequestDto("d1-q1", "m1", "d1", "app", "com.example.reader", "com.example.reader", null, "please", DateTimeOffset.Parse("2026-11-01T16:00:00+02:00"), "pending", null)],
                [new AccountDto("android-user-10", "kid", null, false, Guest: true)]);
            File.WriteAllText(Path.Combine(dir, "upload.json"), JsonSerializer.Serialize(upload, HubApi.Options) + "\n");

            var other = new JsonObject
            {
                ["createRequest"] = JsonSerializer.SerializeToNode(new CreateRequestDto(new WebFilter.Contracts.Admin.RequestDto("x", "m1", "d1", "url", "https://a.example/", "a.example", null, null, DateTimeOffset.Parse("2026-11-01T16:00:00+02:00"), "pending", null)), HubApi.Options),
                ["createRequestResult"] = JsonSerializer.SerializeToNode(new CreateRequestResult("created", "ar-3"), HubApi.Options),
                ["changeEvent"] = JsonSerializer.SerializeToNode(new ChangeEvent(9), HubApi.Options),
                ["uploadResult"] = JsonSerializer.SerializeToNode(new UploadResult(9), HubApi.Options),
            };
            Common.WriteJson(Path.Combine(dir, "small-dtos.json"), other);
        }
    }
}
