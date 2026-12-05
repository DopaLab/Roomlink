<img src="roomlink-ui/assets/roomlink-icon.png" width="88" height="88" alt="Roomlink overlapping screens icon">

# Roomlink

Use an Android TV as a wireless monitor for a Windows PC. Mirror the desktop or give the TV its own extended desktop. Leave audio on your PC speakers or play it through the TV. After setup, pairing and streaming run entirely on your home network.

**[Download the Windows app and Android TV APK](https://github.com/DopaLab/Roomlink/releases/latest)**

<img src="roomlink-ui/windows-preview.png" width="640" alt="Roomlink Windows host showing the pairing and display controls">

## Update and pair

1. Close the old Windows app. Extract the new Windows ZIP to its existing folder and replace the app files. Keep the existing `ffmpeg.exe` if it is already installed. For a clean install, run **Set up FFmpeg.cmd** once. Windows may separately prompt for the [.NET 10 Desktop Runtime (x64)](https://dotnet.microsoft.com/en-us/download/dotnet/10.0).
2. Install the **Roomlink-TV.apk** over your current TV app to get the new interface. The APK uses the original signing key.
3. Open Roomlink on Windows and choose **Make this PC available**. On the TV, select your PC from the list. If discovery is blocked by your network, use **Enter PC address** and type the address shown on Windows.
4. Match the six digits on both screens. Choose **Share desktop** on Windows and **Codes match** on the TV. You can approve in either order. The TV remembers that PC for next time.

Use Back on the TV to end a stream. Use **Stop** on Windows to stop accepting connections. If Windows Firewall asks, allow Roomlink on your private home network. Discovery uses UDP 47822. Streaming uses encrypted TCP 47821.

## Choose quality and sound

| Windows quality limit | Target video bitrate |
| --- | --- |
| 540p at 30 fps | 2 Mbps |
| 720p at 30 fps (starting default) | 4 Mbps |
| 1080p at 30 fps | 8 Mbps |
| 1080p at 60 fps | 16 Mbps |

The TV can further limit quality to 720p or 540p. Choose **Retry in safe mode** after a playback error to retry at 540p. Use **Compatibility mode (CPU encoder)** on Windows if hardware capture or encoding fails. Windows saves the selected quality, audio endpoint, pointer and encoder preferences when you make it available.

**PC speakers** keeps the sound on the PC and sends video only. **TV speakers** sends stereo audio from the selected Windows playback device. Windows continues playing audio on that device. For TV-only sound with external PC speakers, lower their physical volume. The TV’s **Keep on PC** setting can disable TV audio for its next connection regardless of the Windows selection.

Roomlink requires Android 5.0 or later and an H.264 decoder. A compatible external Android TV device can serve as the receiver for a TV that cannot install APKs. Stream quality and delay depend on the PC, decoder, and local network. H.264 uses compression.

## Fit the TV and synchronize sound

During playback, press **OK** on the TV remote to open **Picture and sound**. **Fill** covers the screen while preserving shape and can crop a little of the desktop. **Fit** shows the full desktop with its proportions intact. **Stretch** fills the width and height without cropping and changes the proportions if the screens differ. Use **Zoom** if the TV crops the outside edges or leaves an extra border. Back closes the controls.

For TV sound, **Auto** uses the TV audio playback clock to time video. For further adjustment, **Picture timing** changes by 10 ms per press. Increase it when the picture leads the sound. Decrease it when the picture trails sound on the TV. With PC speakers, Roomlink can add picture delay on the TV. At zero adjustment the TV uses frame timestamps to smooth short bursts, with at most one frame interval of pacing delay.

## Extend the Windows desktop

1. In Roomlink on x64 Windows, select **Extend desktop to TV**. If a second display is already available, Roomlink selects it. If Windows needs a virtual display, approve the Windows admin prompt. If Windows Security asks to install **Virtual Display Driver**, choose **Install**. Roomlink waits for the new display and makes the PC available.
2. Open Roomlink on the TV and pair as usual. Move a window onto the new Windows display by dragging it or pressing **Win + Shift + Left/Right**. The TV shows that separate desktop area.

The optional first-run setup uses the signed x64 driver-only package from [Virtual Display Driver 26.12.3](https://github.com/VirtualDrivers/Virtual-Display-Driver/releases/tag/26.12.3), embedded in Roomlink for offline setup. When you choose **Stop pairing** or close Roomlink, it restores the Windows display layout that was active before you chose Extend. Windows keeps the driver installed so the next session can start without reinstalling it.

## If motion looks uneven

With both apps on 0.7 or later, Roomlink sends a 96 KiB sample over the paired connection before capture. It uses the measured transfer time and your quality limits to choose a starting stream rate, reserving bandwidth for fluctuations. Reconnecting repeats the check. With PC speakers, sound plays locally before the TV finishes decoding and displaying the picture. For dialogue where that gap is noticeable, choose **TV speakers** so both tracks use the TV playback clock.

Start at **720p / 30 fps** with PC speakers. If that is smooth, try **1080p / 30 fps** before trying 60 fps. To check whether Wi-Fi is limiting the stream, connect the PC to the router with Ethernet and repeat the same scene. On older TV hardware, select the 540p limit on the TV. The PC then encodes at the negotiated size.

## If a stream stops

The TV leaves the failure on screen and offers a retry. Windows keeps the last result below its ready status and saves the latest diagnostic under `%LOCALAPPDATA%\Roomlink\last-error.txt`. Try 540p safe mode first if the decoder falls behind. Try Windows Compatibility mode if capture fails. Keep the Windows desktop unlocked while streaming.

## Build

Use the .NET 10 SDK for Windows. For Android use JDK 17 or newer, Android SDK platform 32 or newer, and Build Tools with AAPT, D8, and APK Signer. Set JAVA_HOME and ANDROID_HOME or pass them to `Build.ps1`. Use `-KeyStore` with your previous signing key if you are producing an update to an APK you signed. The key for the supplied TV APK is retained outside the release.

```powershell
.\Build.ps1 -Target Windows
.\Build.ps1 -Target Android
```

Build outputs go into `release/`. The Android build creates a local sideload signing key in `.signing/` on first use. Keep that folder private and backed up to sign future updates.

The Windows host lives in `source/windows`. The Android receiver, MPEG-TS reader and playback clock live in `source/android`. To run the transport regression test on a JDK from the repository root:

```powershell
$receiver = 'source/android/java/app/roomlink/receiver'
New-Item -ItemType Directory -Force obj | Out-Null
javac -d obj "$receiver/MpegTs.java" "$receiver/PlaybackTiming.java" "$receiver/Lan.java" tests/TransportTest.java
java -cp obj app.roomlink.receiver.TransportTest
```

Roomlink uses NAudio for Windows audio capture and the optional Virtual Display Driver for Extend. Their license notices are included with the source and Windows download. The Windows setup helper downloads a checksum-verified FFmpeg build on first setup.
