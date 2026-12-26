package org.jellyfin.androidtv.ui.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.model.api.BaseItemKind
import timber.log.Timber
import java.text.Normalizer
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** An item in a searched folder. The [name] is already prepared with [normalizeSearchText]. */
data class FolderSearchEntry(
	val id: UUID,
	val name: String,
	val type: BaseItemKind,
	val isFolder: Boolean,
)

/** What to tell the user about a search in a folder. */
sealed interface FolderSearchStatus {
	/** Still searching, [folders] folders were read so far. */
	data class Searching(val folders: Int) : FolderSearchStatus
	data object NothingFound : FolderSearchStatus

	/** Finished, but [failed] requests did not work because of [reason]. */
	data class Incomplete(val failed: Int, val reason: String) : FolderSearchStatus
}

private val accents = Regex("\\p{Mn}+")

/**
 * [text] without differences that should not matter when searching: upper and lower case, accents and punctuation. The
 * server compares names in a similar way.
 */
fun normalizeSearchText(text: String): String {
	val plain = if (text.all { it.code < 128 }) text else Normalizer.normalize(text, Normalizer.Form.NFD).replace(accents, "")

	return buildString(plain.length) {
		for (char in plain) {
			if (char.isLetterOrDigit()) append(char.lowercaseChar())
			else if (isNotEmpty() && last() != ' ') append(' ')
		}
	}.trimEnd()
}

/**
 * The names of everything in a folder and all of its subfolders, read one folder at a time with [list].
 */
class FolderSearchIndex(
	private val retryDelay: Duration = 2.seconds,
	private val list: suspend (UUID) -> List<FolderSearchEntry>,
) {
	companion object {
		/** Folders read at the same time. */
		private const val PARALLEL_FOLDERS = 4

		/** How many times a folder that can not be read is tried. */
		private const val ATTEMPTS = 3
	}

	/** [folders] were read and [failed] could not be read, the last one because of [error]. */
	data class Progress(
		val folders: Int = 0,
		val failed: Int = 0,
		val error: ApiClientException? = null,
		val finished: Boolean = false,
	)

	private val entries = mutableListOf<FolderSearchEntry>()

	private val _progress = MutableStateFlow(Progress())
	val progress = _progress.asStateFlow()

	/** Everything found so far, starting at [position]. Entries never change their position. */
	fun entriesFrom(position: Int): List<FolderSearchEntry> = synchronized(entries) {
		entries.subList(position, entries.size).toList()
	}

	/**
	 * Read [rootId] and everything below it. Every folder is read once. Folders that fail are tried again after all the
	 * others, when the server is less busy, and skipped when they keep failing.
	 */
	suspend fun build(rootId: UUID) {
		val known = hashSetOf(rootId)
		var remaining = listOf(rootId)
		var error: ApiClientException? = null

		for (attempt in 1..ATTEMPTS) {
			if (attempt > 1) delay(retryDelay)

			val failures = readAll(remaining, known)
			remaining = failures.map { it.first }
			error = failures.lastOrNull()?.second
			if (remaining.isEmpty()) break
		}

		_progress.update { it.copy(failed = remaining.size, error = error, finished = true) }
	}

	/** Read [folders] and everything below them that is not [known] yet. Returns the folders that failed. */
	private suspend fun readAll(
		folders: List<UUID>,
		known: MutableSet<UUID>,
	): List<Pair<UUID, ApiClientException>> = coroutineScope {
		val permits = Semaphore(PARALLEL_FOLDERS)
		val failures = mutableListOf<Pair<UUID, ApiClientException>>()
		var pending = folders

		while (pending.isNotEmpty()) {
			val results = pending
				.map { id -> async(Dispatchers.IO) { id to permits.withPermit { read(id) } } }
				.awaitAll()

			results.forEach { (id, result) -> (result.exceptionOrNull() as? ApiClientException)?.let { failures += id to it } }
			pending = results.flatMap { (_, result) -> result.getOrDefault(emptyList()) }.filter { known.add(it) }
		}
		failures
	}

	/** Adds what is in the folder with [id] and returns its subfolders. */
	private suspend fun read(id: UUID): Result<List<UUID>> = try {
		val found = list(id)
		synchronized(entries) { entries += found }
		_progress.update { it.copy(folders = it.folders + 1) }
		Result.success(found.filter { it.isFolder }.map { it.id })
	} catch (err: ApiClientException) {
		Timber.w(err, "Unable to read folder $id")
		Result.failure(err)
	}
}

/**
 * Collects the entries that contain [query], up to [limit] for each of the [groups]. New matches are always added after
 * earlier ones.
 */
class FolderSearchMatches(
	query: String,
	private val groups: Map<Int, Set<BaseItemKind>>,
	private val limit: Int,
) {
	private val query = normalizeSearchText(query)
	private val _ids: Map<Int, MutableList<UUID>> = groups.mapValues { mutableListOf() }

	/** The IDs of the matches in every group. */
	val ids: Map<Int, List<UUID>> get() = _ids

	fun add(entries: List<FolderSearchEntry>) {
		if (query.isEmpty()) return

		for (entry in entries) {
			if (!entry.name.contains(query)) continue
			val group = groups.entries.find { (_, kinds) -> entry.type in kinds }?.key ?: continue
			val matches = _ids.getValue(group)
			if (matches.size < limit) matches += entry.id
		}
	}
}
