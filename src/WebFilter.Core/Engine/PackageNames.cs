using System.Text.RegularExpressions;

namespace WebFilter.Core.Engine;

/// <summary>
/// The two shapes an approved app's <c>package</c> value takes: a Windows Store package family name
/// (<c>Microsoft.MinecraftUWP_8wekyb3d8bbwe</c>) or an Android application id in lowercase Java package syntax
/// (<c>com.mojang.minecraftpe</c>; ANDROID-PLAN §3, §4). The engine matches both ignoring case, so a rule stays valid
/// for whichever device looks at it.
/// </summary>
public static partial class PackageNames
{
    /// <summary>Android's own limit on an application id.</summary>
    public const int MaxAndroidLength = 255;

    /// <summary>Lowercase segments of letters, digits and underscores, each starting with a letter, at least two, as Android's application ids.</summary>
    public static bool IsAndroidPackage(string? value) =>
        value is { Length: > 0 and <= MaxAndroidLength } && AndroidPattern().IsMatch(value);

    /// <summary>A package family name: the package name, an underscore and the 13-character publisher id.</summary>
    public static bool IsWindowsFamilyName(string? value) => value is { Length: > 0 } && FamilyPattern().IsMatch(value);

    public static bool IsValid(string? value) => IsAndroidPackage(value) || IsWindowsFamilyName(value);

    [GeneratedRegex(@"^[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+$", RegexOptions.CultureInvariant)]
    private static partial Regex AndroidPattern();

    [GeneratedRegex(@"^[A-Za-z0-9.\-]{3,50}_[0-9a-hjkmnp-tv-z]{13}$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex FamilyPattern();
}
