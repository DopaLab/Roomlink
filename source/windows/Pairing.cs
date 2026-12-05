using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;

namespace Roomlink;

internal static class Pairing
{
    internal const int StreamPort = 47821, DiscoveryPort = 47822;
    internal const int NonceSize = 16;

    internal static async Task Advertise(IPAddress host, CancellationToken stop)
    {
        using var udp = new UdpClient(DiscoveryPort);
        var name = new string(Environment.MachineName.Where(c => char.IsLetterOrDigit(c) || c is '-' or '_').Take(40).ToArray());
        byte[] response = Encoding.UTF8.GetBytes($"ROOMLINK/2 {host} {name}");
        while (!stop.IsCancellationRequested)
        {
            var query = await udp.ReceiveAsync(stop).ConfigureAwait(false);
            if (!query.Buffer.AsSpan().SequenceEqual("ROOMLINK/2?"u8)) continue;
            await udp.SendAsync(response, query.RemoteEndPoint, stop).ConfigureAwait(false);
        }
    }

    internal static string Confirm(Stream stream, byte[] fingerprint)
    {
        // The TV commits its challenge before the PC reveals its own.
        var commitment = new byte[32];
        stream.ReadExactly(commitment);
        var pc = RandomNumberGenerator.GetBytes(NonceSize);
        stream.Write(pc);
        stream.Flush();
        var tv = new byte[NonceSize];
        stream.ReadExactly(tv);
        if (!CryptographicOperations.FixedTimeEquals(commitment, SHA256.HashData(tv)))
            throw new IOException("The TV pairing challenge did not match.");
        return Code(fingerprint, tv, pc);
    }

    internal static string Code(byte[] fingerprint, byte[] tv, byte[] pc)
    {
        byte[] digest = SHA256.HashData([..fingerprint, ..tv, ..pc]);
        return (BinaryPrimitives.ReadUInt32BigEndian(digest) % 1_000_000).ToString("D6");
    }

    internal static void SendFailure(Stream stream, string message, bool modern)
    {
        stream.WriteByte(3);
        if (modern) WriteMessage(stream, message);
    }

    private static void WriteMessage(Stream stream, string message)
    {
        var bytes = Encoding.UTF8.GetBytes(message[..Math.Min(240, message.Length)]);
        Span<byte> size = stackalloc byte[2];
        BinaryPrimitives.WriteUInt16BigEndian(size, (ushort)bytes.Length);
        stream.Write(size);
        stream.Write(bytes);
        stream.Flush();
    }

    internal static async Task<string?> ReadTvReport(Stream stream, CancellationToken stop)
    {
        var kind = new byte[1];
        if (await stream.ReadAsync(kind, stop).ConfigureAwait(false) == 0 || kind[0] == 0) return null;
        var size = new byte[2];
        await stream.ReadExactlyAsync(size, stop).ConfigureAwait(false);
        var length = BinaryPrimitives.ReadUInt16BigEndian(size);
        if (kind[0] != 1 || length > 960) return "The TV sent an invalid playback report.";
        var bytes = new byte[length];
        await stream.ReadExactlyAsync(bytes, stop).ConfigureAwait(false);
        return Encoding.UTF8.GetString(bytes);
    }
}
