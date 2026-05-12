# BooxClaw Companion

> Floating chat overlay for Onyx Boox e-readers, backed by your own OpenClaw gateway.

BooxClaw Companion runs as an Android accessibility service on Onyx Boox devices. It places a floating button over any app; tap it to open a chat panel that talks to your OpenClaw gateway. The overlay is designed for e-ink: pure black on white, partial refresh, no animations. Built for and tested on the Onyx Boox Note Air 5C (Android 13); other Boox or Android devices may work but are untested.

<p align="center">
  <img src="docs/screenshots/chat-overview.png" alt="Chat overlay open over a book" width="32%" />
  <img src="docs/screenshots/chat-conversation.png" alt="Markdown response with code block and headings" width="32%" />
  <img src="docs/screenshots/clipboard.png" alt="Screenshot auto-copied to clipboard, pasted into another app" width="32%" />
</p>

## Features

- **Floating button anywhere** -- overlays the chat panel over any app on the Boox (reader, browser, notes, etc.) without leaving what you're reading. Drag the handle to reposition.
- **Ask about what's on screen** -- two capture modes:
  - **Full-screen capture** sends the whole page to the agent.
  - **Marquee selection** lets you draw a rectangle around a passage, footnote, or figure and only that region goes to the agent.
- **Markdown rendering, e-ink tuned** -- headings, code blocks, tables, and strikethrough render via Markwon, then a partial e-ink refresh is forced so the text is sharp instead of ghosted.
- **Adjustable text size** -- A-/A+ buttons in the chat header bump font size up or down. Useful when you've turned the Boox font size up for reading and want the chat to match.
- **Multiple chat sessions** -- the session button in the header switches between separate conversations (e.g. one for the book you're reading, one for research, one for general scratch). History syncs back from the gateway when you reopen a session.
- **Model and thinking-level switchers** -- pick between Anthropic Sonnet/Opus/Haiku and the agent's thinking level (off / minimal / low / medium / high) without leaving the panel.
- **Auto screenshot -> clipboard (opt-in)** -- when enabled, any system screenshot you take (three-finger swipe) is copied to the clipboard as an image, so you can long-press and paste it into Claude, ChatGPT, or any other app that accepts image paste. Off by default.
- **New / Clear / Delete** -- start a fresh chat, clear local history, or delete the server-side session entirely, all from the header bar.

## Requirements

- An Onyx Boox device on Android 11+ (tested on Note Air 5C, Android 13)
- An [OpenClaw](https://github.com/openclaw/openclaw) gateway you can reach over the network. The companion app is just the client.
- JDK 17+ to build (JDK 21 is what the original developer uses; Onyx's `onyxsdk-device` dep needs JDK 17+).
- Android SDK with `platforms;android-35` and `build-tools;35.0.0` installed.

## Build

```bash
# Adjust JAVA_HOME to your JDK 17+ install
JAVA_HOME=/path/to/jdk-21 ./gradlew :app:assembleDebug
# Produces app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Windows / PowerShell:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\openjdk\jdk-21.0.8'
.\gradlew.bat :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## First-time setup on the Boox

1. Launch BooxClaw on the device.
2. Fill in:
   - **Gateway URL** (e.g. `ws://your-host:18789` or `wss://your-host/ws`)
   - **Gateway Token** (from your OpenClaw gateway -- pair the device first if your gateway requires it)
   - **Agent Name** (default `main` -- change if your gateway runs a different agent)
3. Tap **Test Connection** to verify; it should report `Connected`.
4. Tap **Enable Accessibility Service**, then turn the service on in Android settings.
5. A floating "BooxClaw" handle should now appear over your apps. Tap it to open the chat overlay.

## Configuration

| Setting | Purpose | Default |
|---|---|---|
| Gateway URL | WebSocket endpoint for your OpenClaw gateway | _(none)_ |
| Gateway Token | Device token issued by the gateway after pairing | _(none)_ |
| Agent Name | Name of the agent to route messages to | `main` |
| Screenshot to clipboard | Auto-copy captured screenshots to the system clipboard | off |

## Network security

The app ships with `cleartextTrafficPermitted="true"` so it can talk to a `ws://` gateway. This is fine when the gateway is reachable only over a private network (e.g. Tailscale or a home LAN), where the transport is already encrypted at a lower layer. **If your gateway is reachable over the public internet, use `wss://`** -- the WebSocket carries your gateway token and screenshot content, so a `ws://` link over the open internet is interceptable. The app's auth keys and tokens stay in app-private SharedPreferences and are excluded from cloud backup and device-to-device transfer.

## Boox-specific quirks

- **Disable "App Freeze"** for BooxClaw and your VPN/Tailscale app: `Settings -> Apps & Notifications -> App Freeze`. Without this, the accessibility service is killed in the background.
- **APK reinstall resets accessibility services** on Onyx firmware. Re-enable in Android settings after every install.
- **E-ink refresh**: the overlay forces a partial refresh after rendering new content. Manual refresh via the Onyx system buttons is also fine.

## Known limitations

- Model selector cycles through Anthropic models (Sonnet/Opus/Haiku). The default ("no override") works for any gateway, but switching only cycles through Anthropic. PR welcome to make this configurable per gateway.
- The session-picker dialog reparents views at runtime -- works, but worth refactoring to use a proper FrameLayout wrapper in XML.
- Tested on a single hardware target (Note Air 5C). Behavior on other Boox or vanilla Android is unverified.

## Architecture overview

The app is structured around an accessibility service that owns the overlay lifecycle. All UI is drawn over other apps without requiring `SYSTEM_ALERT_WINDOW`.

- `CompanionAccessibilityService` -- root of the overlay lifecycle, holds the floating button and chat overlay views
- `GatewayClient` -- OkHttp WebSocket client; protocol-version-3 device-paired auth via Ed25519 (BouncyCastle); JSON-RPC-ish over WS
- `ChatOverlayView` -- chat panel UI, message bubbles, session switcher, Markdown rendering
- `ScreenCaptureHelper` + `MarqueeSelectionView` -- full-screen and region capture
- `EInkHelper` -- partial-refresh hints via the Onyx device SDK

## Companion: ADB MCP server for OpenClaw

If you want your OpenClaw gateway to be able to drive the Boox back -- not just receive messages from it -- there's a separate companion package: **[adb-mcp-server](https://github.com/sfaizi24/adb-mcp-server)**.

It's a [Model Context Protocol](https://modelcontextprotocol.io) stdio server that wraps ADB. Plug it into your gateway's MCP config and the agent gets tools for:

- `adb_screencap` -- pull a fresh screenshot off the device on demand
- `adb_input` -- tap, swipe, type text into the focused field
- `adb_shell` -- run an arbitrary shell command on the Boox
- `adb_install` / `adb_push` / `adb_pull` -- move files and APKs between gateway and device
- `adb_status` -- check whether the device is reachable

Together with this app, that gives you a two-way loop: the chat overlay sends user input + screen context to the agent, and the agent can drive ADB to inspect or interact with the device on its own. Setup details and the install snippet (`npm install -g @sfaizi24/adb-mcp-server`) are in that repo's README.

## License

MIT. See [LICENSE](LICENSE).

## Acknowledgements

- [OpenClaw](https://github.com/openclaw/openclaw) -- the gateway/agent stack this is a client for
- [Markwon](https://github.com/noties/Markwon) -- Markdown rendering
- [OkHttp](https://github.com/square/okhttp) -- WebSocket transport
- [BouncyCastle](https://www.bouncycastle.org/) -- Ed25519 for device pairing
- Onyx International -- the `onyxsdk-device` library for e-ink refresh control
