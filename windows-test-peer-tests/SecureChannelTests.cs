using System.Text;
using DirectConnect.WindowsTestPeer.Protocol;
using DirectConnect.WindowsTestPeer.Security;
using Xunit;

namespace DirectConnect.WindowsTestPeer.Tests;

public class SecureChannelTests
{
    private static readonly byte[] Plaintext = Encoding.UTF8.GetBytes("Hello Secure Android");

    [Fact]
    public void BothSidesDeriveTheSameSharedSecret()
    {
        using var initiator = new KeyExchange();
        using var responder = new KeyExchange();

        Assert.Equal(
            initiator.ComputeSharedSecret(responder.PublicKey),
            responder.ComputeSharedSecret(initiator.PublicKey));
    }

    [Fact]
    public void EverySessionUsesAFreshKeyPair()
    {
        using var first = new KeyExchange();
        using var second = new KeyExchange();

        Assert.NotEqual(first.PublicKey, second.PublicKey);
        Assert.Equal(KeyExchange.PublicKeySize, first.PublicKey.Length);
        Assert.Equal(0x04, first.PublicKey[0]);
    }

    [Fact]
    public void BothSidesDeriveMatchingDirectionalKeysAndTheSameCode()
    {
        var (initiatorKeys, responderKeys) = Agree();

        Assert.Equal(initiatorKeys.TransmitKey, responderKeys.ReceiveKey);
        Assert.Equal(initiatorKeys.ReceiveKey, responderKeys.TransmitKey);
        Assert.Equal(initiatorKeys.VerificationCode, responderKeys.VerificationCode);
        Assert.Equal(6, initiatorKeys.VerificationCode.Length);
        Assert.NotEqual(initiatorKeys.TransmitKey, initiatorKeys.ReceiveKey);
    }

    [Fact]
    public void EncryptThenDecryptReturnsTheOriginalPlaintext()
    {
        var (sender, receiver) = ChannelPair();
        using var _ = sender;
        using var __ = receiver;

        var sealedPacket = sender.Encrypt(Message(1));

        Assert.NotEqual(Plaintext, sealedPacket.Payload);
        Assert.Equal(Plaintext, receiver.Decrypt(sealedPacket).Payload);
    }

    [Fact]
    public void ModifiedCiphertextFailsAuthentication()
    {
        var (sender, receiver) = ChannelPair();
        using var _ = sender;
        using var __ = receiver;

        var sealedPacket = sender.Encrypt(Message(1));
        var tampered = (byte[])sealedPacket.Payload.Clone();
        tampered[SecureChannel.SequenceSize] ^= 0x01;

        Assert.Throws<DecryptionFailedException>(() =>
            receiver.Decrypt(new Packet(sealedPacket.ProtocolVersion, sealedPacket.MessageType, sealedPacket.MessageId, tampered)));
    }

    [Fact]
    public void ModifiedTagFailsAuthentication()
    {
        var (sender, receiver) = ChannelPair();
        using var _ = sender;
        using var __ = receiver;

        var sealedPacket = sender.Encrypt(Message(1));
        var tampered = (byte[])sealedPacket.Payload.Clone();
        tampered[^1] ^= 0x01;

        Assert.Throws<DecryptionFailedException>(() =>
            receiver.Decrypt(new Packet(sealedPacket.ProtocolVersion, sealedPacket.MessageType, sealedPacket.MessageId, tampered)));
    }

    [Fact]
    public void ModifiedMessageIdFailsAuthenticationBecauseItIsInTheAad()
    {
        var (sender, receiver) = ChannelPair();
        using var _ = sender;
        using var __ = receiver;

        var sealedPacket = sender.Encrypt(Message(1));

        Assert.Throws<DecryptionFailedException>(() =>
            receiver.Decrypt(new Packet(sealedPacket.ProtocolVersion, sealedPacket.MessageType, 2, sealedPacket.Payload)));
    }

    [Fact]
    public void SamePlaintextWithDifferentSequencesProducesDifferentCiphertext()
    {
        var (sender, receiver) = ChannelPair();
        using var _ = sender;
        using var __ = receiver;

        Assert.NotEqual(sender.Encrypt(Message(1)).Payload, sender.Encrypt(Message(1)).Payload);
    }

    [Fact]
    public void ReplayedSequenceIsRejected()
    {
        var (sender, receiver) = ChannelPair();
        using var _ = sender;
        using var __ = receiver;

        var sealedPacket = sender.Encrypt(Message(1));
        receiver.Decrypt(sealedPacket);

        Assert.Throws<ReplayDetectedException>(() => receiver.Decrypt(sealedPacket));
    }

    [Fact]
    public void TruncatedPayloadIsRejected()
    {
        var (sender, receiver) = ChannelPair();
        using var _ = sender;
        using var __ = receiver;

        var sealedPacket = sender.Encrypt(Message(1));
        var truncated = sealedPacket.Payload.Take(4).ToArray();

        Assert.Throws<DecryptionFailedException>(() =>
            receiver.Decrypt(new Packet(sealedPacket.ProtocolVersion, sealedPacket.MessageType, sealedPacket.MessageId, truncated)));
    }

    private static Packet Message(long id) =>
        new(ProtocolConstants.ProtocolVersion, MessageType.MESSAGE, id, Plaintext);

    private static (SessionKeys, SessionKeys) Agree()
    {
        using var initiator = new KeyExchange();
        using var responder = new KeyExchange();

        return (
            KeyDerivation.DeriveSessionKeys(
                initiator.ComputeSharedSecret(responder.PublicKey),
                initiator.PublicKey,
                responder.PublicKey,
                isInitiator: true),
            KeyDerivation.DeriveSessionKeys(
                responder.ComputeSharedSecret(initiator.PublicKey),
                initiator.PublicKey,
                responder.PublicKey,
                isInitiator: false));
    }

    private static (SecureChannel, SecureChannel) ChannelPair()
    {
        var (initiatorKeys, responderKeys) = Agree();
        return (new SecureChannel(initiatorKeys), new SecureChannel(responderKeys));
    }
}
