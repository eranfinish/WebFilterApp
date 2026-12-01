using WebFilter.Admin.Resources;
using WebFilter.Admin.ViewModels;
using WebFilter.Contracts.Admin;
using WebFilter.Contracts.Hub;

namespace WebFilter.Admin.Tests;

/// <summary>ANDROID-PLAN §5: what a device enforces on the Devices page, an Android package as an approved app, and the pairing QR's text.</summary>
public sealed class AndroidDeviceTests
{
    private readonly FakeAdminClient _client = new();
    private readonly ManualTime _time = new(TestData.Now);

    /// <summary>A tablet that reports part of the list; the other computers report none (Windows agents).</summary>
    private async Task<DevicesViewModel> LoadedWithTabletAsync(IReadOnlyList<string>? capabilities)
    {
        _client.Devices.AddRange(TestData.Devices());
        _client.Devices.Add(new DeviceInfo("tablet-kids", "Kids tablet", "android", TestData.Now.AddDays(-2), TestData.Now.AddSeconds(-20), Revoked: false));
        _client.Settings = _client.Settings with
        {
            Devices = [.. _client.Settings.Devices, new DeviceDto("tablet-kids", "android", "agent", [], capabilities)],
        };
        var vm = new DevicesViewModel(new FamilyContext(_client, _time), new FakeDialogs(), new FakeClipboard(), new ManualTimer());
        await vm.RefreshAsync();
        return vm;
    }

    [Fact]
    public async Task A_device_that_reports_nothing_enforces_everything_and_a_tablet_lists_what_it_enforces_and_what_not()
    {
        var vm = await LoadedWithTabletAsync([DeviceCapabilities.UrlDomain, DeviceCapabilities.ScreenTime, DeviceCapabilities.AppAllowlist]);

        var tablet = vm.Active.Single(d => d.Id == "tablet-kids");
        Assert.Equal("Android", tablet.OsText);
        Assert.Equal("חסימה לפי דומיין, אפליקציות מאושרות, זמן מסך", tablet.EnforcedText);
        Assert.StartsWith("חסימה לפי נתיב באתר, ", tablet.NotEnforcedText);
        Assert.DoesNotContain("זמן מסך", tablet.NotEnforcedText);
        Assert.Contains("זמן גלישה", tablet.NotEnforcedText);

        var windows = vm.Active.Single(d => d.Id == "pc-kids");
        Assert.Equal("Windows", windows.OsText);
        Assert.Equal("הכול, כמו במחשב Windows", windows.EnforcedText);
        Assert.Null(windows.NotEnforcedText);
    }

    [Fact]
    public async Task An_empty_list_means_nothing_is_enforced()
    {
        var none = (await LoadedWithTabletAsync([])).Active.Single(d => d.Id == "tablet-kids");
        Assert.Equal("שום דבר", none.EnforcedText);
        Assert.Equal(DeviceCapabilities.All.Count, none.NotEnforcedText!.Split(", ").Length);
    }

    [Fact]
    public async Task The_full_list_leaves_nothing_out()
    {
        var all = (await LoadedWithTabletAsync(DeviceCapabilities.All)).Active.Single(d => d.Id == "tablet-kids");
        Assert.Null(all.NotEnforcedText);
        Assert.Equal(DeviceCapabilities.All.Count, all.EnforcedText.Split(", ").Length);
    }

    [Fact]
    public void Every_capability_has_wording_in_both_languages_and_a_wire_value_each()
    {
        foreach (var code in DeviceCapabilities.All)
        {
            var hebrew = Strings.ResourceManager.GetString("Capability_" + code, System.Globalization.CultureInfo.InvariantCulture);
            var english = Strings.ResourceManager.GetString("Capability_" + code, new System.Globalization.CultureInfo("en"));
            Assert.False(string.IsNullOrWhiteSpace(hebrew), $"missing Hebrew Capability_{code}");
            Assert.False(string.IsNullOrWhiteSpace(english), $"missing English Capability_{code}");
            Assert.NotEqual(hebrew, english);
        }
    }

    [Theory]
    [InlineData("com.mojang.minecraftpe", "com.mojang.minecraftpe")]
    [InlineData("  com.example.app  ", "com.example.app")]
    [InlineData("Microsoft.MinecraftUWP_8wekyb3d8bbwe", "Microsoft.MinecraftUWP_8wekyb3d8bbwe")]
    public void An_android_package_name_is_approved_as_typed_in_lowercase(string input, string stored)
    {
        Assert.True(AppRuleValidator.TryNormalize(input, "package", out var value, out var error), error);
        Assert.Equal(stored, value);
    }

