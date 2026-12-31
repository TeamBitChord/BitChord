package com.music.bitchord.ui.tv.screens

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.session.MediaController
import com.music.bitchord.R
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.PlaybackSourceType
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.UiState
import com.music.bitchord.playback.PlayerState
import com.music.bitchord.playback.QueueSource
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.tv.components.TvActivityIndicator
import com.music.bitchord.ui.tv.components.TvButton
import com.music.bitchord.ui.tv.components.TvChromePinned
import com.music.bitchord.ui.tv.components.TvEmptyState
import com.music.bitchord.ui.tv.components.TvErrorState
import com.music.bitchord.ui.tv.components.TvListRow
import com.music.bitchord.ui.tv.components.TvLockup
import com.music.bitchord.ui.tv.components.TvSongRow
import com.music.bitchord.ui.tv.components.tvCover
import com.music.bitchord.ui.tv.dialogs.TvSongMenu
import com.music.bitchord.ui.tv.playFrom
import com.music.bitchord.ui.tv.theme.TvDimensions
import com.music.bitchord.ui.tv.theme.TvGlass
import kotlinx.coroutines.launch

/** One entry in Library's sidebar. [key] survives the library reloading under it. */
private sealed class LibraryCategory(val key: String, val title: @Composable () -> String) {
    data object RecentlyPlayed : LibraryCategory("recent", { stringResource(R.string.history) })
    data object Songs : LibraryCategory("songs", { stringResource(R.string.songs) })
    class Collection(val shelf: HomeShelf) : LibraryCategory(
        "shelf:${shelf.title}",
        {
            // The repository names these itself, in English.
            when (shelf.title) {
                YtMusicRepository.PLAYLISTS_SHELF -> stringResource(R.string.playlists)
                "Albums" -> stringResource(R.string.albums)
                "Artists" -> stringResource(R.string.artists)
                "Subscriptions" -> stringResource(R.string.subscriptions)
                else -> shelf.title
            }
        },
    )
}

/**
 * Library, as Apple Music lays it out on tvOS: categories down the left, the
 * focused one's contents on the right. The sidebar follows focus, so moving
 * down it previews each category; Downloaded and On This Device open pages.
 */
