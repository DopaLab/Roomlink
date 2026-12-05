using System.ComponentModel;
using System.Diagnostics;
using System.IO.Compression;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;

namespace Roomlink;

internal static class VirtualDisplaySetup
{
    internal const string Switch = "--setup-extend";
    internal const int RestartRequired = 3010;
    internal const int ApprovalCanceled = 1223;
    private const string HardwareId = @"Root\MttVDD";
    private const string ArchiveDigest = "9238068C6288E05445381E7BFB111D71E1A554D44F5F9293D5156D181C83C066";
    private static readonly string[] DriverFiles = ["MttVDD.inf", "MttVDD.cat", "MttVDD.dll"];
    private static readonly Guid DisplayClass = new("4d36e968-e325-11ce-bfc1-08002be10318");
    private const uint Present = 2, GenerateId = 1, HardwareProperty = 1;
    private const uint RegisterDevice = 0x19, RemoveDevice = 5;
    private const uint Started = 8, DisabledProblem = 22;
    private const int NoMoreItems = 259;
    private static readonly nint InvalidHandle = -1;

    internal static Process? RunElevated() => Process.Start(new ProcessStartInfo(
        Environment.ProcessPath ?? throw new InvalidOperationException("Roomlink could not find its executable."), Switch)
    {
        UseShellExecute = true,
        Verb = "runas",
        WorkingDirectory = AppContext.BaseDirectory
    });

    internal static int Install(nint owner)
    {
        using var user = WindowsIdentity.GetCurrent();
        if (!new WindowsPrincipal(user).IsInRole(WindowsBuiltInRole.Administrator))
            throw new UnauthorizedAccessException("Windows admin approval is required to install the virtual display.");

        using var mutex = new Mutex(false, @"Global\Roomlink.VirtualDisplaySetup");
        bool entered;
        try { entered = mutex.WaitOne(TimeSpan.FromSeconds(10)); }
        catch (AbandonedMutexException) { entered = true; }
        if (!entered) throw new InvalidOperationException("A virtual display setup is already running.");
        try { return InstallOrEnable(owner); }
        finally { mutex.ReleaseMutex(); }
    }

    private static int InstallOrEnable(nint owner)
    {
        var existing = FindExisting();
        if (existing is { } node)
        {
            uint statusResult = CM_Get_DevNode_Status(out var status, out var problem, node, 0);
            if (statusResult == 0 && (status & Started) != 0) return 0;
            if (statusResult == 0 && problem == DisabledProblem && CM_Enable_DevNode(node, 0) == 0) return 0;
        }

        using var package = OpenArchive();
        var classId = DisplayClass;
        nint devices = SetupDiCreateDeviceInfoList(ref classId, 0);
        if (devices == InvalidHandle) throw LastError("Create the display device list");
        var createdDevice = DeviceInfo.Create();
        bool registered = false, installed = false;
        string? staging = null;
        try
        {
            var protectedPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                "Roomlink");
            EnsureOrdinaryDirectory(protectedPath);
            staging = Path.Combine(protectedPath, "DisplaySetup-" + Guid.NewGuid().ToString("N"));
            EnsureOrdinaryDirectory(staging);
            foreach (var file in DriverFiles) Extract(package, file, Path.Combine(staging, file));
            SetDefaultConfiguration(package);

            if (existing is null)
            {
                if (!SetupDiCreateDeviceInfo(devices, "MttVDD", ref classId, "Virtual Display Driver",
                        0, GenerateId, ref createdDevice))
                    throw LastError("Create the virtual display");
                byte[] hardwareIds = Encoding.Unicode.GetBytes(HardwareId + "\0\0");
                if (!SetupDiSetDeviceRegistryProperty(devices, ref createdDevice, HardwareProperty,
                        hardwareIds, (uint)hardwareIds.Length))
                    throw LastError("Set the virtual display hardware ID");
                if (!SetupDiCallClassInstaller(RegisterDevice, devices, ref createdDevice))
                    throw LastError("Register the virtual display");
                registered = true;
            }

            // Windows may need the user's approval for this driver publisher on first use.
            if (!UpdateDriverForPlugAndPlayDevices(owner, HardwareId, Path.Combine(staging, "MttVDD.inf"),
                    0, out bool restart))
                throw LastError("Install the signed virtual display driver");
            installed = true;
            return restart ? RestartRequired : 0;
        }
        finally
        {
            if (registered && !installed) SetupDiCallClassInstaller(RemoveDevice, devices, ref createdDevice);
            SetupDiDestroyDeviceInfoList(devices);
            if (staging is not null)
            {
                try
                {
                    foreach (var file in DriverFiles) File.Delete(Path.Combine(staging, file));
                    Directory.Delete(staging);
                }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
        }
    }

    internal static ZipArchive OpenArchive()
    {
        using var resource = Assembly.GetExecutingAssembly().GetManifestResourceStream("Roomlink.VirtualDisplayDriver.zip")
            ?? throw new InvalidOperationException("The Roomlink display package is missing.");
        using var copy = new MemoryStream();
        resource.CopyTo(copy);
        byte[] payload = copy.ToArray();
        if (Convert.ToHexString(SHA256.HashData(payload)) != ArchiveDigest)
            throw new InvalidDataException("The built-in display package did not pass verification.");
        return new ZipArchive(new MemoryStream(payload, writable: false), ZipArchiveMode.Read);
    }

