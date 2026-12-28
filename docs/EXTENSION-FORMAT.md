# `.bit-extension` file format

A provider extension is one file: a plain ZIP.

```
Spotify-Integration.bit-extension
  = zip( manifest.json, provider.lua, [more .lua] )
```

## Why this shape

- **Plain ZIP** needs no native code — `java.util.zip` reads it on
  JVM and Android alike — and the `PK\x03\x04` magic fails fast on
  renamed APKs or stray files.
- Everything the host trusts is hashed; nothing executes before verify.

## manifest.json

```json
{
  "format": 1,
  "id": "spotify",
  "name": "Spotify",
  "version": "1.0.0",
  "entry": "spotify.lua",
  "capabilities": ["library", "import", "canvas"],
  "settings": [
    {"key": "bearer", "label": "Access token", "hint": "…", "secret": true}
  ],
  "files": {"spotify.lua": "<sha256 hex>", "util.lua": "<sha256 hex>"}
}
```

- `id` must equal the file name (`spotify.bit-extension`); it namespaces
  stored settings (`ext.<id>.<key>`) and detail pages (`ext:<id>:…`).
- `files` covers every payload entry **except** `manifest.json` itself
  (which cannot hash itself). The loader rejects missing files, extra
  files are ignored, and any hash mismatch refuses the whole package.
- `settings` drives the host's auto-generated settings form. Secret values
  go to encrypted storage; everything else is plain prefs.
- Unknown `capabilities` are ignored so old hosts stay forward-compatible.

## Building

```sh
tools/extensions/pack.py extensions/spotify build/extensions/Spotify-Integration.bit-extension
```

`pack.py` fills in `files`, recompresses, then reopens the artifact and
rehashes every entry — a build that fails verification never lands.

## Loading

`BitExtensionPackage.open` checks magic → decompresses (256 MiB cap) →
rejects absolute/`..` ZIP entries → parses the manifest → verifies hashes →
hands the Lua sources to `LuaProviderEngine`. Failures return a reason
string the install UI shows; nothing half-registers.

## The Lua sandbox

Providers run on LuaJ (Lua 5.2) with `io`, `os`, `luajava`, `debug` and
`package` removed — no files, no processes, no native loading, no
`require`. Multi-file packages share globals (entry module loads last).
World access is exactly the `bitchord` table documented in
`extensions/sdk/bitchord.lua`: HTTP, JSON, logging, per-extension settings,
and YouTube Music search for match resolution. Trust model: a hash-verified
package from a source the listener chose, same as sideloading an APK.

## Canvas provider API

A package supplies animated artwork by declaring `"canvas"` in
`capabilities` and implementing three entry-module functions. The host
calls them on a background thread; the player never waits on them.

```lua
-- find the clip for a playing track; album may be nil
canvas_search({title, artist, album}) -> {url, title, artist, album} | nil
-- find the clip for a release page; credit may be nil
canvas_search_album({name, credit}) -> {url, ...} | nil
-- direct fetch by the provider's own track URI, skipping search
canvas_for_uri(track_uri: string) -> url: string | nil
```

- Return a clip only when it matches the query; the host re-checks
  title/artist itself and treats any error or mismatch as "no canvas".
- `url` must be a playable video URL (mp4). Results are cached, misses
  included — a wrong non-nil answer sticks until the cache turns over.
- With several canvas extensions installed the host asks each in turn
  and plays the first hit. The listener picks the order in Settings →
  Canvas source: automatic, extensions first, one named extension, or
  built-ins only. A named extension that is no longer installed simply
  never answers and the order falls through to the rest.
- Auth is extension-owned (token settings in the manifest form); the
  host never sees provider credentials.