@Composable
fun TvLibraryScreen(
    viewModel: MainViewModel,
    mediaController: MediaController?,
    playerState: PlayerState,
    onNavigateToDetail: (browseId: String, title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType) -> Unit,
    onNavigateToNowPlaying: () -> Unit,
    onOpenAccount: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TvChromePinned()
    val signedIn by viewModel.signedIn.collectAsState()
    val libraryState by viewModel.library.collectAsState()
    val library = (libraryState as? UiState.Success)?.data
    val scope = rememberCoroutineScope()
    var menuSong by remember { mutableStateOf<Song?>(null) }

    val categories = remember(library, signedIn) {
        buildList {
            add(LibraryCategory.RecentlyPlayed)
            if (signedIn && library != null) {
                if (library.librarySongs.isNotEmpty()) add(LibraryCategory.Songs)
                library.shelves.filter { it.items.isNotEmpty() }.forEach { add(LibraryCategory.Collection(it)) }
            }
        }
    }
    var selectedKey by rememberSaveable { mutableStateOf(LibraryCategory.RecentlyPlayed.key) }
    val selected = categories.firstOrNull { it.key == selectedKey } ?: categories.first()

    val source = QueueSource(
        selected.title(),
        if (selected == LibraryCategory.RecentlyPlayed) PlaybackSourceType.HISTORY else PlaybackSourceType.BROWSE,
    )
    val play: (List<Song>, Int) -> Unit = { songs, index ->
        scope.launch { mediaController?.playFrom(songs, index, source) }
        onNavigateToNowPlaying()
    }

    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(top = TvDimensions.ContentTop),
    ) {
        val current = remember { FocusRequester() }
        LazyColumn(
            modifier = Modifier
                .width(240.dp)
                .fillMaxHeight()
                // Out of the pane to the category it shows: any other would replace the pane. Back asks for the row it left.
                .focusProperties {
                    onEnter = { if (requestedFocusDirection != FocusDirection.Enter) runCatching { current.requestFocus() } }
                }
                .focusGroup(),
            contentPadding = PaddingValues(start = TvDimensions.SafeMarginHorizontal - 10.dp, end = 6.dp, bottom = 32.dp, top = 5.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            items(categories, key = { it.key }) { category ->
                TvListRow(
                    title = category.title(),
                    modifier = if (category.key == selected.key) Modifier.focusRequester(current) else Modifier,
                    resting = if (category.key == selected.key) Color.White.copy(alpha = 0.12f) else Color.Transparent,
                    onFocused = { selectedKey = category.key },
                    onClick = { selectedKey = category.key },
                )
            }
            // A page of its own: the library has only the first of them, and the page loads them all.
            if (signedIn && !library?.likedSongs.isNullOrEmpty()) item(key = "liked") {
                val title = stringResource(R.string.auto_liked)
                TvListRow(
                    title = title,
                    resting = Color.Transparent,
                    trailingIcon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    onClick = { onNavigateToDetail(YtMusicRepository.LIKED_MUSIC, title, "", null, BrowseType.PLAYLIST) },
                )
            }
            item(key = "downloads") {
                val title = stringResource(R.string.downloaded)
                TvListRow(
                    title = title,
                    resting = Color.Transparent,
                    trailingIcon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    onClick = { onNavigateToDetail("local:downloads", title, "", null, BrowseType.PLAYLIST) },
                )
            }
            item(key = "device") {
                val title = stringResource(R.string.on_device)
                TvListRow(
                    title = title,
                    resting = Color.Transparent,
                    trailingIcon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    onClick = { onNavigateToDetail("local:all", title, "", null, BrowseType.PLAYLIST) },
                )
            }
            if (!signedIn) {
                item(key = "signin") {
                    TvListRow(
                        title = stringResource(R.string.sign_in),
                        resting = Color.Transparent,
                        onClick = onOpenAccount,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            when (selected) {
                LibraryCategory.RecentlyPlayed -> TvRecentlyPlayed(
                    viewModel = viewModel,
                    signedIn = signedIn,
                    onSignIn = onOpenAccount,
                    playingId = playerState.song?.videoId,
                    isPlaying = playerState.isPlaying,
                    onPlay = play,
                    onSongMenu = { menuSong = it },
                )
                LibraryCategory.Songs -> TvLibrarySongs(
                    songs = library?.librarySongs.orEmpty(),
                    playingId = playerState.song?.videoId,
                    isPlaying = playerState.isPlaying,
                    onPlay = play,
                    onSongMenu = { menuSong = it },
                )
                is LibraryCategory.Collection -> TvLibraryGrid(
                    shelf = selected.shelf,
                    onPlaySong = { play(listOf(it), 0) },
                    onSongMenu = { menuSong = it },
                    onNavigateToDetail = onNavigateToDetail,
                )
            }

            if (signedIn && selected == LibraryCategory.RecentlyPlayed) {
                when (val state = libraryState) {
                    is UiState.Error -> TvLibraryBanner(message = state.message, onRetry = { viewModel.loadLibrary() })
                    else -> Unit
                }
            }
        }
    }

    menuSong?.let { song ->
        TvSongMenu(
            song = song,
            viewModel = viewModel,
            mediaController = mediaController,
            onNavigateToDetail = onNavigateToDetail,
            onDismiss = { menuSong = null },
        )
    }
}

@Composable
private fun TvRecentlyPlayed(
    viewModel: MainViewModel,
    signedIn: Boolean,
    onSignIn: () -> Unit,
    playingId: String?,
    isPlaying: Boolean,
    onPlay: (List<Song>, Int) -> Unit,
    onSongMenu: (Song) -> Unit,
) {
    val profile by viewModel.activeProfileId.collectAsState()
    LaunchedEffect(profile) { viewModel.loadHistory() }
    val history by viewModel.history.collectAsState()
    when (val state = history) {
        UiState.Loading -> TvPaneLoading()
        is UiState.Error -> if (signedIn) {
            TvErrorState(message = state.message, onRetry = { viewModel.loadHistory() })
        } else {
            TvEmptyState(
                title = stringResource(R.string.history),
                message = stringResource(R.string.history_sign_in_required),
                action = { TvButton(text = stringResource(R.string.sign_in), onClick = onSignIn) },
            )
        }
        is UiState.Success -> TvLibrarySongs(state.data, playingId, isPlaying, onPlay, onSongMenu)
    }
}

@Composable
private fun TvLibrarySongs(
    songs: List<Song>,
    playingId: String?,
    isPlaying: Boolean,
    onPlay: (List<Song>, Int) -> Unit,
    onSongMenu: (Song) -> Unit,
) {
    if (songs.isEmpty()) {
        TvEmptyState(title = stringResource(R.string.tv_no_songs), message = stringResource(R.string.tv_nothing_to_play))
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = TvDimensions.SafeMarginHorizontal, top = 5.dp, bottom = 38.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(songs, key = { index, song -> "${song.videoId}#$index" }) { index, song ->
            TvSongRow(
                song = song,
                isCurrent = song.videoId == playingId,
                isPlaying = isPlaying,
                showArtwork = true,
                onClick = { onPlay(songs, index) },
                onLongClick = { onSongMenu(song) },
            )
        }
    }
}

@Composable
private fun TvLibraryGrid(
    shelf: HomeShelf,
    onPlaySong: (Song) -> Unit,
    onSongMenu: (Song) -> Unit,
    onNavigateToDetail: (browseId: String, title: String, subtitle: String, thumbnailUrl: String?, type: BrowseType) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(120.dp),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 22.dp, end = TvDimensions.SafeMarginHorizontal, top = 11.dp, bottom = 38.dp),
        horizontalArrangement = Arrangement.spacedBy(TvDimensions.CardSpacing),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        items(shelf.items.distinctBy { it.browseId ?: it.videoId ?: it.title }, key = { it.browseId ?: it.videoId ?: it.title }) { item ->
            val artist = item.browseId?.startsWith("UC") == true
            TvLockup(
                title = item.title,
                subtitle = if (artist) null else item.subtitle,
                artworkUrl = tvCover(item),
                circle = artist,
                width = 120.dp,
                onClick = { openShelfItem(item, onPlaySong, onNavigateToDetail) },
                onLongClick = item.toSong()?.let { song -> { onSongMenu(song) } },
            )
        }
    }
}

@Composable
private fun TvPaneLoading() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        TvActivityIndicator()
    }
}

/** The library failed to load; Recently Played still works, so this sits at the bottom instead of replacing it. */
@Composable
private fun TvLibraryBanner(message: String, onRetry: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().padding(bottom = 22.dp), contentAlignment = Alignment.BottomCenter) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
            androidx.compose.material3.Text(
                text = message,
                style = com.music.bitchord.ui.tv.theme.TvType.Caption,
                color = TvGlass.TextSecondary,
                maxLines = 1,
            )
            TvButton(text = stringResource(R.string.try_again), onClick = onRetry)
        }
    }
}
