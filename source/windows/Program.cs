using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace Roomlink;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        Application.SetHighDpiMode(HighDpiMode.PerMonitorV2);
        Application.EnableVisualStyles();
        if (args.Length == 1 && args[0] == VirtualDisplaySetup.Switch) return RunDisplaySetup();
        Application.Run(new HostWindow());
        return 0;
    }

    private static int RunDisplaySetup()
    {
        using var window = new Form
        {
            Text = "Roomlink display setup",
            StartPosition = FormStartPosition.CenterScreen,
            ClientSize = new Size(410, 120),
            FormBorderStyle = FormBorderStyle.FixedDialog,
            ControlBox = false,
            AutoScaleMode = AutoScaleMode.Dpi
        };
        window.Controls.Add(new Label
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(20),
            TextAlign = ContentAlignment.MiddleCenter,
            Text = "Setting up the second display. If Windows asks about Virtual Display Driver, choose Install to continue.",
        });
        int result = 1;
        window.Shown += (_, _) =>
        {
            window.Update();
            try { result = VirtualDisplaySetup.Install(window.Handle); }
            catch (System.ComponentModel.Win32Exception error) when (error.NativeErrorCode == VirtualDisplaySetup.ApprovalCanceled)
            {
                result = VirtualDisplaySetup.ApprovalCanceled;
            }
            catch (Exception error)
            {
                MessageBox.Show(window, error.Message, window.Text, MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
            finally { window.Close(); }
        };
        Application.Run(window);
        return result;
    }
}

internal sealed record Quality(int Width, int Height, int Fps, int Mbps)
{
    public override string ToString() => $"{Height}p at {Fps} fps   ·   {Mbps} Mbps";
}

internal sealed record AudioOutput(string Id, string Name)
{
    public override string ToString() => Name;
}

internal sealed record SessionSettings(Quality Quality, bool TvAudio, string? Endpoint, Rectangle Screen,
    bool SingleMonitor, bool Cursor = true, bool Compatibility = false);

internal sealed class HostWindow : Form
{
    private static readonly Quality[] Qualities =
    {
        new(960, 540, 30, 2), new(1280, 720, 30, 4), new(1920, 1080, 30, 8), new(1920, 1080, 60, 16)
    };

    private readonly Color ink = Color.FromArgb(37, 33, 29);
    private readonly Color quiet = Color.FromArgb(106, 88, 78);
    private readonly Color accent = Color.FromArgb(137, 63, 50);
    private readonly Color line = Color.FromArgb(217, 203, 187);
    private readonly ComboBox address = new(), quality = new(), audio = new(), endpoint = new();
    private readonly ComboBox display = new();
    private readonly Button extend = new() { Text = "Extend desktop to TV", AutoSize = true };
    private readonly Button start = new();
    private readonly Label status = new(), pairing = new(), lastResult = new();
    private readonly PictureBox masthead = new();
    private readonly CheckBox compatibility = new() { Text = "Compatibility mode (CPU encoder)", AutoSize = true };
    private readonly CheckBox mouse = new() { Text = "Include mouse pointer", AutoSize = true, Checked = true };
    private readonly X509Certificate2 certificate;
    private readonly byte[] fingerprint;
    private readonly string? ffmpeg = FindFfmpeg();
    private CancellationTokenSource? run;
    private DesktopTopology.Snapshot? previousLayout;
    private string? previousDisplay;
    private Task? extendOperation, pairingOperation;
    private bool closingRequested, closeComplete;


