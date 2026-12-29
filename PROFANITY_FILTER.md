# Profanity Filter (fork feature)

This fork of CloudStream can automatically mute profanity during playback.
It reads the selected subtitle track, flags cues containing blocked words,
and silences the audio for those cues (plus a small buffer on each side).
Captions can stay visible or be hidden while filtering.

## Quick litmus test (30 seconds, no movie needed)

1. Open **Settings → Player → Profanity Filter**.
2. Tap **Test Profanity Filter**.
3. A short bundled clip plays six labeled lines with subtitles:

   | Line | Content | Default settings |
   |------|---------|------------------|
   | 1 | Clean sentence | Audible |
   | 2 | Strong profanity | **Muted around the word** |
   | 3 | Moderate profanity | **Muted around the word** |
   | 4 | Mild profanity | Audible (muted only if Mild is on) |
   | 5 | "classic assistant from Scunthorpe works at night" | Audible (false-positive check) |
   | 6 | Clean sentence | Audible |

If the swear words in lines 2 and 3 are silenced while their subtitles show, the filter works
with your current settings. Toggle tiers and re-run the test to hear the
difference before starting a movie.

## Settings

- **Enable Profanity Filter** (on by default)
- **Mute Strong Profanity** (on) — severe profanity and slurs
- **Mute Moderate Profanity** (on) — moderate profanity and crude terms
- **Mute Mild Profanity** (off) — mild PG-13 words
- **Hide Subtitles While Filtering** (off) — captions hidden, muting continues
- **Keep Background Audio** (on) — during a mute, only the dialogue is removed (center channel in 5.1, mid/side extraction in stereo), so music and effects keep playing; centered music content is reduced too. Applies from next playback
- **Precise Muting** (on) — mute only around the flagged word, estimated from its position in the subtitle line; off mutes the whole line
- **Extra Custom Blocked Words** — comma-separated words/phrases to also mute
- **Test Profanity Filter** — the litmus test above
- **Dub Replacement Words** (on) — play a random clean word ("Fudge!", "Shoot!", "Son of a biscuit!") over each mute, TV-edit style
- **Custom Test Video Link** — paste a YouTube or direct video link (defaults to the Patton opening speech clip) and play it with **Play Custom Test Link** instead of the bundled clip; filtering depends on an installed extractor providing subtitles for that link

## Test videos
- https://youtu.be/KoB2W_9KFm8 — Every Major Curse Word In The MCU (Kevin W)
- https://youtu.be/pMf1LHd8gy4 — vocabulary lesson (auto-captions censor/mishear)
- https://youtu.be/IGQGkViR5k4 — cuss word song (default custom test link)
- https://youtu.be/XByiHpUvrj0 — History of Swear Words (Netflix trailer, manual en-US captions, widest spread)
- https://youtu.be/x2WK_eWihdU — Pulp Fiction Ezekiel (Movieclips, manual + ASR)
- https://youtu.be/kyBH5oNQOS0 — Carlin (ASR only)
- Every Swear In Deadpool | Swear Count #18 (99 swears, via YouTube provider search)

## Pre-release cleanup TODO
- Remove diagnostic toast ("Profanity filter: N mute(s) loaded" / fetch failed)
- Remove ProfanityLog file logging and "Share Filter Log" settings item
- These are testing aids only; final release must not ship them.

## Limitations

- Only external/downloaded subtitle tracks can be filtered. Streams whose
  subtitles are embedded in the video file itself will not mute.
- Subtitle files have no word-level timing. Precise Muting estimates the
  word's position inside its cue and pads generously, so it may clip a
  neighboring word or, rarely, let an edge through. Turn it off to mute
  the whole flagged line instead.
- SDH sound descriptions like `[cursing]` or `[door slams]` are ignored;
  only spoken dialogue is scanned.
- Settings changed mid-playback apply on the next subtitle load.

The app checks this fork's rolling `latest` release for updates (respecting the Show App Updates setting).
