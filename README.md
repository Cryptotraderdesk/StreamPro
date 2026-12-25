# StreamPro — Fast Mobile Live Streaming for Android

Lightweight, open-source Android live streaming app built with Kotlin, Compose Multiplatform, OpenGL ES GPU shaders, and RootEncoder — designed for clean zero-border screen + facecam broadcasts on YouTube Live, Twitch, and Custom RTMP.

## Download APK (1-Click Install)

- **Latest APK (`v11.0`):** [Download StreamPro-v11.apk](https://github.com/Cryptotraderdesk/StreamPro/releases/latest/download/StreamPro-v11.apk)
- **All Releases:** [GitHub Releases](https://github.com/Cryptotraderdesk/StreamPro/releases)

## Key Features

- **Zero-Border Screen Capture (9:16, 16:9, 1:1 & Any Custom Ratio):** Captures at your phone's real physical aspect ratio with an interactive **Set Area** overlay (4 draggable corner handles + `Over App` mode) so viewers never see black bars.
- **Screen + Camera (`Both` Mode) with Free-Move Facecam:** GPU-composited OpenGL ES pipeline supports Single-App and Entire-Screen capture with zero double-face and zero camera stretch. Drag your floating camera anywhere on screen, tap to resize (`S/M/L/XL`), switch shape (`Circle` / `Box`), switch layout (`PiP` / `Split` / `SBS`), or flip front/back camera live.
- **1-Click Fast Connect & Ultra-Low Latency:** Built-in 4x automatic RTMP retry/reconnect, YouTube `Ultra Low` latency default, 1-second keyframes (`iFrameInterval = 1`), and automatic YouTube live broadcast completion when you tap Stop.
- **Always-Awake & Floating LIVE Pill:** Draggable live timer pill with quick Pause/Resume and Stop controls keeps the screen awake over any app while streaming.
- **100% Free & Clean UI:** Full-screen camera preview with compact semi-transparent floating controls, no watermarks, and no popups.

## Quick Setup

1. Install **`StreamPro-v11.apk`** on Android (allow *Install unknown apps* if prompted).
2. Open **Settings → Accounts / Destinations** and connect YouTube or add your RTMP URL + Stream Key.
3. Grant **Display over other apps** permission for the floating camera, LIVE timer pill, and **Set Area** box.
4. Select **Screen**, **Both**, or **Camera**, optionally tap **Set Area** to frame your chart/app, and tap **Go Live**.

## Credits & License

Customized on top of the open-source [AOSSIE Ogh](https://github.com/AOSSIE-Org/Ogh) project and [RootEncoder](https://github.com/pedroSG94/RootEncoder).
