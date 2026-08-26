using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace DirectConnect.WindowsTestPeer.Security;

/// <summary>
/// Everything derived from one ECDH exchange. Keys are directional: what one side
/// transmits with, the other side receives with.
/// </summary>
public sealed class SessionKeys
{
    public SessionKeys(
        byte[] transmitKey,
        byte[] receiveKey,
        byte[] transmitNoncePrefix,
        byte[] receiveNoncePrefix,
        string verificationCode)
    {
        TransmitKey = transmitKey;
        ReceiveKey = receiveKey;
        TransmitNoncePrefix = transmitNoncePrefix;
        ReceiveNoncePrefix = receiveNoncePrefix;
        VerificationCode = verificationCode;
    }

    public byte[] TransmitKey { get; }
    public byte[] ReceiveKey { get; }
    public byte[] TransmitNoncePrefix { get; }
    public byte[] ReceiveNoncePrefix { get; }
    public string VerificationCode { get; }
}

/// <summary>
/// HKDF-SHA256 with the same salt and labels as the Android SDK. The Windows peer is
/// always the responder, so it transmits with the responder-to-initiator key.
/// </summary>
public static class KeyDerivation
{
    public const int KeySize = 32;
    public const int NoncePrefixSize = 4;
    public const int VerificationCodeDigits = 6;

    private const string SaltLabel = "DirectConnect v1 salt";
    private const string InitiatorKeyLabel = "DirectConnect v1 initiator-to-responder key";
    private const string InitiatorNonceLabel = "DirectConnect v1 initiator-to-responder nonce";
    private const string ResponderKeyLabel = "DirectConnect v1 responder-to-initiator key";
    private const string ResponderNonceLabel = "DirectConnect v1 responder-to-initiator nonce";
    private const string VerificationLabel = "DirectConnect v1 verification";

    public static SessionKeys DeriveSessionKeys(
        byte[] sharedSecret,
        byte[] initiatorPublicKey,
        byte[] responderPublicKey,
        bool isInitiator)
    {
        var salt = TranscriptSalt(initiatorPublicKey, responderPublicKey);
        var prk = HKDF.Extract(HashAlgorithmName.SHA256, sharedSecret, salt);

        var initiatorKey = Expand(prk, InitiatorKeyLabel, KeySize);
        var initiatorNonce = Expand(prk, InitiatorNonceLabel, NoncePrefixSize);
        var responderKey = Expand(prk, ResponderKeyLabel, KeySize);
        var responderNonce = Expand(prk, ResponderNonceLabel, NoncePrefixSize);

        return new SessionKeys(
            transmitKey: isInitiator ? initiatorKey : responderKey,
            receiveKey: isInitiator ? responderKey : initiatorKey,
            transmitNoncePrefix: isInitiator ? initiatorNonce : responderNonce,
            receiveNoncePrefix: isInitiator ? responderNonce : initiatorNonce,
            verificationCode: VerificationCode(prk));
    }

    /// <summary>
    /// Six digits both users compare out loud. It comes from the shared secret and both
    /// public keys, so a man in the middle holding two different ECDH exchanges cannot
    /// make the two devices show the same code.
    /// </summary>
    public static string VerificationCode(byte[] pseudoRandomKey)
    {
        var bytes = Expand(pseudoRandomKey, VerificationLabel, 4);
        uint value = BinaryPrimitives.ReadUInt32BigEndian(bytes);
        return (value % 1_000_000).ToString().PadLeft(VerificationCodeDigits, '0');
    }

    public static byte[] TranscriptSalt(byte[] initiatorPublicKey, byte[] responderPublicKey)
    {
        using var digest = SHA256.Create();
        var label = Encoding.UTF8.GetBytes(SaltLabel);
        digest.TransformBlock(label, 0, label.Length, null, 0);
        digest.TransformBlock(initiatorPublicKey, 0, initiatorPublicKey.Length, null, 0);
        digest.TransformFinalBlock(responderPublicKey, 0, responderPublicKey.Length);
        return digest.Hash!;
    }

    public static byte[] Extract(byte[] salt, byte[] inputKeyMaterial) =>
        HKDF.Extract(HashAlgorithmName.SHA256, inputKeyMaterial, salt);

    public static byte[] Expand(byte[] pseudoRandomKey, string label, int length) =>
        HKDF.Expand(HashAlgorithmName.SHA256, pseudoRandomKey, length, Encoding.UTF8.GetBytes(label));
}
