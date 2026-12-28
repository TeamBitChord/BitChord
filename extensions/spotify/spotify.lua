-- Provider provider for BitChord (.bit-extension).
--
-- Capabilities:
--   import  — public playlist links, no sign-in (embed endpoint + paging).
--   library — your playlists + Liked Songs, needs a `bearer` token and, for
--             some calls, a `client_token` (extension settings; paste both
--             from the web player's devtools network traffic).
--   canvas  — animated artwork via REST search + canvaz-cache, needs `bearer`.
--
-- Token minting (the old in-tree WebView flow) is intentionally NOT part of
-- this module: the host never sees provider credentials except through its
-- encrypted per-extension settings store.
--
-- Lua 5.2 only (LuaJ): no `//`, no goto, no bitwise ops, no string.pack.

local M = {}

M.id = "spotify"

local UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
local APP_UA = "Spotify/9.0.34.593 iOS/18.4 (iPhone15,3)"
local EMBED_URL = "https://open.spotify.com/embed/playlist/"
local PATHFINDER_V1 = "https://api-partner.spotify.com/pathfinder/v1/query"
local GQL_V2 = "https://api-partner.spotify.com/pathfinder/v2/query"
local SEARCH_URL = "https://api.spotify.com/v1/search"
local ALBUM_TRACKS_URL = "https://api.spotify.com/v1/albums"
local CANVAS_URL = "https://spclient.wg.spotify.com/canvaz-cache/v0/canvases"

local FETCH_PLAYLIST_HASH = "5c94045b048151be305a86df3e5c339309cbe07082e2f7975dbf14b055b06e6b"
local LIBRARY_HASH = "83c39c86ce0bd2f045ba068154ef1bf7a75483951fa1c7f1bf28a77b9540f38c"
local PLAYLIST_HASH = "5c94045b048151be305a86df3e5c339309cbe07082e2f7975dbf14b055b06e6b"
local LIKED_HASH = "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240"
local LIKED_ID = "liked"
local LIKED_COVER = "https://misc.scdn.co/liked-songs/liked-songs-640.png"

-- ---------------------------------------------------------------------------
-- small utilities (self-contained: no require in the sandbox)
-- ---------------------------------------------------------------------------

local function trim(s)
  return (s:gsub("^%s+", ""):gsub("%s+$", ""))
end

local function url_encode(s)
  return (s:gsub("[^A-Za-z0-9%-%._~]", function(c)
    return string.format("%%%02X", c:byte())
  end))
end

local function json_escape(s)
  return (s:gsub('[%c\\"]', function(c)
    if c == '"' then return '\\"'
    elseif c == '\\' then return '\\\\'
    elseif c == '\n' then return '\\n'
    elseif c == '\r' then return '\\r'
    elseif c == '\t' then return '\\t'
    else return string.format("\\u%04X", c:byte()) end
  end))
end

-- Latin-1 accents folded to ASCII so matching survives diacritics.
local ACCENTS = {
  ["\195\128"]="A",["\195\129"]="A",["\195\130"]="A",["\195\131"]="A",
  ["\195\132"]="A",["\195\133"]="A",["\195\134"]="AE",["\195\135"]="C",
  ["\195\136"]="E",["\195\137"]="E",["\195\138"]="E",["\195\139"]="E",
  ["\195\140"]="I",["\195\141"]="I",["\195\142"]="I",["\195\143"]="I",
  ["\195\144"]="D",["\195\145"]="N",["\195\146"]="O",["\195\147"]="O",
  ["\195\148"]="O",["\195\149"]="O",["\195\150"]="O",["\195\151"]="x",
  ["\195\152"]="O",["\195\153"]="U",["\195\154"]="U",["\195\155"]="U",
  ["\195\156"]="U",["\195\157"]="Y",["\195\159"]="ss",
  ["\195\160"]="a",["\195\161"]="a",["\195\162"]="a",["\195\163"]="a",
  ["\195\164"]="a",["\195\165"]="a",["\195\166"]="ae",["\195\167"]="c",
  ["\195\168"]="e",["\195\169"]="e",["\195\170"]="e",["\195\171"]="e",
  ["\195\172"]="i",["\195\173"]="i",["\195\174"]="i",["\195\175"]="i",
  ["\195\176"]="d",["\195\177"]="n",["\195\178"]="o",["\195\179"]="o",
  ["\195\180"]="o",["\195\181"]="o",["\195\182"]="o",["\195\183"]="-",
  ["\195\184"]="o",["\195\185"]="u",["\195\186"]="u",["\195\187"]="u",
  ["\195\188"]="u",["\195\189"]="y",["\195\191"]="y",
}

local function normalize(s)
  s = s:lower()
  for from, to in pairs(ACCENTS) do
    s = s:gsub(from, to)
  end
  s = s:gsub("[^a-z0-9 ]", " ")
  return (s:gsub("%s+", " "):gsub("^%s+", ""):gsub("%s+$", ""))
end

local ARTIST_SEPS = { ",", "&", "×", " x ", " feat. ", " feat ", " ft. ", " ft ", " featuring ", " with " }

local function split_artists(raw)
  local lowered = " " .. normalize(raw) .. " "
  for _, sep in ipairs(ARTIST_SEPS) do
    lowered = lowered:gsub(" " .. sep .. " ", " | ")
  end
  local out = {}
  for part in lowered:gmatch("[^|]+") do
    part = trim(part)
    if part ~= "" then out[#out + 1] = part end
  end
  return out
end

local function tokens(s)
  local out = {}
  for w in normalize(s):gmatch("%S+") do out[#out + 1] = w end
  return out
end

-- ---------------------------------------------------------------------------
-- playlist link handling
-- ---------------------------------------------------------------------------

local function valid_id(id)
  return id ~= nil and #id == 22 and id:match("^[A-Za-z0-9]+$") ~= nil
end

--- Extract a playlist id from raw text, a URI or a provider:playlist: link.
function M.extract_playlist_id(input)
  local s = trim(input or "")
  if s == "" then return nil end
  local uri_style = s:match("^spotify:playlist:([^%?/]+)")
  if uri_style and valid_id(uri_style) then return uri_style end
  local scheme, rest = s:match("^(https?)://(.+)$")
  if not scheme then return nil end
  local host = (rest:match("^([^/]+)") or ""):lower()
  if host ~= "spotify.com" and not host:match("%.spotify%.com$") then return nil end
  local path = rest:match("^[^/]+(/[^%?]*)") or ""
  local segs = {}
  for seg in path:gmatch("[^/]+") do segs[#segs + 1] = seg end
  for i, seg in ipairs(segs) do
    if seg == "playlist" and segs[i + 1] and valid_id(segs[i + 1]) then
      return segs[i + 1]
    end
  end
  return nil
end

-- ---------------------------------------------------------------------------
-- http + json helpers (through the host bridge)
-- ---------------------------------------------------------------------------

local function err_detail(res)
  return "http " .. tostring(res.status) .. ": " .. (res.body or ""):sub(1, 200)
end

local function get_json(url, headers)
  local res = bitchord.http_get(url, headers or { ["User-Agent"] = UA })
  if res.status < 200 or res.status >= 300 then
    return nil, err_detail(res)
  end
  local data = bitchord.json_decode(res.body)
  if data == nil then return nil, "bad json" end
  return data, nil
end

local function post_json(url, body_table, headers)
  local h = { ["User-Agent"] = UA, ["Content-Type"] = "application/json" }
  if headers then
    for k, v in pairs(headers) do h[k] = v end
  end
  local res = bitchord.http_post(url, bitchord.json_encode(body_table), h)
  if res.status < 200 or res.status >= 300 then
    return nil, err_detail(res)
  end
  local data = bitchord.json_decode(res.body)
  if data == nil then return nil, "bad json" end
  return data, nil
end

-- ---------------------------------------------------------------------------
-- public playlist import (no sign-in)
-- ---------------------------------------------------------------------------

--- Fetch a public playlist's title + tracks. Returns {title, tracks}.
function M.fetch_tracks(args)
  local playlist_id = args.playlistId
  local res = bitchord.http_get(
    EMBED_URL .. url_encode(playlist_id),
    { ["User-Agent"] = UA })
  if res.status < 200 or res.status >= 300 then
    error("could not load playlist (http " .. tostring(res.status) .. ")")
  end
  local script = res.body:match('<script id="__NEXT_DATA__" type="application/json">([%s%S]-)</script>')
  if not script then
    error("could not parse playlist metadata (is it public?)")
  end
  local root = bitchord.json_decode(script)
  if root == nil then error("could not parse playlist metadata") end
  local props = ((root.props or {}).pageProps) or {}
  local state_data = ((((props.state or {}).data) or {}).entity)
  local entity = state_data or props.entity
  if entity == nil then error("playlist is private or missing") end

  local title = entity.name or entity.title or "Imported Spotify Playlist"
  local raw_tracks = entity.trackList or entity.tracks or {}
  local tracks = {}
  for _, item in ipairs(raw_tracks) do
    local name = item.title or item.name
    if name ~= nil and name ~= "" then
      local artist = item.subtitle
      if artist == nil then
        local names = {}
        for _, a in ipairs(item.artists or {}) do
          if a.name then names[#names + 1] = a.name end
        end
        artist = table.concat(names, ", ")
      end
      tracks[#tracks + 1] = { title = name, artist = artist or "" }
    end
  end
  if #tracks == 0 then error("no tracks in this playlist") end

  -- The embed page stops at 100 tracks; the web player's own query pages on.
  if #tracks >= 100 then
    local token = (((props.state or {}).settings or {}).session or {}).accessToken
    if token ~= nil then
      local rest = M.fetch_remaining_tracks(playlist_id, token, #tracks)
      for _, t in ipairs(rest) do tracks[#tracks + 1] = t end
    end
  end
  return { title = title, tracks = tracks }
end

function M.fetch_remaining_tracks(playlist_id, token, start)
  local out = {}
  local offset = start
  while true do
    local variables = '{"uri":"spotify:playlist:' .. playlist_id ..
      '","offset":' .. tostring(offset) ..
      ',"limit":100,"enableWatchFeedEntrypoint":false}'
    local url = PATHFINDER_V1
      .. "?operationName=" .. url_encode("fetchPlaylist")
      .. "&variables=" .. url_encode(variables)
      .. "&extensions=" .. url_encode(
        '{"persistedQuery":{"version":1,"sha256Hash":"' .. FETCH_PLAYLIST_HASH .. '"}}')
    local data, err = get_json(url, {
      ["User-Agent"] = UA,
      ["Authorization"] = "Bearer " .. token,
      ["App-platform"] = "WebPlayer",
      ["Accept"] = "application/json",
    })
    if not data then break end
    local content = ((data.data or {}).playlistV2 or {}).content
    if content == nil then break end
    local items = content.items or {}
    for _, item in ipairs(items) do
      local track = (((item.itemV2 or {}).data) or {})
      local name = track.name
      if name ~= nil and name ~= "" then
        local names = {}
        for _, a in ipairs(((track.artists or {}).items) or {}) do
          local n = ((a.profile or {}).name)
          if n then names[#names + 1] = n end
        end
        out[#out + 1] = { title = name, artist = table.concat(names, ", ") }
      end
    end
    local total = content.totalCount or 0
    offset = offset + #items
    if #items == 0 or offset >= total then break end
  end
  return out
end

-- ---------------------------------------------------------------------------
-- track matching (scores host search results)
-- ---------------------------------------------------------------------------

local function token_overlap(got, want)
  local gset = {}
  for _, w in ipairs(tokens(got)) do gset[w] = true end
  local hit, n = 0, 0
  for _, w in ipairs(tokens(want)) do
    n = n + 1
    if gset[w] then hit = hit + 1 end
  end
  if n == 0 then return 0 end
  return hit / n
end

local function score_candidate(c, want)
  local ct, wt = normalize(c.title or ""), normalize(want.title or "")
  if ct == "" or wt == "" then return -1000 end
  local s
  if ct == wt then
    s = 50
  else
    local ov = token_overlap(ct, wt)
    if ov == 0 then return -1000 end
    s = ov * 40
  end
  local ca, wa = normalize(c.artist or ""), normalize(want.artist or "")
  if ca ~= "" and wa ~= "" then
    if ca == wa then
      s = s + 30
    elseif ca:find(wa, 1, true) or wa:find(ca, 1, true) then
      s = s + 15
    else
      s = s - 20
    end
  end
  if want.album and want.album ~= "" and c.album and c.album ~= "" then
    if normalize(c.album) == normalize(want.album) then s = s + 10 end
  end
  if want.durationMs and want.durationMs > 0 and c.durationSec and c.durationSec > 0 then
    local d = math.abs(c.durationSec - want.durationMs / 1000)
    if d <= 3 then s = s + 10
    elseif d <= 10 then s = s + 5
    else s = s - d end
  end
  return s
end

--- Best host search hit for one provider track, or nil.
function M.match_track(args)
  local qparts = {}
  if args.title and args.title ~= "" then qparts[#qparts + 1] = args.title end
  if args.artist and args.artist ~= "" then qparts[#qparts + 1] = args.artist end
  local cands = bitchord.search_songs(table.concat(qparts, " "))
  local best, best_score = nil, -1000
  for _, c in ipairs(cands) do
    local s = score_candidate(c, args)
    if s > best_score then
      best, best_score = c, s
    end
  end
  if best == nil and #cands > 0 then best = cands[1] end
  return best
end

-- ---------------------------------------------------------------------------
-- signed-in library (needs `bearer`, optionally `client_token`, in settings)
-- ---------------------------------------------------------------------------

local function auth_headers()
  local bearer = bitchord.get_setting("bearer")
  if bearer == nil or trim(bearer) == "" then
    error("Spotify sign-in missing: paste an access token in extension settings")
  end
  local h = {
    ["Authorization"] = "Bearer " .. trim(bearer),
    ["Accept"] = "application/json",
    ["app-platform"] = "WebPlayer",
    ["Origin"] = "https://open.spotify.com",
    ["Referer"] = "https://open.spotify.com/",
    ["User-Agent"] = UA,
  }
  local ct = bitchord.get_setting("client_token")
  if ct ~= nil and trim(ct) ~= "" then h["Client-Token"] = trim(ct) end
  return h
end

local function gql(operation, hash, variables)
  local data, err = post_json(GQL_V2, {
    variables = variables,
    operationName = operation,
    extensions = { persistedQuery = { version = 1, sha256Hash = hash } },
  }, auth_headers())
  if not data then error("Spotify " .. operation .. " failed (" .. tostring(err) .. ")") end
  local first_err = ((data.errors or {})[1] or {}).message
  if first_err then error("Spotify " .. operation .. ": " .. first_err) end
  return data
end

local function cover_url(images)
  local items = (images or {}).items
  if items == nil or #items == 0 then return nil end
  local best_url, best_w = nil, -1
  for _, src in ipairs(items[1].sources or {}) do
    if src.url and (src.width or 0) > best_w then
      best_url, best_w = src.url, (src.width or 0)
    end
  end
  return best_url
end

function M.library_playlists()
  local headers = auth_headers()
  local out = {}
  local offset = 0
  while true do
    local data = gql("libraryV3", LIBRARY_HASH, {
      filters = { "Playlists" },
      order = "Recents",
      textFilter = "",
      features = { "LIKED_SONGS", "YOUR_EPISODES_V2", "PRERELEASES", "EVENTS" },
      limit = 50,
      offset = offset,
      flatten = true,
      expandedFolders = {},
      includeFoldersWhenFlattening = false,
    })
    local lib = ((data.data or {}).me or {}).libraryV3
    if lib == nil then error("Spotify library response was empty") end
    local items = lib.items or {}
    for _, el in ipairs(items) do
      local wrap = el.item
      if wrap ~= nil then
        local tname = wrap.__typename or ""
        if tname:lower():find("playlist", 1, true) then
          local d = wrap.data
          if d ~= nil and d.__typename == "Playlist" then
            local uri = wrap._uri or ""
            local name = d.name or ""
            if uri ~= "" and name ~= "" then
              local pid = uri:match("([^:]+)$")
              out[#out + 1] = {
                id = pid,
                name = name,
                owner = ((d.ownerV2 or {}).data or {}).name,
                image = cover_url(d.images),
              }
            end
          end
        end
      end
    end
    offset = offset + #items
    if #items == 0 or offset >= (lib.totalCount or #items) then break end
    _ = headers
  end
  table.insert(out, 1, { id = LIKED_ID, name = "Liked Songs", image = LIKED_COVER })
  return { items = out }
end

local function parse_track_page(data)
  local content = ((data.data or {}).playlistV2 or {}).content
  if content == nil then error("Spotify playlist response was empty") end
  local out = {}
  for _, el in ipairs(content.items or {}) do
    local d = (((el.itemV2 or {}).data) or {})
    local title = d.name or ""
    if title ~= "" then
      local uri = d.uri or d._uri or ""
      local names = {}
      for _, a in ipairs(((d.artists or {}).items) or {}) do
        local n = ((a.profile or {}).name)
        if n and n ~= "" then names[#names + 1] = n end
      end
      local album = d.albumOfTrack or {}
      local covers = ((album.coverArt or {}).sources) or {}
      local img = covers[#covers] and covers[#covers].url or nil
      out[#out + 1] = {
        id = uri:match("([^:]+)$") or "",
        title = title,
        artist = table.concat(names, ", "),
        album = album.name,
        durationMs = ((d.duration or {}).totalMilliseconds) or 0,
        image = img,
      }
    end
  end
  return out, (content.totalCount or #out)
end

local function parse_liked_page(data)
  local tracks = (((data.data or {}).me or {}).library or {}).tracks
  if tracks == nil then error("Spotify liked songs response was empty") end
  local out = {}
  for _, el in ipairs(tracks.items or {}) do
    local wrap = el.track or {}
    local d = wrap.data or {}
    local title = d.name or ""
    if title ~= "" then
      local uri = wrap._uri or d.uri or ""
      local album = d.albumOfTrack or {}
      local covers = ((album.coverArt or {}).sources) or {}
      local img = covers[#covers] and covers[#covers].url or nil
      local names = {}
      for _, a in ipairs(((d.artists or {}).items) or {}) do
        local n = ((a.profile or {}).name)
        if n and n ~= "" then names[#names + 1] = n end
      end
      out[#out + 1] = {
        id = uri:match("([^:]+)$") or "",
        title = title,
        artist = table.concat(names, ", "),
        album = album.name,
        durationMs = ((d.trackDuration or d.duration or {}).totalMilliseconds) or 0,
        image = img,
      }
    end
  end
  return out, (tracks.totalCount or #out)
end

function M.library_tracks(args)
  local pid = args.playlistId
  local out, offset = {}, 0
  while true do
    local data, total, raw
    if pid == LIKED_ID then
      data = gql("fetchLibraryTracks", LIKED_HASH, { offset = offset, limit = 100 })
      local page
      page, total = parse_liked_page(data)
      raw = #page
      for _, t in ipairs(page) do out[#out + 1] = t end
    else
      data = gql("fetchPlaylist", PLAYLIST_HASH, {
        uri = "spotify:playlist:" .. pid,
        offset = offset,
        limit = 100,
        enableWatchFeedEntrypoint = false,
      })
      local page
      page, total = parse_track_page(data)
      raw = #page
      for _, t in ipairs(page) do out[#out + 1] = t end
    end
    offset = offset + raw
    if raw == 0 or offset >= total then break end
  end
  return { items = out }
end

function M.library_cover(playlist_id)
  if playlist_id == LIKED_ID then return LIKED_COVER end
  local data = gql("fetchPlaylist", PLAYLIST_HASH, {
    uri = "spotify:playlist:" .. playlist_id,
    offset = 0,
    limit = 1,
    enableWatchFeedEntrypoint = false,
  })
  return cover_url((((data.data or {}).playlistV2 or {}).images))
end

-- ---------------------------------------------------------------------------
-- canvas (needs `bearer`; canvaz-cache queried directly)
-- ---------------------------------------------------------------------------

local function canvas_headers()
  local bearer = bitchord.get_setting("bearer")
  if bearer == nil or trim(bearer) == "" then
    error("Spotify sign-in missing: paste an access token in extension settings")
  end
  local h = {
    ["Authorization"] = "Bearer " .. trim(bearer),
    ["User-Agent"] = APP_UA,
  }
  local ct = bitchord.get_setting("client_token")
  if ct ~= nil and trim(ct) ~= "" then h["Client-Token"] = trim(ct) end
  return h
end

local function rest_search(what, query)
  local url = SEARCH_URL .. "?q=" .. url_encode(query)
    .. "&type=" .. what .. "&limit=10"
  local res = bitchord.http_get(url, canvas_headers())
  if res.status < 200 or res.status >= 300 then
    bitchord.log("spotify", "search http " .. res.status .. " for '" .. query .. "'")
    return nil
  end
  return bitchord.json_decode(res.body)
end

local function is_match(got_name, got_artists, want_name, want_artist)
  if normalize(got_name or "") ~= normalize(want_name or "") then return false end
  local wanted = split_artists(want_artist or "")
  if #wanted == 0 then return false end
  local credited = {}
  for _, a in ipairs(got_artists) do
    local n = normalize(a)
    if n ~= "" then credited[#credited + 1] = n end
  end
  if #credited == 0 then return false end
  for _, w in ipairs(wanted) do
    local found = false
    for _, c in ipairs(credited) do
      if c == w then found = true break end
    end
    if not found then return false end
  end
  return true
end

-- Hand-rolled protobuf: CanvasRequest{ bytes canvas = 1 } wrapping
-- Track{ string uri = 1 }. The response is only regex-scanned for the clip.
local function varint(n)
  local parts = {}
  repeat
    local b = n % 128
    n = math.floor(n / 128)
    if n > 0 then b = b + 128 end
    parts[#parts + 1] = string.char(b)
  until n == 0
  return table.concat(parts)
end

local function pb_string(field_no, s)
  return varint(field_no * 8 + 2) .. varint(#s) .. s
end

local function fetch_canvas_url(track_uri)
  local inner = pb_string(1, track_uri)
  local body = pb_string(1, inner)
  local h = canvas_headers()
  h["Accept"] = "application/protobuf"
  h["Accept-Language"] = "en"
  h["User-Agent"] = APP_UA
  h["Content-Type"] = "application/protobuf"
  local res = bitchord.http_post(CANVAS_URL, body, h)
  if res.status < 200 or res.status >= 300 then return nil end
  return res.body:match("(https://[^\"'%s%c]-%.cnvs%.mp4)")
end

function M.canvas_search(args)
  local root = rest_search("track",
    (args.title or "") .. " " .. (args.artist or "") ..
    ((args.album and args.album ~= "") and (" " .. args.album) or ""))
  local items = ((root or {}).tracks or {}).items or {}
  bitchord.log("spotify", "canvas search '" .. (args.title or "") .. " - " .. (args.artist or "") .. "': " .. #items .. " tracks")
  for _, item in ipairs(items) do
    local name = item.name or ""
    local artists = {}
    for _, a in ipairs(item.artists or {}) do
      if a.name then artists[#artists + 1] = a.name end
    end
    if is_match(name, artists, args.title or "", args.artist or "") then
      local uri = item.uri
      if uri then
        bitchord.log("spotify", "canvas match: " .. name .. " / " .. uri)
        local url = M.canvas_for_uri(uri)
        if url then
          return {
            url = url,
            title = name,
            artist = table.concat(artists, ", "),
            album = ((item.album or {}).name),
          }
        end
      end
    end
  end
  return nil
end

local function first_track_uri(album_id)
  local res = bitchord.http_get(
    ALBUM_TRACKS_URL .. "/" .. url_encode(album_id) .. "/tracks?limit=1",
    canvas_headers())
  if res.status < 200 or res.status >= 300 then return nil end
  local root = bitchord.json_decode(res.body)
  local first = ((root or {}).items or {})[1]
  return first and first.uri or nil
end

function M.canvas_search_album(args)
  local root = rest_search("album",
    (args.name or "") .. " " .. (args.credit or ""))
  local items = ((root or {}).albums or {}).items or {}
  bitchord.log("spotify", "canvas album search '" .. (args.name or "") .. "': " .. #items .. " albums")
  for _, rec in ipairs(items) do
    local name = rec.name or ""
    local artists = {}
    for _, a in ipairs(rec.artists or {}) do
      if a.name then artists[#artists + 1] = a.name end
    end
    if is_match(name, artists, args.name or "", args.credit or "") then
      local album_id = rec.id
      if album_id then
        local uri = first_track_uri(album_id)
        if uri then
          bitchord.log("spotify", "canvas album match: " .. name .. " / " .. uri)
          local url = M.canvas_for_uri(uri)
          if url then
            return { url = url, title = name, artist = table.concat(artists, ", ") }
          end
        end
      end
    end
  end
  return nil
end


-- ---------------------------------------------------------------------------
-- canvas via the web player's own `canvas` query (pathfinder v2).
-- The hash below is verified against the live bundle on every pack; a stale
-- hash reads as PersistedQueryNotFound and falls back to canvaz.
-- ---------------------------------------------------------------------------

local KNOWN_CANVAS_HASH = "575138ab27cd5c1b3e54da54d0a7cc8d85485402de26340c2145f0f6bb5e7a9f"

local function canvas_via_query(track_uri)
  local data, err = post_json(GQL_V2, {
    operationName = "canvas",
    variables = { trackUri = track_uri },
    extensions = { persistedQuery = { version = 1, sha256Hash = KNOWN_CANVAS_HASH } },
  }, auth_headers())
  if not data then return nil, err end
  if data.errors then
    return nil, ((data.errors[1] or {}).message) or "canvas query errors"
  end
  local canvas = ((data.data or {}).trackUnion or {}).canvas
  if type(canvas) ~= "table" then return nil, "no canvas" end
  local url = canvas.url
  if type(url) == "string" and url:match("^https://") and url:lower():match("%.mp4([?#]|$)") then
    return url, nil
  end
  return nil, "not a video canvas"
end

--- Same job as the canvaz path below, tried first.
function M.canvas_for_uri(track_uri)
  local url, qerr = canvas_via_query(track_uri)
  if url then
    bitchord.log("spotify", "canvas query hit: " .. track_uri)
    return url
  end
  local curl = fetch_canvas_url(track_uri)
  if curl then
    bitchord.log("spotify", "canvaz fallback hit: " .. track_uri)
    return curl
  end
  bitchord.log("spotify", "canvas miss: " .. track_uri .. " (" .. tostring(qerr) .. ")")
  return nil
end

return M
