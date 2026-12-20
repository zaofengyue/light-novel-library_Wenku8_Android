package org.mewx.wenku8.data.update

import android.content.Context
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.Call
import org.mewx.wenku8.data.local.preferences.UserPreferencesRepository
import org.mewx.wenku8.data.remote.diagnostics.RelayRouteController
import org.mewx.wenku8.data.repository.ServerNoticeAndUpdateRepository

/**
 * Pure local reader stub factory (`default` channel).
 * In-app APK downloading, signature verification, and package-install flows were removed
 * alongside `INTERNET` and `REQUEST_INSTALL_PACKAGES` permissions.
 */
object ChannelAppUpdateFactory {
    @Suppress("UNUSED_PARAMETER")
    fun create(
        context: Context,
        serverNoticeAndUpdateRepository: ServerNoticeAndUpdateRepository,
        userPreferencesRepository: UserPreferencesRepository,
        applicationScope: CoroutineScope,
        directGetCallFactory: Call.Factory,
        relayRouteController: RelayRouteController,
    ): AppUpdateCoordinator = NoOpAppUpdateCoordinator
}

private object NoOpAppUpdateCoordinator : AppUpdateCoordinator {
    override val uiState: StateFlow<AppUpdateUiState> = MutableStateFlow(AppUpdateUiState.Idle)
    override val pendingAutoPrompt: StateFlow<AppUpdateAutoPrompt?> = MutableStateFlow(null)
    override val showProfileUpdateBadge: StateFlow<Boolean> = MutableStateFlow(false)
    override val isPlayStoreChannel: Boolean = false

    override suspend fun checkForUpdate(isUserInitiated: Boolean) = Unit
    override suspend fun onHostResumed() = Unit
    override fun startFlexibleUpdate(launcher: ActivityResultLauncher<IntentSenderRequest>): Boolean = false
    override suspend fun onUpdateFlowResult(resultCode: Int) = Unit
    override fun completeUpdate() = Unit
    override suspend fun dismissAutoPrompt(suppressForThisVersion: Boolean) = Unit
    override fun clearProfileUpdateBadge() = Unit
    override fun dispose() = Unit
}
