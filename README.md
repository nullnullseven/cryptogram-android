<p align="center"><img src="docs/banner/en.png" width="100%" alt="Cryptogram: Telegram chats encrypted with the Signal library"></p>

<h1 align="center">Cryptogram for Android</h1>

<p align="center"><i>A postman can read a telegram. Only the recipient can read a cryptogram.</i></p>

<p align="center">
  <a href="https://github.com/nullnullseven/cryptogram-android/releases/latest"><img src="https://img.shields.io/badge/Download-GitHub-1b5688?style=for-the-badge&labelColor=07131f&logo=github&logoColor=white" alt="Download: GitHub"></a>
  <a href="https://zapstore.dev/apps/org.cryptogram.messenger"><img src="https://img.shields.io/badge/Download-Zapstore-2e8b3a?style=for-the-badge&labelColor=07131f" alt="Download: Zapstore"></a>
</p>

<p align="center">
  <a href="https://github.com/nullnullseven/cryptogram-android/releases/latest"><img src="https://img.shields.io/github/v/release/nullnullseven/cryptogram-android?label=version&color=2e8b3a&labelColor=07131f" alt="version"></a>
  <a href="#two-versions"><img src="https://img.shields.io/badge/Android-6.0%2B-1b5688?style=flat&labelColor=07131f" alt="Android 6.0+"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0-1b5688?style=flat&labelColor=07131f" alt="license: AGPL-3.0"></a>
</p>

<p align="center">
  <a href="#how-the-lock-works">How the lock works</a> ·
  <a href="#what-else-is-added">What is added</a> ·
  <a href="#which-leaks-we-closed">Closed leaks</a> ·
  <a href="#how-to-use-it">How to use</a> ·
  <a href="#security-honestly">Security</a> ·
  <a href="#two-versions">Two versions</a>
</p>

<p align="center"><a href="README.ru.md">Русский</a> · <a href="README.zh.md">中文</a> · <a href="README.ar.md">العربية</a></p>

---

Cryptogram is an unofficial fork of Telegram for Android. It adds end-to-end encryption based on the Signal library to ordinary private chats and groups: tap the lock, and Telegram's server sees only ciphertext instead of your messages.

