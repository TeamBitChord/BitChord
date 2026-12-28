# BitChord provider extensions

Out-of-tree music providers, one directory each:

- `spotify/` — the Spotify provider (`spotify.lua` + `manifest.json`).
- `sdk/bitchord.lua` — the host API contract + shared pure-Lua helpers.

`sdk/` is documentation, not a dependency: providers copy what they need
(the sandbox has no `require`). To add TIDAL or Apple Music, copy the
`spotify/` directory, swap endpoints/parsers/auth, and pack:

```sh
tools/extensions/pack.py extensions/<id> build/extensions/<Id>-Integration.bit-extension
```

Built artifacts are release handoffs, never committed — see
`docs/EXTENSION-FORMAT.md` and `docs/PROVIDER-EXTENSION.md`.
