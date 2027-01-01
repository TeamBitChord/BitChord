package com.music.bitchord.data.spotify

import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.SPOTIFY_LIKED_BROWSE_ID
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.SpotifyIds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SpotifyParsersTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun spotifyIdsClassifyEntitiesCleanly() {
        assertEquals("spotify:track:abc123", SpotifyIds.track("abc123"))
        assertEquals("spotify:track:abc123", SpotifyIds.track("spotify:track:abc123"))
        assertEquals("abc123", SpotifyIds.raw("spotify:track:abc123"))

        assertEquals("spotify:album:alb1", SpotifyIds.album("alb1"))
        assertEquals("spotify:artist:art1", SpotifyIds.artist("art1"))
        assertEquals("spotify:playlist:pl1", SpotifyIds.playlist("pl1"))
        assertEquals(SPOTIFY_LIKED_BROWSE_ID, SpotifyIds.playlist("liked"))
        assertEquals(SPOTIFY_LIKED_BROWSE_ID, SpotifyIds.playlist("VLLM"))

        assertTrue(SpotifyIds.isTrack("spotify:track:abc123"))
        assertTrue(SpotifyIds.isAlbum("spotify:album:alb1"))
        assertTrue(SpotifyIds.isArtist("spotify:artist:art1"))
        assertTrue(SpotifyIds.isPlaylist("spotify:playlist:pl1"))
        assertTrue(SpotifyIds.isLiked(SPOTIFY_LIKED_BROWSE_ID))
        assertFalse(SpotifyIds.isTrack("dQw4w9WgXcQ"))
    }

    @Test
    fun parsesRestAccount() {
        val root = json.parseToJsonElement(
            """
            {
              "id": "bitchord_user",
              "display_name": "Mohammad",
              "email": "user@example.com",
              "images": [
                {"url": "https://i.scdn.co/small.jpg", "width": 64},
                {"url": "https://i.scdn.co/large.jpg", "width": 300}
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val account = SpotifyParsers.parseRestAccount(root)
        assertEquals("Mohammad", account.name)
        assertEquals("user@example.com", account.email)
        assertEquals("https://i.scdn.co/large.jpg", account.thumbnailUrl)
        assertEquals("bitchord_user", SpotifyParsers.parseUserId(root))
    }

    @Test
    fun parsesPathfinderHomeWithChipsAndShelves() {
        val root = json.parseToJsonElement(
            """
            {
              "data": {
                "home": {
                  "homeChips": {
                    "items": [
                      {"id": "music", "label": {"transformedLabel": "Music"}},
                      {"id": "podcasts", "label": {"transformedLabel": "Podcasts"}}
                    ]
                  },
                  "sectionContainer": {
                    "sections": {
                      "items": [
                        {
                          "data": {"title": {"transformedLabel": "Made For You"}},
                          "sectionItems": {
                            "items": [
                              {
                                "uri": "spotify:playlist:37i9dQZF1E35abc",
                                "content": {
                                  "data": {
                                    "__typename": "Playlist",
                                    "uri": "spotify:playlist:37i9dQZF1E35abc",
                                    "name": "Daily Mix 1",
                                    "description": "<b>Radiohead</b> and more",
                                    "ownerV2": {"data": {"name": "Spotify"}},
                                    "images": {"items": [{"sources": [{"url": "https://i.scdn.co/mix1.jpg", "width": 640}]}]}
                                  }
                                }
                              }
                            ]
                          }
                        },
                        {
                          "data": {"title": {"transformedLabel": "Quick picks"}},
                          "sectionItems": {
                            "items": [
                              {
                                "uri": "spotify:track:trk1",
                                "content": {
                                  "data": {
                                    "__typename": "Track",
                                    "uri": "spotify:track:trk1",
                                    "name": "Paranoid Android",
                                    "duration": {"totalMilliseconds": 383000},
                                    "artists": {"items": [{"uri": "spotify:artist:art1", "profile": {"name": "Radiohead"}}]},
                                    "albumOfTrack": {
                                      "uri": "spotify:album:alb1",
                                      "name": "OK Computer",
                                      "coverArt": {"sources": [{"url": "https://i.scdn.co/okc.jpg", "width": 640}]}
                                    }
                                  }
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val feed = SpotifyParsers.parsePathfinderHome(root)
        assertEquals(listOf("Music", "Podcasts"), feed.chips.map { it.title })
        assertEquals(2, feed.shelves.size)
        assertEquals("Made For You", feed.shelves[0].title)
        assertEquals("Radiohead and more", feed.shelves[0].items.first().subtitle)
        assertEquals("spotify:playlist:37i9dQZF1E35abc", feed.shelves[0].items.first().browseId)
        assertEquals(ShelfLayout.CARDS, feed.shelves[0].layout)

        assertEquals("Quick picks", feed.shelves[1].title)
        assertEquals(ShelfLayout.LIST, feed.shelves[1].layout)
        assertEquals("spotify:track:trk1", feed.shelves[1].items.first().videoId)
    }

    @Test
    fun parsesRestSearchWithTopTrackAndBrowseItems() {
        val root = json.parseToJsonElement(
            """
            {
              "tracks": {
                "total": 2,
                "items": [
                  {
                    "id": "t1",
                    "name": "Creep",
                    "duration_ms": 238000,
                    "explicit": true,
                    "artists": [{"id": "a1", "name": "Radiohead"}],
                    "album": {
                      "id": "al1",
                      "name": "Pablo Honey",
                      "images": [{"url": "https://i.scdn.co/ph.jpg", "width": 640}]
                    }
                  }
                ]
              },
              "artists": {
                "total": 1,
                "items": [
                  {"id": "a1", "name": "Radiohead", "images": [{"url": "https://i.scdn.co/rh.jpg", "width": 640}]}
                ]
              },
              "albums": {
                "total": 1,
                "items": [
                  {
                    "id": "al1",
                    "name": "Pablo Honey",
                    "release_date": "1993-02-22",
                    "artists": [{"name": "Radiohead"}],
                    "images": [{"url": "https://i.scdn.co/ph.jpg", "width": 640}]
                  }
                ]
              }
            }
            """.trimIndent(),
        ).jsonObject

        val (rows, total) = SpotifyParsers.parseRestSearch(root, promoteTopTrack = true)
        assertEquals(2, total)
        assertEquals(3, rows.size)
        val top = rows[0] as SearchResult.TopTrack
        assertEquals("spotify:track:t1", top.song.videoId)
        assertEquals("3:58", top.song.durationText)
        assertEquals(true, top.song.isExplicit)
        assertEquals("spotify:artist:a1", top.song.artistId)
        assertEquals("spotify:album:al1", top.song.albumId)

        val artist = rows[1] as SearchResult.Browse
        assertEquals(BrowseType.ARTIST, artist.item.type)
        assertEquals("spotify:artist:a1", artist.item.browseId)

        val album = rows[2] as SearchResult.Browse
        assertEquals(BrowseType.ALBUM, album.item.type)
        assertEquals("Radiohead • 1993", album.item.subtitle)
    }

    @Test
    fun parsesPathfinderArtistOverview() {
        val root = json.parseToJsonElement(
            """
            {
              "data": {
                "artistUnion": {
                  "saved": true,
                  "profile": {
                    "name": "Radiohead",
                    "biography": {"text": "<p>English rock band</p>"}
                  },
                  "stats": {
                    "followers": 9500000,
                    "monthlyListeners": 28400000
                  },
                  "visuals": {
                    "avatarImage": {"sources": [{"url": "https://i.scdn.co/avatar.jpg", "width": 640}]}
                  },
                  "discography": {
                    "topTracks": {
                      "items": [
                        {
                          "track": {
                            "uri": "spotify:track:t1",
                            "name": "Karma Police",
                            "duration": {"totalMilliseconds": 264000},
                            "artists": {"items": [{"uri": "spotify:artist:a1", "profile": {"name": "Radiohead"}}]},
                            "albumOfTrack": {"uri": "spotify:album:al1", "name": "OK Computer", "coverArt": {"sources": [{"url": "https://i.scdn.co/okc.jpg", "width": 640}]}}
                          }
                        }
                      ]
                    },
                    "albums": {
                      "items": [
                        {
                          "releases": {
                            "items": [
                              {
                                "uri": "spotify:album:al1",
                                "name": "OK Computer",
                                "type": "ALBUM",
                                "date": {"year": 1997},
                                "coverArt": {"sources": [{"url": "https://i.scdn.co/okc.jpg", "width": 640}]}
                              }
                            ]
                          }
                        }
                      ]
                    }
                  },
                  "relatedContent": {
                    "relatedArtists": {
                      "items": [
                        {
                          "uri": "spotify:artist:a2",
                          "profile": {"name": "Thom Yorke"},
                          "visuals": {"avatarImage": {"sources": [{"url": "https://i.scdn.co/ty.jpg", "width": 640}]}}
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val page = SpotifyParsers.parsePathfinderArtist(root, "spotify:artist:a1")
        assertNotNull(page)
        assertEquals("Radiohead", page.name)
        assertEquals("English rock band", page.description)
        assertEquals("28.4M monthly listeners", page.monthlyListenerCount)
        assertEquals("9.5M followers", page.subscriberCountText)
        assertEquals(true, page.subscription?.subscribed)
        assertEquals(1, page.songs.size)
        assertEquals("spotify:track:t1", page.songs[0].videoId)
        assertEquals(2, page.sections.size)
        assertEquals("Albums", page.sections[0].title)
        assertEquals("Fans also like", page.sections[1].title)
    }

    @Test
    fun parsesRestRecentlyPlayedAndCategories() {
        val recentRoot = json.parseToJsonElement(
            """
            {
              "items": [
                {"track": {"id": "t1", "name": "Song A", "duration_ms": 180000, "artists": [{"id": "a1", "name": "Artist A"}]}},
                {"track": {"id": "t1", "name": "Song A", "duration_ms": 180000, "artists": [{"id": "a1", "name": "Artist A"}]}},
                {"track": {"id": "t2", "name": "Song B", "duration_ms": 200000, "artists": [{"id": "a2", "name": "Artist B"}]}}
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val recents = SpotifyParsers.parseRestRecentlyPlayed(recentRoot)
        assertEquals(listOf("spotify:track:t1", "spotify:track:t2"), recents.map { it.videoId })

        val catRoot = json.parseToJsonElement(
            """
            {
              "categories": {
                "items": [
                  {"id": "pop", "name": "Pop", "icons": [{"url": "https://t.scdn.co/pop.jpg", "width": 274}]}
                ]
              }
            }
            """.trimIndent(),
        ).jsonObject

        val sections = SpotifyParsers.parseRestCategories(catRoot)
        assertEquals(1, sections.size)
        assertEquals("spotify:category:pop", sections[0].items[0].browseId)
    }

    @Test
    fun parsesPathfinderBrowseAllAndRecents() {
        val browseAllRoot = json.parseToJsonElement(
            """
            {
              "data": {
                "browseStart": {
                  "sections": {
                    "items": [
                      {
                        "sectionItems": {
                          "items": [
                            {
                              "uri": "spotify:page:0JQ5DAqbMKFEC4WFtoNRpw",
                              "content": {
                                "data": {
                                  "data": {
                                    "cardRepresentation": {
                                      "title": { "transformedLabel": "Pop" },
                                      "backgroundColor": { "hex": "#477D95" }
                                    }
                                  }
                                }
                              }
                            }
                          ]
                        }
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val browseSections = SpotifyParsers.parsePathfinderBrowseAll(browseAllRoot)
        assertEquals(1, browseSections.size)
        assertEquals("Pop", browseSections[0].items[0].title)
        assertEquals("spotify:page:0JQ5DAqbMKFEC4WFtoNRpw", browseSections[0].items[0].browseId)
        assertEquals(0xFF477D95L, browseSections[0].items[0].stripeColor)

        val recentsRoot = json.parseToJsonElement(
            """
            {
              "data": {
                "lists": [
                  {
                    "items": {
                      "items": [
                        {
                          "entity": {
                            "data": {
                              "uri": "spotify:track:r1",
                              "identityTrait": {
                                "name": "GASS",
                                "contributors": { "items": [{"name": "Nemzzz", "uri": "spotify:artist:n1"}] }
                              },
                              "consumptionExperienceTrait": { "duration": { "seconds": 145 } }
                            }
                          }
                        }
                      ]
                    }
                  }
                ]
              }
            }
            """.trimIndent(),
        ).jsonObject

        val recents = SpotifyParsers.parsePathfinderRecents(recentsRoot)
        assertEquals(1, recents.size)
        assertEquals("spotify:track:r1", recents[0].videoId)
        assertEquals("GASS", recents[0].title)
        assertEquals("Nemzzz", recents[0].artist)
        assertEquals("2:25", recents[0].durationText)
    }

    @Test
    fun parsesYouTubeWebSearchForSpotifyAudioBridge() {
        val root = json.parseToJsonElement(
            """
            {
              "contents": {
                "twoColumnSearchResultsRenderer": {
                  "primaryContents": {
                    "sectionListRenderer": {
                      "contents": [
                        {
                          "itemSectionRenderer": {
                            "contents": [
                              {
                                "videoRenderer": {
                                  "videoId": "fHI8X4OXluQ",
                                  "title": { "runs": [{ "text": "The Weeknd - Blinding Lights (Official Audio)" }] },
                                  "ownerText": { "runs": [{ "text": "The Weeknd - Topic" }] },
                                  "lengthText": { "simpleText": "3:22" },
                                  "thumbnail": { "thumbnails": [{ "url": "https://i.ytimg.com/vi/fHI8X4OXluQ/hqdefault.jpg" }] }
                                }
                              },
                              {
                                "videoRenderer": {
                                  "videoId": "fHI8X4OXluQ",
                                  "title": { "runs": [{ "text": "Duplicate" }] }
                                }
                              }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val candidates = SpotifyAudioBridge.parseYouTubeWebSearch(root)
        assertEquals(1, candidates.size)
        assertEquals("fHI8X4OXluQ", candidates[0].videoId)
        assertEquals("The Weeknd - Blinding Lights (Official Audio)", candidates[0].title)
        assertEquals("The Weeknd", candidates[0].artist)
        assertEquals("3:22", candidates[0].durationText)
    }

    @Test
    fun parsesPathfinderLibraryAlbumsAndArtists() {
        val albumsRoot = json.parseToJsonElement(
            """
            {
              "data": {
                "me": {
                  "libraryV3": {
                    "items": [
                      {
                        "item": {
                          "__typename": "AlbumResponseWrapper",
                          "_uri": "spotify:album:al99",
                          "data": {
                            "uri": "spotify:album:al99",
                            "name": "After Hours",
                            "artists": { "items": [{ "profile": { "name": "The Weeknd" } }] },
                            "coverArt": { "sources": [{ "url": "https://i.scdn.co/ah.jpg", "width": 640 }] }
                          }
                        }
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val albums = SpotifyParsers.parsePathfinderLibraryAlbums(albumsRoot)
        assertEquals(1, albums.size)
        assertEquals("spotify:album:al99", albums[0].browseId)
        assertEquals("After Hours", albums[0].title)
        assertEquals("The Weeknd", albums[0].subtitle)

        val artistsRoot = json.parseToJsonElement(
            """
            {
              "data": {
                "me": {
                  "libraryV3": {
                    "items": [
                      {
                        "item": {
                          "__typename": "ArtistResponseWrapper",
                          "_uri": "spotify:artist:ar99",
                          "data": {
                            "uri": "spotify:artist:ar99",
                            "profile": { "name": "The Weeknd" },
                            "visuals": { "avatarImage": { "sources": [{ "url": "https://i.scdn.co/tw.jpg", "width": 640 }] } }
                          }
                        }
                      }
                    ]
                  }
                }
              }
            }
            """.trimIndent(),
        ).jsonObject

        val artists = SpotifyParsers.parsePathfinderLibraryArtists(artistsRoot)
        assertEquals(1, artists.size)
        assertEquals("spotify:artist:ar99", artists[0].browseId)
        assertEquals("The Weeknd", artists[0].title)
    }
}