    public HostWindow()
    {
        using var key = RSA.Create(2048);
        var request = new CertificateRequest("CN=Roomlink", key, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        using var generated = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(30));
        // Windows Schannel requires a key imported into the current user's key store.
        var password = Convert.ToHexString(RandomNumberGenerator.GetBytes(24));
        var bundle = generated.Export(X509ContentType.Pkcs12, password);
        try
        {
            certificate = X509CertificateLoader.LoadPkcs12(bundle, password, X509KeyStorageFlags.UserKeySet);
        }
        finally { CryptographicOperations.ZeroMemory(bundle); }
        fingerprint = SHA256.HashData(certificate.RawData);

        Text = "Roomlink";
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        StartPosition = FormStartPosition.CenterScreen;
        MinimumSize = new Size(825, 620);
        ClientSize = new Size(910, 660);
        AutoScaleMode = AutoScaleMode.Dpi;
        BackColor = Color.FromArgb(245, 239, 229);
        ForeColor = ink;
        Font = new Font("Segoe UI", 11F);
        var columns = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1 };
        columns.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 374));
        columns.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        columns.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        var brand = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoScroll = true,
            BackColor = Color.FromArgb(237, 227, 212), FlowDirection = FlowDirection.TopDown,
            WrapContents = false, Padding = new Padding(26, 25, 12, 20), Margin = Padding.Empty };
        var stack = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoScroll = true,
            FlowDirection = FlowDirection.TopDown, WrapContents = false,
            Padding = new Padding(26, 25, 16, 20), Margin = Padding.Empty };
        columns.Controls.Add(brand, 0, 0);
        columns.Controls.Add(stack, 1, 0);
        Controls.Add(columns);

        Label AddLabel(string value, int size = 11, Color? color = null, FlowLayoutPanel? panel = null)
        {
            var label = new Label { Text = value, ForeColor = color ?? ink, AutoSize = true,
                MaximumSize = new Size(panel == brand ? 310 : 390, 0), Font = new Font("Segoe UI", size),
                Margin = new Padding(0, 5, 0, 3) };
            (panel ?? stack).Controls.Add(label);
            return label;
        }
        void AddChoice(string prompt, ComboBox box)
        {
            AddLabel(prompt, color: quiet);
            box.DropDownStyle = ComboBoxStyle.DropDownList;
            box.FlatStyle = FlatStyle.Flat;
            box.BackColor = Color.FromArgb(251, 247, 239);
            box.ForeColor = ink;
            box.Size = new Size(386, 30);
            box.Margin = new Padding(0, 0, 0, 8);
            stack.Controls.Add(box);
        }

        var wordmark = AddLabel("Roomlink", panel: brand);
        wordmark.Font = new Font("Georgia", 42F);
        AddLabel("Stream this PC to your TV.", color: quiet, panel: brand);
        masthead.Size = new Size(310, 129);
        masthead.Margin = new Padding(0, 19, 0, 14);
        masthead.SizeMode = PictureBoxSizeMode.Zoom;
        using (var art = typeof(HostWindow).Assembly.GetManifestResourceStream("Roomlink.Masthead.jpg"))
        {
            if (art is not null)
            {
                using var decoded = Image.FromStream(art);
                masthead.Image = new Bitmap(decoded);
                brand.Controls.Add(masthead);
            }
        }
        brand.Controls.Add(new Panel { Size = new Size(310, 1), BackColor = line, Margin = new Padding(0, 9, 0, 10) });
        AddChoice("Display to stream", display);
        var displayActions = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = new Padding(0, 0, 0, 4) };
        displayActions.Controls.Add(extend);
        extend.FlatStyle = FlatStyle.Flat;
        extend.FlatAppearance.BorderColor = accent;
        extend.ForeColor = accent;
        extend.Padding = new Padding(9, 3, 9, 3);
        extend.Margin = new Padding(0, 0, 0, 1);
        stack.Controls.Add(displayActions);
        AddChoice("PC address", address);
        AddChoice("Maximum quality", quality);
        AddChoice("Play audio on", audio);
        AddChoice("Windows audio source for TV", endpoint);
        var preferences = HostPreferences.Load();
        LoadDisplays(preferences.DisplayId);
        extend.Click += (_, _) => extendOperation = ExtendDesktop();
        foreach (var ip in LocalAddresses()) address.Items.Add(ip);
        if (address.Items.Count > 0) address.SelectedIndex = 0;
        quality.Items.AddRange(Qualities);
        quality.SelectedIndex = Math.Clamp(preferences.MaxQuality, 0, Qualities.Length - 1);
        audio.Items.AddRange(new object[] { "PC speakers", "TV speakers" });
        audio.SelectedIndex = preferences.TvAudio ? 1 : 0;
        endpoint.Items.Add(new AudioOutput("", "Windows default playback device"));
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            foreach (var device in enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
            {
                using (device) endpoint.Items.Add(new AudioOutput(device.ID, device.FriendlyName));
            }
        }
        catch (Exception) { }
        var preferredEndpoint = endpoint.Items.Cast<AudioOutput>().FirstOrDefault(item => item.Id == preferences.Endpoint);
        endpoint.SelectedItem = preferredEndpoint ?? endpoint.Items[0];
        endpoint.Enabled = preferences.TvAudio;
        audio.SelectedIndexChanged += (_, _) => endpoint.Enabled = run is null && audio.SelectedIndex == 1;

        mouse.Checked = preferences.Cursor;
        compatibility.Checked = preferences.Compatibility;
        stack.Controls.Add(mouse);
        stack.Controls.Add(compatibility);

        start.Text = "Make this PC available";
        start.Size = new Size(386, 43);
        start.Margin = new Padding(0, 6, 0, 15);
        start.BackColor = accent;
        start.ForeColor = BackColor;
        start.FlatStyle = FlatStyle.Flat;
        start.FlatAppearance.BorderSize = 0;
        start.Click += Toggle;
        stack.Controls.Add(start);
        stack.Controls.SetChildIndex(start, 3);
        pairing.AutoSize = true;
        pairing.Font = new Font("Consolas", 16F);
        pairing.ForeColor = accent;
        pairing.Margin = new Padding(0, 7, 0, 1);
        brand.Controls.Add(pairing);
        status.AutoSize = true;
        status.MaximumSize = new Size(310, 0);
        status.ForeColor = quiet;
        status.Margin = new Padding(0, 5, 0, 0);
        brand.Controls.Add(status);
        lastResult.AutoSize = true;
        lastResult.MaximumSize = new Size(310, 0);
        lastResult.ForeColor = accent;
        brand.Controls.Add(lastResult);
        status.Text = ffmpeg is null ? "Place ffmpeg.exe beside Roomlink or install it on PATH."
            : address.Items.Count == 0 ? "Connect the PC to your home network and reopen Roomlink."
            : "Open Roomlink on your TV after starting pairing.";
        start.Enabled = ffmpeg != null && address.Items.Count > 0;
        FormClosing += FinishBeforeClose;
        FormClosed += (_, _) => {
            Microsoft.Win32.SystemEvents.DisplaySettingsChanged -= DisplaysChanged;
            certificate.Dispose();
            masthead.Image?.Dispose();
        };
        Microsoft.Win32.SystemEvents.DisplaySettingsChanged += DisplaysChanged;
    }

    private void LoadDisplays(string? previous, bool preferExtended = false)
    {
        var available = DisplaySource.Read();
        display.Items.Clear();
        display.Items.AddRange(available);
        display.SelectedItem = (preferExtended ? available.FirstOrDefault(item => !item.Primary) : null)
            ?? available.FirstOrDefault(item => item.Id == previous)
            ?? available.FirstOrDefault();
    }

    private void DisplaysChanged(object? sender, EventArgs args)
    {
        if (!IsHandleCreated || IsDisposed) return;
        try { BeginInvoke(() => { if (run is null) LoadDisplays((display.SelectedItem as DisplaySource)?.Id); }); }
        catch (InvalidOperationException) { }
    }

    private async Task ExtendDesktop()
    {
        if (run is not null || closingRequested) return;
        extend.Enabled = start.Enabled = display.Enabled = false;
        bool ready = false;
        try
        {
            previousLayout ??= DesktopTopology.Capture();
            previousDisplay ??= (display.SelectedItem as DisplaySource)?.Id;
            lastResult.Text = "Preparing an extended desktop for the TV…";
            var previous = (display.SelectedItem as DisplaySource)?.Id;
            DesktopTopology.Extend();
            ready = await SelectExtendedDisplay(previous, false);
            if (ready || closingRequested || IsDisposed) return;
            if (System.Runtime.InteropServices.RuntimeInformation.OSArchitecture != System.Runtime.InteropServices.Architecture.X64)
                throw new InvalidOperationException("Automatic virtual display setup requires x64 Windows.");

            lastResult.Text = "Approve the Windows prompt to set up the second display.";
            using var setup = VirtualDisplaySetup.RunElevated()
                ?? throw new InvalidOperationException("Windows could not start display setup.");
            await setup.WaitForExitAsync();
            if (closingRequested || IsDisposed) return;
            if (setup.ExitCode == VirtualDisplaySetup.ApprovalCanceled)
            {
                lastResult.Text = "Display driver approval was canceled. You can try Extend again.";
                return;
            }
            if (setup.ExitCode == VirtualDisplaySetup.RestartRequired)
            {
                lastResult.Text = "Display driver installed. Restart Windows, then choose Extend desktop to TV.";
                return;
            }
            if (setup.ExitCode != 0)
                throw new InvalidOperationException("Virtual display setup did not complete. See the Windows setup message.");
            lastResult.Text = "The display driver is ready. Waiting for Windows to activate the second screen…";
            ready = await SelectExtendedDisplay(previous, true);
            if (!ready && !IsDisposed)
                lastResult.Text = "Windows has not activated the second display yet. Try Extend desktop to TV again.";
        }
        catch (System.ComponentModel.Win32Exception error) when (error.NativeErrorCode == VirtualDisplaySetup.ApprovalCanceled)
        {
            if (!IsDisposed) lastResult.Text = "Windows approval was canceled. You can try Extend again.";
        }
        catch (Exception error)
        {
            if (!IsDisposed) lastResult.Text = error.Message;
        }
        finally
        {
            if (!IsDisposed)
            {
                if (ready)
                {
                    lastResult.Text = "Extended display selected.";
                    if (ffmpeg != null && address.Items.Count > 0 && !closingRequested) Toggle(start, EventArgs.Empty);
                }
                if (pairingOperation is not { IsCompleted: false })
                {
                    await RestoreLayout();
                    extend.Enabled = display.Enabled = true;
                    start.Enabled = ffmpeg != null && address.Items.Count > 0;
                }
            }
        }
    }

    private async Task<bool> SelectExtendedDisplay(string? previous, bool waitForDriver)
    {
        int checks = waitForDriver ? 24 : 3;
        for (int probe = 0; probe < checks && !IsDisposed && !closingRequested; probe++)
        {
            LoadDisplays(previous, true);
            if (display.SelectedItem is DisplaySource { Primary: false }) return true;
            if (waitForDriver && probe % 3 == 0) DesktopTopology.Extend();
            await Task.Delay(500);
        }
        return false;
    }

    private async void FinishBeforeClose(object? sender, FormClosingEventArgs args)
    {
        if (closeComplete) return;
        if (extendOperation is not { IsCompleted: false } && pairingOperation is not { IsCompleted: false } &&
            previousLayout is null) return;
        args.Cancel = true;
        if (closingRequested) return;
        closingRequested = true;
        run?.Cancel();
        await Task.Yield();
        if (extendOperation is not null) await extendOperation;
        if (pairingOperation is not null) await pairingOperation;
        if (!await RestoreLayout())
        {
            MessageBox.Show(this, lastResult.Text, "Roomlink", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }
        closeComplete = true;
        Close();
    }

    private async Task<bool> RestoreLayout()
    {
        if (previousLayout is null) return true;
        int result = previousLayout.Restore();
        for (int attempt = 0; result != 0 && attempt < 3; attempt++)
        {
            await Task.Delay(300);
            result = previousLayout.Restore();
        }
        if (result != 0)
        {
            lastResult.Text = $"Windows could not restore the previous display layout (error {result}). Review Display settings.";
            return false;
        }
        previousLayout = null;
        LoadDisplays(previousDisplay);
        previousDisplay = null;
        return true;
    }

    private void Toggle(object? sender, EventArgs args)
    {
        if (run is { } active)
        {
            start.Enabled = false;
            active.Cancel();
            return;
        }
        if (!closingRequested) pairingOperation = Pair();
    }

    private async Task Pair()
    {
        if (address.SelectedItem is not IPAddress ip || quality.SelectedItem is not Quality limit ||
            display.SelectedItem is not DisplaySource source) return;
        using var lifetime = new CancellationTokenSource();
        run = lifetime;
        masthead.Visible = false;
        var options = new SessionSettings(limit, audio.SelectedIndex == 1,
            (endpoint.SelectedItem as AudioOutput)?.Id, source.Area, Screen.AllScreens.Length == 1, mouse.Checked, compatibility.Checked);
        new HostPreferences(quality.SelectedIndex, options.TvAudio, options.Endpoint, options.Cursor, options.Compatibility, source.Id).Save();
        address.Enabled = quality.Enabled = audio.Enabled = endpoint.Enabled = mouse.Enabled = compatibility.Enabled = false;
        display.Enabled = extend.Enabled = false;
        lastResult.Text = "";
        pairing.Text = $"{ip}";
        start.Text = "Stop pairing";
        start.Enabled = true;
        IProgress<string> progress = new Progress<string>(message => status.Text = message);
        IProgress<string> result = new Progress<string>(message => lastResult.Text = message);
        try
        {
            await Task.Run(() => Serve(ip, options, progress, result, lifetime.Token));
            status.Text = "Pairing stopped.";
        }
        catch (Exception) when (lifetime.IsCancellationRequested) { status.Text = "Pairing stopped."; }
        catch (Exception error) { status.Text = error.Message; }
        finally
        {
            bool restored = previousLayout is not null && await RestoreLayout();
            run = null;
            masthead.Visible = masthead.Image != null;
            pairing.Text = "";
            start.Text = "Make this PC available";
            start.Enabled = address.Enabled = quality.Enabled = audio.Enabled = mouse.Enabled = compatibility.Enabled = true;
            display.Enabled = extend.Enabled = true;
            endpoint.Enabled = audio.SelectedIndex == 1;
            if (restored && lifetime.IsCancellationRequested) status.Text = "Pairing stopped. Display layout restored.";
        }
    }

    private void Serve(IPAddress ip, SessionSettings options, IProgress<string> progress,
        IProgress<string> result, CancellationToken token)
    {
        var listener = new TcpListener(ip, Pairing.StreamPort);
        listener.Start(2);
        using var stop = token.Register(listener.Stop);
        using var discoveryStop = CancellationTokenSource.CreateLinkedTokenSource(token);
        var discovery = Pairing.Advertise(ip, discoveryStop.Token);
        try
        {
            while (!token.IsCancellationRequested)
            {
                progress.Report(discovery.IsFaulted
                    ? $"Discovery unavailable. Enter {ip} on the TV."
                    : $"Ready. Select {Environment.MachineName} on the TV.");
                using var client = listener.AcceptTcpClient();
                client.NoDelay = true;
                client.SendBufferSize = 128 * 1024;
                client.SendTimeout = 8000;
                client.ReceiveTimeout = 10000;
                using var abort = token.Register(client.Close);
                using var stream = new SslStream(client.GetStream());
                try
                {
                    stream.AuthenticateAsServer(certificate, false, SslProtocols.Tls12, false);
                    var hello = new byte[5];
                    stream.ReadExactly(hello);
                    if (!hello.AsSpan(0, 4).SequenceEqual("RLK2"u8)) continue;
                    var shortCode = Pairing.Confirm(stream, fingerprint);
                    var match = Array.IndexOf(Qualities, options.Quality);
                    while (match >= 0 && (hello[4] & (1 << match)) == 0) match--;
                    if (match < 0)
                    {
                        stream.WriteByte(2);
                        continue;
                    }
                    var allowed = (bool)Invoke(() => !token.IsCancellationRequested && Approve(shortCode));
                    if (!allowed || token.IsCancellationRequested)
                    {
                        stream.WriteByte(1);
                        continue;
                    }

                    stream.WriteByte(4);
                    stream.Flush();
                    client.ReceiveTimeout = 70000;
                    if (stream.ReadByte() != 'O') continue;
                    var selected = Qualities[match];
                    if ((hello[4] & 0x20) != 0)
                    {
                        progress.Report("Checking the connection to your TV…");
                        client.ReceiveTimeout = 12000;
                        var rate = Pairing.MeasureMbps(stream);
                        selected = Pairing.FitLink(Qualities, hello[4], ref match, rate);
                    }
                    client.ReceiveTimeout = 0;
                    result.Report("");
                    progress.Report($"Starting {selected.Height}p at {selected.Fps} fps.");
                    var tvAudio = options.TvAudio && (hello[4] & 0x80) == 0;
                    var pictureArea = (hello[4] & 0x40) != 0;
                    Play(stream, selected, (byte)match, options with { TvAudio = tvAudio }, pictureArea, progress, result, token);
                }
                catch (Exception error) when (!token.IsCancellationRequested)
                {
                    RememberFailure(error is AuthenticationException
                        ? "The TV could not establish a secure connection." : error.Message, result);
                }
            }
        }
        finally
        {
            discoveryStop.Cancel();
            listener.Stop();
            try { discovery.GetAwaiter().GetResult(); }
            catch (Exception error) when (error is OperationCanceledException or SocketException) { }
        }
    }

    private bool Approve(string code)
    {
        using var dialog = new Form
        {
            Text = "Roomlink pairing", StartPosition = FormStartPosition.CenterParent, ShowInTaskbar = false,
            ClientSize = new Size(385, 186), FormBorderStyle = FormBorderStyle.FixedDialog,
            MaximizeBox = false, MinimizeBox = false, BackColor = BackColor, ForeColor = ink, Font = Font
        };
        var title = new Label
        {
            Text = "Does this code match the TV?", TextAlign = ContentAlignment.MiddleCenter,
            Bounds = new Rectangle(12, 12, 361, 32)
        };
        var digits = new Label
        {
            Text = $"{code[..3]} {code[3..]}", ForeColor = accent, TextAlign = ContentAlignment.MiddleCenter,
            Bounds = new Rectangle(12, 45, 361, 61)
        };
        using var font = new Font("Consolas", 32, FontStyle.Bold);
        digits.Font = font;
        var yes = new Button { Text = "Share desktop", DialogResult = DialogResult.Yes, Bounds = new Rectangle(32, 127, 150, 39) };
        var no = new Button { Text = "Cancel", DialogResult = DialogResult.No, Bounds = new Rectangle(203, 127, 150, 39) };
        yes.BackColor = accent;
        yes.ForeColor = BackColor;
        no.FlatStyle = FlatStyle.Flat;
        dialog.Controls.AddRange([title, digits, yes, no]);
        dialog.CancelButton = no;
        dialog.Shown += (_, _) => no.Focus();
        using var timeout = new System.Windows.Forms.Timer { Interval = 65000 };
        timeout.Tick += (_, _) => { timeout.Stop(); dialog.DialogResult = DialogResult.No; };
        timeout.Start();
        return dialog.ShowDialog(this) == DialogResult.Yes;
    }

    private void Play(SslStream stream, Quality selected, byte index, SessionSettings options, bool pictureArea,
        IProgress<string> progress, IProgress<string> result, CancellationToken token)
    {
        using var captureStop = CancellationTokenSource.CreateLinkedTokenSource(token);
        using var reportStop = new CancellationTokenSource();
        var report = WatchTv();
        var started = false;
        try
        {
            var capture = new Capture(ffmpeg!, options with { Quality = selected });
            capture.Send(stream, index, progress, captureStop.Token, () => started = true, pictureArea);
        }
        catch (CaptureStartException error) when (!captureStop.IsCancellationRequested)
        {
            RememberFailure(error.Message, result);
            Pairing.SendFailure(stream, error.UserMessage, true);
        }
        catch (Exception error) when (!started && !captureStop.IsCancellationRequested)
        {
            RememberFailure(error.Message, result);
            Pairing.SendFailure(stream, "Capture could not start. Check the last result in Roomlink on your PC.", true);
        }
        catch (Exception) when (captureStop.IsCancellationRequested && !token.IsCancellationRequested) { }
        finally
        {
            reportStop.Cancel();
            report.GetAwaiter().GetResult();
        }

        async Task WatchTv()
        {
            try
            {
                var message = await Pairing.ReadTvReport(stream, reportStop.Token).ConfigureAwait(false);
                if (message is null) result.Report("TV disconnected. Select this PC again to reconnect.");
                else RememberFailure(message, result);
                captureStop.Cancel();
            }
            catch (Exception error) when (error is IOException or OperationCanceledException or ObjectDisposedException)
            {
                if (!reportStop.IsCancellationRequested) captureStop.Cancel();
            }
        }
    }

    private static void RememberFailure(string message, IProgress<string> result)
    {
        var diagnostic = new string(message.Select(c => char.IsControl(c) ? ' ' : c).Take(4096).ToArray());
        result.Report(diagnostic[..Math.Min(360, diagnostic.Length)]);
        try
        {
            var path = HostPreferences.LastErrorPath;
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            File.WriteAllText(path, diagnostic);
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    private static IEnumerable<IPAddress> LocalAddresses() => NetworkInterface.GetAllNetworkInterfaces()
        .Where(network => network.OperationalStatus == OperationalStatus.Up &&
            network.NetworkInterfaceType is not NetworkInterfaceType.Loopback and not NetworkInterfaceType.Tunnel)
        .OrderByDescending(network => network.GetIPProperties().GatewayAddresses.Any(entry =>
            entry.Address.AddressFamily == AddressFamily.InterNetwork && !entry.Address.Equals(IPAddress.Any)))
        .ThenByDescending(network => network.NetworkInterfaceType == NetworkInterfaceType.Ethernet)
        .SelectMany(network => network.GetIPProperties().UnicastAddresses)
        .Select(entry => entry.Address)
        .Where(ip => ip.AddressFamily == AddressFamily.InterNetwork &&
            !ip.ToString().StartsWith("169.254.", StringComparison.Ordinal))
        .Distinct();

    private static string? FindFfmpeg()
    {
        var local = Path.Combine(AppContext.BaseDirectory, "ffmpeg.exe");
        if (File.Exists(local)) return local;
        foreach (var folder in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';'))
        {
            if (string.IsNullOrWhiteSpace(folder)) continue;
            var executable = Path.Combine(folder.Trim().Trim('"'), "ffmpeg.exe");
            if (File.Exists(executable)) return executable;
        }
        return null;
    }
}
