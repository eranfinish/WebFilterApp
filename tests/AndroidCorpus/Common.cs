using System.Globalization;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;
using System.Text.Json.Nodes;
using WebFilter.Contracts.Hub;
using WebFilter.Core.Engine;
using WebFilter.Core.Model;
using WebFilter.Core.Time;

namespace AndroidCorpus;

/// <summary>Paths, JSON output and the bundle mapping (the service's BundleMapper lives outside Core, so it is written out here).</summary>
internal static class Common
{
    public static readonly string Root = FindRoot();
    public static readonly string Simulation = Path.Combine(Root, "tests", "simulation");
    public static readonly string OutCorpus = Path.Combine(Root, "src", "android", "core", "src", "test", "resources", "corpus");
    public static readonly string OutGolden = Path.Combine(Root, "src", "android", "core", "src", "test", "resources", "golden");

    private static readonly JsonSerializerOptions Pretty = new()
    {
        WriteIndented = false,
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    private static string FindRoot()
    {
        for (var dir = new DirectoryInfo(AppContext.BaseDirectory); dir is not null; dir = dir.Parent)
            if (File.Exists(Path.Combine(dir.FullName, "WebFilter.slnx"))) return dir.FullName;
        throw new InvalidOperationException("WebFilter.slnx not found above " + AppContext.BaseDirectory);
    }

    /// <summary>Writes one JSON document with one array element per line (readable diffs, small files).</summary>
    public static void WriteLines(string path, string header, string arrayName, IEnumerable<JsonNode?> items, JsonObject? extra = null)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        var sb = new StringBuilder();
        sb.Append("{\n  \"_generator\": ").Append(JsonSerializer.Serialize(header, Pretty)).Append(",\n");
        if (extra is not null)
            foreach (var (key, value) in extra)
                sb.Append("  ").Append(JsonSerializer.Serialize(key, Pretty)).Append(": ").Append(value?.ToJsonString(Pretty) ?? "null").Append(",\n");
        sb.Append("  ").Append(JsonSerializer.Serialize(arrayName, Pretty)).Append(": [\n");
        var first = true;
        foreach (var item in items)
        {
            if (!first) sb.Append(",\n");
            first = false;
            sb.Append("    ").Append(item?.ToJsonString(Pretty) ?? "null");
        }
        sb.Append("\n  ]\n}\n");
        File.WriteAllText(path, sb.ToString(), new UTF8Encoding(false));
    }

