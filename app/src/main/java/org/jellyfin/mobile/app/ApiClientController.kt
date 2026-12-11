package org.jellyfin.mobile.app

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.data.JellyfinDatabase
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.ServerUser
import org.jellyfin.mobile.data.entity.UserEntity
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.ApiClient
import java.util.UUID

class ApiClientController(
    private val appPreferences: AppPreferences,
    private val jellyfin: Jellyfin,
    private val apiClient: ApiClient,
    private val database: JellyfinDatabase,
    private val selector: WifiEndpointSelector,
) {
    private val serverDao = database.serverDao
    private val userDao = database.userDao
    private val mutex = Mutex()
    private val baseDeviceInfo get() = requireNotNull(jellyfin.options.deviceInfo)
    private val activeEndpoint = MutableStateFlow<ServerEndpoint?>(null)
    val endpoint = activeEndpoint.asStateFlow()
    private var revision = 0L
    val routeChanges = merge(endpoint.map { Unit }, selector.wifi.map { Unit })

    suspend fun resume(): ServerEntity? = mutex.withLock {
        observeWifi(refresh = true)
        configureSavedServer()
    }

    suspend fun setupServer(hostname: String): ServerEntity? = mutex.withLock {
        appPreferences.currentServerId = withContext(Dispatchers.IO) {
            serverDao.getServerByHostname(hostname)?.id ?: serverDao.insert(hostname)
        }
        observeWifi()
        configureSavedServer()
    }

    suspend fun setupUser(route: ServerEndpoint, userId: UUID, accessToken: String): Boolean = mutex.withLock {
        if (activeEndpoint.value != route) return false

        val savedId = database.withTransaction {
            if (route.local) {
                val server = serverDao.getServer(route.serverId)
                if (server?.localNetworkUrl != route.url) return@withTransaction null
                val id = userDao.getByUserId(route.serverId, userId)?.id ?: userDao.insert(route.serverId, userId, null)
                userDao.setLocalToken(id, route.url, accessToken)
                id
            } else {
                userDao.upsert(route.serverId, userId, accessToken)
            }
        } ?: return false
        appPreferences.currentUserId = savedId
        apiClient.update(baseUrl = route.url, accessToken = accessToken, deviceInfo = deviceInfo(userId))
        true
    }

    suspend fun getSavedServerEndpoint(hostname: String): String? = mutex.withLock {
        observeWifi()
        val server = withContext(Dispatchers.IO) { serverDao.getServerByHostname(hostname) } ?: return null
        selector.resolve(server)
    }

    suspend fun loadSavedServer(): ServerEntity? = withContext(Dispatchers.IO) {
        appPreferences.currentServerId?.let(serverDao::getServer)
    }

    suspend fun loadSavedUser(): UserEntity? = withContext(Dispatchers.IO) {
        val serverId = appPreferences.currentServerId ?: return@withContext null
        val userId = appPreferences.currentUserId ?: return@withContext null
        userDao.getServerUser(serverId, userId)?.user
    }

    suspend fun loadSavedServerUser(): ServerUser? = mutex.withLock {
        val server = if (activeEndpoint.value == null) {
            observeWifi()
            configureSavedServer()
        } else {
            loadSavedServer()
        } ?: return null
        val user = loadSavedUser() ?: return null
        ServerUser(user, server)
    }

    suspend fun loadPreviouslyUsedServers(): List<ServerEntity> = withContext(Dispatchers.IO) {
        serverDao.getAllServers().filterNot { it.id == appPreferences.currentServerId }
    }

    suspend fun saveLocalNetwork(serverId: Long, ssid: String?, url: String?) = mutex.withLock {
        database.withTransaction {
            val server = serverDao.getServer(serverId) ?: return@withTransaction
            if (server.localNetworkUrl != url) userDao.clearLocalTokens(serverId)
            serverDao.updateLocalNetwork(serverId, ssid, url)
        }
    }

    private suspend fun observeWifi(refresh: Boolean = false) {
        val enabled = withContext(Dispatchers.IO) { serverDao.hasLocalNetworkRules() }
        selector.observe(refresh, enabled)
    }

    private suspend fun configureSavedServer(): ServerEntity? {
        val server = loadSavedServer()
        val user = loadSavedUser()
        val url = server?.let(selector::resolve)
        val previous = activeEndpoint.value
        val route = if (server != null && url != null) {
            if (previous?.serverId == server.id && previous.url == url) previous
            else ServerEndpoint(
                serverId = server.id,
                url = url,
                local = url == server.localNetworkUrl,
                revision = ++revision,
                alternateUrl = if (url == server.localNetworkUrl) server.hostname else server.localNetworkUrl,
            )
        } else {
            null
        }
        apiClient.update(
            baseUrl = url,
            accessToken = route?.let { user?.tokenFor(it.url, it.local) },
            deviceInfo = deviceInfo(user?.userId),
        )
        activeEndpoint.value = route
        return server
    }

    suspend fun getApiClient(server: Long, user: Long): ApiClient? = mutex.withLock {
        observeWifi()
        val serverUser = withContext(Dispatchers.IO) { userDao.getServerUser(server, user) } ?: return null
        // The active server retains its route until resume, even if settings have just been edited.
        val route = activeEndpoint.value?.takeIf { it.serverId == server }
        val url = route?.url ?: selector.resolve(serverUser.server)
        val local = route?.local ?: (url == serverUser.server.localNetworkUrl)
        val token = serverUser.user.tokenFor(url, local) ?: return null
        jellyfin.createApi(baseUrl = url, accessToken = token, deviceInfo = deviceInfo(serverUser.user.userId))
    }

    private fun deviceInfo(userId: UUID?) = if (userId == null) baseDeviceInfo else baseDeviceInfo.copy(id = baseDeviceInfo.id + userId)

    private fun UserEntity.tokenFor(url: String, local: Boolean): String? =
        if (local) localAccessToken?.takeIf { localTokenUrl == url } else accessToken
}

data class ServerEndpoint(
    val serverId: Long,
    val url: String,
    val local: Boolean,
    val revision: Long,
    val alternateUrl: String?,
)
