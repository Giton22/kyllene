<div align="center">

<img src="docs/logo.svg" alt="" width="96" height="96">

# Kyllene

**A free, open-source Android app for [Hermes Agent](https://github.com/NousResearch/hermes-agent).**
Chat with your own Hermes agent, approve what it wants to do, and follow its work from your Android phone, Wear OS or Pebble watch.

Website: **[kyllene.app](https://kyllene.app)**

[![Website](https://img.shields.io/badge/website-kyllene.app-1F5CF2?style=flat)](https://kyllene.app)
[![Latest release](https://img.shields.io/github/v/release/Giton22/kyllene?style=flat&label=release)](https://github.com/Giton22/kyllene/releases/latest)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat&logo=android&logoColor=white)](#install)
[![Kotlin Multiplatform](https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?style=flat&logo=kotlin&logoColor=white)](#development)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue?style=flat)](LICENSE)
[![GitHub stars](https://img.shields.io/github/stars/Giton22/kyllene?style=flat&logo=github)](https://github.com/Giton22/kyllene/stargazers)
[![Discord](https://img.shields.io/badge/Discord-join%20the%20community-5865F2?style=flat&logo=discord&logoColor=white)](https://discord.gg/wCtyvQ3KcM)
[![Ko-fi](https://img.shields.io/badge/Ko--fi-tip-FF5E5B?style=flat&logo=kofi&logoColor=white)](https://ko-fi.com/giton)
[![GitHub Sponsors](https://img.shields.io/badge/Sponsor-GitHub-EA4AAA?style=flat&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/Giton22)

<img src="docs/screenshots/reply.jpg" width="250" alt="A finished reply with reasoning, tools and a code block">&nbsp;
<img src="docs/screenshots/sidebar.jpg" width="250" alt="The sessions sidebar with projects, filters and chat states">&nbsp;
<img src="docs/screenshots/approval.jpg" width="250" alt="The agent asking for approval to run a command">

</div>

Kyllene connects to the `hermes dashboard` you already run on a server, homelab, VPS or Tailnet, the
same way Hermes Desktop's "Remote gateway" connection does. There is no Kyllene server and no account:
the app talks to your gateway directly.

> [!NOTE]
> Kyllene is an independent project. It isn't made or endorsed by Nous Research.

## Contents

- [Features](#features)
- [Screenshots](#screenshots)
- [Install](#install)
- [Support Kyllene](#support-kyllene)
- [Requirements](#requirements)
- [Privacy](#privacy)
- [Community](#community)
- [Development](#development)
- [Releasing](#releasing)
- [License](#license)

## Features

**Chat**
- Streaming replies with Markdown, syntax-highlighted code, TeX math, reasoning and tool activity
- One live status line for the task at work, with its plan and the running tool
- Send while the agent works: steer the running reply, queue the next prompt, or stop and send
- Select any part of a reply to comment on, explain or ask about on the side
- Copy, edit, regenerate or branch from any message; every chat keeps its unsent draft
- A prompt that may not have arrived can be checked, resent or edited; nothing resends by itself
- Model, thinking level, fast mode and profile per chat, with starred and recent models
- Photos, camera, files and PDFs; pictures and files the agent sends back
- Dictation (on the device or through the gateway), hands-free voice chat and live voice calls

**Control**
- Approvals, questions, sudo, secret and password-manager prompts, also from a notification
- Subagents, background processes and checkpoints: watch, stop and restore
- A chat's cost, token use and what fills its context window

**Organize**
- Sessions sidebar with search, pins, projects, archive, export and Running / Needs you filters
- Bots and rooms: chat with each bot, follow their exchanges, and @mention them in a room
- Scheduled jobs: create, edit, pause and run them, and open each run as a chat
- Capabilities: turn skills, toolsets and MCP servers on or off, and test a server
- Config: change Hermes's own settings, or each bot's, by section or by search, or edit config.yaml
- Insights: cost, sessions and tokens by day, and the models, tools and skills used most

**Stay connected**
- Notifications when a turn finishes or needs you, with inline approve, answer and reply
- Optional end-to-end encrypted push from outside your network, without Google services
- Several saved gateways, each kept signed in
- An encrypted offline copy of recent chats, readable while the gateway can't be reached
- App lock with fingerprint, face or screen lock
- Wear OS and Pebble watches: talk to Hermes, pick a chat, and ring along with the phone when the agent needs you

The full feature list, and what's planned, is in the [roadmap](docs/ROADMAP.md).

## Screenshots

| A reply | At work | Subagents |
|:---:|:---:|:---:|
| <img src="docs/screenshots/reply.jpg" width="240" alt="A finished reply with reasoning, tools and a code block"> | <img src="docs/screenshots/working.jpg" width="240" alt="A running turn with its status above the composer"> | <img src="docs/screenshots/subagents.jpg" width="240" alt="Three subagents working side by side"> |
| **Delivery check** | **Bots** | **A room** |
| <img src="docs/screenshots/undelivered.jpg" width="240" alt="Prompts without a reply, offering Check, Resend and Edit"> | <img src="docs/screenshots/bots.jpg" width="240" alt="The bot roster with a needs-you inbox and rooms"> | <img src="docs/screenshots/room.jpg" width="240" alt="Three bots talking in a room"> |
| **Voice chat** | **Model picker** | **Usage and context** |
| <img src="docs/screenshots/voice.jpg" width="240" alt="A hands-free voice chat, listening"> | <img src="docs/screenshots/models.jpg" width="240" alt="Starred and recent models, with thinking level and fast mode"> | <img src="docs/screenshots/usage.jpg" width="240" alt="A chat's cost and what fills its context window"> |
| **Background processes** | **Checkpoints** | **Insights** |
| <img src="docs/screenshots/processes.jpg" width="240" alt="Processes the agent started, with their output and Stop"> | <img src="docs/screenshots/checkpoints.jpg" width="240" alt="Checkpoints, one opened on its changes"> | <img src="docs/screenshots/insights.jpg" width="240" alt="Cost, sessions and tokens by day over 30 days"> |
| **A scheduled job** | **Capabilities** | **Connect** |
| <img src="docs/screenshots/scheduled-job.jpg" width="240" alt="A scheduled job with Run now, Pause and its runs"> | <img src="docs/screenshots/capabilities.jpg" width="240" alt="The profile's skills, each with a switch"> | <img src="docs/screenshots/connect.jpg" width="240" alt="Connecting to a gateway that answered"> |

<sub>All screenshots show sample data, not a real gateway.</sub>

## Install

1. On your Android phone (Android 8.0 or newer), download the APK from the
   [latest release](https://github.com/Giton22/kyllene/releases/latest). For almost every phone that is
   the `arm64-v8a` build; the release notes say which fits other devices.
2. Open it, and allow installing from your browser when Android asks.
3. Kyllene tells you when a new release is out. Install it over the old one; your sign-in and settings stay.

**Pebble watch:** download `kyllene-pebble-<version>.pbw` from the same release and open it on the phone; the Pebble
app installs it on the watch. It works on every Pebble with a microphone (Pebble Time, Time Round, Pebble 2,
Pebble 2 Duo, Time 2 and Round 2) and talks through Kyllene on the phone, which needs no setup beyond being signed in.
What it does, and how, is in [docs/pebble.md](docs/pebble.md).

## Support Kyllene

Kyllene is free, open source and has no ads. Volunteers build it, and donations pay for the tools and the
developer fees it needs. If it's useful to you:

- [Star it on GitHub](https://github.com/Giton22/kyllene). A star helps other people find it.
- Give once on [Ko-fi](https://ko-fi.com/giton), or every month on [GitHub Sponsors](https://github.com/sponsors/Giton22).

In the app, it's all under **Settings → Support Kyllene**, with the people who build Kyllene and help pay for it
under **Contributors and supporters**. New contributors and public GitHub sponsors are added each week. If you give
on Ko-fi and would like your name there, say so in your message.

**Maintainer:** [Giton22](https://github.com/Giton22)

**Contributors:** [StavenCross](https://github.com/StavenCross), [AlexGreenUK](https://github.com/AlexGreenUK),
[StefanoHernandez](https://github.com/StefanoHernandez), [Rockey011](https://github.com/Rockey011),
[faultoverload](https://github.com/faultoverload), [jcrabapple](https://github.com/jcrabapple),
[asmodaydoescoding](https://github.com/asmodaydoescoding), [goetterbote2342](https://github.com/goetterbote2342),
[oriolj](https://github.com/oriolj), [0rcasec](https://github.com/0rcasec), [guberm](https://github.com/guberm),
[matanrom](https://github.com/matanrom), [jaffer1979](https://github.com/jaffer1979),
[vdexter221](https://github.com/vdexter221), [smhc](https://github.com/smhc), [maxdewald](https://github.com/maxdewald),
[kiwipaulrob](https://github.com/kiwipaulrob), [humbledude](https://github.com/humbledude),
[crabiosa](https://github.com/crabiosa), [ZeroOttantotto](https://github.com/ZeroOttantotto),
[subhashhhhhh](https://github.com/subhashhhhhh), [rusty4444](https://github.com/rusty4444),
[lamahuissn-web](https://github.com/lamahuissn-web), [danno131313](https://github.com/danno131313),
[Aquillum](https://github.com/Aquillum), [palominoz](https://github.com/palominoz), [igitur](https://github.com/igitur),
[grantjayy](https://github.com/grantjayy), [workforakng](https://github.com/workforakng),
[soymarketing](https://github.com/soymarketing), [ophirhan](https://github.com/ophirhan),
[kosmo888](https://github.com/kosmo888), [WasserEsser](https://github.com/WasserEsser),
[volldammboy](https://github.com/volldammboy), [Rofii](https://github.com/Rofii), [kaiogu](https://github.com/kaiogu),
[Junsung-Lee-coder](https://github.com/Junsung-Lee-coder), [GarrettSmith](https://github.com/GarrettSmith),
[Ejmathewp](https://github.com/Ejmathewp), [billysams21](https://github.com/billysams21) and
[alex-w2](https://github.com/alex-w2)

**Supporters:** [dimitar-gif](https://github.com/dimitar-gif), [m3nowak](https://github.com/m3nowak),
[scwall](https://github.com/scwall) and [Lili0114](https://github.com/Lili0114). Thank you!

## Requirements

| | |
|---|---|
| **Hermes Agent** | Hermes Agent 0.22.0 or newer (tested to 0.23.4), with the dashboard running (`hermes dashboard`) and reachable from your phone. On an older version Kyllene still connects, and says to run `hermes update`. |
| **Network** | The same Wi-Fi, [Tailscale](https://tailscale.com), or an `https://` address. Kyllene warns before it would send a password over the internet unencrypted. Gateways behind Cloudflare Access are supported with a service token. |
| **Sign-in** | A dashboard username and password, or browser sign-in on SSO/OIDC gateways. |

If something doesn't connect, **Settings → Check connection** tests the server, the sign-in and the live
connection one at a time and says what to fix.

## Privacy

- Kyllene talks only to your gateway, with these exceptions, each under your control:
  - it asks GitHub whether a newer release exists (can be turned off in Settings);
  - it loads pictures embedded in replies when you tap them;
  - webpage previews automatically fetch up to three linked pages per completed reply and their
    thumbnails, without gateway cookies and never from addresses on your own networks, only if you
    allow it;
  - if you install the push plugin, notifications from outside your network go through ntfy,
    end-to-end encrypted and signed.
- Your sign-in and the offline copy of your chats are encrypted with a key held in the Android
  Keystore. App data is excluded from backups.
- No analytics, no tracking.
- Phone tools are off until you switch each one on in Settings → Phone tools. What a tool reads (your
  location, calendar, contacts, or steps, sleep and heart rate from Health Connect) goes only to your
  gateway's agent, in the chat that asked, when the agent calls it. Kyllene only reads health data, never
  writes it, and keeps none of it.

## Community

Join the [Discord](https://discord.gg/wCtyvQ3KcM) to get help, share your setup, suggest features
and hear about new releases first. In the app, it's under **Settings → About → Join the Discord**.

Found a bug? [Open an issue](https://github.com/Giton22/kyllene/issues/new/choose) here or post it in
the server's #bug-reports.

## Development

Want to contribute? Read [CONTRIBUTING.md](CONTRIBUTING.md) first.

**Requirements:** JetBrains Runtime 25 (Android Studio's bundled JBR is one; Gradle downloads it when none is found) and the Android SDK with API 37. For inline widgets and plugin pages in the desktop app, use the JBR build with JCEF.

Build, test and install a debug build:

```bash
./gradlew :androidApp:assembleDebug
```

```bash
./gradlew :shared:core:testAndroidHostTest :shared:ui:testAndroidHostTest
```

```bash
./gradlew :androidApp:installFullDebug
```

Run the experimental desktop app, or package it (an MSI on Windows, a DMG on macOS, a DEB on Linux):

```bash
./gradlew :desktopApp:run
```

```bash
./gradlew :desktopApp:packageReleaseDistributionForCurrentOS
```

### Project layout

```
shared/core          protocol, auth, network, repositories (no UI)
shared/designsystem  design tokens and components on Compose Unstyled
shared/ui            screens and view models (commonMain)
androidApp           Android host: Application, Activity, notifications, manifest
desktopApp           desktop host (experimental): the window, Escape as back
wearApp              Wear OS companion
pebbleApp            Pebble watchapp, in C (built with pebble-tool: `cd pebbleApp && pebble build`)
```

The gateway protocol notes are in [docs/hermes-protocol-research.md](docs/hermes-protocol-research.md).

### Previews and screenshots

Every main screen has a Compose `@Preview` drawn from sample data
([`HeraldPreviews.kt`](shared/ui/src/commonMain/kotlin/dev/hermeskotlin/ui/preview/HeraldPreviews.kt)), so it
shows in Android Studio without a gateway. Debug builds also include `PreviewGalleryActivity`, which shows
one scene full-screen. The README screenshots are taken from it on an emulator, then scaled to 840 px
wide and saved as JPEG:

```bash
adb shell am start -S -n dev.herald.android/dev.hermeskotlin.android.PreviewGalleryActivity --es scene Reply --ez dark true
```

```bash
adb exec-out screencap -p > reply.png
```

The scene names are the `PreviewScene` values in `HeraldPreviews.kt`, such as `Reply`, `Working`,
`Approval`, `Subagents`, `Sidebar`, `Bots`, `Room`, `Models`, `Insights` and `Settings`.

> [!TIP]
> On Windows, if host tests fail with `Could not find or load main class Files\...`, your `PATH`
> contains a stray `"` character. Remove it from the environment variable.

## Releasing

Pushing a tag such as `v0.3.0` runs the tests, builds APKs signed with the release key and attaches
them, each with its SHA-256, to a draft release: a universal APK and one per ABI, about a third of its
size. The Wear OS app and the Pebble watchapp (`.pbw`) go with them. Publishing the draft makes it the update
the app offers. The version comes from the tag
(`1.2.3` → version code `10203`), so tags must only go up.

The workflow needs these repository secrets: `ANDROID_KEYSTORE_BASE64` (the keystore, base64-encoded),
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`. Local release builds read
the same values from an untracked `keystore.properties` at the repository root.

## Star history

<a href="https://www.star-history.com/?type=date&repos=Giton22%2Fkyllene">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=Giton22/kyllene&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=Giton22/kyllene&type=date&legend=top-left" />
   <img alt="Star history chart" src="https://api.star-history.com/chart?repos=Giton22/kyllene&type=date&legend=top-left" />
 </picture>
</a>

## License

Kyllene is released under the [MIT License](LICENSE).

It's built to work with [Hermes Agent](https://github.com/NousResearch/hermes-agent) by Nous Research,
also MIT-licensed, and follows Hermes Desktop's behaviour and some of its wording so the two feel alike.
"Hermes" and "Hermes Agent" are names of Nous Research's project; Kyllene uses them only to say what it
works with. Icons are from [Lucide](https://lucide.dev) (ISC License).
