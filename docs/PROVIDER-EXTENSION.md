# Provider extensions (Lua)

Core ships no providers. A provider extension adds one back as a
`.bit-extension` file the listener installs from
Settings → Account & integrations → Provider extensions
(import opens the system file picker — anything downloaded, including from
a browser, installs the same way). No core file needs editing.

## The pieces

- **Format**: [EXTENSION-FORMAT.md](EXTENSION-FORMAT.md) — plain ZIP +
  manifest, hash-verified on install and on every load.
- **Host API**: `extensions/sdk/bitchord.lua` — the exact `bitchord.*`
  functions a provider may call, plus copy-paste pure-Lua helpers.
- **Example**: `extensions/spotify/` — the full Spotify provider
  (`spotify.lua`, ~660 lines) implementing all three capabilities.
  Pack it with:

```sh
tools/extensions/pack.py extensions/spotify build/extensions/Spotify-Integration.bit-extension
```

## Capabilities

| capability | what it enables | needs sign-in |
|---|---|---|
| `import` | playlist-link import (public links work anonymously) | no |
| `library` | your playlists + Liked Songs, covers, paging | yes — paste tokens in the extension's settings form |
| `canvas` | animated artwork: REST search, then the web player's own `canvas` GraphQL query with canvaz-cache fallback | yes |

Auth is deliberately extension-owned: the host never sees provider
credentials. Tokens live in the extension's encrypted settings
(`ext.<id>.<key>`), entered through the auto-generated settings form
(manifest `settings` array). The old in-tree WebView token mint is gone
and is not coming back — a headless mint that impersonates a browser is
exactly the kind of thing providers revoke.

## Adding another provider (TIDAL, Apple Music, …)

1. Copy `extensions/spotify/` to `extensions/<id>/` (keep the layout:
   `<id>.lua` + `manifest.json`).
2. Implement the same function names against the new provider's endpoints.
   `bitchord.http_*`, `json_*`, `search_songs` and the settings store are
   provider-agnostic; only URLs, parsers and auth differ.
3. Pack it: `tools/extensions/pack.py extensions/<id> build/extensions/<Id>-Integration.bit-extension`.
4. Install the artifact on a device (file picker, or `adb push` + import)
   and exercise import → library → canvas in that order.

## Notes

- Detail pages use `ext:<providerId>:<playlistId>`; pending rows use
  `ext:` / `ext-miss:`.
- Device-local playlists live in `LocalPlaylistStore`, untouched by providers.
- Extension canvas resolves through `ExtensionHost` and is attributed to
  `CanvasSource.PROVIDER`.
- Match resolution runs provider-side: the host only supplies search
  results. Keep per-track work synchronous; the host parallelises across
  tracks and reports progress.
- Pathfinder persisted-query hashes rotate when the provider rebuilds its
  web player (a stale hash reads as `PersistedQueryNotFound` / HTTP 400
  `Invalid query hash`). Refresh them from the live `web-player.*.js`
  bundle (`"<operation>","query","<64 hex>"`) and re-pack.
- `bitchord.json_encode` maps Lua values by exact type: numbers stay
  numbers (whole ones as integers — GraphQL `Int` rejects `50.0`) and
  numeric strings stay strings. A value that cannot cross (function,
  userdata, …) fails the call with its type named, instead of arriving
  downstream as a confusing nil.
