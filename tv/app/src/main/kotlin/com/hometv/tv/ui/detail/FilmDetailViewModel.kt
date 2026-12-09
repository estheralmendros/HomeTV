package com.hometv.tv.ui.detail

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hometv.tv.R
import com.hometv.tv.core.api.ApiException
import com.hometv.tv.core.api.Avatar
import com.hometv.tv.core.api.FilmDetail
import com.hometv.tv.core.api.MediaFile
import com.hometv.tv.core.data.AppEvent
import com.hometv.tv.core.data.AppEventSink
import com.hometv.tv.core.data.CatalogRepository
import com.hometv.tv.core.data.RatingKind
import com.hometv.tv.core.data.RatingsRepository
import com.hometv.tv.core.data.SessionStore
import com.hometv.tv.core.data.WatchRepository
import com.hometv.tv.core.data.WatchTarget
import com.hometv.tv.core.data.WatchlistKind
import com.hometv.tv.core.data.WatchlistRepository
import com.hometv.tv.core.playback.Choice
import com.hometv.tv.core.playback.Grouping
import com.hometv.tv.core.playback.TieredVersions
import com.hometv.tv.core.playback.VersionCaps
import com.hometv.tv.core.playback.VersionGroup
import com.hometv.tv.core.playback.VersionNames
import com.hometv.tv.core.playback.VersionSelector
import com.hometv.tv.core.util.Format
import com.hometv.tv.data.DetailRefresh
import com.hometv.tv.data.HomeRefresh
import com.hometv.tv.data.RatingPrompts
import com.hometv.tv.ui.common.ScreenError
import com.hometv.tv.ui.navigation.NavRequest
import com.hometv.tv.ui.navigation.PlayRequest
import com.hometv.tv.ui.ratings.RatingDialogUi
import com.hometv.tv.ui.text.UiText
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

sealed interface FilmDetailUiState {
    data object Loading : FilmDetailUiState

    data class Content(
        val film: FilmDetail,
        /** "2021 · 2 h 35 min · ★ 7,8 · Ciencia ficción, Aventura". */
        val meta: UiText,
        /** `match_status == "matched"`; else "Metadatos no disponibles" replaces the overview. */
        val matched: Boolean,
        val buttons: List<DetailButton>,
        /** "Esta película no se puede reproducir (…)" when no file is readable. */
        val unplayableMessage: UiText?,
        val dialog: ListDialogUi? = null,
        /** The button that should hold focus (initial: the first one). */
        val focus: ButtonId,
        val focusVersion: Int,
        /** The "Reparto" row: directors first, then the cast ([castCards]). */
        val cast: List<CastCardUi> = emptyList(),
        /** The cast card that opened the Person screen: it takes focus instead of [focus] on re-entry. */
        val castFocus: CastFocus? = null,
        /** "No se ha podido actualizar Mi lista." under the buttons after a failed write, until the next action. */
        val watchlistError: UiText? = null,
        /** The ratings block under the buttons. */
        val ratingsRow: RatingsRowUi = RatingsRowUi.EMPTY,
        /** The manual rating dialog ([Puntuar] / [Cambiar]). */
        val ratingDialog: RatingDialogUi? = null,
        /** The "Puntuaciones" list ("y N más"); separate from [dialog] (never picks a version). */
        val othersDialog: ListDialogUi? = null,
    ) : FilmDetailUiState

    data class Error(val error: ScreenError) : FilmDetailUiState
}

/**
 * Film detail: Resume/Play buttons from `VersionSelector` (next part, matching
 * versions), the Version / Part / Part-version dialogs, the watched toggle, the optimistic "Mi lista"
 * toggle, 404 → ItemGone.
 */
