using WebFilter.Core.Engine;
using WebFilter.Core.Model;

namespace WebFilter.Core.Tests.Engine;

/// <summary>ANDROID-PLAN §5.3: an approved app's <c>package</c> is a Windows family name or a lowercase Android package name.</summary>
public class PackageNameTests
{
    private static readonly DateTimeOffset Now = DateTimeOffset.Parse("2026-11-02T15:00:00+02:00");

    [Theory]
    [InlineData("com.example.app")]
    [InlineData("com.mojang.minecraftpe")]
    [InlineData("org.a_b.c9")]
    [InlineData("a.b")]
    public void Lowercase_java_package_names_are_android_packages(string value)
    {
        Assert.True(PackageNames.IsAndroidPackage(value));
        Assert.Null(RuleValidator.Validate(new AppRule("a", "noa", AppMatchType.Package, value, RuleAction.Allow)));
    }

    [Theory]
    [InlineData("")]
    [InlineData("minecraft")]                 // one segment
    [InlineData("Com.Example.App")]           // capitals
    [InlineData("com.example.")]              // empty segment
    [InlineData(".com.example")]
    [InlineData("com..example")]
    [InlineData("com.1example.app")]          // a segment starts with a digit
    [InlineData("com.exa-mple.app")]
    [InlineData("com.example.app ")]
    [InlineData("com.exämple.app")]
    public void Other_text_is_not_an_android_package(string value) => Assert.False(PackageNames.IsAndroidPackage(value));

    [Fact]
    public void The_length_is_capped_at_androids_255()
    {
        var longest = "com." + new string('a', 251);
        Assert.Equal(255, longest.Length);
        Assert.True(PackageNames.IsAndroidPackage(longest));
        Assert.False(PackageNames.IsAndroidPackage(longest + "a"));
    }

    [Theory]
    [InlineData("Microsoft.MinecraftUWP_8wekyb3d8bbwe")]
    [InlineData("SpotifyAB.SpotifyMusic_zpdnekdrzrea0")]
    public void Windows_package_family_names_still_pass(string value)
    {
        Assert.True(PackageNames.IsWindowsFamilyName(value));
        Assert.Null(RuleValidator.Validate(new AppRule("a", "noa", AppMatchType.Package, value, RuleAction.Allow)));
    }

    [Theory]
    [InlineData("Minecraft")]
    [InlineData("Microsoft.MinecraftUWP_8wekyb3d8bbw")]
    [InlineData(@"C:\Games\minecraft.exe")]
    [InlineData("com example app")]
    public void Anything_else_is_refused_as_a_package(string value) =>
        Assert.NotNull(RuleValidator.Validate(new AppRule("a", "noa", AppMatchType.Package, value, RuleAction.Allow)));

    [Fact]
    public void Paths_and_publishers_are_only_checked_for_being_present()
    {
        Assert.Null(RuleValidator.Validate(new AppRule("a", "noa", AppMatchType.Path, @"C:\Games\minecraft.exe", RuleAction.Allow)));
        Assert.Null(RuleValidator.Validate(new AppRule("a", "noa", AppMatchType.Publisher, "CN=Mojang", RuleAction.Allow)));
        Assert.NotNull(RuleValidator.Validate(new AppRule("a", "noa", AppMatchType.Path, " ", RuleAction.Allow)));
        Assert.Throws<ArgumentException>(() => RuleValidator.EnsureValid(new AppRule("a", "noa", AppMatchType.Package, "Minecraft", RuleAction.Allow)));
    }

    /// <summary>A parent's new rule is checked strictly; a rule an agent's request brought in earlier (any text it sent) never blocks a later save.</summary>
    [Fact]
    public void A_settings_replacement_refuses_a_new_bad_package_but_keeps_what_was_already_there()
    {
        var hub = new HubCore(new FamilyConfig
        {
            TimeZone = TimeZoneInfo.Utc,
            Members = [new FamilyMember("noa", "Noa", Role.Child, 8, FilterMode.Allowlist, YouTubeMode.Allowlist)],
            AppRules = [new AppRule("req-1", "noa", AppMatchType.Package, "SomeOldAgentText", RuleAction.Allow)],
        });
        var same = hub.Config.Clone();
        hub.ReplaceSettings(same, Now);

        var withBad = hub.Config.Clone();
        withBad.AppRules.Add(new AppRule("new-1", "noa", AppMatchType.Package, "Minecraft", RuleAction.Allow));
        Assert.Throws<ArgumentException>(() => hub.ReplaceSettings(withBad, Now));

        var withGood = hub.Config.Clone();
        withGood.AppRules.Add(new AppRule("new-2", "noa", AppMatchType.Package, "com.mojang.minecraftpe", RuleAction.Allow));
        hub.ReplaceSettings(withGood, Now);
        Assert.Equal(2, hub.Config.AppRules.Count);
    }

    [Fact]
    public void The_whole_bundle_check_only_refuses_blank_values_and_package_names_with_spaces()
    {
        FamilyConfig Config(params AppRule[] apps) => new() { TimeZone = TimeZoneInfo.Utc, AppRules = [.. apps] };

        Assert.Null(SettingsValidator.Validate(Config(new AppRule("a", null, AppMatchType.Package, "SomeOldAgentText", RuleAction.Allow))));
        Assert.Null(SettingsValidator.Validate(Config(new AppRule("a", null, AppMatchType.Package, "com.example.app", RuleAction.Allow))));
        Assert.Equal("App rule 'a' has a blank value or a package name with spaces.",
            SettingsValidator.Validate(Config(new AppRule("a", null, AppMatchType.Package, "com example", RuleAction.Allow))));
        Assert.NotNull(SettingsValidator.Validate(Config(new AppRule("a", null, AppMatchType.Path, "", RuleAction.Allow))));
    }

    /// <summary>ANDROID-PLAN §5.1: a device reporting the same list again does not move the version.</summary>
    [Fact]
    public void Reporting_capabilities_moves_the_version_only_when_they_change()
    {
        var hub = new HubCore(new FamilyConfig { TimeZone = TimeZoneInfo.Utc, Devices = [new Device("pc-hub", "windows", "hub", [])] });
        hub.AddDevice("tablet", "android", Now);
        var v = hub.Version;

        hub.ReportCapabilities("tablet", null, Now);
        hub.ReportCapabilities("nobody", ["urlDomain"], Now);
        Assert.Equal(v, hub.Version);

        hub.ReportCapabilities("tablet", ["urlDomain"], Now);
        hub.ReportCapabilities("tablet", ["urlDomain"], Now);
        Assert.Equal(v + 1, hub.Version);
        Assert.Equal(["urlDomain"], hub.Config.Device("tablet").Capabilities);

        hub.ReportCapabilities("tablet", [], Now);
        Assert.Equal(v + 2, hub.Version);
        Assert.Empty(hub.Config.Device("tablet").Capabilities!);

        // Pairing the same device again keeps what it reported.
        hub.ReportCapabilities("tablet", ["screenTime"], Now);
        hub.AddDevice("tablet", "android", Now);
        Assert.Equal(["screenTime"], hub.Config.Device("tablet").Capabilities);
    }
}