Many people think Telegram chats are encrypted by default, but they are not. Cloud chats (ordinary private messages, public and private groups, channels and chats with bots) have no end-to-end encryption: they are encrypted on the way from the app to the server, but on the server they are decrypted and accessible to Telegram. The Telegram team is therefore technically able to see all messages, likes and your activity in the messenger. The article [What a Telegram server can store](https://github.com/nullnullseven/telegram-mtproto-server-analysis/blob/main/mtproto-telegram.md) describes roughly how this works.

For the same reason, Telegram is technically able to hand over messages on request. Its [privacy policy](https://telegram.org/privacy) speaks only of handing over the IP address and phone number, and Telegram says it has never disclosed messages to anyone. But [it writes itself](https://telegram.org/faq#q-do-you-process-data-requests) that it can be forced to give up data in exceptional cases, and any policy can change. **So what matters is not whether the developers want to hand over your messages, but that it is technically impossible for them to do so.** In Cryptogram, chats with a lock are encrypted without Telegram's involvement: only you and the people you talk to have the keys, and the key exchange has post-quantum protection.

Cryptogram takes into account the recommendations of security experts and human rights defenders, who have criticised the official Telegram for many years for its weak protection of users' privacy and confidentiality.

**Security experts and human rights defenders on Telegram:**

* [Cryptographer Matthew Green: Is Telegram really an encrypted messaging app?](https://blog.cryptographyengineering.com/2024/08/25/telegram-is-not-really-an-encrypted-messaging-app/) (English)
* [Cryptographer Matthew Green: Telegram’s campaign against Signal](https://x.com/matthew_d_green/status/1789687898863792453) (English)
* [IEEE Spectrum: Telegram may not be as secure as it claims](https://spectrum.ieee.org/telegram-security) (English)
* [rys.io: tracking Telegram users through network traffic](https://rys.io/en/179.html) (English)
* [Symbolic Software: a review of MTProto](https://symbolic.software/blog/2026-05-21-telegram-mtproto-review/) (English)
* [Whonix: the shortcomings of Telegram](https://www.whonix.org/wiki/Telegram) (English)
* [Weaknesses in MTProto found in 2021](https://mtpsym.github.io/) (English)
* [Access Now: a call on Telegram to protect its users’ rights](https://www.accessnow.org/press-release/telegram-protect-the-rights-of-500-million-people/) (English)
* [Freedom of the Press Foundation: Telegram’s growing mountain of data requests](https://freedom.press/digisec/blog/telegrams-growing-mountain-of-data-requests/) (English)
* [TechCrunch: experts on Telegram’s team of 30 engineers](https://techcrunch.com/2024/06/24/experts-say-telegrams-30-engineers-team-is-a-security-red-flag/) (English)
* [Just Security: Telegram’s security sham](https://www.justsecurity.org/99869/telegrams-security-sham/) (English)
* [Mashable: Telegram is not end-to-end encrypted by default](https://mashable.com/article/russia-telegram-encryption) (English)
* [First Department: how to choose a secure messenger](https://dept.one/memo/safe-messenger/) (Russian)
* [404 Media: how Telegram hands data to the U.S. government](https://www.404media.co/heres-what-telegram-giving-data-to-the-u-s-government-looks-like/) (English)
* [IStories: Durov admitted that Telegram hands personal data to the authorities of various countries](https://istories.media/news/2027/01/02/durov-priznavalsya-chto-telegram-peredaet-lichnie-dannie-vlastyam-raznikh-stran/) (Russian; based on leaked documents)
* [Encrypt It Already: Telegram should encrypt private chats by default](https://encryptitalready.org/) (English)

## How the lock works

**Telegram is only the postman here.** A message is encrypted on your phone before it is sent and decrypted only on the phones of the people you are talking to. The private Signal keys are created on the phone and are never sent to Telegram: only encrypted data and public keys pass through its server, and they are not enough to read the conversation. To make sure nobody has swapped the public keys on the way, compare the digits with the other person.

* **You decide when to encrypt.** The lock is open by default so that you can keep chatting as usual with people who do not use Cryptogram: they could not read an encrypted message. Without the lock, a chat stays an ordinary Telegram chat, and a notice at the top says so.
* **Encrypted:** text, photos, videos, voice messages, files and stickers.
* **Only the members have the keys.** Keys are created and stored on their phones.
* **Keys are protected twice:** with conventional (X25519) and post-quantum (ML-KEM-768) cryptography. An attacker has to break both to open a key in transit.
* **Number check.** Compare the digits on both screens in person or on a call to make sure nobody is in the middle.
* **Warnings** about a new key, a new phone or a new member.
* **Likes are off** because they are not encrypted. You can turn them on in the settings, but then Telegram will see every like.
* **Up to three phones** per account and up to 50 people in an encrypted group.
* **Backups of chats and keys** stay on your phone, protected by a password.

Everyone in the chat needs Cryptogram. The regular Telegram app shows a string of letters instead of the message.

## What the lock does not hide

* who you talk to, when and how often;
* the size of messages and files;
* the group's name and its members;
* your phone number, IP address and Android version.

Calls and Telegram's own secret chats work as in the official app.

## What else is added

* a secret passcode that opens the app without the encrypted chats, the Cryptogram settings and the accounts you choose;
* hidden chats behind a separate password;
* “Security check”: what is worth fixing in your account and phone;
* “My traces”: finds your messages in groups and deletes the ones you choose;
* “Temporary card”: a link to you that stops working after a time;
* “Notes to IDs”: a note about a person that stays even if they change their name and photo;
* editing of encrypted messages and captions, and search in chats with a lock right on the phone;
* a news feed from channels, websites (RSS), Mastodon, Bluesky, Nostr, YouTube and GitHub, with search, stop words and tags, and up to five separate feeds. Pictures from outside Telegram load only when tapped and are opened by a separate process with no access to the network or your keys. The feed is deliberately minimalist: less code leaves less room for bugs and vulnerabilities;
* a reminder about new releases: once a day the app asks GitHub for the number of the latest one. It can be switched off, and the F-Droid version does not have it;
* bookmarks for public channels without subscribing (they can be read in the news feed);
* a prompt before opening links, and removal of tracking parameters;
* the built-in browser erases its history, cookies, cache and site data every time the app locks (with a passcode set);
* auto-lock after 5 minutes, notifications without text and a hidden phone number by default;
* anonymous sending of stars and gifts by default;
* advice on getting around blocking;
* a minimalist look (without the bottom bar) and a cyberpunk theme.

## Which leaks we closed

The lock hides the text of your messages, but the app can tell a lot about you without it. Here is what we closed and how it works in regular Telegram.

**We remove the place, the date and the phone model from photos and videos.**<br>
*In regular Telegram:* if you send a photo as a file, these details go with it. The recipient may see on a map where the picture was taken: your home, for example.

**We do not report what you read and listen to.**<br>
*In regular Telegram:* the app tells the server which channel posts you looked at and for how many milliseconds each was on the screen. For music, it tells which song you played and for how many seconds.

**We do not send what you have not finished writing.**<br>
*In regular Telegram:* you typed a message, changed your mind and left the chat. The draft is already on the server.

**We do not give your number to new contacts.**<br>
*In regular Telegram:* if your number is hidden, a “share my phone number” box appears when you add a person to your contacts, and it is already ticked. Miss it, and the person gets your number.

**We do not take your phone book without your consent.**<br>
*In regular Telegram:* contact syncing is already on when you log in. If you allow access to contacts, the names and numbers of the people you know go to the server, even if they do not use Telegram.

**We do not name the real phone model, the time zone or where the app was installed from.**<br>
*In regular Telegram:* all of this is reported to the server when the app connects.

**We do not send reports about the SIM card.**<br>
*In regular Telegram:* the server can turn on SIM card reports for an account: your mobile operator, the country of the card, how many cards the phone has and when you changed them.

**We do not tell Telegram which sites you open in the built-in browser, or the search engine what you have not finished typing.**<br>
*In regular Telegram:* the address of the page goes to Telegram to prepare a quick view. The words in the address bar go to the search engine before you press “Search”.

**We encrypt the chats stored on the phone.**<br>
*In regular Telegram:* the passcode only closes the screen. The chat database has no encryption of its own: whoever copies the phone’s memory can read it without the passcode.

**We can translate right on the phone.**<br>
*In regular Telegram:* the text goes to the server, which, under Telegram’s rules, may pass it to Google or Microsoft.

Two of these depend on you. Chats on the phone are encrypted from the start on a new installation; after an update from an older version, turn this on in “Chat and file protection”. Translation on the phone is turned on in the settings and needs the free Translator app.

**What the server still sees:** ordinary chats in full. In chats with a lock, whom you talk to and when. It also sees your phone number, IP address and account ID.

## Why we do not use the built-in secret chats

* Telegram uses MTProto, a home-made protocol in which a flaw has already been found that let the server silently decrypt secret chats; it was fixed long ago (see [The Most Backdoor-Looking Bug I’ve Ever Seen](https://words.filippo.io/telegram-ecdh/));
* we know of no full independent security audit of Telegram: its server code is closed. Researchers have studied the protocol itself and found weaknesses in it;
* secret chats have no backup: when you buy a new phone, your old secret chats are lost;
* secret chats do not support groups (one-to-one only).

We deliberately changed nothing in secret chats and leave that work to Telegram's developers.

## Security, honestly

* The encryption is built on the open [libsignal](https://github.com/signalapp/libsignal) library, but the way we fitted it into Telegram chats is our own. We have done our best to check the code thoroughly, but **it is not the complete Signal protocol, and it has not been independently audited.**
* No protection is absolute. Encryption does not help if the phone is infected or falls into the wrong hands while unlocked.
* If someone's life or freedom depends on a conversation, use [SimpleX](https://simplex.chat) or [Signal](https://signal.org): these messengers have been through many independent audits.

## Why it looks like Telegram on the phone

This is deliberate: someone glancing at your phone does not need to know that you use encryption. With a different icon and name, Cryptogram users would stand out from the crowd; this disguise helps them avoid unwanted questions and extra checks. That is why we say it plainly here: this is a fork, not the official app.

## How to use it

These are screenshots of the app. The people and messages in them are made up.

### The lock in a chat

| Lock open | Lock closed |
|---|---|
| <img src="docs/guide/en-chat-open.webp" width="300" alt="Chat with the lock open"> | <img src="docs/guide/en-chat-locked.webp" width="300" alt="Chat with the lock closed"> |
| **1.** Tap the lock, then “Turn on”. The other person has to do the same on their phone.<br>**2.** More about what Telegram can see. | **1.** Green lock: messages are encrypted. Tap it to compare digits with the other person (“Compare keys”) or to open the lock.<br>**2.** Three dots, then “Backup and cleanup”: the backup is there. |

* **Orange lock** – this phone is not yet connected to encryption in this chat. Tap the lock to connect it.
* **The lock in Saved Messages** turns them into a safe: new notes and files are encrypted.

### Menu and settings

| Three dots above the chat list | Settings → Privacy & Security |
|---|---|
| <img src="docs/guide/en-menu.webp" width="300" alt="Menu above the chat list"> | <img src="docs/guide/en-settings.webp" width="300" alt="Privacy and Security screen"> |
| **1.** Cyberpunk-style theme.<br>**2.** Simple look without the bottom bar.<br>**3.** News feed: channels, websites and Nostr.<br>**4.** Bookmarked channels. | **1.** A note on what Telegram can see.<br>**2.** A check of how well your account and phone are protected.<br>**3.** Finds and deletes your messages in groups.<br>**4.** A link to you that expires.<br>**5.** All your notes about people.<br>**6.** Encryption of the chats stored on the phone.<br>**7.** Chats behind a separate password.<br>The passcode and the backup are higher on the same screen. |

* **Backup.** Tap “Turn on backup” and choose a password. The backup is kept on the phone in the “Backup” folder inside Downloads. Copy it to a computer as well: if the phone is lost, encrypted chats cannot be restored without a backup.
* **The spare passcode** opens the app without the locked chats and without the chats you chose to hide. Set the ordinary passcode first.
* **Bookmarking a channel.** Open a public channel, tap the three dots and “Add to bookmarks”. You do not need to subscribe.
* **Websites, Mastodon, Bluesky and Nostr in the feed.** Open the feed and tap “Websites (RSS)”: the list of what can be added is there. To remove a channel or a website from the feed, press and hold one of its posts.

### Hidden chats

| How to open them | The list of hidden chats |
|---|---|
| <img src="docs/guide/en-hidden-ask.webp" width="300" alt="Password window for hidden chats"> | <img src="docs/guide/en-hidden.webp" width="300" alt="Hidden chats screen"> |
| Press the name of the app above the chat list, hold it for two seconds and enter the password. | Here you choose the chats to hide. They disappear from the chat list, folders, search and forwarding. |

Remember how to open them: the settings do not show whether you have hidden chats.

### Protection of the phone and the account

| Settings → Privacy & Security → Chat and file protection | Settings → Privacy & Security → Security check |
|---|---|
| <img src="docs/guide/en-vault.webp" width="300" alt="Chat and file protection screen"> | <img src="docs/guide/en-safety.webp" width="300" alt="Security check screen"> |
| **Step 1** encrypts the chats stored on the phone.<br>**Step 2** closes them with a password of your own. A forgotten password cannot be recovered, so make a backup first. | A green mark means all is well, a yellow one is worth a look. Tap a line to open its setting. |

### Note to an ID

| The note in a person’s profile |
|---|
| <img src="docs/guide/en-note.webp" width="300" alt="Profile with a note to the ID"> |

Open the person’s profile, tap the three dots and “Note to ID”. Only you see the note. If the person changes their name and photo, it stays, with the earlier name next to it.

## Two versions

| | With Google | Without Google (F-Droid) |
|---|---|---|
| Download | [GitHub](https://github.com/nullnullseven/cryptogram-android/releases) | [GitHub](https://github.com/nullnullseven/cryptogram-android/releases), [Zapstore](https://zapstore.dev/apps/org.cryptogram.messenger) |
| Google services | yes | no |
| Notifications | Google or our own connection | our own connection |
| Maps | Google | OpenStreetMap (MapLibre, OpenFreeMap) |
| Emoji | Apple | Noto and Twemoji |
| Encryption | the same | the same |

## Check that the app was built from this code

You need Linux, git, and podman or docker.

```sh
git clone --recursive -b v13.4.6-1 https://github.com/nullnullseven/cryptogram-android
cd cryptogram-android
sh reproduce/build.sh
python3 apkdiff.py TMessagesProj_App/build/outputs/apk/afat/release/app.apk downloaded.apk
```

`v13.4.6-1` is the release tag: use the one you downloaded. Tags of the version without Google end in `-fdroid`.

`apkdiff.py` compares the contents of the two files. Only the signature should differ.

## Support the project

Cryptogram is free, and none of its features depend on donations. If it is useful to you, you can support its development:

**Monero (XMR)**
```
8C2yWmpDVKY29Rg54DHy6M9JxCLTxJrB3NKMcXnWeNYD58USoPBqzGp7iALfEEvkiJAsNjxrfmMZNFKcAwKtUFby8UkDQRt
```

**Zcash (ZEC), shielded address**
```
u1v6kc57pdtum5jjrwjq080sjvf6mvfxh42pqxz5e89zyjnqcj9pec7kprrannen0dqwnahg8jpmtm2hnq6pstwxjhfz3hllph4g6pksvx
```

**Zcash (ZEC), transparent address**
```
t1Npz7jgAtfCQV7Y2qWpZnEqAPMyUHqeVVe
```

**Bitcoin (BTC)**
```
bc1ql2vfup3wq5u75zey354ve2f3ujssnr00jghxz9
```

**Ethereum (ETH)**
```
0xCa7Df21cFD16f1b8498De0a5434a0CeAbFAdf1Bf
```
**Tron (TRX)**
```
TNroZrpSVihoGVcyGmd2QAUwaPwTxhXcqN
```
**Gram (TON)**
```
UQCtgzCNJ-BSsRy5RoW2fVsfuWJPKHh_enmLdJzmcuo6tpQA
```

Monero and shielded Zcash protect your privacy best: transfers in the other currencies are visible to everyone.

## Licence and thanks

Telegram's code is licensed under GPL-2.0 or later, libsignal under AGPL-3.0. The app as a whole is distributed under GPL-3.0 together with AGPL-3.0.

Thanks to the authors of [Telegram for Android](https://github.com/DrKLO/Telegram), [Signal](https://github.com/signalapp/libsignal), [Mercurygram](https://github.com/Mercurygram/Mercurygram) (building libraries from source, the Google-free version and other fixes) and [Partisan-Telegram-Android](https://github.com/wrwrabbit/Partisan-Telegram-Android). Some fixes come from [Inugram](https://github.com/teidesu/inugram) (MIT). See [NOTICE.md](NOTICE.md) for details.
