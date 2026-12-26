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
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * An item in a searched folder. The [name] is already prepared with [normalizeSearchText]. Folders also have a
 * [folderName], the name to show.
 */
data class FolderSearchEntry(
	val id: UUID,
	val name: String,
	val type: BaseItemKind,
	val folderName: String? = null,
) {
	val isFolder get() = folderName != null
}

/** What to tell the user about a search in a folder. */
sealed interface FolderSearchStatus {
	/** Still searching, [folders] folders were read so far. */
	data class Searching(val folders: Int) : FolderSearchStatus
	data object NothingFound : FolderSearchStatus

	/** Finished, but there are more than the [limit] results that are shown per group. */
	data class CutOff(val limit: Int) : FolderSearchStatus

	/** Finished, but [failed] requests did not work because of [reason]. [folderName] is one of the folders they were for. */
	data class Incomplete(val failed: Int, val reason: String, val folderName: String? = null) : FolderSearchStatus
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
	/** Reads the folder with an ID. The flag is set when an earlier try failed, to ask for the same in another way. */
	private val list: suspend (UUID, Boolean) -> List<FolderSearchEntry>,
) {
	companion object {
		/** Folders read at the same time. */
		private const val PARALLEL_FOLDERS = 4

		/** How many times a folder that can not be read is tried. */
		private const val ATTEMPTS = 3
	}

	/** [folders] were read and [failed] could not be read, [failedFolder] is one of them, because of [error]. */
	data class Progress(
		val folders: Int = 0,
		val failed: Int = 0,
		val failedFolder: String? = null,
		val error: ApiClientException? = null,
		val finished: Boolean = false,
	)

	private val entries = mutableListOf<FolderSearchEntry>()
	private val folderNames = ConcurrentHashMap<UUID, String>()
	private val known = mutableSetOf<UUID>()
	private var remaining = emptyList<UUID>()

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
	suspend fun build(rootId: UUID, rootName: String) {
		known += rootId
		folderNames[rootId] = rootName
		remaining = listOf(rootId)
		readRemaining(firstAttempt = 1)
	}

	/** Mark the index as unfinished when folders failed. The caller must then call [retryFailed]. */
	fun reopen(): Boolean {
		if (!_progress.value.finished || remaining.isEmpty()) return false
		_progress.update { it.copy(failed = 0, failedFolder = null, error = null, finished = false) }
		return true
	}

	/** Try the folders that failed once more. Everything that was read before is kept. */
	suspend fun retryFailed() = readRemaining(firstAttempt = ATTEMPTS)

	private suspend fun readRemaining(firstAttempt: Int) {
		var error: ApiClientException? = null

		for (attempt in firstAttempt..ATTEMPTS) {
			if (attempt > firstAttempt) delay(retryDelay)

			val failures = readAll(remaining, isRetry = attempt > 1)
			remaining = failures.map { it.first }
			error = failures.lastOrNull()?.second
			if (remaining.isEmpty()) break
		}

		val failedFolder = remaining.lastOrNull()?.let { folderNames[it] }
		_progress.update { it.copy(failed = remaining.size, failedFolder = failedFolder, error = error, finished = true) }
	}

	/** Read [folders] and everything below them that is not [known] yet. Returns the folders that failed. */
	private suspend fun readAll(
		folders: List<UUID>,
		isRetry: Boolean,
	): List<Pair<UUID, ApiClientException>> = coroutineScope {
		val permits = Semaphore(PARALLEL_FOLDERS)
		val failures = mutableListOf<Pair<UUID, ApiClientException>>()
		var pending = folders

		while (pending.isNotEmpty()) {
			val results = pending
				.map { id -> async(Dispatchers.IO) { id to permits.withPermit { read(id, isRetry) } } }
				.awaitAll()

			results.forEach { (id, result) -> (result.exceptionOrNull() as? ApiClientException)?.let { failures += id to it } }
			pending = results.flatMap { (_, result) -> result.getOrDefault(emptyList()) }.filter { known.add(it) }
		}
		failures
	}

	/** Adds what is in the folder with [id] and returns its subfolders. */
	private suspend fun read(id: UUID, isRetry: Boolean): Result<List<UUID>> = try {
		val found = list(id, isRetry)
		synchronized(entries) { entries += found }
		_progress.update { it.copy(folders = it.folders + 1) }
		found.forEach { entry -> entry.folderName?.let { folderNames[entry.id] = it } }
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

	/** Whether a group has more matches than [limit]. */
	var cutOff = false
		private set

	fun add(entries: List<FolderSearchEntry>) {
		if (query.isEmpty()) return

		for (entry in entries) {
			if (!entry.name.contains(query)) continue
			val group = groups.entries.find { (_, kinds) -> entry.type in kinds }?.key ?: continue
			val matches = _ids.getValue(group)
			if (matches.size < limit) matches += entry.id else cutOff = true
		}
	}
}
