# CloudStream — Family Friendly Fork 🔇

A **family-friendly, user-friendly** fork of [CloudStream](https://github.com/recloudstream/cloudstream):

- **Automatic profanity muting/dubbing** from subtitles
- **NSFW guard always on** (not a setting): adult providers never load,
  adult search results are stripped, and media is prescreened before playback
- **Download Scrubbed Version**: save the last played stream with
  mutes/dubs baked into the audio
- One-tap official extensions repo, built-in litmus test, in-app updates

It reads the selected subtitle track, flags cues containing blocked words,
and silences the audio for those cues (plus ~250 ms on each side). Three
tiers (strong / moderate / mild), custom blocked words, and an option to
hide captions while filtering — all under
**Settings → Player → Profanity Filter**.

## Skeptical? Run the 30-second litmus test

Tap **Test Profanity Filter** in those settings. A bundled clip plays six
labeled lines with subtitles: the strong and moderate lines should be
muted, the clean, mild, and false-positive-check lines audible. No movie,
no network, no trust required. Details and limitations:
[PROFANITY_FILTER.md](PROFANITY_FILTER.md)

## Download

Download the latest build APK:
https://github.com/Sanjayestaban/cloudstream/releases/download/latest/app-prerelease-debug.apk
(The upstream download button that used to be here pointed at the original
app without the filter, so it was removed.)

## What's different from upstream?

Only the profanity filter: a `profanityfilter/` player package, its
settings section and test clip, a bundled word list, and a weekly
upstream-sync workflow. Everything else — extension repositories,
backup/restore, playback — is upstream CloudStream, synced weekly.

## Issues and contributions

This is a personal fork, not the upstream project. Please don't open
issues or pull requests here expecting upstream support — for anything
about CloudStream itself, go to
[recloudstream/cloudstream](https://github.com/recloudstream/cloudstream).
Filter-specific bugs are the only thing this fork tracks, and fixes land
at the maintainer's discretion.

## Upstream

CloudStream is an extension-based media center; by default it provides no
video sources, you install extensions to add functionality. Documentation,
installation steps, and extension development live upstream:
[recloudstream/cloudstream](https://github.com/recloudstream/cloudstream).
This fork syncs from upstream weekly and is not affiliated with or
endorsed by the upstream project.