class FilmDetailViewModel(
    private val filmId: Long,
    private val catalog: CatalogRepository,
    private val watch: WatchRepository,
    watchlist: WatchlistRepository,
    ratings: RatingsRepository,
    private val ratingPrompts: RatingPrompts,
    private val store: SessionStore,
    /** Exo-first version tiers (`AppContainer.versionCaps`): the default version is the one the Player would choose. */
    private val versionCaps: suspend () -> VersionCaps,
    private val events: AppEventSink,
    private val refresh: HomeRefresh,
    private val detailRefresh: DetailRefresh,
    /** `/api/info` avatars (the other profiles' colours in the ratings block). */
    avatars: () -> List<Avatar> = { emptyList() },
) : ViewModel() {
    private sealed interface Entry {
        data class Standalone(val fileId: Long) : Entry

        data object InParts : Entry
    }

    private val _state = MutableStateFlow<FilmDetailUiState>(FilmDetailUiState.Loading)
    val state: StateFlow<FilmDetailUiState> = _state.asStateFlow()
    private val _navigation = Channel<NavRequest>(Channel.BUFFERED)
    val navigation: Flow<NavRequest> = _navigation.receiveAsFlow()

    private var film: FilmDetail? = null
    /** The [versionCaps] tiers, read once per ViewModel at the first fetch. */
    private var tiers: VersionCaps? = null
    private var choice: Choice? = null
    private var entry: Entry? = null
    private var part: Int? = null
    private var partFileId: Long? = null
    private var userChose = false
    private var dialog: ListDialogUi? = null
    private var focus: ButtonId? = null
    private var focusVersion = 0
    private var castFocus: CastFocus? = null

    private val listToggle = DetailWatchlistToggle(
        WatchlistKind.FILM,
        filmId,
        watchlist,
        store,
        viewModelScope,
        showsContent = { _state.value is FilmDetailUiState.Content },
        onRolledBack = { value -> film = film?.copy(in_watchlist = value) },
        onScreenError = ::fail,
        publish = ::publish,
    )
    private val ratingsBlock = DetailRatings(
        RatingKind.FILM,
        filmId,
        ratings,
        viewModelScope,
        avatars,
        onScreenError = ::fail,
        onDialogClosed = { requestFocus(ButtonId.RATING_MINE) },
        refetch = ::refetchSilently,
        showsContent = { _state.value is FilmDetailUiState.Content },
        publishScreen = ::publish,
    )
    private var job: Job? = null

    /** A rating change asked for a silent refetch while [job] was fetching. */
    private var refetchPending = false
    private var seenGeneration = detailRefresh.generation()

    init {
        load()
    }

    fun retry() = load()

    /**
     * The screen resumed (e.g. the Player popped back). When a Player was launched since the last
     * fetch, the detail is refetched in place (no Loading, focus kept): progress, the next part
     * and the watched mark change while playing.
     */
    fun onVisible() {
        if (detailRefresh.generation() == seenGeneration || job?.isActive == true) return
        seenGeneration = detailRefresh.generation()
        job = viewModelScope.launch {
            try {
                fetch(afterPlayback = true)
            } catch (e: ApiException) {
                return@launch fail(e)
            }
            if (refetchPending) silentFetches()
        }
    }

    /**
     * OK on a cast card: remember the card for the focus restore on
     * Back, then open the Person screen. No `focusVersion` bump: the card already has focus.
     */
    fun onCastSelected(key: String, index: Int, personId: Long) {
        castFocus = CastFocus(key, index)
        listToggle.clearError()
        ratingsBlock.clearError()
        publish()
        _navigation.trySend(NavRequest.Person(personId))
    }

    fun onButton(id: ButtonId) {
        val content = _state.value as? FilmDetailUiState.Content ?: return
        if (content.buttons.firstOrNull { it.id == id }?.enabled != true) return
        // A button press gives focus back to the buttons (the pressed one while it exists). A remembered
        // cast card is dropped and published before any navigation, so no screen re-entry sees it.
        focus = id
        val hadCastFocus = castFocus != null
        castFocus = null
        val cleared = listToggle.clearError() or ratingsBlock.clearError()
        if (cleared || hadCastFocus) publish()
        // Before the file check: the list toggle also works on a film with no playable file.
        if (id == ButtonId.WATCHLIST) return toggleWatchlist()
        val file = currentFile() ?: return
        when (id) {
            ButtonId.RESUME, ButtonId.PLAY, ButtonId.PLAY_PART -> play(file, fromStart = false)
            ButtonId.PLAY_FROM_START -> play(file, fromStart = true)
            ButtonId.WATCHED -> toggleWatched()
            ButtonId.VERSION -> openDialog(versionDialog())
            ButtonId.PART -> openDialog(partDialog())
            ButtonId.PART_VERSION -> openDialog(partVersionDialog())
            ButtonId.WATCHLIST -> Unit
            // The ratings chips have their own handlers and never call onButton.
            ButtonId.RATING_MINE, ButtonId.RATING_MORE -> Unit
        }
    }

    /** OK on `rating_mine` ([Puntuar] / [Cambiar]): the manual rating dialog. */
    fun onRatingMine() {
        val f = film ?: return
        listToggle.clearError()
        ratingsBlock.open(f.title, f.poster?.small)
        publish()
    }

    /** OK on `rating_more` ("y N más"): the "Puntuaciones" list. */
    fun onRatingMore() {
        listToggle.clearError()
        ratingsBlock.openOthers()
        publish()
    }

    /** OK on an item or Back on the "Puntuaciones" list: focus back on `rating_more` (`userChose` untouched). */
    fun onOthersDialogClose() {
        ratingsBlock.closeOthers()
        requestFocus(ButtonId.RATING_MORE)
    }

    /** The open manual rating dialog's keys and buttons, forwarded to [DetailRatings]. */
    fun onRatingStep(delta: Int) = ratingsBlock.step(delta)

    fun onRatingSave() = ratingsBlock.save()

    fun onRatingSecondary() = ratingsBlock.secondary()

    fun onRatingRemove() = ratingsBlock.remove()

    fun onRatingDismiss() = ratingsBlock.dismiss()

    fun onDialogSelect(index: Int) {
        val open = dialog ?: return
        val f = film ?: return
        val grouping = VersionSelector.group(f.media_files)
        when (open.opener) {
            ButtonId.VERSION -> {
                val entries = entries(grouping)
                when (val chosen = entries.getOrNull(index) ?: return) {
                    is Entry.Standalone -> entry = chosen
                    Entry.InParts -> {
                        entry = Entry.InParts
                        selectPart(defaultPartNumber(f, grouping))
                    }
                }
            }
            ButtonId.PART -> grouping.parts.getOrNull(index)?.let { selectPart(it.number) }
            ButtonId.PART_VERSION -> grouping.versionsOf(VersionGroup.Part(part ?: return)).getOrNull(index)?.let { partFileId = it.id }
            else -> Unit
        }
        userChose = true
        closeDialog(open.opener)
    }

    fun onDialogDismiss() {
        dialog?.let { closeDialog(it.opener) }
    }

    private fun closeDialog(opener: ButtonId) {
        dialog = null
        listToggle.clearError()
        requestFocus(opener)
    }

    /** Focus goes to [id] (a button or a ratings chip) on the next composition. */
    private fun requestFocus(id: ButtonId) {
        focus = id
        castFocus = null
        focusVersion++
        publish()
    }

    private fun openDialog(d: ListDialogUi?) {
        dialog = d ?: return
        publish()
    }

    private fun play(file: MediaFile, fromStart: Boolean) {
        _navigation.trySend(NavRequest.Play(PlayRequest("film", filmId, mediaFileId = file.id, fromStart = fromStart)))
    }

    private fun toggleWatched() {
        val watched = film?.progress?.watched == true
        viewModelScope.launch {
            try {
                val result = watch.setWatched(WatchTarget.FILM, filmId, !watched)
                // The root host opens the prompt over this screen.
                result.ratingPrompt?.let { ratingPrompts.offer(store.session.value.profileId, it) }
                refresh.markStale()
                focus = ButtonId.WATCHED
                focusVersion++
                fetch()
            } catch (e: ApiException) {
                fail(e)
            }
        }
    }

    /**
     * Optimistic: the label flips at once, focus stays on the button (no
     * `focusVersion` bump, no refetch). The write runs in `appScope`, coalesced per title, so it
     * survives Back; this ViewModel only awaits it to confirm or roll back.
     */
    private fun toggleWatchlist() {
        val f = film ?: return
        val target = !f.in_watchlist
        film = f.copy(in_watchlist = target)
        publish()
        listToggle.toggle(target)
    }

    /** After a rating change: the average and the other profiles, refetched in place (no Loading, focus kept). */
    private fun refetchSilently() {
        if (_state.value !is FilmDetailUiState.Content) return
        // A fetch in flight may have left before the write committed: one more runs after it.
        if (job?.isActive == true) return run { refetchPending = true }
        job = viewModelScope.launch { silentFetches() }
    }

    /** One silent fetch, again while a change asked for one meanwhile; failures keep what the row shows. */
    private suspend fun silentFetches() {
        do {
            refetchPending = false
            try {
                fetch()
            } catch (_: ApiException) {
                return // Silent: the next visit refetches.
            }
        } while (refetchPending)
    }

    private fun load() {
        job?.cancel()
        refetchPending = false
        _state.value = FilmDetailUiState.Loading
        seenGeneration = detailRefresh.generation()
        job = viewModelScope.launch {
            try {
                fetch()
            } catch (e: ApiException) {
                return@launch fail(e)
            }
            if (refetchPending) silentFetches()
        }
    }

    /**
     * Fetches the detail and recomputes the default choice. An explicit choice is kept while its file
     * still exists; after playback an "in parts" choice follows the default when that is a part, so
     * a finished part moves on to the next one.
     */
    private suspend fun fetch(afterPlayback: Boolean = false) {
        val fetched = catalog.film(filmId)
        val tiers = this.tiers ?: versionCaps().also { this.tiers = it }
        val detail = fetched.copy(in_watchlist = listToggle.fetched(fetched.in_watchlist, film?.in_watchlist))
        film = detail
        ratingsBlock.fetched(detail.my_rating, detail.ratings, detail.household_average)
        val files = detail.media_files
        choice = TieredVersions.defaultChoice(files, tiers, detail.progress)
        val followParts = afterPlayback && entry == Entry.InParts && choice?.group is VersionGroup.Part
        val keep = userChose && currentFile() != null && !followParts
        if (!keep) {
            userChose = false
            choice?.let { c ->
                when (val group = c.group) {
                    VersionGroup.Standalone -> entry = Entry.Standalone(c.file.id)
                    is VersionGroup.Part -> {
                        entry = Entry.InParts
                        part = group.number
                        partFileId = c.file.id
                    }
                }
            }
        }
        publish()
    }

    private fun fail(e: ApiException) {
        val error = ScreenError.from(e, store.session.value.serverUrl)
        if (error == ScreenError.ItemGone) {
            events.emit(AppEvent.ItemGone("film", filmId))
            refresh.markStale()
        }
        _state.value = FilmDetailUiState.Error(error)
    }

    private fun publish() {
        val f = film ?: return
        val buttons = buttons(f)
        // Kept only while the cast still has that card at that position (a refetch can change the cast);
        // a dropped card is forgotten, so a later refetch restoring the old cast does not bring it back.
        val cast = castCards(f)
        castFocus = castFocus?.takeIf { c -> cast.getOrNull(c.index)?.key == c.key }
        val ratingsRow = ratingsBlock.row()
        _state.value = FilmDetailUiState.Content(
            film = f,
            meta = meta(f),
            matched = f.match_status == "matched",
            buttons = buttons,
            unplayableMessage = if (choice == null) UiText.Res(R.string.detail_unplayable) else null,
            dialog = dialog,
            // The ratings chips survive the filter: `rating_mine` is always on Content, `rating_more` only with "y N más".
            focus = when (val target = focus) {
                ButtonId.RATING_MINE -> target
                ButtonId.RATING_MORE -> if (ratingsRow.moreCount > 0) target else ButtonId.RATING_MINE
                else -> target?.takeIf { id -> buttons.any { it.id == id } } ?: buttons.first().id
            },
            focusVersion = focusVersion,
            cast = cast,
            castFocus = castFocus,
            watchlistError = listToggle.error,
            ratingsRow = ratingsRow,
            ratingDialog = ratingsBlock.dialog,
            othersDialog = ratingsBlock.othersDialog,
        )
    }

    private fun buttons(f: FilmDetail): List<DetailButton> {
        val files = f.media_files
        val grouping = VersionSelector.group(files)
        val file = currentFile()
        val c = choice
        val play = when {
            c == null || file == null -> listOf(DetailButton(ButtonId.PLAY, UiText.Res(R.string.detail_play), enabled = false))
            !userChose && c.startAtZero && c.file.id == file.id ->
                listOf(DetailButton(ButtonId.PLAY_PART, UiText.Res(R.string.detail_play_part, listOf((file.part_number ?: 1).toString()))))
            else -> {
                val start = VersionSelector.startFor(file, files, f.progress)
                if (start.positionSeconds > 0) {
                    listOf(
                        DetailButton(ButtonId.RESUME, UiText.Res(R.string.detail_resume_from, listOf(Format.clock(start.positionSeconds)))),
                        DetailButton(ButtonId.PLAY_FROM_START, UiText.Res(R.string.detail_play_from_start)),
                    )
                } else {
                    listOf(DetailButton(ButtonId.PLAY, UiText.Res(R.string.detail_play)))
                }
            }
        }
        val watched = DetailButton(ButtonId.WATCHED, UiText.Res(if (f.progress?.watched == true) R.string.mark_unwatched else R.string.mark_watched))
        val extra = buildList {
            val entries = entries(grouping)
            val current = entry
            if (c != null && entries.size > 1 && current != null) add(DetailButton(ButtonId.VERSION, UiText.Res(R.string.detail_version, listOf(entryArg(current, grouping)))))
            val p = part
            if (c != null && current == Entry.InParts && p != null) {
                add(DetailButton(ButtonId.PART, UiText.Res(R.string.detail_part_of, listOf(p.toString(), grouping.parts.size.toString()))))
                if (grouping.versionsOf(VersionGroup.Part(p)).size > 1 && file != null) {
                    add(DetailButton(ButtonId.PART_VERSION, UiText.Res(R.string.detail_part_version, listOf(labelArg(file)))))
                }
            }
        }
        return play + watched + watchlistButton(f.in_watchlist) + extra
    }

    private fun versionDialog(): ListDialogUi? {
        val f = film ?: return null
        val grouping = VersionSelector.group(f.media_files)
        val entries = entries(grouping)
        val items = entries.map { e ->
            when (e) {
                is Entry.Standalone -> labelText(f.media_files.first { it.id == e.fileId })
                Entry.InParts -> inParts(grouping)
            }
        }
        return ListDialogUi(UiText.Res(R.string.detail_versions_title), items, entries.indexOf(entry).coerceAtLeast(0), ButtonId.VERSION)
    }

    private fun partDialog(): ListDialogUi? {
        val f = film ?: return null
        val parts = VersionSelector.group(f.media_files).parts
        val items = parts.map { UiText.Res(R.string.part_n, listOf(it.number.toString())) }
        return ListDialogUi(UiText.Res(R.string.detail_parts_title), items, parts.indexOfFirst { it.number == part }.coerceAtLeast(0), ButtonId.PART)
    }

    private fun partVersionDialog(): ListDialogUi? {
        val f = film ?: return null
        val versions = VersionSelector.group(f.media_files).versionsOf(VersionGroup.Part(part ?: return null))
        return ListDialogUi(
            UiText.Res(R.string.detail_part_versions_title),
            versions.map(::labelText),
            versions.indexOfFirst { it.id == partFileId }.coerceAtLeast(0),
            ButtonId.PART_VERSION,
        )
    }

    private fun selectPart(number: Int) {
        val f = film ?: return
        part = number
        val tiers = this.tiers ?: return
        partFileId = (
            TieredVersions.select(f.media_files, tiers, f.progress, VersionGroup.Part(number))
                ?: VersionSelector.group(f.media_files).versionsOf(VersionGroup.Part(number)).firstOrNull()
            )?.id
    }

    /** The part of the last-played file when it is a part, else Part 1. */
    private fun defaultPartNumber(f: FilmDetail, grouping: Grouping): Int {
        val lastPart = f.media_files.firstOrNull { it.id == f.progress?.media_file_id }?.part_number
        return lastPart ?: grouping.parts.first().number
    }

    private fun currentFile(): MediaFile? {
        val files = film?.media_files ?: return null
        return when (val e = entry) {
            is Entry.Standalone -> files.firstOrNull { it.id == e.fileId }
            Entry.InParts -> files.firstOrNull { it.id == partFileId }
            null -> null
        }
    }

    private fun entries(grouping: Grouping): List<Entry> =
        grouping.standalone.map { Entry.Standalone(it.id) } + listOfNotNull(Entry.InParts.takeIf { grouping.hasParts })

    private fun entryArg(e: Entry, grouping: Grouping): Any = when (e) {
        is Entry.Standalone -> film?.media_files?.firstOrNull { it.id == e.fileId }?.let(::labelArg) ?: UiText.Res(R.string.version_label_unknown)
        Entry.InParts -> inParts(grouping)
    }

    private fun inParts(grouping: Grouping): UiText = UiText.Res(R.string.detail_in_parts, listOf(grouping.parts.size.toString()))

    /** A version is named by its file name ([VersionNames]); "Desconocido" when blank. */
    private fun labelArg(file: MediaFile): Any = VersionNames.name(file) ?: UiText.Res(R.string.version_label_unknown)

    private fun labelText(file: MediaFile): UiText = VersionNames.name(file)?.let(UiText::Data) ?: UiText.Res(R.string.version_label_unknown)

    companion object {
        /** "2021 · 2 h 35 min · ★ 7,8 · Ciencia ficción, Aventura" (missing parts are skipped). */
        fun meta(year: Int?, runtimeMinutes: Int?, rating: Double?, genres: List<String>): UiText = UiText.Joined(
            listOfNotNull(
                year?.let { UiText.Data(it.toString()) },
                runtimeMinutes?.takeIf { it > 0 }?.let { UiText.Value(Format.runtime(it)) },
                rating?.takeIf { it > 0 }?.let { UiText.Res(R.string.rating, listOf(Format.rating(it))) },
                genres.takeIf { it.isNotEmpty() }?.let { g -> UiText.Joined(g.map { UiText.Data(it) }, R.string.separator_comma) },
            ),
        )

        private fun meta(f: FilmDetail) = meta(f.year, f.runtime_minutes, f.vote_average, f.genres.map { it.name })
    }
}
