using System.Buffers.Binary;
using System.Runtime.InteropServices;

namespace Roomlink;

internal sealed record DisplaySource(string Id, Rectangle Area, bool Primary)
{
    internal static DisplaySource[] Read() => Screen.AllScreens.OrderByDescending(screen => screen.Primary)
        .Select(screen => new DisplaySource(screen.DeviceName, screen.Bounds, screen.Primary)).ToArray();

    public override string ToString()
    {
        var number = Id.Split("DISPLAY", StringSplitOptions.None).Last();
        return $"{(Primary ? "Main display" : $"Display {number}")}   ·   {Area.Width} × {Area.Height}";
    }
}

internal readonly record struct VideoArea(int Left, int Top, int Width, int Height)
{
    internal static VideoArea Fit(Rectangle screen, Quality stream)
    {
        int width = stream.Width, height = stream.Height;
        if ((long)screen.Width * height >= (long)width * screen.Height)
            height = Math.Max(2, (int)((long)width * screen.Height / screen.Width) & ~1);
        else
            width = Math.Max(2, (int)((long)height * screen.Width / screen.Height) & ~1);
        return new(((stream.Width - width) / 2) & ~1, ((stream.Height - height) / 2) & ~1, width, height);
    }

    internal void Write(Stream stream)
    {
        Span<byte> bytes = stackalloc byte[8];
        BinaryPrimitives.WriteUInt16BigEndian(bytes, (ushort)Left);
        BinaryPrimitives.WriteUInt16BigEndian(bytes[2..], (ushort)Top);
        BinaryPrimitives.WriteUInt16BigEndian(bytes[4..], (ushort)Width);
        BinaryPrimitives.WriteUInt16BigEndian(bytes[6..], (ushort)Height);
        stream.Write(bytes);
    }
}

internal static class DesktopTopology
{
    private const uint Apply = 0x80;
    private const uint TopologyExtend = 0x4;
    private const uint ActivePaths = 0x2, QueryVirtualModes = 0x10, QueryVirtualRefresh = 0x40;
    private const uint SuppliedConfig = 0x20, SaveToDatabase = 0x200;
    private const uint SetVirtualModes = 0x8000, SetVirtualRefresh = 0x20000, ValidateOnly = 0x40;
    private const int PathSize = 72, ModeSize = 64, BufferTooSmall = 122, InvalidParameter = 87;

    internal sealed class Snapshot(byte[] paths, uint pathCount, byte[] modes, uint modeCount, uint flags)
    {
        internal int Restore(bool validateOnly = false) => SetSuppliedConfig(pathCount, paths, modeCount, modes,
            SuppliedConfig | flags | (validateOnly ? ValidateOnly : Apply | SaveToDatabase));
    }

    internal static Snapshot Capture()
    {
        uint flags = ActivePaths | QueryVirtualModes;
        if (OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000)) flags |= QueryVirtualRefresh;
        int result = TryCapture(flags, out var snapshot);
        if (result == InvalidParameter && (flags & QueryVirtualRefresh) != 0)
            result = TryCapture(ActivePaths | QueryVirtualModes, out snapshot);
        return result == 0 && snapshot != null ? snapshot
            : throw new InvalidOperationException($"Windows did not provide the current display layout (error {result}).");
    }

    private static int TryCapture(uint flags, out Snapshot? snapshot)
    {
        snapshot = null;
        for (int attempt = 0; attempt < 5; attempt++)
        {
            int result = GetDisplayConfigBufferSizes(flags, out uint pathCount, out uint modeCount);
            if (result != 0) return result;
            if (pathCount == 0) return InvalidParameter;
            byte[] paths = new byte[checked((int)pathCount * PathSize)];
            byte[] modes = new byte[checked((int)modeCount * ModeSize)];
            result = QueryDisplayConfig(flags, ref pathCount, paths, ref modeCount, modes, 0);
            if (result == BufferTooSmall) continue;
            if (result == 0)
                snapshot = new Snapshot(paths, pathCount, modes, modeCount, SetVirtualModes |
                    ((flags & QueryVirtualRefresh) != 0 ? SetVirtualRefresh : 0));
            return result;
        }
        return BufferTooSmall;
    }

    [DllImport("user32.dll", ExactSpelling = true)]
    private static extern int SetDisplayConfig(uint pathCount, nint paths, uint modeCount, nint modes, uint flags);

    [DllImport("user32.dll", ExactSpelling = true)]
    private static extern int GetDisplayConfigBufferSizes(uint flags, out uint pathCount, out uint modeCount);

    [DllImport("user32.dll", ExactSpelling = true)]
    private static extern int QueryDisplayConfig(uint flags, ref uint pathCount, [Out] byte[] paths,
        ref uint modeCount, [Out] byte[] modes, nint topologyId);

    [DllImport("user32.dll", EntryPoint = "SetDisplayConfig", ExactSpelling = true)]
    private static extern int SetSuppliedConfig(uint pathCount, [In] byte[] paths,
        uint modeCount, [In] byte[] modes, uint flags);

    internal static int Extend() => SetDisplayConfig(0, 0, 0, 0, Apply | TopologyExtend);
}
