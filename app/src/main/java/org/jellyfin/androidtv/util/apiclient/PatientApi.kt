package org.jellyfin.androidtv.util.apiclient

import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpClientOptions
import kotlin.time.Duration.Companion.minutes

/**
 * Searching a large library or folder tree can take the server longer than the app's usual 30 second limit, so those
 * requests get their own, more patient, API client.
 */
class PatientApi(
	private val api: ApiClient,
	private val jellyfin: Jellyfin,
	private val httpClientOptions: HttpClientOptions,
) {
	companion object {
		private val TIMEOUT = 3.minutes
	}

	private var cache: Pair<List<String?>, ApiClient>? = null

	/** The client for the current session. */
	@Synchronized
	fun get(): ApiClient {
		val key = listOf(api.baseUrl, api.accessToken)
		cache?.let { (cachedKey, cachedApi) -> if (cachedKey == key) return cachedApi }

		val patientApi = jellyfin.createApi(
			baseUrl = api.baseUrl,
			accessToken = api.accessToken,
			clientInfo = api.clientInfo,
			deviceInfo = api.deviceInfo,
			httpClientOptions = httpClientOptions.copy(
				requestTimeout = TIMEOUT,
				socketTimeout = TIMEOUT,
			),
		)
		cache = key to patientApi
		return patientApi
	}
}
