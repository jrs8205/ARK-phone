<p align="center">
  <img src="docs/icon.png" width="128" alt="ARK-phone icon">
</p>

<h1 align="center">ARK-phone</h1>

<p align="center">
  <a href="https://github.com/jrs8205/ARK-phone/releases/latest"><img src="https://img.shields.io/github/v/release/jrs8205/ARK-phone" alt="Latest release"></a>
  <a href="https://github.com/jrs8205/ARK-phone/releases"><img src="https://img.shields.io/github/downloads/jrs8205/ARK-phone/total" alt="Downloads"></a>
  <a href="https://www.virustotal.com/gui/file/4741c7ca68a4fece658a9b7272f4e6b49f21ededd778089172ae5f0fa9f05d33"><img src="https://img.shields.io/badge/VirusTotal%201.31-0%2F67-brightgreen" alt="VirusTotal scan of 1.31: 0 of 67 scanners flag it"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/jrs8205/ARK-phone" alt="License"></a>
</p>

<p align="center">
<strong>Free, encrypted internet calls between friends — inside a complete
replacement for your phone's Phone and Messages apps.</strong><br>
Android · Kotlin · Jetpack Compose · Material 3 · no ads, no tracking
</p>

## ARK calls: free, encrypted, phone to phone

ARK-phone is an alternative to WhatsApp, Signal, Telegram, Viber and other
VoIP apps for voice calls: calling is completely free, there is no account
and no phone-number registration, and the calls are placed from the phone app
you already use — not from a separate messenger.

1. **Create your ARK code** in Settings and share it with the people you call.
2. **Link a friend's code** on their contact card.
3. **Call as usual.** When the other phone is reachable the call goes over the
   internet, free of charge; when it is not, the same call goes over your
   carrier — a call always goes through.

- End-to-end encrypted audio (WebRTC with DTLS-SRTP) that travels phone to
  phone; a relay steps in only when no direct path exists, and it cannot
  decrypt anything
- Rings on a locked, sleeping phone, on Wi-Fi and on mobile data
- Nothing to sign up for: no phone number, e-mail or account — just a code
- Your settings, code and links can be saved to a backup file and moved to a
  new phone

