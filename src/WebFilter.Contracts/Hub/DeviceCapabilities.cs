namespace WebFilter.Contracts.Hub;

/// <summary>
/// What a device really enforces (ANDROID-PLAN §5). A closed list like the reason codes (CLAUDE.md rule 8): this class,
/// <c>$defs/capability</c> in tests/simulation/schema/scenario.schema.json, ANDROID-PLAN §5 and the admin app's
/// <c>Capability_*</c> wording change together. A device that reports none (<see cref="UploadDto.Capabilities"/> and
/// <see cref="DeviceDto.Capabilities"/> absent) enforces everything a Windows agent does, so existing agents need no change.
/// </summary>
public static class DeviceCapabilities
{
    public const string UrlDomain = "urlDomain";
    public const string UrlPath = "urlPath";
    public const string UrlRegex = "urlRegex";
    public const string YouTubeRestricted = "youtubeRestricted";
    public const string YouTubeChannels = "youtubeChannels";
    public const string YouTubeChannelSearch = "youtubeChannelSearch";
    public const string ImageSearch = "imageSearch";
    public const string AiMode = "aiMode";
    public const string JumpGuard = "jumpGuard";
    public const string Ads = "ads";
    public const string SearchLog = "searchLog";
    public const string AppAllowlist = "appAllowlist";
    public const string AppNetwork = "appNetwork";
    public const string ScreenTime = "screenTime";
    public const string BrowsingTime = "browsingTime";

    /// <summary>Every capability, in the order the admin app lists them.</summary>
    public static readonly IReadOnlyList<string> All =
    [
        UrlDomain, UrlPath, UrlRegex, YouTubeRestricted, YouTubeChannels, YouTubeChannelSearch, ImageSearch, AiMode,
        JumpGuard, Ads, SearchLog, AppAllowlist, AppNetwork, ScreenTime, BrowsingTime,
    ];

    public static bool IsKnown(string? capability) => capability is not null && All.Contains(capability, StringComparer.Ordinal);

    /// <summary>
    /// What a device reported, cleaned for storing: unknown values dropped (an agent newer than the hub is not an error),
    /// duplicates removed, in the order of <see cref="All"/>. Null stays null ("not reported": a Windows agent).
    /// </summary>
    public static IReadOnlyList<string>? Normalize(IEnumerable<string>? reported)
    {
        if (reported is null) return null;
        var set = reported.ToHashSet(StringComparer.Ordinal);
        return All.Where(set.Contains).ToList();
    }
}
