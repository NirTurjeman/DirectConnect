using System.Text.Json;
using DirectConnect.WindowsTestPeer.Protocol;
using DirectConnect.WindowsTestPeer.Security;
using Xunit;

namespace DirectConnect.WindowsTestPeer.Tests;

/// <summary>
/// Asserts the Windows implementation against security-test-vectors.json.
/// The Android SDK runs the same assertions against the same file, so neither side
/// can change a label, a nonce layout or an encoding without the other side failing.
/// </summary>
public class SharedTestVectorsTests
{
    private static readonly Dictionary<string, string> Vectors = SharedTestVectors.Load();

    [Fact]
    public void PublicKeyEncodingMatches()
    {
        Assert.Equal(Vectors["initiatorPublic"], Hex(KeyExchangeFor("initiator").PublicKey));
        Assert.Equal(Vectors["responderPublic"], Hex(KeyExchangeFor("responder").PublicKey));
    }

    [Fact]
    public void EcdhSharedSecretMatches()
    {
        using var initiator = KeyExchangeFor("initiator");
        using var responder = KeyExchangeFor("responder");

        Assert.Equal(Vectors["sharedSecret"], Hex(initiator.ComputeSharedSecret(responder.PublicKey)));
        Assert.Equal(Vectors["sharedSecret"], Hex(responder.ComputeSharedSecret(initiator.PublicKey)));
    }

    [Fact]
    public void SaltAndPseudoRandomKeyMatch()
    {
        var salt = KeyDerivation.TranscriptSalt(Bytes("initiatorPublic"), Bytes("responderPublic"));

        Assert.Equal(Vectors["salt"], Hex(salt));
        Assert.Equal(Vectors["prk"], Hex(KeyDerivation.Extract(salt, Bytes("sharedSecret"))));
    }

    [Fact]
    public void DirectionalKeysAndVerificationCodeMatch()
    {
        var keys = KeyDerivation.DeriveSessionKeys(
            Bytes("sharedSecret"),
            Bytes("initiatorPublic"),
            Bytes("responderPublic"),
            isInitiator: false);

        Assert.Equal(Vectors["responderToInitiatorKey"], Hex(keys.TransmitKey));
        Assert.Equal(Vectors["responderToInitiatorNoncePrefix"], Hex(keys.TransmitNoncePrefix));
        Assert.Equal(Vectors["initiatorToResponderKey"], Hex(keys.ReceiveKey));
        Assert.Equal(Vectors["initiatorToResponderNoncePrefix"], Hex(keys.ReceiveNoncePrefix));
        Assert.Equal(Vectors["verificationCode"], keys.VerificationCode);
    }

    [Fact]
    public void NonceAndAdditionalDataMatch()
    {
        long sequence = long.Parse(Vectors["sequence"]);
        long messageId = long.Parse(Vectors["messageId"]);

        Assert.Equal(
            Vectors["nonce"],
            Hex(SecureChannel.Nonce(Bytes("initiatorToResponderNoncePrefix"), sequence)));
        Assert.Equal(
            Vectors["aad"],
            Hex(SecureChannel.AdditionalData(MessageType.MESSAGE, messageId, sequence)));
    }

    /// <summary>Windows produces the exact ciphertext Android recorded for the same inputs.</summary>
    [Fact]
    public void AesGcmCiphertextMatches()
    {
        using var sender = new SecureChannel(InitiatorKeys());
        var sealedPacket = sender.Encrypt(PlaintextPacket());

        Assert.Equal(Vectors["securedPayload"], Hex(sealedPacket.Payload));
    }

    /// <summary>Windows decrypts what Android encrypted.</summary>
    [Fact]
    public void AesGcmDecryptsTheRecordedCiphertext()
    {
        using var receiver = new SecureChannel(ResponderKeys());
        var sealedPacket = new Packet(
            ProtocolConstants.ProtocolVersion,
            MessageType.MESSAGE,
            long.Parse(Vectors["messageId"]),
            Bytes("securedPayload"));

        Assert.Equal(Hex(Bytes("plaintext")), Hex(receiver.Decrypt(sealedPacket).Payload));
    }

    [Fact]
    public void MessageTypeCodeMatches()
    {
        Assert.Equal(Vectors["messageType"], ((int)MessageType.MESSAGE).ToString());
    }

    [Fact]
    public void ProtocolConstantsMatchAndroid()
    {
        Assert.Equal(0xDC01, ProtocolConstants.Magic);
        Assert.Equal(1, ProtocolConstants.ProtocolVersion);
        Assert.Equal(16, ProtocolConstants.HeaderSize);
        Assert.Equal("secp256r1", Vectors["curve"]);
    }

    private static SessionKeys InitiatorKeys() => new(
        transmitKey: Bytes("initiatorToResponderKey"),
        receiveKey: Bytes("responderToInitiatorKey"),
        transmitNoncePrefix: Bytes("initiatorToResponderNoncePrefix"),
        receiveNoncePrefix: Bytes("responderToInitiatorNoncePrefix"),
        verificationCode: Vectors["verificationCode"]);

    private static SessionKeys ResponderKeys() => new(
        transmitKey: Bytes("responderToInitiatorKey"),
        receiveKey: Bytes("initiatorToResponderKey"),
        transmitNoncePrefix: Bytes("responderToInitiatorNoncePrefix"),
        receiveNoncePrefix: Bytes("initiatorToResponderNoncePrefix"),
        verificationCode: Vectors["verificationCode"]);

    private static Packet PlaintextPacket() => new(
        ProtocolConstants.ProtocolVersion,
        MessageType.MESSAGE,
        long.Parse(Vectors["messageId"]),
        Bytes("plaintext"));

    private static KeyExchange KeyExchangeFor(string role) =>
        KeyExchange.FromPrivateScalar(Bytes(role + "Private"), Bytes(role + "Public"));

    private static byte[] Bytes(string key) => SharedTestVectors.HexToBytes(Vectors[key]);

    private static string Hex(byte[] bytes) => Convert.ToHexString(bytes).ToLowerInvariant();
}

public static class SharedTestVectors
{
    private const string FileName = "security-test-vectors.json";

    public static Dictionary<string, string> Load()
    {
        using var document = JsonDocument.Parse(File.ReadAllText(Locate()));
        var values = new Dictionary<string, string>();
        foreach (var property in document.RootElement.EnumerateObject())
        {
            if (property.Value.ValueKind == JsonValueKind.String)
            {
                values[property.Name] = property.Value.GetString()!;
            }
        }
        return values;
    }

    public static byte[] HexToBytes(string text) => Convert.FromHexString(text);

    private static string Locate()
    {
        var directory = new DirectoryInfo(Directory.GetCurrentDirectory());
        while (directory != null)
        {
            var candidate = Path.Combine(directory.FullName, FileName);
            if (File.Exists(candidate))
            {
                return candidate;
            }
            directory = directory.Parent;
        }
        throw new FileNotFoundException($"{FileName} was not found above {Directory.GetCurrentDirectory()}");
    }
}
