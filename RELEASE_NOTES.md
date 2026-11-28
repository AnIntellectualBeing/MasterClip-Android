# 1.2.5 — Captions on time

- **Captions now show when the words are said.** Word times come from matching each word to the sound (DTW). The old times could be 1 second or more off, often late.

# 1.2.4 — Much better Hinglish, 3 minute clips

- **A model trained for Hinglish.** Hindi and Hindi-English speech is now written straight in English letters by Whisper-Hindi2Hinglish-Swift (by Oriserve, Apache 2.0). On a Hindi gaming stream it gave readable sentences where the old 182 MiB model gave broken, looping text, and it is several times quicker. 57 MiB, downloaded once.
- **Spoken language: Auto / Hinglish / English** (under Captions). Pick Hinglish if Auto ever gets it wrong.
- **Hindi videos are listened to** even when YouTube has subtitles for them. The subtitles are the backup.
- **3 min** clip length.
- **Captions up to 2.5x faster** on phones with 2 fast and 6 slow processor cores: the slow cores are no longer used (they held the fast ones back).
- Fixed: when two clips started captions at the same moment, one could run without the voice detector.
- A subtitle stuck on one word no longer stays on screen for the whole clip.

# 1.2.3 — Captions in sync, faster on every phone

- **Captions stay on the words.** A voice detector (Silero, under 1 MB, inside the app) now finds the speech before recognition. Before, a clip that started with silence or had a music break showed words 2–4 seconds early and kept a word on screen through the break. Words are now kept inside the speech that was actually heard.
- **Hindi is no longer written in Urdu script.** Whisper often labels Hindi speech as Urdu; Hindi/Urdu speech, and Hinglish that gets a real share of the Hindi vote, is now written as Hindi and turned into Roman Hinglish.
- **Caption speed: Auto / Fast / Accurate** (under Captions). Auto picks the 57 MiB base model on most phones (about 3.5x faster) and the 182 MiB small model only on phones with 6 GB+ memory and 4+ fast cores. Accurate is best for Hindi and noisy videos.
- **Faster on more phones.** Whisper threads now follow the phone's fast CPU cores instead of a fixed count. Flash attention is on. x86_64 builds (Chromebooks, emulators) now pick SSE/AVX2 code at run time. The model is freed after each job, so the phone has more memory between jobs.
- **Fewer garbage captions.** Non-speech tokens are suppressed, a window that loops or makes no sense is decoded again, and leftover "hai hai hai hai…" loops are cut.
- **Cleaner sound for recognition.** 44.1/48 kHz audio is low-pass filtered when resampled to 16 kHz, and float PCM decoders are supported.
- **Safer model download.** Interrupted downloads resume, and the file is checked against its published SHA-256.
- YouTube subtitle captions now line up with the real start of the downloaded part. Very long single words are squeezed to fit instead of running off the frame.

# 1.2.2 — Hinglish captions

- Hindi subtitle and speech text now uses the same local Hinglish spelling rules as the desktop app. English text and word timings are preserved.
- Speech recognition no longer repeats Hindi transcription with an unrelated example prompt.
- Replaced the tiny speech model with multilingual Whisper small and beam decoding to preserve spoken Hindi instead of producing English translations. The new model downloads once (about 182 MiB / 190 MB); transcription takes longer on the phone.
- Fixed overlapping highlights when words have very close or identical timestamps. Common English terms written in Hindi use their English spelling.
- Added regression coverage for mixed Hindi/English, punctuation, Hindi digits, and subtitle timing. Speech recognition can still mishear individual words; review captions before sharing.

## MasterClip for Android 1.2.1

- Captions now decode AAC audio that starts with a negative priming timestamp instead of treating it as an empty file.
- When a selected clip has no subtitle words, the app uses speech recognition even if subtitles exist elsewhere in the video.
- Words spoken across the start of a clip remain visible and are trimmed to the clip boundary.
- Website APK updates retain the existing signing certificate so current installations can update in place. This test-signed build is for website delivery; Google Play production signing is separate.

## MasterClip for Android 1.1.0

Turn any YouTube or Twitch video into vertical Shorts, Reels and TikToks, right on your phone. Install it over 1.0.0: your settings stay.

**What's new**
- **Captions on every clip.** Live clips, videos from your phone and YouTube videos without subtitles now get word-by-word captions. They are made on your phone. A small 31 MB caption model downloads once, the first time you need it. Hindi comes out in English letters.
- **Post from the phone.** Add your Zernio key under "Posting to Instagram and YouTube". Tap **Post** on a clip to post now or schedule it. Turn on **Auto-post every clip** to post new clips one after the other, even with the app closed. Instagram allows up to 10 posts a day, YouTube up to 50 a day per account.
- **Live streams.** Clip what already happened on a YouTube live, or record the next 5 to 30 minutes. Twitch recordings skip the ad pieces.
- **Search** YouTube and Twitch streams inside the app.
- **Faster.** Three clips from a 15-minute video in about a minute and a half.
- **Caption styles and templates.** Six caption looks, three positions, and layout cards.

**Which file do I download?**
- **MasterClip-1.1.0-arm64-v8a.apk**: almost every phone from 2017 onwards. Pick this one if you're not sure.
- **MasterClip-1.1.0-armeabi-v7a.apk**: very old or very cheap phones, if the first one says "App not installed". Captions are slower here.
- **MasterClip-1.1.0-x86_64.apk**: emulators and Chromebooks.

**How to install**
1. Download the APK on your phone and open it.
2. If your phone asks, allow "Install unknown apps" for your browser or Files app.
3. Open MasterClip, paste a link (or share it from the YouTube app), and tap **Make clips**.

No account and no sign-in. Clips stay on your phone until you share or post them.