    public static void WriteJson(string path, JsonNode node)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        File.WriteAllText(path, node.ToJsonString(new JsonSerializerOptions { WriteIndented = true, Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping }) + "\n", new UTF8Encoding(false));
    }

    public static string Iso(DateTimeOffset t) => t.ToString("yyyy-MM-dd'T'HH:mm:sszzz", CultureInfo.InvariantCulture);

    public static DateTimeOffset At(string iso) => DateTimeOffset.Parse(iso, CultureInfo.InvariantCulture);

    // ---- bundle <-> config (as WebFilter.Service.Mapping.BundleMapper) ----

    public static FamilyBundle LoadFixtureBundle(string name) =>
        FamilyBundleJson.Deserialize(File.ReadAllText(Path.Combine(Simulation, "fixtures", name + ".json")));

    public static FamilyConfig ToConfig(FamilyBundle bundle)
    {
        var config = new FamilyConfig
        {
            TimeZone = TimeZoneInfo.FindSystemTimeZoneById(bundle.TimeZone),
            Members = bundle.Members.Select(m => new FamilyMember(m.Id, m.DisplayName, Parse<Role>(m.Role), m.Age, Parse<FilterMode>(m.FilterMode), Parse<YouTubeMode>(m.YouTubeMode),
                m.BlockImageSearch, m.JumpGuard, m.BlockYouTubeShorts, m.LogSearches, m.BlockAds, m.YouTubeChannelSearch)).ToList(),
            Devices = bundle.Devices.Select(d => new Device(d.Id, d.Os, d.Role, d.Accounts.Select(a => new DeviceAccount(a.AccountId, a.Name, a.Member, a.IsAdmin, a.Guest && a.Member is null)).ToList())).ToList(),
            MemberCategories = bundle.MemberCategories.Select(c => new MemberCategory(c.Member, c.Category, Parse<RuleAction>(c.Action))).ToList(),
            Rules = bundle.Rules.Select(r => new Rule(r.Id, r.Member, r.Pattern, Parse<PatternType>(r.Type), Parse<RuleAction>(r.Action), r.AlwaysAllowed, r.ExpiresAt)).ToList(),
            Schedules = bundle.Schedules.Select(s => new Schedule(s.Member, s.Days.Select(d => (DayOfWeek)d).ToHashSet(), Minutes(s.Start), Minutes(s.End))).ToList(),
            DailyLimits = bundle.DailyLimits.Select(l => new DailyLimit(l.Member, l.Days.Select(d => (DayOfWeek)d).ToHashSet(), l.Minutes)).ToList(),
            YouTubeChannels = bundle.YouTubeChannels.Select(c => new YouTubeChannel(c.ChannelId, c.Handle, c.Title, c.Member, Parse<RuleAction>(c.Action))).ToList(),
            SupportedBrowsers = [.. bundle.SupportedBrowsers],
            AppRules = bundle.AppRules.Select(r => new AppRule(r.Id, r.Member, Parse<AppMatchType>(r.Match), r.Value, Parse<RuleAction>(r.Action), r.AlwaysAllowed, r.ExpiresAt)).ToList(),
            WindowsFeatures = bundle.WindowsFeatures is { } f ? new WindowsFeatures(f.NotificationsAndSync, f.OneDrive, f.WebSearchInStart) : WindowsFeatures.Default,
            Baseline = bundle.Baseline is { } b ? new BaselineProtection(b.BlockAdult, b.JumpGuard, b.BlockAds, b.SafeSearch) : BaselineProtection.Default,
        };
        foreach (var (name, domains) in bundle.Categories) config.Categories[name] = domains;
        return config;
    }

    public static FamilyBundle ToBundle(FamilyConfig config, string zoneId, int version) => new()
    {
        Version = version,
        TimeZone = zoneId,
        Members = config.Members.Select(m => new MemberDto(m.Id, m.DisplayName, Lower(m.Role), m.Age, Lower(m.FilterMode), Lower(m.YouTubeMode),
            m.BlockImageSearch, m.JumpGuard, m.BlockYouTubeShorts, m.LogSearches, m.BlockAds, m.YouTubeChannelSearch)).ToList(),
        Devices = config.Devices.Select(d => new DeviceDto(d.Id, d.Os, d.Role, d.Accounts.Select(a => new AccountDto(a.AccountId, a.Name, a.MemberId, a.IsAdmin, a.Guest)).ToList())).ToList(),
        Categories = config.Categories.ToDictionary(kv => kv.Key, kv => kv.Value),
        MemberCategories = config.MemberCategories.Select(c => new MemberCategoryDto(c.MemberId, c.Category, Lower(c.Action))).ToList(),
        Rules = config.Rules.Select(r => new RuleDto(r.Id, r.MemberId, r.Pattern, Lower(r.Type), Lower(r.Action), r.AlwaysAllowed, r.ExpiresAt)).ToList(),
        Schedules = config.Schedules.Select(s => new ScheduleDto(s.MemberId, s.Days.Select(d => (int)d).Order().ToList(), HhMm(s.StartMinute), HhMm(s.EndMinute))).ToList(),
        DailyLimits = config.DailyLimits.Select(l => new DailyLimitDto(l.MemberId, l.Days.Select(d => (int)d).Order().ToList(), l.Minutes)).ToList(),
        YouTubeChannels = config.YouTubeChannels.Select(c => new YouTubeChannelDto(c.ChannelId, c.Handle, c.Title, c.MemberId, Lower(c.Action))).ToList(),
        SupportedBrowsers = [.. config.SupportedBrowsers],
        AppRules = config.AppRules.Select(r => new AppRuleDto(r.Id, r.MemberId, Lower(r.Match), r.Value, Lower(r.Action), r.AlwaysAllowed, r.ExpiresAt)).ToList(),
        WindowsFeatures = new WindowsFeaturesDto(config.WindowsFeatures.NotificationsAndSync, config.WindowsFeatures.OneDrive, config.WindowsFeatures.WebSearchInStart),
        Baseline = new BaselineDto(config.Baseline.BlockAdult, config.Baseline.JumpGuard, config.Baseline.BlockAds, config.Baseline.SafeSearch),
    };

    /// <summary>The state the engine decides on, as the hub sends it to an agent.</summary>
    public static SnapshotDto ToSnapshotDto(FamilyConfig config, string zoneId, IReadOnlyDictionary<string, MemberRuntime> runtime, UsageLedger usage, int version = 1) => new(
        version,
        ToBundle(config, zoneId, version),
        runtime.ToDictionary(kv => kv.Key, kv => new RuntimeDto(kv.Value.PausedUntil, kv.Value.HomeworkUntil,
            kv.Value.Grants.Select(g => new GrantDto(g.LocalDate.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture), g.ExtraMinutes, g.TempWindowStart, g.TempWindowEnd)).ToList())),
        usage.Entries().GroupBy(e => (e.MemberId, e.DeviceId))
            .Select(g => new UsageDto(g.Key.MemberId, g.Key.DeviceId, g.Select(e => e.Minute.ToUnixTimeSeconds() / 60).Order().ToList())).ToList());

    public static JsonNode ToNode(SnapshotDto dto) => JsonSerializer.SerializeToNode(dto, HubApi.Options)!;

    private static T Parse<T>(string value) where T : struct, Enum => Enum.Parse<T>(value, ignoreCase: true);

    private static string Lower<T>(T value) where T : struct, Enum => value.ToString().ToLowerInvariant();

    private static string HhMm(int minutes) => $"{minutes / 60:00}:{minutes % 60:00}";

    private static int Minutes(string hhmm) => int.Parse(hhmm[..2], CultureInfo.InvariantCulture) * 60 + int.Parse(hhmm[3..5], CultureInfo.InvariantCulture);
}
