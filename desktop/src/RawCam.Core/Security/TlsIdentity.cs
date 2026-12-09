using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace RawCam.Core.Security;

/// <summary>
/// The host's TLS identity.
///
/// A self-signed certificate is generated on first run and kept in the user's
/// local application data. Nothing is trusted because Windows says so — the phone
/// pins the SHA-256 fingerprint of this certificate and refuses a different one,
/// which is the same model SSH host keys use.
/// </summary>
public sealed class TlsIdentity : IDisposable
{
    private const string FileName = "rawcam-identity.pfx";
    private const string PasswordFile = "rawcam-identity.key";

    private readonly X509Certificate2 _certificate;

    private TlsIdentity(X509Certificate2 certificate) => _certificate = certificate;

    public X509Certificate2 Certificate => _certificate;

    /// <summary>SHA-256 of the certificate's DER bytes, hex — what the phone pins.</summary>
    public string FingerprintSha256
    {
        get
        {
            using var sha = SHA256.Create();
            return Convert.ToHexString(sha.ComputeHash(_certificate.RawData));
        }
    }

    /// <summary>Short, human-comparable form shown in the UI.</summary>
    public string FingerprintGrouped =>
        string.Join(" ", FingerprintSha256.Chunk(4).Select(c => new string(c)));

    public static TlsIdentity LoadOrCreate()
    {
        var directory = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "RawCam");
        Directory.CreateDirectory(directory);

        var pfxPath = Path.Combine(directory, FileName);
        var passwordPath = Path.Combine(directory, PasswordFile);

        if (File.Exists(pfxPath) && File.Exists(passwordPath))
        {
            try
            {
                var stored = File.ReadAllText(passwordPath).Trim();
                return new TlsIdentity(X509CertificateLoader.LoadPkcs12(
                    File.ReadAllBytes(pfxPath), stored, X509KeyStorageFlags.UserKeySet));
            }
            catch (CryptographicException)
            {
                // Corrupt or unreadable: fall through and mint a new one. The phone
                // will see a fingerprint change and refuse, which is the correct
                // behaviour — it is better to fail loudly than to silently re-trust.
                File.Delete(pfxPath);
            }
        }

        var newPassword = Convert.ToBase64String(RandomNumberGenerator.GetBytes(24));

        using var rsa = RSA.Create(2048);
        var request = new CertificateRequest(
            "CN=RawCam Host", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);

        // SAN with no DNS names: this certificate identifies a machine to a phone
        // that already knows where it is, so name matching is not the trust anchor.
        var certificate = request.CreateSelfSigned(
            DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(10));

        File.WriteAllBytes(pfxPath, certificate.Export(X509ContentType.Pfx, newPassword));
        File.WriteAllText(passwordPath, newPassword);

        return new TlsIdentity(X509CertificateLoader.LoadPkcs12(
            File.ReadAllBytes(pfxPath), newPassword, X509KeyStorageFlags.UserKeySet));
    }

    public void Dispose() => _certificate.Dispose();
}
