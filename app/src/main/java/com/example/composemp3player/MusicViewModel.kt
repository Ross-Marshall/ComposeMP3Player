package com.example.composemp3player

import android.app.Application
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class MusicViewModel(application: Application) : AndroidViewModel(application) {

    // 1. ALL STATE VARIABLES
    var songs by mutableStateOf(listOf<AudioFile>())
    var isPlaying by mutableStateOf(false)
    var currentSong by mutableStateOf<AudioFile?>(null)
    var searchQuery by mutableStateOf("")
    var playlistSearchQuery by mutableStateOf("")

    var selectedTab by mutableIntStateOf(0) // 0=Songs, 1=Albums, 2=Playlists, 3=Queue
    var selectedAlbum by mutableStateOf<Album?>(null)
    var selectedPlaylist by mutableStateOf<Playlist?>(null)
    var playlistTracks by mutableStateOf<List<AudioFile>>(emptyList())

    var isShuffleOn by mutableStateOf(false)
    var repeatMode by mutableIntStateOf(Player.REPEAT_MODE_ALL)
    var currentPosition by mutableLongStateOf(0L)
    var totalDuration by mutableLongStateOf(0L)

    var queue by mutableStateOf(listOf<AudioFile>())
    var isQueueActive by mutableStateOf(false)

    var playlists by mutableStateOf<List<Playlist>>(emptyList())

    var genres by mutableStateOf(listOf<Genre>())
    var selectedGenre by mutableStateOf<Genre?>(null)

    private val prefs = application.getSharedPreferences("playlist_art", Context.MODE_PRIVATE)

    // 2. MEDIA CONTROLLER CONNECTION TO PlaybackService
    private val sessionToken = SessionToken(
        application,
        ComponentName(application, PlaybackService::class.java)
    )
    private val controllerFuture = MediaController.Builder(application, sessionToken).buildAsync()
    private var controller: MediaController? = null
    private var pendingAction: ((MediaController) -> Unit)? = null

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            isShuffleOn = shuffleModeEnabled
        }

        override fun onRepeatModeChanged(newRepeatMode: Int) {
            repeatMode = newRepeatMode
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val activeController = controller ?: return
            val currentMediaItem = activeController.currentMediaItem
            if (currentMediaItem != null) {
                val uriString = currentMediaItem.localConfiguration?.uri.toString()
                val sourceList = if (isQueueActive) queue else songs
                val matchedSong = sourceList.find { it.uri.toString() == uriString }
                    ?: songs.find { it.uri.toString() == uriString }
                currentSong = matchedSong
                matchedSong?.let { updateMetadata(activeController, it) }
            }
        }
    }

    // 3. DERIVED STATES
    val filteredSongs by derivedStateOf {
        if (searchQuery.isEmpty()) {
            songs
        } else {
            songs.filter {
                it.title.contains(searchQuery, ignoreCase = true) ||
                        (it.artist?.contains(searchQuery, ignoreCase = true) == true)
            }
        }
    }

    val filteredAlbums by derivedStateOf {
        val allAlbums = songs.groupBy { it.albumId }.map { (id, trackList) ->
            val representative = trackList.first()
            Album(
                id = id,
                title = representative.album ?: "Unknown Album",
                artist = representative.artist ?: "Unknown Artist",
                tracks = trackList.sortedBy { it.trackNumber }
            )
        }
        if (searchQuery.isEmpty()) {
            allAlbums.sortedBy { it.title }
        } else {
            allAlbums.filter {
                it.title.contains(searchQuery, ignoreCase = true) ||
                        it.artist.contains(searchQuery, ignoreCase = true)
            }.sortedBy { it.title }
        }
    }

    val filteredPlaylists: List<Playlist>
        get() = if (playlistSearchQuery.isEmpty()) {
            playlists
        } else {
            playlists.filter { playlist ->
                val nameMatch = playlist.name.contains(playlistSearchQuery, ignoreCase = true)
                val songMatch = playlist.songTitles.any { it.contains(playlistSearchQuery, ignoreCase = true) }
                nameMatch || songMatch
            }
        }

    init {
        controllerFuture.addListener({
            if (controllerFuture.isCancelled) return@addListener
            try {
                val connectedController = controllerFuture.get()
                controller = connectedController
                connectedController.addListener(playerListener)

                // Sync UI state from the service's current player
                isPlaying = connectedController.isPlaying
                isShuffleOn = connectedController.shuffleModeEnabled
                repeatMode = connectedController.repeatMode
                currentPosition = connectedController.currentPosition.coerceAtLeast(0L)
                totalDuration = connectedController.duration.coerceAtLeast(0L)

                connectedController.currentMediaItem?.localConfiguration?.uri?.toString()?.let { uriString ->
                    val sourceList = if (isQueueActive) queue else songs
                    currentSong = sourceList.find { it.uri.toString() == uriString }
                        ?: songs.find { it.uri.toString() == uriString }
                }

                // Run any action requested before connection completed
                pendingAction?.invoke(connectedController)
                pendingAction = null
            } catch (e: Exception) {
                println("DEBUG: Failed to connect MediaController: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(application))

        viewModelScope.launch {
            while (true) {
                val activeController = controller
                if (activeController != null) {
                    currentPosition = activeController.currentPosition.coerceAtLeast(0L)
                    val dur = activeController.duration
                    totalDuration = if (dur > 0L) dur else 0L
                }
                delay(1000)
            }
        }
    }

    private fun withController(block: (MediaController) -> Unit) {
        val activeController = controller
        if (activeController != null) {
            block(activeController)
        } else {
            pendingAction = block
        }
    }

    // --- METADATA UPDATE (For Notification / Lock Screen / Bluetooth / Tesla) ---
    private fun updateMetadata(activeController: MediaController, song: AudioFile) {
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setAlbumTitle(song.album)
            .setArtworkUri(song.uri)
            .build()
        activeController.playlistMetadata = metadata
    }

    // --- MEDIA CONTROL FUNCTIONS ---
    fun togglePlay() {
        withController { mc ->
            if (mc.isPlaying) mc.pause() else mc.play()
        }
    }

    fun next() {
        withController { it.seekToNext() }
    }

    fun previous() {
        withController { it.seekToPrevious() }
    }

    fun seekTo(position: Long) {
        withController { it.seekTo(position) }
    }

    fun toggleShuffle() {
        val nextShuffle = !isShuffleOn
        isShuffleOn = nextShuffle
        withController { it.shuffleModeEnabled = nextShuffle }
    }

    fun cycleRepeatMode() {
        val nextMode = when (repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        repeatMode = nextMode
        withController { it.repeatMode = nextMode }
    }

    // --- QUEUE MANAGEMENT ---
    fun addToQueue(song: AudioFile) {
        val updated = queue + song
        queue = updated
        if (!isQueueActive && currentSong == null) {
            playQueueAt(0)
        } else if (isQueueActive) {
            withController { it.addMediaItem(MediaItem.fromUri(song.uri)) }
        }
    }

    fun playNextInQueue(song: AudioFile) {
        if (!isQueueActive) {
            queue = listOfNotNull(currentSong, song)
            playQueueAt(if (currentSong != null) 1 else 0)
            return
        }
        withController { mc ->
            val insertIndex = (mc.currentMediaItemIndex + 1).coerceIn(0, queue.size)
            queue = queue.toMutableList().apply { add(insertIndex, song) }
            mc.addMediaItem(insertIndex, MediaItem.fromUri(song.uri))
        }
    }

    fun playQueueAt(index: Int) {
        if (index !in queue.indices) return
        isQueueActive = true
        val targetSong = queue[index]
        currentSong = targetSong
        val items = queue.map { MediaItem.fromUri(it.uri) }
        withController { mc ->
            mc.setMediaItems(items, index, 0L)
            mc.prepare()
            mc.play()
            updateMetadata(mc, targetSong)
        }
    }

    fun removeFromQueue(index: Int) {
        if (index !in queue.indices) return
        val updated = queue.toMutableList().apply { removeAt(index) }
        queue = updated
        withController { mc ->
            if (isQueueActive && index < mc.mediaItemCount) {
                mc.removeMediaItem(index)
            }
        }
        if (updated.isEmpty()) {
            isQueueActive = false
        }
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in queue.indices || toIndex !in queue.indices || fromIndex == toIndex) return
        val updated = queue.toMutableList().apply {
            val item = removeAt(fromIndex)
            add(toIndex, item)
        }
        queue = updated
        withController { mc ->
            if (isQueueActive && fromIndex < mc.mediaItemCount && toIndex < mc.mediaItemCount) {
                mc.moveMediaItem(fromIndex, toIndex)
            }
        }
    }

    fun clearQueue() {
        queue = emptyList()
        isQueueActive = false
    }

    fun updatePlaylistCover(playlistId: Long, uri: String) {
        prefs.edit().putString("custom_art_$playlistId", uri).apply()
        playlists = playlists.map {
            if (it.id == playlistId) it.copy(customCoverUri = uri) else it
        }
    }

    // --- PLAYBACK LOGIC ---
    fun playSongFromList(targetList: List<AudioFile>, index: Int) {
        if (index < 0 || index >= targetList.size) return
        isQueueActive = false
        val targetSong = targetList[index]
        currentSong = targetSong
        val mediaItems = targetList.map { MediaItem.fromUri(it.uri) }
        withController { mc ->
            mc.setMediaItems(mediaItems, index, 0L)
            mc.prepare()
            mc.play()
            updateMetadata(mc, targetSong)
        }
    }

    // --- PLAYLIST & LIBRARY LOADING ---
    fun loadLibrary(context: Context) {
        val songList = mutableListOf<AudioFile>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val projection = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.TRACK, MediaStore.Audio.Media.DATA
        )

        context.contentResolver.query(collection, projection, selection, null, "${MediaStore.Audio.Media.TITLE} ASC")?.use { cursor ->
            val cols = object {
                val id = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val title = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artist = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val album = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumId = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val duration = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val track = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val data = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
            }

            while (cursor.moveToNext()) {
                val trackRaw = cursor.getInt(cols.track)
                songList.add(
                    AudioFile(
                        id = cursor.getLong(cols.id),
                        title = cursor.getString(cols.title) ?: "Unknown",
                        artist = cursor.getString(cols.artist) ?: "Unknown",
                        album = cursor.getString(cols.album) ?: "Unknown",
                        uri = ContentUris.withAppendedId(collection, cursor.getLong(cols.id)),
                        albumId = cursor.getLong(cols.albumId),
                        durationMs = cursor.getLong(cols.duration),
                        trackNumber = if (trackRaw >= 1000) trackRaw % 1000 else trackRaw,
                        path = cursor.getString(cols.data) ?: ""
                    )
                )
            }
        }
        songs = songList
        loadGenres(context)
        loadPlaylists(context)
    }

    fun loadGenres(context: Context) {
        val songsById = songs.associateBy { it.id }
        val genreMap = mutableMapOf<String, MutableList<AudioFile>>()
        val genreIds = mutableMapOf<String, Long>()

        val genresUri = MediaStore.Audio.Genres.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Genres._ID,
            MediaStore.Audio.Genres.NAME
        )

        try {
            context.contentResolver.query(genresUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Genres._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Genres.NAME)

                while (cursor.moveToNext()) {
                    val genreId = cursor.getLong(idCol)
                    val rawName = cursor.getString(nameCol)?.trim()
                    val genreName = if (rawName.isNullOrEmpty()) "Unknown Genre" else rawName

                    val membersUri = MediaStore.Audio.Genres.Members.getContentUri("external", genreId)
                    val memberProjection = arrayOf(MediaStore.Audio.Genres.Members.AUDIO_ID)

                    context.contentResolver.query(membersUri, memberProjection, null, null, null)?.use { memberCursor ->
                        val audioIdCol = memberCursor.getColumnIndexOrThrow(MediaStore.Audio.Genres.Members.AUDIO_ID)
                        while (memberCursor.moveToNext()) {
                            val audioId = memberCursor.getLong(audioIdCol)
                            songsById[audioId]?.let { audioFile ->
                                val bucket = genreMap.getOrPut(genreName) { mutableListOf() }
                                if (bucket.none { it.id == audioFile.id }) {
                                    bucket.add(audioFile)
                                }
                                genreIds.putIfAbsent(genreName, genreId)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            println("DEBUG: Error loading genres: ${e.message}")
        }

        genres = genreMap
            .filterValues { it.isNotEmpty() }
            .map { (name, trackList) ->
                Genre(
                    id = genreIds[name] ?: name.hashCode().toLong(),
                    name = name,
                    tracks = trackList.sortedBy { it.title.lowercase() }
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    fun playGenreInOrder(genre: Genre) {
        if (genre.tracks.isEmpty()) return
        isShuffleOn = false
        withController { it.shuffleModeEnabled = false }
        playSongFromList(genre.tracks, 0)
    }

    fun playGenreShuffled(genre: Genre) {
        if (genre.tracks.isEmpty()) return
        val shuffledTracks = genre.tracks.shuffled()
        isShuffleOn = true
        withController { it.shuffleModeEnabled = true }
        playSongFromList(shuffledTracks, 0)
    }

    fun closeGenre() {
        selectedGenre = null
    }

    fun loadPlaylists(context: Context) {
        val playlistList = mutableListOf<Playlist>()
        val uri = MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Playlists._ID,
            MediaStore.Audio.Playlists.NAME,
            MediaStore.Audio.Playlists.DATA
        )
        val normalizedLib = songs.associateBy { normalizeForComparison(it.path?.substringAfterLast("/") ?: "") }

        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Playlists._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Playlists.NAME)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Playlists.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol)
                val path = cursor.getString(dataCol) ?: ""

                val file = File(path)
                if (file.exists()) {
                    val savedUri = prefs.getString("custom_art_$id", null)
                    val artIds = mutableListOf<Long>()
                    val titlesInPlaylist = mutableListOf<String>()

                    try {
                        file.useLines(Charsets.ISO_8859_1) { lines ->
                            lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                                val fileName = line.substringAfterLast("/").trim()
                                val match = normalizedLib[normalizeForComparison(fileName)]
                                match?.let {
                                    titlesInPlaylist.add(it.title)
                                    if (artIds.size < 4) artIds.add(it.albumId)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        println("DEBUG: Error reading $path: ${e.message}")
                    }

                    playlistList.add(Playlist(id, name, titlesInPlaylist.size, artIds, titlesInPlaylist, savedUri))
                } else {
                    println("DEBUG: Skipping ghost playlist at $path")
                }
            }
        }
        playlists = playlistList
    }

    fun openPlaylist(context: Context, playlist: Playlist) {
        selectedPlaylist = playlist
        val tracks = mutableListOf<AudioFile>()
        val normalizedLibrary = songs.associateBy { normalizeForComparison(it.path?.substringAfterLast("/") ?: "") }

        var filePath: String? = null
        context.contentResolver.query(
            MediaStore.Audio.Playlists.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Playlists.DATA),
            "${MediaStore.Audio.Playlists._ID} = ?",
            arrayOf(playlist.id.toString()),
            null
        )?.use {
            if (it.moveToFirst()) filePath = it.getString(0)
        }

        filePath?.let { path ->
            val file = File(path)
            if (file.exists()) {
                file.useLines(Charsets.ISO_8859_1) { lines ->
                    lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                        normalizedLibrary[normalizeForComparison(line.substringAfterLast("/").trim())]?.let { tracks.add(it) }
                    }
                }
            }
        }
        playlistTracks = tracks
    }

    fun closePlaylist() {
        selectedPlaylist = null
        playlistTracks = emptyList()
    }

    fun closeAlbum() {
        selectedAlbum = null
    }

    fun normalizeForComparison(name: String): String = name.replace(Regex("[^a-zA-Z0-9]"), "").lowercase()

    fun formatDuration(ms: Long): String {
        val s = ms / 1000
        val m = s / 60
        val h = m / 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m % 60, s % 60) else String.format("%02d:%02d", m % 60, s % 60)
    }

    override fun onCleared() {
        controller?.removeListener(playerListener)
        controller = null
        MediaController.releaseFuture(controllerFuture)
        super.onCleared()
    }
}