    private static void Extract(ZipArchive package, string name, string destination)
    {
        var entry = package.Entries.SingleOrDefault(item => item.Name == name)
            ?? throw new InvalidDataException($"The display package is missing {name}.");
        using var input = entry.Open();
        using var output = new FileStream(destination, FileMode.CreateNew, FileAccess.Write, FileShare.None);
        input.CopyTo(output);
    }

    private static void SetDefaultConfiguration(ZipArchive package)
    {
        const string folder = @"C:\VirtualDisplayDriver";
        string file = Path.Combine(folder, "vdd_settings.xml");
        if (File.Exists(file)) return;
        EnsureOrdinaryDirectory(folder);
        if (!File.Exists(file)) Extract(package, "vdd_settings.xml", file);
    }

    private static void EnsureOrdinaryDirectory(string path)
    {
        var directory = Directory.CreateDirectory(path);
        if ((directory.Attributes & FileAttributes.ReparsePoint) != 0)
            throw new IOException("The virtual display setup folder is redirected.");
    }

    private static uint? FindExisting()
    {
        var classId = DisplayClass;
        nint devices = SetupDiGetClassDevs(ref classId, 0, 0, Present);
        if (devices == InvalidHandle) throw LastError("Read existing display devices");
        try
        {
            var data = DeviceInfo.Create();
            byte[] property = new byte[4096];
            for (uint member = 0; ; member++)
            {
                if (!SetupDiEnumDeviceInfo(devices, member, ref data))
                {
                    if (Marshal.GetLastWin32Error() == NoMoreItems) return null;
                    throw LastError("Read a display device");
                }
                if (SetupDiGetDeviceRegistryProperty(devices, ref data, HardwareProperty, out _, property,
                        (uint)property.Length, out uint bytes) &&
                    Encoding.Unicode.GetString(property, 0, (int)bytes).Split('\0')
                        .Contains(HardwareId, StringComparer.OrdinalIgnoreCase))
                    return data.DevInst;
            }
        }
        finally { SetupDiDestroyDeviceInfoList(devices); }
    }

    private static Win32Exception LastError(string operation)
    {
        int code = Marshal.GetLastWin32Error();
        string message = (uint)code == 0xE0000242
            ? $"{operation} failed because Windows did not approve the driver publisher (0x{code:X8})."
            : $"{operation} failed (Windows error 0x{code:X8}).";
        return new Win32Exception(code, message);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DeviceInfo
    {
        internal uint Size;
        internal Guid ClassGuid;
        internal uint DevInst;
        internal nuint Reserved;
        internal static DeviceInfo Create() => new() { Size = (uint)Marshal.SizeOf<DeviceInfo>() };
    }

    [DllImport("setupapi.dll", SetLastError = true)]
    private static extern nint SetupDiCreateDeviceInfoList(ref Guid classGuid, nint owner);

    [DllImport("setupapi.dll", EntryPoint = "SetupDiGetClassDevsW", SetLastError = true)]
    private static extern nint SetupDiGetClassDevs(ref Guid classGuid, nint enumerator, nint owner, uint flags);

    [DllImport("setupapi.dll", EntryPoint = "SetupDiCreateDeviceInfoW", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool SetupDiCreateDeviceInfo(nint devices, string name, ref Guid classGuid,
        string description, nint owner, uint flags, ref DeviceInfo data);

    [DllImport("setupapi.dll", SetLastError = true)]
    private static extern bool SetupDiEnumDeviceInfo(nint devices, uint member, ref DeviceInfo data);

    [DllImport("setupapi.dll", EntryPoint = "SetupDiGetDeviceRegistryPropertyW", SetLastError = true)]
    private static extern bool SetupDiGetDeviceRegistryProperty(nint devices, ref DeviceInfo data, uint property,
        out uint propertyType, [Out] byte[] value, uint size, out uint requiredSize);

    [DllImport("setupapi.dll", EntryPoint = "SetupDiSetDeviceRegistryPropertyW", SetLastError = true)]
    private static extern bool SetupDiSetDeviceRegistryProperty(nint devices, ref DeviceInfo data, uint property,
        byte[] value, uint size);

    [DllImport("setupapi.dll", SetLastError = true)]
    private static extern bool SetupDiCallClassInstaller(uint function, nint devices, ref DeviceInfo data);

    [DllImport("setupapi.dll", SetLastError = true)]
    private static extern bool SetupDiDestroyDeviceInfoList(nint devices);

    [DllImport("newdev.dll", EntryPoint = "UpdateDriverForPlugAndPlayDevicesW", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool UpdateDriverForPlugAndPlayDevices(nint owner, string hardwareId,
        string inf, uint flags, out bool rebootRequired);

    [DllImport("cfgmgr32.dll")]
    private static extern uint CM_Get_DevNode_Status(out uint status, out uint problem, uint node, uint flags);

    [DllImport("cfgmgr32.dll")]
    private static extern uint CM_Enable_DevNode(uint node, uint flags);
}
