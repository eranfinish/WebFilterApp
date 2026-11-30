#:project ../../../../../../WebFilter.Service/WebFilter.Service.csproj
#:property TargetFramework=net10.0-windows
#:property PublishAot=false

// Test-vector generator for :hub-client (a .NET 10 file-based app; nothing from it is shipped).
//
//   dotnet run src/android/hub-client/src/test/resources/vectors/GenerateProofVectors.cs -- src/android/hub-client/src/test/resources/vectors/proof-vectors.json
//
// It builds its own tiny PKI (a CA and a server leaf with EKU serverAuth, no machine name or other personal data in them), then
// calls the REAL hub code on those bytes: HubPairing.AgentProofData / HubPairing.Mac (the pairing proofs) and
// HubCertificates.IssueClientCertificate (the device certificate). The Kotlin test checks its own implementation against the
// output, so the comparison is between two implementations, not an implementation and itself.

using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using WebFilter.Service.Hub;

if (args.Length != 1)
{
    Console.Error.WriteLine("usage: GenerateProofVectors <outFile>");
    return 2;
}

var now = DateTimeOffset.UtcNow.AddMinutes(-5);

using var caKey = ECDsa.Create(ECCurve.NamedCurves.nistP256);
var caRequest = new CertificateRequest("CN=WebFilter Hub CA vector", caKey, HashAlgorithmName.SHA256);
caRequest.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, true, 0, true));
caRequest.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign | X509KeyUsageFlags.CrlSign, true));
var ca = caRequest.CreateSelfSigned(now, now.AddYears(30));

using var serverKey = ECDsa.Create(ECCurve.NamedCurves.nistP256);
var serverRequest = new CertificateRequest("CN=WebFilter Hub vector", serverKey, HashAlgorithmName.SHA256);
var san = new SubjectAlternativeNameBuilder();
san.AddIpAddress(IPAddress.Loopback);
serverRequest.CertificateExtensions.Add(san.Build());
serverRequest.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
serverRequest.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
serverRequest.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension([new Oid("1.3.6.1.5.5.7.3.1")], false));
using var server = serverRequest.Create(ca, now, now.AddYears(30), RandomNumberGenerator.GetBytes(16));

using var deviceKey = ECDsa.Create(ECCurve.NamedCurves.nistP256);
var csr = new CertificateRequest("CN=device:vector-device", deviceKey, HashAlgorithmName.SHA256).CreateSigningRequest();

var certificates = new HubCertificates { HubId = "vector", Ca = ca, Server = server };
using var issued = certificates.IssueClientCertificate(csr, "vector-device");

// Lower case with dashes on purpose: Normalize must turn it into ABCDEFGHJKMN before it becomes the HMAC key.
const string code = "abcd-efgh-jkmn";
var vectors = new Dictionary<string, string>
{
    ["code"] = code,
    ["csrDerBase64"] = Convert.ToBase64String(csr),
    ["serverLeafDerBase64"] = Convert.ToBase64String(server.RawData),
    ["caDerBase64"] = Convert.ToBase64String(ca.RawData),
    ["clientCertDerBase64"] = Convert.ToBase64String(issued.RawData),
    // The agent's proof: HMAC(code, CSR || SHA-256(server TLS LEAF)).
    ["agentProofBase64"] = Convert.ToBase64String(HubPairing.Mac(code, HubPairing.AgentProofData(csr, server.RawData))),
    // Negative vector: the same over the CA (what the comment in HubApi.cs wrongly describes). The hub refuses it with 403.
    ["agentProofOverCaBase64"] = Convert.ToBase64String(HubPairing.Mac(code, HubPairing.AgentProofData(csr, ca.RawData))),
    // The hub's proof: HMAC(code, client certificate DER || hub CA DER).
    ["hubProofBase64"] = Convert.ToBase64String(HubPairing.Mac(code, issued.RawData, ca.RawData)),
    // The same, in the wrong order (negative).
    ["hubProofWrongOrderBase64"] = Convert.ToBase64String(HubPairing.Mac(code, ca.RawData, issued.RawData)),
    // Finding (A0-8): the hub's own ChainsTo accepts a device certificate as a hub certificate; the Kotlin client must not.
    ["csharpChainsToAcceptsDeviceCertAsHub"] = HubCertificates.ChainsTo(issued, ca).ToString(),
};
File.WriteAllText(args[0], JsonSerializer.Serialize(vectors, new JsonSerializerOptions { WriteIndented = true }));
Console.WriteLine($"wrote {args[0]}");
return 0;