    [Theory]
    [InlineData("Com.Example.App")]
    [InlineData("com..example")]
    [InlineData("com.example.")]
    [InlineData("com.1abc.app")]
    [InlineData("com example app")]
    public void Other_text_is_still_not_a_package_name(string input)
    {
        Assert.False(AppRuleValidator.TryNormalize(input, "package", out _, out var error));
        Assert.Equal(Strings.Validation_AppPackageForm, error);
    }

    // The cases of PairingUriTest.kt in the hub client, from the sending side.
    [Fact]
    public void The_qr_text_has_every_address_then_the_hubs_name_the_port_and_the_code()
    {
        Assert.Equal("webfilter://pair?h=192.168.1.20,10.0.0.5,Parents-PC&p=47800&c=ABCD-EFGH-JKMN",
            PairingUri.Build(["192.168.1.20", "10.0.0.5"], null, "Parents-PC", 47800, "ABCD-EFGH-JKMN"));
        Assert.Equal("webfilter://pair?h=192.168.1.20&p=5000&c=ABCDEFGHJKMN",
            PairingUri.Build(["192.168.1.20"], null, null, 5000, "ABCDEFGHJKMN"));
    }

    [Fact]
    public void The_chosen_address_goes_first_and_unreachable_or_repeated_ones_are_left_out()
    {
        Assert.Equal("webfilter://pair?h=10.0.0.5,192.168.1.20,Hub&p=47800&c=C",
            PairingUri.Build(["192.168.1.20", "169.254.3.4", "10.0.0.5", "192.168.1.20", "0.0.0.0", "not an address"], "10.0.0.5", "Hub", 47800, "C"));
        // A chosen address that is not usable changes nothing; with no usable address there is no QR.
        Assert.Equal("webfilter://pair?h=192.168.1.20&p=47800&c=C", PairingUri.Build(["192.168.1.20"], "169.254.1.1", null, 47800, "C"));
        Assert.Null(PairingUri.Build(["169.254.3.4"], null, "Hub", 47800, "C"));
        Assert.Null(PairingUri.Build([], null, "Hub", 47800, "C"));
    }

    [Theory]
    [InlineData("Mom's PC", "Mom%27s%20PC")]
    [InlineData("a+b", "a%2Bb")]
    [InlineData("מחשב הורים", "%D7%9E%D7%97%D7%A9%D7%91%20%D7%94%D7%95%D7%A8%D7%99%D7%9D")]
    [InlineData("Mom, Dad", "Mom%20%20Dad")]       // a comma would split the entry
    public void The_name_is_percent_encoded_and_cannot_break_the_address_list(string name, string encoded) =>
        Assert.Equal($"webfilter://pair?h=192.168.1.20,{encoded}&p=47800&c=C", PairingUri.Build(["192.168.1.20"], null, name, 47800, "C"));

    [Theory]
    [InlineData(null)]
    [InlineData("  ")]
    [InlineData("192.168.1.99")]   // read by the agent as an address, not a name
    public void A_missing_or_address_like_name_is_left_out(string? name) =>
        Assert.Equal("webfilter://pair?h=192.168.1.20&p=47800&c=C", PairingUri.Build(["192.168.1.20"], null, name, 47800, "C"));

    [Fact]
    public async Task The_pairing_panel_offers_the_qr_text_for_its_code_and_follows_the_picked_address()
    {
        var vm = new DevicesViewModel(new FamilyContext(_client, _time), new FakeDialogs(), new FakeClipboard(), new ManualTimer());
        _client.Devices.AddRange(TestData.Devices());
        await vm.RefreshAsync();
        await vm.StartPairingCommand.ExecuteAsync(null);

        var pairing = Assert.IsType<PairingViewModel>(vm.Pairing);
        Assert.Equal("webfilter://pair?h=192.168.1.20,172.24.48.1,PARENTS-PC&p=47800&c=K7QM-2RXD-9HBA", pairing.QrText);
        pairing.SelectedAddress = "172.24.48.1";
        Assert.Equal("webfilter://pair?h=172.24.48.1,192.168.1.20,PARENTS-PC&p=47800&c=K7QM-2RXD-9HBA", pairing.QrText);

        _client.PairingCode = "ABCD-EFGH-JKMN";
        await pairing.NewCodeCommand.ExecuteAsync(null);
        Assert.Equal("webfilter://pair?h=172.24.48.1,192.168.1.20,PARENTS-PC&p=47800&c=ABCD-EFGH-JKMN", pairing.QrText);

        // A hub without any address has nothing to scan.
        _client.PairingAddresses.Clear();
        await pairing.NewCodeCommand.ExecuteAsync(null);
        Assert.Null(pairing.QrText);
    }
}
