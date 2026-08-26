using System.Security.Cryptography;

namespace DirectConnect.WindowsTestPeer.Security;

/// <summary>
/// Ephemeral ECDH on curve P-256, matching the Android SDK.
///
/// Public keys travel as the 65-byte SEC1 uncompressed point:
/// 0x04 || X (32 bytes, big endian) || Y (32 bytes, big endian).
/// </summary>
public sealed class KeyExchange : IDisposable
{
    public const int PublicKeySize = 65;
    private const int CoordinateSize = 32;
    private const byte UncompressedPointTag = 0x04;

    private ECDiffieHellman? _ecdh;

    public KeyExchange()
        : this(ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256))
    {
    }

    internal KeyExchange(ECDiffieHellman ecdh)
    {
        _ecdh = ecdh;
        PublicKey = EncodePublicKey(ecdh.ExportParameters(false));
    }

    public byte[] PublicKey { get; }

    public byte[] ComputeSharedSecret(byte[] remotePublicKey)
    {
        var ecdh = _ecdh ?? throw new InvalidOperationException("Key exchange already disposed");
        using var remote = ECDiffieHellman.Create(DecodePublicKey(remotePublicKey));
        return ecdh.DeriveRawSecretAgreement(remote.PublicKey);
    }

    public void Dispose()
    {
        _ecdh?.Dispose();
        _ecdh = null;
    }

    internal static KeyExchange FromPrivateScalar(byte[] scalar, byte[] publicKey)
    {
        var point = DecodePublicKey(publicKey).Q;
        var parameters = new ECParameters
        {
            Curve = ECCurve.NamedCurves.nistP256,
            D = scalar,
            Q = point
        };
        parameters.Validate();
        return new KeyExchange(ECDiffieHellman.Create(parameters));
    }

    public static byte[] EncodePublicKey(ECParameters parameters)
    {
        var encoded = new byte[PublicKeySize];
        encoded[0] = UncompressedPointTag;
        Buffer.BlockCopy(parameters.Q.X!, 0, encoded, 1, CoordinateSize);
        Buffer.BlockCopy(parameters.Q.Y!, 0, encoded, 1 + CoordinateSize, CoordinateSize);
        return encoded;
    }

    public static ECParameters DecodePublicKey(byte[] bytes)
    {
        if (bytes.Length != PublicKeySize || bytes[0] != UncompressedPointTag)
        {
            throw new ArgumentException($"Public key must be a {PublicKeySize} byte uncompressed P-256 point");
        }

        var x = new byte[CoordinateSize];
        var y = new byte[CoordinateSize];
        Buffer.BlockCopy(bytes, 1, x, 0, CoordinateSize);
        Buffer.BlockCopy(bytes, 1 + CoordinateSize, y, 0, CoordinateSize);

        return new ECParameters
        {
            Curve = ECCurve.NamedCurves.nistP256,
            Q = new ECPoint { X = x, Y = y }
        };
    }
}
