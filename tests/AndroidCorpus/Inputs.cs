using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace AndroidCorpus;

/// <summary>The inputs the corpora are generated from: what the scenarios and C# tests use, plus edge cases.</summary>
internal static class Inputs
{
    /// <summary>Every string under a property of one of <paramref name="keys"/>, anywhere in the scenario files, in file order.</summary>
    public static List<string> ScenarioStrings(params string[] keys)
    {
        var found = new List<string>();
        foreach (var file in Directory.GetFiles(Path.Combine(Common.Simulation, "scenarios"), "*.json", SearchOption.AllDirectories).Order(StringComparer.Ordinal))
            Walk(JsonNode.Parse(File.ReadAllText(file)), keys, found);
        return found;
    }

    private static void Walk(JsonNode? node, string[] keys, List<string> found)
    {
        switch (node)
        {
            case JsonObject obj:
                foreach (var (key, value) in obj)
                {
                    if (keys.Contains(key) && value is JsonValue v && v.TryGetValue<string>(out var s)) found.Add(s);
                    else Walk(value, keys, found);
                }
                break;
            case JsonArray arr:
                foreach (var item in arr) Walk(item, keys, found);
                break;
        }
    }

    public static List<JsonObject> ScenarioObjects(string key)
    {
        var found = new List<JsonObject>();
        foreach (var file in Directory.GetFiles(Path.Combine(Common.Simulation, "scenarios"), "*.json", SearchOption.AllDirectories).Order(StringComparer.Ordinal))
            WalkObjects(JsonNode.Parse(File.ReadAllText(file)), key, found);
        return found;
    }

    private static void WalkObjects(JsonNode? node, string key, List<JsonObject> found)
    {
        switch (node)
        {
            case JsonObject obj:
                foreach (var (k, value) in obj)
                {
                    if (k == key && value is JsonObject o) found.Add(JsonNode.Parse(o.ToJsonString())!.AsObject());
                    else WalkObjects(value, key, found);
                }
                break;
            case JsonArray arr:
                foreach (var item in arr) WalkObjects(item, key, found);
                break;
        }
    }

    /// <summary>The string literals of the C# URL tests that look like URLs or hosts (unescaped as C# reads them).</summary>
    public static List<string> TestLiterals(string relativePath)
    {
        var text = File.ReadAllText(Path.Combine(Common.Root, relativePath));
        var result = new List<string>();
        foreach (Match m in Regex.Matches(text, "\"((?:[^\"\\\\\\r\\n]|\\\\.)*)\""))
        {
            var raw = m.Groups[1].Value;
            string value;
            try { value = Regex.Unescape(raw); }
            catch (ArgumentException) { continue; }
            if (value.Length > 0 && (value.Contains(':') || value.Contains('.') || value.Contains('[') || value.Contains('%'))) result.Add(value);
        }
        return result;
    }

