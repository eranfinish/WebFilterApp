using System.Text.Json;
using System.Text.RegularExpressions;
using WebFilter.Contracts.Hub;

namespace WebFilter.Contracts.Tests;

/// <summary>ANDROID-PLAN §5.1: what a device enforces travels as an optional list, and the closed list is the same in code, schema, plan and README.</summary>
public class DeviceCapabilitiesTests
{
    private static readonly string[] Expected =
    [
        "urlDomain", "urlPath", "urlRegex", "youtubeRestricted", "youtubeChannels", "youtubeChannelSearch", "imageSearch", "aiMode",
        "jumpGuard", "ads", "searchLog", "appAllowlist", "appNetwork", "screenTime", "browsingTime",
    ];

    [Fact]
    public void The_closed_list_has_exactly_the_plans_fifteen_values()
    {
        Assert.Equal(Expected, DeviceCapabilities.All);
        Assert.All(Expected, c => Assert.True(DeviceCapabilities.IsKnown(c)));
        Assert.False(DeviceCapabilities.IsKnown("URLDOMAIN"));
        Assert.False(DeviceCapabilities.IsKnown(null));
    }

    [Fact]
    public void Normalizing_drops_unknown_values_and_duplicates_and_keeps_null_as_not_reported()
    {
        Assert.Null(DeviceCapabilities.Normalize(null));
        Assert.Empty(DeviceCapabilities.Normalize([])!);
        Assert.Equal(["urlDomain", "screenTime"], DeviceCapabilities.Normalize(["screenTime", "nope", "urlDomain", "screenTime"]));
    }

    [Fact]
    public void The_schema_the_plan_and_the_readme_list_the_same_values()
    {
        var root = RepoRoot();
        using var schema = JsonDocument.Parse(File.ReadAllText(Path.Combine(root, "tests", "simulation", "schema", "scenario.schema.json")));
        var inSchema = schema.RootElement.GetProperty("$defs").GetProperty("capability").GetProperty("enum").EnumerateArray().Select(e => e.GetString()!).ToList();
        Assert.Equal(DeviceCapabilities.All, inSchema);

        var plan = File.ReadAllText(Path.Combine(root, "docs", "ANDROID-PLAN.md"));
        var section = plan[plan.IndexOf("### 5. ", StringComparison.Ordinal)..];
        section = section[..section.IndexOf("### 6. ", StringComparison.Ordinal)];
        var inPlan = Regex.Matches(section, @"`([a-zA-Z]+)`").Select(m => m.Groups[1].Value).Where(DeviceCapabilities.IsKnown).Distinct().ToList();
        Assert.Equal(DeviceCapabilities.All.OrderBy(c => c), inPlan.OrderBy(c => c));

        var readme = File.ReadAllText(Path.Combine(root, "tests", "simulation", "README.md"));
        Assert.All(DeviceCapabilities.All, c => Assert.Contains($"`{c}`", readme, StringComparison.Ordinal));
    }

    [Fact]
    public void An_upload_carries_capabilities_only_when_it_has_them()
    {
        var with = new UploadDto("tablet", [], [], [], null, ["urlDomain", "screenTime"]);
        var json = JsonSerializer.Serialize(with, HubApiJsonContext.Default.UploadDto);
        Assert.Contains("\"capabilities\":[\"urlDomain\",\"screenTime\"]", json, StringComparison.Ordinal);
        Assert.Equal(with.Capabilities, JsonSerializer.Deserialize(json, HubApiJsonContext.Default.UploadDto)!.Capabilities);

        var without = JsonSerializer.Serialize(new UploadDto("laptop", [], [], []), HubApiJsonContext.Default.UploadDto);
        Assert.DoesNotContain("capabilities", without, StringComparison.Ordinal);
        // An upload from an agent that has never heard of the field, and one that sends an empty list ("enforces nothing").
        Assert.Null(JsonSerializer.Deserialize("""{"deviceId":"laptop","usage":[],"events":[],"queuedRequests":[]}""", HubApiJsonContext.Default.UploadDto)!.Capabilities);
        Assert.Empty(JsonSerializer.Deserialize("""{"deviceId":"t","usage":[],"events":[],"queuedRequests":[],"capabilities":[]}""", HubApiJsonContext.Default.UploadDto)!.Capabilities!);
    }

    [Fact]
    public void A_bundle_device_carries_capabilities_only_when_it_has_them_and_an_older_reader_skips_them()
    {
        var bundle = new FamilyBundle
        {
            TimeZone = "Asia/Jerusalem",
            Devices =
            [
                new DeviceDto("pc", "windows", "hub", []),
                new DeviceDto("tablet", "android", "agent", [], ["urlDomain", "appAllowlist"]),
            ],
        };
        var json = FamilyBundleJson.Serialize(bundle);

        Assert.Contains("""{"id":"pc","os":"windows","role":"hub","accounts":[]}""", json, StringComparison.Ordinal);
        Assert.Contains("""{"id":"tablet","os":"android","role":"agent","accounts":[],"capabilities":["urlDomain","appAllowlist"]}""", json, StringComparison.Ordinal);
        var back = FamilyBundleJson.Deserialize(json);
        Assert.Null(back.Devices[0].Capabilities);
        Assert.Equal(["urlDomain", "appAllowlist"], back.Devices[1].Capabilities);
        Assert.Equal(bundle.Devices[1].Accounts, back.Devices[1].Accounts);

        // The fixtures every existing scenario uses stay byte-compatible: no "capabilities" appears.
        var fixture = FamilyBundleJson.Deserialize(File.ReadAllText(Path.Combine(RepoRoot(), "tests", "simulation", "fixtures", "family-base.json")));
        Assert.DoesNotContain("capabilities", FamilyBundleJson.Serialize(fixture), StringComparison.Ordinal);
    }

    private static string RepoRoot()
    {
        for (var dir = new DirectoryInfo(AppContext.BaseDirectory); dir is not null; dir = dir.Parent)
            if (File.Exists(Path.Combine(dir.FullName, "WebFilter.slnx"))) return dir.FullName;
        throw new InvalidOperationException("WebFilter.slnx not found");
    }
}
