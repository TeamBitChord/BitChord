# Third-Party Credits & Notices

This fork of BitChord is licensed under the **GNU General Public License v3.0 (GPL-3.0)** (see [`LICENSE`](../LICENSE)). Any binary or APK distribution must include or make available the complete corresponding source code under GPL-3.0.

## Spotify Playback Stack & Soloist Adaptation

- **Myspoti / Revera** — https://github.com/kota-zo/myspoti (GPL-3.0)
  - `:api`, `:api-spotify`, `:api-web`, `:engine`, `:engine-android`, `:host-android`, `audio-transport-rust`, and `:soloist` runtime adaptation.
- **Square** — https://github.com/Lelonio/Square (GPL-3.0)
  - Soloist Android launcher, seccomp/guard shims, PulseAudio FIFO shim (`soloist/launch/launch.c`, `soloist/pulse/pulse.c`, `soloist/seccomp/audit.c`, `soloist/seccomp/guard.c`), and `SoloistAudio` / `SoloistDownload` / `SoloistRuntime` foundations.
- **Spotifast** — https://github.com/crmne/spotifast (GPL-3.0)
  - Soloist process lifecycle and `ws.port` / `ws.addr` / ZeroConf patterns.

## Soloist Runtime Libraries (`soloist/src/main/jniLibs/arm64-v8a`)

- `libsqld.so`, `libsqc.so`, `libsqm.so`, `libsqpthread.so`, `libsqdl.so`, `libsqrt.so`: GNU C Library (`glibc 2.41-12+deb13u5`, arm64) under LGPL-2.1-or-later, with the byte patches documented in [`soloist/README.md`](../soloist/README.md).
- `libsqgcc.so`, `libsqatomic.so`: `libgcc_s` and `libatomic` from the same Debian release under GPL-3.0 with the GCC Runtime Library Exception.
- Spotify's official `soloist` binary is never redistributed in this repository; it is fetched on-device from Spotify's CDN and used with the user's own Soloist key.
