# ARK-phone user guide

How to set ARK-phone up and use it. For what the app is and where to get it,
see the [README](../README.md).

## First start

ARK-phone asks to become your default phone app and for the permissions it
needs (call log, contacts, phone, microphone, notifications). Without the
default-app role it cannot answer or place calls. Becoming the default SMS app
is optional and is offered when you open Messages for the first time.

Settings live behind the gear icon on the home screen.

## ARK internet calls

ARK calls are free, end-to-end encrypted calls between two phones that both
run ARK-phone. They are off until you create a code.

### Create your ARK code

1. Open **Settings → ARK internet calls**.
2. Type a nickname — the name your friends will see — and tap
   **Create ARK code**. The code looks like `ARK-XXXX-XXXX`.
3. Tap **Share code** to send it to the people you want to call.
4. Allow the microphone and notifications when asked. For the call screen on
   a locked phone, also allow full-screen notifications: see
   [ARK calls on a locked phone](#ark-calls-on-a-locked-phone).

Use a code on one phone only. A new phone gets a new code — or your old one
through a [backup](#backup-and-restore).

### Link a friend

1. Open the friend's contact card.
2. Enter the ARK code they sent you and tap **Link**. The card now shows the
   link; tap it again to unlink.

Both phones need to link each other: your friend links your code on your
contact card the same way.

### Make and receive calls

Call a linked contact as you always do — from the keypad, the history or the
contact card. If the friend's phone is reachable, the call goes over the
internet and the in-call screen says so. If it is not (the phone is off, has
no connection, or has ARK calls switched off), the very same call goes over
your carrier instead; you do not need to try again.

When a call to a contact would go over ARK, the call button reads **ARK call**
and the contact's rows carry the ARK mark. ARK calls need the microphone
permission; without it the mark is not shown and calls go over the carrier.

An incoming ARK call rings like any other call, also on a locked and sleeping
phone, and appears in the history like any other call. When the caller's code
is linked to one of your contacts, the call shows that contact's name;
otherwise it shows the nickname the caller chose.

Hold is greyed out in an ARK call: ARK calls cannot be put on hold yet, and
answering another call ends the ARK call.

### ARK calls on a locked phone

An incoming ARK call rings on a locked phone in any case. What you see depends
on one Android setting, **Full-screen notifications**:

- **Allowed**: the call screen opens over the lock screen, as it does for an
  ordinary call.
- **Not allowed**: only a notification appears. You can still answer or
  decline from that notification without unlocking the phone, and end the call
  from the lock screen.

Android can leave this setting off after the app is installed or updated, and
it does not tell you. Check it once, and again if the call screen stops
appearing:

1. Open ARK-phone. When the access is missing, the Home tab and
   **Settings → ARK internet calls** show the notice *Allow full-screen
   notifications to show incoming ARK calls automatically on the lock screen*.
   Tap **Open settings** and switch the access on. The notice disappears when
   you return.
2. Or open it from the phone's own settings: **Settings → Apps → Special app
   access → Full-screen notifications → ARK-phone**. The names differ a little
   between phone makers; searching the settings for "full-screen" finds the
   page.

Ordinary carrier calls do not need this setting: their call screen always
opens over the lock screen.

### Switch ARK calls off

The switch **Use ARK internet calls** at the top of the ARK screen sends every
call over the carrier again. Your code and links are kept.

## Calls

- **Keypad**: type a name or number; T9 matching finds contacts as you type.
  Long-press 2–9 to assign or dial a speed dial. Paste a number from the
  clipboard with the paste button. A Bluetooth or USB keyboard types into
  the field too.
- **Paste number**: when the clipboard holds a phone number, the keypad
  offers **Paste number**. On Android 12 and newer ARK-phone reads what is
  on the clipboard only when you tap it.
- **SMS and WhatsApp from the keypad**: with a number in the field, **SMS**
  beside Call starts a text message to it, and **WhatsApp** (shown when
  WhatsApp is installed) opens a WhatsApp chat with it. If you have saved
  [message templates](#messages), you can pick one first. **Add to
  contacts** saves a number that is not in your contacts yet.
- **Codes**: `*#06#` on the keypad shows the phone's IMEI (ARK-phone must be
  the default SMS app to read it). Codes of the form `*#*#…#*#*`, such as
  `*#*#4636#*#*`, open the phone's hidden menus as soon as the last `*` is
  typed.
- **App shortcuts**: a long press on the app icon opens New message, Keypad
  or Search directly.
- **In a call**: mute, speaker, hold and the keypad are on the call screen.
  The screen turns off when the phone is at your ear.
- **Ringing**: an incoming call rings with the phone's ringtone and
  vibration, also when calls follow each other quickly. If the call screen
  is not in front (you unlocked the phone or pressed Home while it rang), a
  banner with Answer and Decline appears.
- **Answer on speaker**: **Settings → Answer on speaker** turns the speaker
  on when you answer, unless a headset or Bluetooth device is connected.
- **Your own call screen for a contact**: open the contact's card and tap
  **Customise call screen**. Choose a picture or one of eight colours, look
  at the incoming and ongoing call in **Preview**, and tap **Save**.
  **Default** returns the ordinary call screen. The look is used for that
  contact's incoming and outgoing calls.
- **Unknown numbers**: a number that is not in your contacts gets
  **Search the web** in the history and in the call details. The search
  opens in your default browser after you confirm, with the engine chosen in
  **Settings → Search engine** (Google or DuckDuckGo).
- **Search**: the search field on the home screen finds contacts and calls by
  name or number. Tap a contact to open its card, or its handset to call.
- **History**: filter by missed, outgoing, blocked or WhatsApp calls. Repeated
  calls from one number are grouped; tap a row for details and a callback.
- **Call details**: Call, Message and, when WhatsApp can reach the number, a
  WhatsApp button. Chat buttons open the number in WhatsApp, Signal or
  Telegram: for a saved contact the apps listed on the contact, for other
  numbers the apps installed on your phone. The menu adds the number to your
  contacts, edits the contact or shows its card. A WhatsApp caller shown only
  by number gets the same actions.
- **Contacts**: favorites and most-called first, then everyone. Edits open the
  system contact editor and sync to your Google account.

## Call blocking

Open **Settings → Call blocking**. For the rules to work, ARK-phone must be
the phone's caller ID & spam app — the screen offers to set it.

- **Block all calls**: only favorites, allowed numbers and repeat callers get
  through. Combine with **Block only at set times** for quiet nights.
- **Block hidden numbers**, **Block callers not in your contacts**.
- **Blocked prefixes**: numbers starting with a prefix (for example `+358700`)
  are always blocked, even saved contacts and outside the schedule.
- **Blocked numbers** and **Allowed numbers**: always blocked, or always
  through, whatever the other rules say.
- **Let repeat callers through**: a number that calls again within the time
  window is not blocked.
- **Apply the rules to**: all SIMs or one of them.
- **What happens to a blocked call**: reject immediately, or let it ring to
  voicemail — your phone stays silent and shows nothing, the caller hears
  normal ringing.

Blocked calls do not ring and are listed in the history as blocked.

## Spoken caller announcement

**Settings → Spoken caller announcement** reads the caller's name (or number)
aloud while the phone rings, repeated at the interval you choose, also on the
lock screen. It uses the phone's speech engine; if the engine lacks your
language, the screen says so and links to the system's speech settings.
**Announce WhatsApp calls** does the same for WhatsApp and needs notification
access, which the screen asks for.

In Do Not Disturb, a call that Do Not Disturb lets through rings with the
ringtone, but the name is not spoken: Android mutes an app's own speech in
that mode.

## Messages

With ARK-phone as the default SMS app, Messages shows your conversations with
unread indicators and search. Picture messages (MMS) and group messages work
in both directions; a failed picture download can be retried with a tap.
Notifications offer quick reply and mark-as-read. Text and pictures shared
from other apps open a new message. Blocked senders never ring or notify.

- **Times**: every message shows its clock time. The conversation list shows
  the time for today's messages and the date for older ones.
- **Drafts**: text you type but do not send is kept as a draft. The
  conversation moves to the top of the list with a **Draft** label, and the
  text is back in the field when you open it. Pictures are not kept.
- **Scheduled messages**: in a conversation with one recipient, type the text
  and tap the clock next to Send (or long-press Send), then pick the day and
  time. The message waits at the end of the conversation with its send time;
  tap it to send it now, edit it or cancel it. The first time, the app asks
  for the system permission **Alarms & reminders**. If the phone was off at
  the send time, the message goes out when the phone is on again, unless it
  is more than an hour late: then it is not sent, and a notification lets you
  send or edit it. Group and picture messages cannot be scheduled.
- **Message templates**: save texts you use often in
  **Settings → Message templates** (up to 50, each with an optional name).
  When the message field is active, the templates appear as a row above it:
  tap one to insert its text, or **Message templates** to see them all with
  their text. The same templates are offered by the SMS and WhatsApp buttons
  on the keypad.
- **Verification codes**: a message that carries a one-time code gets a
  **Copy code** button on its notification. Unlock the phone to use it; the
  message stays unread.
- **Pictures**: tap the picture button and choose **Take a photo** or
  **Choose a picture**. The photo is taken with the phone's camera app, so
  ARK-phone asks for no camera permission.
- **Length**: when a text message is close to its limit or needs more than
  one part, the field shows the characters left and the number of parts,
  for example `9 / 1`.
- **Copy, share, delete**: long-press a message, select more if you like,
  and use Copy, Share or Delete in the top bar. Several messages are copied
  in the order of the conversation, one per line.
- **Delete a conversation**: the trash icon in the top bar, or the menu,
  deletes the whole conversation after a confirmation.
- **Contact actions**: the conversation menu adds the number to your
  contacts, edits the contact or shows its card.

## Dual SIM

**Settings → SIM for calls** chooses the SIM ARK-phone calls with; each call
in the history shows the SIM it used. **Settings → SIM cards** shows the
operator, number, slot and country of each SIM, and opens the system's SIM
settings.

With two SIMs, a button above the message field shows the SIM a message
goes out with; tap it to change. A conversation starts with the SIM its
last message used, and a scheduled message keeps the SIM chosen for it.

## Backup and restore

**Settings → Backup** saves everything ARK-phone itself owns — settings,
blocking rules, speed dials, message templates, call screen colours and
pictures, your ARK code with its linked contacts and the WhatsApp call
history — into one file. Calls, messages and contacts are not included; they
are Android's and stay in your Google backup.

- **Save backup to file**: keep the password on. The file contains the key to
  your ARK code, and anyone who has the file can take over the code and see
  the call screen pictures and phone numbers in it. A forgotten password
  cannot be recovered.
- **Call screens on another phone**: a restored call screen goes to the
  contact with the same phone number, when exactly one contact has it. The
  preview tells how many were matched and how many were left out.
- **Restore from file**: choose the file, enter its password, and the app
  shows what the file brings — the ARK code and the number of linked
  contacts — before anything is replaced. An ARK code must be used on one
  phone only: after restoring onto a new phone, create a new code on the old
  one or stop using it.

A restore is refused while a call is in progress.

## Languages

The app follows the device language — English, Finnish, Swedish, German,
French, Spanish, Estonian, Russian, Portuguese, Italian or Polish — and falls
back to English. On Android 13 and newer you can choose a language for
ARK-phone alone in the system's app language settings.

## Troubleshooting

- **Google Play Protect warns that the app may be harmful.** In testing, the
  published release files have installed without a warning, but Play Protect
  may still flag the app on some phones. It has flagged test builds that were
  copied to a phone by hand, including a rebuild of a version whose published
  file installs normally. ARK-phone contains no malware and no tracking: the
  source code is in this repository, and every release links the VirusTotal
  scan of its file. If the warning appears, choose **More details → Install
  anyway**.
- **No Signal or Telegram button for a saved contact.** The button comes from
  the entry that app adds to the contact. Allow contacts access in Signal or
  Telegram and let it sync.
- **A call to a linked friend went over the carrier.** The friend's phone was
  not reachable within a few seconds: it was off, had no internet, had ARK
  calls switched off, or had not allowed the microphone. The call still went
  through, over the carrier.
- **An incoming ARK call shows only a notification on a locked phone, not the
  call screen.** Android has full-screen notifications switched off for
  ARK-phone. Switch them on as described in
  [ARK calls on a locked phone](#ark-calls-on-a-locked-phone).
- **Incoming ARK calls do not ring on a locked phone.** Allow notifications
  for ARK-phone and exclude it from battery optimisation in the system
  settings.
- **The caller's name is not spoken.** Check the speech engine in
  **Settings → Spoken caller announcement**; the screen says when the engine
  or your language is missing.
- **Blocking rules have no effect.** Set ARK-phone as the caller ID & spam
  app from **Settings → Call blocking**.
- **Group messages arrive as separate conversations.** Some carriers strip
  the other recipients from group MMS; the messages are the same, only the
  grouping is lost.
