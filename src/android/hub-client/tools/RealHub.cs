#:project ../../../WebFilter.Service/WebFilter.Service.csproj
#:property TargetFramework=net10.0-windows
#:property PublishAot=false

// Harness for RealHubTest (opt-in): the REAL hub (FamilyService + HubServer from WebFilter.Service, unmodified) on loopback,
// driven over stdin/stdout, the way HubSyncTests runs it. All state lives in the data directory it is given (a temp folder).
// REALHUB_PORT=<n> listens on that port instead of a free one, so a device paired earlier with this data directory reconnects.
//
//   dotnet run src/android/hub-client/tools/RealHub.cs -- <dataDir> <bundle.json>
//
// stdout: "READY port=<n> code=<XXXX-XXXX-XXXX>" once listening. stdin commands (one per line):
//   newcode   -> "CODE <code>"          a fresh pairing code
//   push      -> "PUSHED version=<n>"   a settings change (bumps the version, the change stream announces it)
//   devices   -> "DEVICES <json>"       every paired device: id, os, revoked, revokedReason, lastSeen
//   revoke <deviceId> -> "REVOKED <true|false>"   what a parent's Revoke on the Devices screen does
//   link <deviceId> <accountId> <memberId>   -> "LINKED version=<n>"   links an account to a member (the new-account card)
//   requests  -> "REQUESTS <json>"       every access request
//   approve <requestId> [host|page] [minutes]  -> "APPROVED <id> before_ms=<ms> after_ms=<ms>"   a parent approves it
//   rules     -> "RULES <json>"          every site rule: id, member, pattern, action, expiresAt
//   addrule <id> <member> <domain|prefix|wildcard> <allow|block> <pattern> [minutes] -> "ADDED <id> version=<n> expiresAt=<ms>"
//   unapprove <ruleId>  -> "UNAPPROVED version=<n>"   removes the rule an approval created
//   quit

using System.Text.Json;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
using WebFilter.Core.Engine;
using WebFilter.Core.Model;
using WebFilter.Service;
using WebFilter.Service.Hub;
using WebFilter.Service.Mapping;

if (args.Length != 2)
{
    Console.Error.WriteLine("usage: RealHub <dataDir> <bundle.json>");
    return 2;
}

using var family = new FamilyService(Options.Create(new ServiceOptions
{
    Role = "hub", DeviceId = "pc-parents", DataDirectory = args[0], ProfileDirectory = Path.Combine(args[0], "profiles"),
    HubBindAddress = "127.0.0.1", HubPort = int.TryParse(Environment.GetEnvironmentVariable("REALHUB_PORT"), out var fixedPort) ? fixedPort : 0, BootstrapBundlePath = args[1],
}), TimeProvider.System, NullLogger<FamilyService>.Instance);
family.Start();

var server = new HubServer(family, NullLogger<HubServer>.Instance);
await server.StartAsync(CancellationToken.None);
var port = await server.Port.WaitAsync(TimeSpan.FromSeconds(30));
Console.WriteLine($"READY port={port} code={family.Pairing.Create(DateTimeOffset.UtcNow)}");

string? line;
while ((line = Console.ReadLine()) is not null)
{
    var parts = line.Trim().Split(' ', 2);
    switch (parts[0])
    {
        case "newcode":
            Console.WriteLine($"CODE {family.Pairing.Create(DateTimeOffset.UtcNow)}");
            break;
        case "push":
            var version = family.WithHub((hub, now) =>
            {
                hub.ReplaceSettings(BundleMapper.ToConfig(BundleMapper.ToBundle(hub.Config, hub.Version)), now);
                return hub.Version;
            });
            Console.WriteLine($"PUSHED version={version}");
            break;
        case "devices":
            Console.WriteLine("DEVICES " + JsonSerializer.Serialize(family.Devices!.All().Select(d => new
            {
                id = d.Id, os = d.Os, revoked = d.RevokedAt is not null, revokedReason = d.RevokedReason, lastSeen = d.LastSeenAt is not null,
            })));
            break;
        case "link": // link <deviceId> <accountId> <memberId>: what a parent does on the new-account card
        {
            var a = parts[1].Split(' ');
            var v = family.WithHub((hub, now) =>
            {
                var bundle = BundleMapper.ToBundle(hub.Config, hub.Version);
                var devices = bundle.Devices.Select(d => d.Id != a[0] ? d : d with
                {
                    Accounts = d.Accounts.Select(x => x.AccountId == a[1] ? x with { Member = a[2] } : x).ToList(),
                }).ToList();
                hub.ReplaceSettings(BundleMapper.ToConfig(bundle with { Devices = devices }), now);
                return hub.Version;
            });
            Console.WriteLine($"LINKED version={v}");
            break;
        }
        case "requests": // every request: id, member, device, kind, target, status
            Console.WriteLine("REQUESTS " + JsonSerializer.Serialize(family.WithHub((hub, _) => hub.Requests.Select(r => new
            {
                id = r.Id, member = r.MemberId, device = r.DeviceId, kind = r.Kind.ToString(), target = r.Target, status = r.Status.ToString(),
            }).ToList())));
            break;
        case "approve": // approve <requestId> [host|page] [minutes]: the parent's approval; prints the host clock (ms) around the call
        {
            var a = parts[1].Split(' ');
            var scope = a.Length > 1 && a[1] == "page" ? ApproveScope.Page : ApproveScope.Host;
            var duration = a.Length > 2 ? ApprovalDuration.For(int.Parse(a[2])) : ApprovalDuration.Always;
            var before = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            family.Decide(a[0], true, scope, duration, null);
            Console.WriteLine($"APPROVED {a[0]} before_ms={before} after_ms={DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}");
            break;
        }
        case "rules": // every site rule: id, member, pattern, action, expiresAt (to find an approval's rule for unapprove)
            Console.WriteLine("RULES " + JsonSerializer.Serialize(family.WithHub((hub, _) => hub.Config.Rules.Select(r => new
            {
                id = r.Id, member = r.MemberId, pattern = r.Pattern, action = r.Action.ToString(), expiresAt = r.ExpiresAt,
            }).ToList())));
            break;
        case "addrule": // addrule <id> <member> <domain|prefix|wildcard> <allow|block> <pattern> [minutes]: a parent's rule on the rules screen
        {
            var a = parts[1].Split(' ');
            var rule = new Rule(a[0], a[1], a[4], Enum.Parse<PatternType>(a[2], true), Enum.Parse<RuleAction>(a[3], true),
                ExpiresAt: a.Length > 5 ? DateTimeOffset.UtcNow.AddMinutes(int.Parse(a[5])) : null);
            Console.WriteLine($"ADDED {a[0]} version={family.WithHub((hub, now) => { hub.AddRule(rule, now); return hub.Version; })} expiresAt={rule.ExpiresAt?.ToUnixTimeMilliseconds()}");
            break;
        }
        case "unapprove": // unapprove <ruleId>: removes an approval's rule again (to repeat a measurement with the same site)
            Console.WriteLine($"UNAPPROVED version={family.WithHub((hub, now) => { hub.RemoveRule(parts[1], now); return hub.Version; })}");
            break;
        case "revoke":
            Console.WriteLine($"REVOKED {family.Devices!.Revoke(parts[1], DateTimeOffset.UtcNow)}");
            break;
        case "quit":
            goto stop;
    }
}
stop:
using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(10));
await server.StopAsync(timeout.Token);
return 0;