    /// <summary>Hand-written edge cases for normalization: hosts, ports, IPv4 and IPv6 forms, IDN, escapes.</summary>
    public static readonly string[] Edge =
    [
        // schemes and shapes
        "", " ", "example.com", "//example.com/", "ftp://example.com/", "file:///c:/x", "data:text/html,hi", "chrome://settings", "about:blank", "javascript:alert(1)",
        "HTTP://EXAMPLE.COM:8080/Path?Q=1", "http://", "https://", "https:///", "http://:80/", "http://@/", "http://a b/", "http://exa mple.com/", "https://example.com:99999/",
        "https://example.com:65535/", "https://example.com:65536/", "https://example.com:-1/", "https://example.com:8a/", "http://example.com:080/",
        // userinfo and delimiters
        "https://user@example.com/", "https://user:pw@example.com:8443/x", "https://example.com@evil.test/", "https://evil.test\\@example.com/", "https://example.com#@evil.test/",
        "https://example.com?@evil.test/", "https://a.test/\\..\\..\\b", "https://a.test/%2E%2E/%2e/b", "https://a.test/a%2fb", "https://a.test/a%zz", "https://a.test/%", "https://a.test/%4",
        "https://a.test/?a=%zz&b=%", "https://a.test/path with space", "https://a.test/pa\"th<>`{}", "https://a.test/?q=\"'<>`{}|", "https://a.test/\u00e9\u05e9", "https://a.test/?\u00e9=\u05e9",
        "https://a.test/\uD83D\uDE00", "https://a.test/#f", "https://a.test/?#", "https://a.test?", "https://a.test#",
        // dots and trailing dots
        "https://a.test./", "https://a.test../", "https://.a.test/", "https://a..test/", "https://a.test.:8080/", "https://.", "https://..",
        // forbidden host characters
        "https://a<b.test/", "https://a>b.test/", "https://a^b.test/", "https://a|b.test/", "https://a%2Fb.test/", "https://a%3Ab.test/", "https://a%40b.test/", "https://a%20b.test/", "https://a%00b.test/",
        "https://a_b.test/", "https://a-b.test/", "https://-a.test/", "https://a-.test/", "https://a--b.test/", "https://xn--a.test/", "https://xn--bcher-kva.example/",
        // IPv4 in every form
        "http://127.0.0.1/", "http://127.1/", "http://127.0.1/", "http://2130706433/", "http://0x7f000001/", "http://0x7f.1/", "http://017700000001/", "http://0177.0.0.1/", "http://0x7F.0X0.0.1/",
        "http://192.168.1.50:8080/admin", "http://192.168.1.50./", "http://256.1.1.1/", "http://1.2.3.4.5/", "http://1.2.3/", "http://4294967295/", "http://4294967296/", "http://0/", "http://00/", "http://0x/",
        "http://1.2.3.256/", "http://1.2.3.4./", "http://a.1/", "http://a.0x1/", "http://a.09/", "http://09/", "http://1e3.com/", "http://123.com/", "http://com.123/", "http://0x1g/", "http://%31%32%37.0.0.1/",
        "http://１２７.０.０.１/", "http://127。0。0。1/",
        // IPv6
        "http://[::1]/", "http://[::1]:8080/", "http://[0:0:0:0:0:0:0:1]/", "http://[2001:db8::1]/", "http://[2001:DB8:0:0:0:0:0:1]/", "http://[2001:db8:0:0:1:0:0:1]/", "http://[::ffff:192.168.1.1]/",
        "http://[::ffff:c0a8:101]/", "http://[1:2:3:4:5:6:7:8]/", "http://[1:2:3:4:5:6:7:8:9]/", "http://[1::2::3]/", "http://[::]/", "http://[1:2:3:4:5:6:7::]/", "http://[::1.2.3.4]/", "http://[::1.2.3]/",
        "http://[::01.2.3.4]/", "http://[::1.2.3.256]/", "http://[fe80::1%25eth0]/", "http://[g::1]/", "http://[::1/", "http://::1/", "http://[]/", "http://[:]/", "http://[1:2:3:4:5:6:7]/", "http://[0:0:1:0:0:0:0:1]/",
        // IDN
        "https://bücher.example/", "https://BÜCHER.example./", "https://faß.de/", "https://FASS.de/", "https://ς.example/", "https://Σ.example/", "https://ΣΑΣ.example/", "https://a\u200Db.example/", "https://a\u200Cb.example/",
        "https://\u200D.example/", "https://ab--ü.example/", "https://-ü.example/", "https://ü-.example/", "https://" + new string('a', 64) + "ü.example/", "https://" + new string('a', 63) + ".example/",
        "https://" + new string('a', 64) + ".example/", "https://日本語.jp/", "https://例え.テスト/", "https://ｅｘａｍｐｌｅ．ｃｏｍ/", "https://example\u3002com/", "https://example\uFF0Ecom/", "https://example\uFF61com/",
        "https://aש.example/", "https://שa.example/", "https://שלום.example/", "https://שלום-1.example/", "https://\u00ADexample.com/", "https://exa\u00ADmple.com/", "https://e\u0301.example/", "https://\u00e9.example/",
        "https://a\u0640b.example/", "https://xn--zca.example/", "https://ü.xn--zca.example/", "https://☃.net/", "https://\u2028.example/", "https://exam\u00A0ple.com/", "https://%C3%BCber.example/", "https://%FF.example/",
        "https://%C3.example/", "https://ex\u00E4mple%2E.com/", "https://xn--nxasmq6b.example/", "https://\uFFFD.example/",
        // misc real-world shapes
        "https://www.google.com/search?q=cats&udm=2", "https://www.google.com/search?udm=2", "https://www.google.com/search?q=a&tbm=isch#x", "https://www.google.com/search?q=udm%3D2", "https://www.google.com/search?q=a#udm=2",
        "https://www.google.co.il/imghp", "https://www.google.com./search?udm=50", "https://www.google.com:443/search?udm=50&q=a", "https://images.google.com/", "https://lens.google.com/upload",
        "https://www.bing.com/images/search?q=a", "https://www.bing.com/imagesx", "https://duckduckgo.com/?q=a&iax=images&ia=images", "https://duckduckgo.com/?q=a&ia=images", "https://yandex.ru/images/search?text=a",
        "https://yandex.com.tr/images/", "https://www.youtube.com/watch?v=abc", "https://youtu.be/abc", "https://www.youtube.com/@Handle", "https://www.youtube.com/channel/UC123", "https://accounts.youtube.com/accounts/SetSID",
        "https://notyoutube.com/", "https://youtube.com.evil.test/", "https://music.youtube.com/search?q=x", "https://m.youtube.com/results?search_query=x&sp=EgIQAg%253D%253D", "https://www.youtube-nocookie.com/embed/abc",
    ];
}
