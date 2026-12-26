package org.jellyfin.androidtv.ui.search

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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

	/** Finished, but the server did not answer every request. */
	data object Incomplete : FolderSearchStatus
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
class FolderSearchIndex(private val list: suspend (UUID) -> List<FolderSearchEntry>) {
	companion object {
		/** Folders read at the same time. */
		private const val PARALLEL_FOLDERS = 4
	}

	/** [folders] were read and [failed] could not be read. */
	data class Progress(val folders: Int = 0, val failed: Int = 0, val finished: Boolean = false)

	private val entries = mutableListOf<FolderSearchEntry>()

	private val _progress = MutableStateFlow(Progress())
	val progress = _progress.asStateFlow()

	/** Everything found so far, starting at [position]. Entries never change their position. */
	fun entriesFrom(position: Int): List<FolderSearchEntry> = synchronized(entries) {
		entries.subList(position, entries.size).toList()
	}

	/**
	 * Read [rootId] and everything below it. Every folder is read once. A folder that fails is tried once more and then
	 * skipped, so one bad folder does not stop the search.
	 */
	suspend fun build(rootId: UUID) = coroutineScope {
		val permits = Semaphore(PARALLEL_FOLDERS)
		val known = hashSetOf(rootId)
		var pending = listOf(rootId)

		while (pending.isNotEmpty()) {
			pending = pending
				.map { id -> async(Dispatchers.IO) { permits.withPermit { read(id) } } }
				.awaitAll()
				.flatten()
				.filter { known.add(it) }
		}
		_progress.update { it.copy(finished = true) }
	}

	/** Adds what is in the folder with [id] and returns its subfolders. */
	private suspend fun read(id: UUID): List<UUID> {
		val found = try {
			try {
				list(id)
			} catch (err: ApiClientException) {
				Timber.w(err, "Unable to read folder $id, trying again")
				list(id)
			}
		} catch (err: ApiClientException) {
			Timber.e(err, "Unable to read folder $id, skipping it")
			_progress.update { it.copy(failed = it.failed + 1) }
			return emptyList()
		}

		synchronized(entries) { entries += found }
		_progress.update { it.copy(folders = it.folders + 1) }
		return found.filter { it.isFolder }.map { it.id }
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
