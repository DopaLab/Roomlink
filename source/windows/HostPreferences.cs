using System.Text.Json;

namespace Roomlink;

internal sealed record HostPreferences(int MaxQuality = 1, bool TvAudio = false, string? Endpoint = null,
    bool Cursor = true, bool Compatibility = false, string? DisplayId = null)
{
    private static string Folder => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Roomlink");

    internal static string LastErrorPath => Path.Combine(Folder, "last-error.txt");

    internal static HostPreferences Load()
    {
        try
        {
            return JsonSerializer.Deserialize<HostPreferences>(File.ReadAllText(Path.Combine(Folder, "settings.json")))
                ?? new();
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or JsonException)
        {
            return new();
        }
    }

    internal void Save()
    {
        var pending = Path.Combine(Folder, $"settings-{Environment.ProcessId}.tmp");
        try
        {
            Directory.CreateDirectory(Folder);
            File.WriteAllText(pending, JsonSerializer.Serialize(this));
            File.Move(pending, Path.Combine(Folder, "settings.json"), true);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException) { }
    }
}
