using System.Diagnostics;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace Roomlink;

internal sealed class CaptureStartException(string userMessage, string detail, Exception? inner = null)
    : Exception(detail, inner)
{
    internal string UserMessage { get; } = userMessage;
}

internal sealed class Capture(string ffmpeg, SessionSettings settings)
{
    private sealed record Encoder(string Label, string[] Options, bool Direct = false);
    private static readonly Encoder Direct = new("NVIDIA / DXGI", ["-c:v", "h264_nvenc", "-preset", "p1",
        "-tune", "ull", "-zerolatency", "1", "-delay", "0", "-rc-lookahead", "0"], true);
    private static readonly Encoder[] Encoders =
    [
        Direct with { Label = "NVIDIA", Direct = false },
        new("Intel Quick Sync", ["-c:v", "h264_qsv", "-preset", "veryfast", "-async_depth", "1", "-look_ahead", "0"]),
        new("AMD", ["-c:v", "h264_amf", "-usage", "ultralowlatency", "-quality", "speed"]),
        new("CPU", ["-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency"])
    ];

    public void Send(Stream connection, byte index, IProgress<string> progress, CancellationToken token,
        Action? onStart = null, bool pictureArea = false)
    {
        MMDeviceEnumerator? enumerator = null;
        MMDevice? device = null;
        try
        {
            if (settings.TvAudio)
            {
                enumerator = new MMDeviceEnumerator();
                device = string.IsNullOrEmpty(settings.Endpoint)
                    ? enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia)
                    : enumerator.GetDevice(settings.Endpoint);
            }
        }
        catch (Exception error)
        {
            enumerator?.Dispose();
            throw new CaptureStartException("Windows audio could not start. Select PC speakers and reconnect.",
                $"Windows audio could not start: {error.Message}", error);
        }
        using var ownedEnumerator = enumerator;
        using var ownedDevice = device;
        var candidates = settings.Compatibility ? Encoders.TakeLast(1) : settings.SingleMonitor &&
            settings.Screen.Width == settings.Quality.Width && settings.Screen.Height == settings.Quality.Height
            ? new[] { Direct }.Concat(Encoders) : Encoders;
        var errors = new List<string>();
        foreach (var encoder in candidates)
        {
            token.ThrowIfCancellationRequested();
            progress.Report($"Starting {settings.Quality.Height}p with {encoder.Label}…");
            using var audio = device is null ? null : new WasapiLoopbackCapture(device);
            var rawFormat = audio is null ? null : GetRawFormat(audio.WaveFormat);
            using var process = Start(encoder, audio?.WaveFormat, rawFormat);
            using var terminate = token.Register(() => Kill(process));
            var stderr = process.StandardError.ReadToEndAsync();
            using var audioStop = CancellationTokenSource.CreateLinkedTokenSource(token);
            Task? writer = null;
            EventHandler<WaveInEventArgs>? onSamples = null;
            var capturing = false;
            var started = false;
            try
            {
                if (audio is not null)
                {
                    var wave = audio.WaveFormat;
                    var samples = new BufferedWaveProvider(wave)
                    {
                        BufferDuration = TimeSpan.FromMilliseconds(150), DiscardOnBufferOverflow = true, ReadFully = true
                    };
                    onSamples = (_, e) => samples.AddSamples(e.Buffer, 0, e.BytesRecorded);
                    audio.DataAvailable += onSamples;
                    audio.StartRecording();
                    capturing = true;
                    writer = Task.Run(() => SendSamples(process.StandardInput.BaseStream, samples, audioStop.Token));
                }

                var stdout = process.StandardOutput.BaseStream;
                // Pipe reads return available bytes immediately. Give TLS a full record on larger bursts.
                byte[] packet = new byte[16 * 1024];
                using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
                using var interrupt = deadline.Token.Register(() => Kill(process));
                deadline.CancelAfter(12000);
                var count = stdout.ReadAsync(packet, deadline.Token).AsTask().GetAwaiter().GetResult();
                deadline.CancelAfter(Timeout.Infinite);
                if (count == 0) throw new InvalidOperationException("The encoder returned no video.");
                started = true;
                onStart?.Invoke();
                connection.Write(new byte[] {pictureArea ? (byte)5 : (byte)0, index, (byte)(settings.TvAudio ? 1 : 0)});
                if (pictureArea) VideoArea.Fit(settings.Screen, settings.Quality).Write(connection);
                connection.Flush();
                progress.Report($"Streaming {settings.Quality}   ·   {encoder.Label}");
                do
                {
                    token.ThrowIfCancellationRequested();
                    connection.Write(packet, 0, count);
                    count = stdout.Read(packet, 0, packet.Length);
                } while (count > 0);
                throw new InvalidOperationException("Capture ended. Check that the Windows desktop is unlocked.");
            }
            catch (Exception error) when (!started && !token.IsCancellationRequested)
            {
                Kill(process);
                var detail = stderr.GetAwaiter().GetResult().Trim();
                var reason = detail.Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries)
                    .Take(2);
                errors.Add($"{encoder.Label}: {(detail.Length > 0 ? string.Join(" ", reason) : error.Message)}");
            }
            finally
            {
                audioStop.Cancel();
                Kill(process);
                if (capturing) audio!.StopRecording();
                if (onSamples is not null) audio!.DataAvailable -= onSamples;
                if (writer is not null)
                {
                    try { writer.GetAwaiter().GetResult(); }
                    catch (Exception error) when (error is IOException or ObjectDisposedException or OperationCanceledException) { }
                }
            }
        }
        throw new CaptureStartException("Windows could not start screen capture. Unlock the desktop and try Compatibility mode.",
            "Capture failed. " + string.Join(" / ", errors));
    }

    private Process Start(Encoder encoder, WaveFormat? audio, string? rawFormat)
    {
        var mode = settings.Quality;
        var screen = settings.Screen;
        var input = new ProcessStartInfo(ffmpeg)
        {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardInput = audio is not null,
            RedirectStandardOutput = true, RedirectStandardError = true
        };
        void Add(params string[] values)
        {
            foreach (var value in values) input.ArgumentList.Add(value);
        }
        var cursor = settings.Cursor ? "1" : "0";
        Add("-hide_banner", "-loglevel", "error", "-nostdin", "-thread_queue_size", "4");
        if (audio is not null) Add("-use_wallclock_as_timestamps", "1");
        if (encoder.Direct)
            Add("-f", "lavfi", "-i", $"ddagrab=framerate={mode.Fps}:draw_mouse={cursor}");
        else
            Add("-f", "gdigrab", "-framerate", $"{mode.Fps}", "-draw_mouse", cursor,
                "-offset_x", $"{screen.X}", "-offset_y", $"{screen.Y}",
                "-video_size", $"{screen.Width}x{screen.Height}", "-i", "desktop");
        if (audio is not null)
        {
            Add("-thread_queue_size", "24", "-probesize", "32", "-analyzeduration", "0",
                "-use_wallclock_as_timestamps", "1", "-isync", "0", "-f", rawFormat!,
                "-ar", $"{audio.SampleRate}", "-ac", $"{audio.Channels}", "-i", "pipe:0");
        }
        Add("-map", "0:v:0");
        if (!encoder.Direct)
        {
            var area = VideoArea.Fit(screen, mode);
            Add("-vf", $"scale={area.Width}:{area.Height}:flags=fast_bilinear,"
                + $"pad={mode.Width}:{mode.Height}:{area.Left}:{area.Top},setsar=1,format=yuv420p");
        }
        if (encoder.Direct) Add("-r", $"{mode.Fps}", "-fps_mode", "cfr");
        Add(encoder.Options);
        Add("-profile:v", "baseline", "-bf", "0", "-g", $"{mode.Fps}", "-b:v", $"{mode.Mbps}M",
            "-maxrate", $"{mode.Mbps}M", "-bufsize", $"{mode.Mbps * 500}k", "-streamid", "0:256");
        if (audio is not null)
            Add("-map", "1:a:0", "-af", "aresample=async=100:min_hard_comp=0.1",
                "-c:a", "aac", "-profile:a", "aac_low", "-ac", "2", "-ar", "48000",
                "-b:a", "128k", "-streamid", "1:257", "-pes_payload_size", "0");
        Add("-mpegts_flags", "+resend_headers", "-omit_video_pes_length", "0", "-muxdelay", "0", "-muxpreload", "0",
            "-flush_packets", "1", "-f", "mpegts", "pipe:1");
        return Process.Start(input) ?? throw new InvalidOperationException("FFmpeg could not start.");
    }

    private static string GetRawFormat(WaveFormat format)
    {
        var ieee = format.Encoding == WaveFormatEncoding.IeeeFloat ||
            format is WaveFormatExtensible extended &&
                extended.SubFormat == new Guid("00000003-0000-0010-8000-00aa00389b71");
        if (ieee && format.BitsPerSample == 32) return "f32le";
        return format.BitsPerSample switch
        {
            16 => "s16le", 24 => "s24le", 32 => "s32le",
            _ => throw new InvalidOperationException("Unsupported Windows playback format.")
        };
    }

    private static void SendSamples(Stream target, BufferedWaveProvider source, CancellationToken stop)
    {
        var wave = source.WaveFormat;
        var buffer = new byte[(wave.SampleRate / 100) * wave.BlockAlign];
        var watch = Stopwatch.StartNew();
        long next = 0;
        while (!stop.IsCancellationRequested)
        {
            source.Read(buffer, 0, buffer.Length);
            target.Write(buffer, 0, buffer.Length);
            next = Math.Max(next + 10, watch.ElapsedMilliseconds - 10);
            int wait = (int)(next - watch.ElapsedMilliseconds);
            if (wait > 0 && stop.WaitHandle.WaitOne(wait)) break;
        }
    }

    private static void Kill(Process process)
    {
        try
        {
            if (!process.HasExited) process.Kill();
        }
        catch (InvalidOperationException) { }
        catch (System.ComponentModel.Win32Exception) { }
    }
}
