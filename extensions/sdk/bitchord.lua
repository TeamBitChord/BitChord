-- BitChord provider SDK notes (Lua 5.2, runs on LuaJ).
--
-- A provider package is a directory with manifest.json plus one or more
-- .lua files. Every .lua file runs in the same sandbox, sorted with the
-- entry module last, so helpers can share through globals:
--
--     -- util.lua
--     Norm = {}
--     function Norm.text(s) ... end
--
-- There is no `require`: the `package`, `io`, `os`, `luajava` and `debug`
-- libraries are removed. The only world access is the `bitchord` table:
--
--   bitchord.http_get(url, headers) -> {status=number, body=string}
--   bitchord.http_post(url, body, headers) -> {status=number, body=string}
--     headers is a table like {["User-Agent"] = "..."}; POSTs default to
--     application/json unless headers["Content-Type"] says otherwise.
--   bitchord.json_decode(str) -> table or nil
--   bitchord.json_encode(table) -> string or nil
--   bitchord.log(tag, message)
--   bitchord.get_setting(key) -> string or nil      (per-provider storage)
--   bitchord.set_setting(key, value or nil)
--   bitchord.search_songs(query) -> [{videoId,title,artist,album,durationSec,imageUrl}]
--
-- The entry module returns the provider table. Every function receives one
-- argument table and returns one table (or nil on failure):
--
--   extract_playlist_id(input: string) -> id: string | nil
--   fetch_tracks({playlistId}) -> {title, tracks=[{title,artist,album,durationMs,image}]} | nil
--   match_track({title,artist,album,durationMs}) -> candidate table | nil
--     (return one of the tables bitchord.search_songs gave you)
--   library_playlists() -> {items=[{id,name,owner,image}]}
--   library_tracks({playlistId}) -> {items=[{id,title,artist,album,durationMs,image}]}
--   library_cover(playlistId: string) -> url: string | nil
--   canvas_search({title,artist,album}) -> {url,title,artist,album} | nil
--   canvas_search_album({name,credit}) -> {url,...} | nil
--   canvas_for_uri(track_uri: string) -> url: string | nil
--
-- Conventions across providers (tidal.lua, apple.lua, ... all follow these):
--   * track tables use keys: title, artist, album, durationMs, image.
--   * playlist tables use keys: id, name, owner, image.
--   * throw with error("...") for auth problems; the host surfaces it.
--   * never store secrets in globals — read tokens via get_setting.
--   * canvas: return a clip only when it matches the query; the host
--     re-checks title/artist and treats any error as "no canvas".
--     canvas_for_uri takes the provider's own track URI and skips search.

local M = {}

--- Trim ASCII whitespace.
function M.trim(s)
  return (s:gsub("^%s+", ""):gsub("%s+$", ""))
end

--- Split a string on a plain separator.
function M.split(s, sep)
  local out = {}
  local start = 1
  while true do
    local pos = s:find(sep, start, true)
    if not pos then
      out[#out + 1] = s:sub(start)
      break
    end
    out[#out + 1] = s:sub(start, pos - 1)
    start = pos + #sep
  end
  return out
end

--- Percent-encode for query strings (RFC 3986 unreserved set left alone).
function M.url_encode(s)
  return (s:gsub("[^A-Za-z0-9%-%._~]", function(c)
    return string.format("%%%02X", c:byte())
  end))
end

return M
