<p align="center"><img src="docs/icon.svg" width="128" alt="Retro Antenna icon"></p>
<h1 align="center">Retro Antenna</h1>
<p align="center"><img src="docs/banner.svg" width="480" alt="Retro Antenna banner on the Android TV home screen"></p>

An IPTV player for Android TV, built from scratch for the TiVo Stream 4K. It also runs on Android phones (minSdk 24).

Bring your own playlist: the app ships with no channels or content.

## What it does
- **Playlists:** M3U/M3U8 links and Xtream Codes logins, several playlists at once. A pasted `get.php?username=…` link is recognised as an Xtream login automatically.
- **Browse:** Live TV, Movies, Series, Favorites, Recent and Search, as categories → list → details.
- **TV guide (EPG):** XMLTV (from the playlist's `url-tvg` or a link you enter, `.gz` works) and Xtream's per-channel guide.
- **Player:** ExoPlayer with hardware decoding for HLS, MPEG-TS, MP4/MKV and DASH. It reconnects on its own, zaps with ▲▼ / CH±, jumps to a channel when you type its number, remembers where you stopped, and plays the next episode.
- **Phone companion:** scan a QR code on the TV to open a page on your phone, then paste a link (a Google Drive folder works) or send videos from the phone straight to the TV.
- The UI comes in 8 languages: English, Hebrew, Spanish, Polish, Russian, Swedish, French and Greek.

## Icons
You choose the home-screen icon in Settings → Display: 5 shapes × 7 colours. Each one comes with a matching TV banner.

<p><img src="docs/icon.svg" width="56" alt="antenna"> <img src="docs/icon-bars.svg" width="56" alt="bars"> <img src="docs/icon-signal.svg" width="56" alt="signal"> <img src="docs/icon-smile.svg" width="56" alt="smile"> <img src="docs/icon-wink.svg" width="56" alt="wink"></p>
<p><img src="docs/icon-antenna-coral.svg" width="56" alt="coral"> <img src="docs/icon-antenna-sky.svg" width="56" alt="sky"> <img src="docs/icon-antenna-mint.svg" width="56" alt="mint"> <img src="docs/icon-antenna-grape.svg" width="56" alt="grape"> <img src="docs/icon-antenna-sun.svg" width="56" alt="sun"> <img src="docs/icon-antenna-rose.svg" width="56" alt="rose"> <img src="docs/icon-antenna-night.svg" width="56" alt="night"></p>

## How it's built
- The UI is one HTML page (`app/assets/index.html`) in a WebView. `MainActivity` serves the assets and a small local proxy, so playlist downloads skip CORS. `Epg.java` parses guides natively.
- Long lists are virtual (only visible rows are in the DOM), so 50,000-item playlists stay fast on a TV stick.
- D-pad navigation is done in JavaScript: focus moves to the nearest element in the pressed direction.
- Data lives in localStorage and IndexedDB, and the catalog cache refreshes every 12 hours.

## Build
No Gradle: `app/build.sh` runs aapt2 → javac → d8 → zipalign → apksigner directly.
You need JDK 17, Android SDK platform 34 with build-tools 34.0.0, and the AndroidX Media3 1.4.1 (ExoPlayer) jars plus Guava in `libs/`. Edit the paths at the top of `build.sh`, then run `sh app/build.sh`. Sign the APK with your own keystore.

Built with AI-assisted development ("vibe coding") by [Liav Bateman](https://liavbateman.com).