Step-by-step instructions are in the [user guide](docs/USAGE.md#ark-internet-calls).
For the call screen on a locked phone Android needs one setting switched on:
see [ARK calls on a locked phone](docs/USAGE.md#ark-calls-on-a-locked-phone).

## A complete phone and messaging app

### Calls

- Full in-call screen: mute, speaker, hold, keypad; the screen turns off
  against your cheek
- A call screen of your own for each contact: a picture or one of eight
  colours, with a preview before you save
- Answer or decline from the lock-screen notification without unlocking, and
  answer on the speaker if you like
- Keypad with T9 search, speed dial and hardware keyboard input; `*#06#`
  shows the IMEI and secret codes such as `*#*#4636#*#*` run
- SMS and WhatsApp buttons beside Call on the keypad, an offer to paste a
  number from the clipboard, and Add to contacts for a new number
- Web search for an unknown number in your own browser, with Google or
  DuckDuckGo
- App shortcuts on the launcher icon: New message, Keypad and Search
- Recent calls with search, filters (missed, outgoing, blocked, WhatsApp) and
  grouping of repeated calls; WhatsApp calls in the history with a direct
  WhatsApp callback
- Home search that finds contacts and calls
- Call details with chat buttons for WhatsApp, Signal and Telegram, and menus
  to add, edit or show the contact
- Contacts with favorites, most-called, search and a full contact card
- Spoken caller announcement and caller photo, also on the lock screen
- Dual SIM: default SIM for calls, SIM shown per call, SIM info page

### Call blocking

- Block single numbers, hidden numbers, callers not in your contacts, number
  prefixes, everything at set times, or per SIM
- Allow list, favorites and repeat callers get through
- Blocked calls are rejected or sent silently to voicemail, and listed in the
  history as blocked

### Messages

- Default SMS app: SMS and picture messages (MMS), including groups
- Search, unread indicators, message times, delivery status, tappable links
  and numbers
- Drafts for unsent text, scheduled text messages and a character counter
- Message templates for texts you use often: one tap above the message
  field, or straight from the keypad into an SMS or a WhatsApp chat
- A photo straight from the camera, and with two SIMs a choice of SIM for
  each message
- Notifications with quick reply, mark-as-read and a Copy code button for
  verification codes; blocked senders stay silent
- Multi-select copy, share and delete; share text and pictures from other
  apps straight into ARK-phone

## Screenshots

| Home | Keypad | Messages | Conversation |
|---|---|---|---|
| ![Recent calls](docs/screenshots/home.png) | ![Keypad with SMS and WhatsApp buttons](docs/screenshots/keypad.png) | ![Conversations](docs/screenshots/messages.png) | ![Conversation with the message template row](docs/screenshots/conversation.png) |

| Your own call screen | Call screen editor | ARK call | WhatsApp from the keypad |
|---|---|---|---|
| ![Incoming call with a picture chosen for the contact](docs/screenshots/incoming-call.png) | ![Customise call screen: picture, colours and preview](docs/screenshots/call-screen-editor.png) | ![Incoming ARK call](docs/screenshots/ark-call.png) | ![Open a WhatsApp chat with a message template](docs/screenshots/whatsapp-templates.png) |

## Privacy

- No analytics, no crash reporting, no ads, no third-party SDKs that phone home
- Calls, messages and contacts stay in Android's own system stores
- Until you create an ARK code, the app makes no network connection at all
- With ARK calls on, a small signaling server (a Cloudflare Worker run by the
  author) stores your nickname, ARK code, public key and push token, sees your
  IP address while the app is connected, forwards call-setup messages and
  never carries audio
- A locked phone is woken for an incoming ARK call through Firebase Cloud
  Messaging; that push carries only the caller's ARK code
- The server address is in the source, so you can run your own

## Install

1. Download `ARK-phone-<version>-release.apk` from the
   [latest release](https://github.com/jrs8205/ARK-phone/releases/latest)
   or from its mirror on [SourceForge](https://sourceforge.net/projects/ark-phone/).
2. Open the file on your phone and allow installing from unknown sources
   when asked.
3. Set ARK-phone as the default phone app, and optionally as the default SMS
   app, when the app offers it.

Requires Android 8.0 (API 26) or newer. Tested on Pixel and Samsung Galaxy
phones. Everything else — ARK calls, blocking rules, backups, troubleshooting
— is in the [user guide](docs/USAGE.md).

**Registered with Google.** The package name and signing key are registered in
Google's Android Developer Console, so the app keeps installing as usual under
Google's new [sideloading
rules](https://developer.android.com/developer-verification).

**If Play Protect warns.** In testing, the published release files have
installed without a warning, but Google Play Protect may still flag the app as
"may be harmful" on some phones: it has done so for test builds copied to a
phone by hand. ARK-phone contains no malware and no tracking: the source code
is here, and each release links the VirusTotal scan of its file. If the
warning appears, choose **More details → Install anyway**; more in the
[user guide](docs/USAGE.md#troubleshooting).

## Development

```
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:lintDebug
```

The debug APK is written to `app/build/outputs/apk/debug/`. ARK calls work
out of the box; a Firebase `app/google-services.json` is optional and only
adds the push wake-up for locked phones. To point the app at your own
signaling server, set `arkphone.voip.workerUrl` in `local.properties`. The
suite has 1 500+ unit tests and lint runs with `warningsAsErrors`.

`./gradlew :app:assembleDiag` builds a diagnostic variant that records the
app's own event log for troubleshooting ARK calls. The release build
contains none of that code.

## Languages

English, Finnish, Swedish, German, French, Spanish, Estonian, Russian,
Portuguese, Italian and Polish. The app follows the device language and falls
back to English; Android 13 and newer can pick a language per app.

## Support development

If ARK-phone is useful to you, you can support its development:

- [GitHub Sponsors](https://github.com/sponsors/jrs8205) — monthly or one-time
- [Buy Me a Coffee](https://buymeacoffee.com/jrs8205) — no sign-up needed

## License

GPL-3.0 — see [LICENSE](LICENSE). The author's other public apps are listed
at [jrs8205.com](https://jrs8205.com).
