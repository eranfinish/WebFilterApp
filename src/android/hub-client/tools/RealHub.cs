#:project ../../../WebFilter.Service/WebFilter.Service.csproj
#:property TargetFramework=net10.0-windows
#:property PublishAot=false

// Harness for RealHubTest (opt-in): the REAL hub (FamilyService + HubServer from WebFilter.Service, unmodified) on loopback,
// driven over stdin/stdout, the way HubSyncTests runs it. All state lives in the data directory it is given (a temp folder).
//
//   dotnet run src/android/hub-client/tools/RealHub.cs -- <dataDir> <bundle.json>
//
// stdout: "READY port=<n> code=<XXXX-XXXX-XXXX>" once listening. stdin commands (one per line):
//   newcode   -> "CODE <code>"          a fresh pairing code
//   push      -> "PUSHED version=<n>"   a settings change (bumps the version, the change stream announces it)
//   devices   -> "DEVICES <json>"       every paired device: id, os, revoked, revokedReason, lastSeen
//   revoke <deviceId> -> "REVOKED <true|false>"   what a parent's Revoke on the Devices screen does
//   quit

using System.Text.Json;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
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
    HubBindAddress = "127.0.0.1", HubPort = 0, BootstrapBundlePath = args[1],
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
