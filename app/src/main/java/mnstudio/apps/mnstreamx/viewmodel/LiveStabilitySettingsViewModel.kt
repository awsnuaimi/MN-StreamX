package mnstudio.apps.mnstreamx.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import mnstudio.apps.mnstreamx.data.datastore.DeviceLiveStabilitySettings
import mnstudio.apps.mnstreamx.domain.performance.LiveStabilityPreferences
import javax.inject.Inject

data class LiveStabilitySettingsState(
    val value: LiveStabilityPreferences = LiveStabilityPreferences(),
    val ready: Boolean = false,
    val busy: Boolean = false,
    val failed: Boolean = false
)

@HiltViewModel
class LiveStabilitySettingsViewModel @Inject constructor(@ApplicationContext context: Context) : ViewModel() {
    private val store = DeviceLiveStabilitySettings.forApp(context)
    private val mutable = MutableStateFlow(LiveStabilitySettingsState())
    val state = mutable.asStateFlow()
    init { load() }

    fun load() {
        if (mutable.value.busy) return
        mutable.value = mutable.value.copy(busy = true, failed = false)
        viewModelScope.launch {
            try { mutable.value = LiveStabilitySettingsState(value = store.load(), ready = true) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutable.value = mutable.value.copy(busy = false, failed = true, ready = false) }
        }
    }

    fun update(change: (LiveStabilityPreferences) -> LiveStabilityPreferences) {
        val old = mutable.value
        if (!old.ready || old.busy) return
        val next = change(old.value)
        if (next == old.value) return
        mutable.value = old.copy(busy = true, failed = false)
        viewModelScope.launch {
            try {
                val saved = store.save(next)
                // Keep the last acknowledged value if writing fails; require a reload.
                mutable.value = if (saved) LiveStabilitySettingsState(next, ready = true)
                    else old.copy(busy = false, ready = false, failed = true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { mutable.value = old.copy(busy = false, ready = false, failed = true) }
        }
    }
}