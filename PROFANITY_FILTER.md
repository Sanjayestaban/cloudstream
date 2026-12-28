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
   | 2 | Strong profanity | **Muted** |
   | 3 | Moderate profanity | **Muted** |
   | 4 | Mild profanity | Audible (muted only if Mild is on) |
   | 5 | "classic assistant from Scunthorpe works at night" | Audible (false-positive check) |
   | 6 | Clean sentence | Audible |

If lines 2 and 3 are silent while their subtitles show, the filter works
with your current settings. Toggle tiers and re-run the test to hear the
difference before starting a movie.

## Settings

- **Enable Profanity Filter** (on by default)
- **Mute Strong Profanity** (on) — severe profanity and slurs
- **Mute Moderate Profanity** (on) — moderate profanity and crude terms
- **Mute Mild Profanity** (off) — mild PG-13 words
- **Hide Subtitles While Filtering** (off) — captions hidden, muting continues
- **Extra Custom Blocked Words** — comma-separated words/phrases to also mute
- **Test Profanity Filter** — the litmus test above

## Limitations

- Only external/downloaded subtitle tracks can be filtered. Streams whose
  subtitles are embedded in the video file itself will not mute.
- The whole flagged subtitle cue is muted (plus ~250 ms each side), so a
  long cue means a few seconds of silence. Subtitle files have no
  word-level timing.
- Settings changed mid-playback apply on the next subtitle load.
