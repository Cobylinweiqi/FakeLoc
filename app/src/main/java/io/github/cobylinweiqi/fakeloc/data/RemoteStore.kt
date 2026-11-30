package io.github.cobylinweiqi.fakeloc.data

import android.content.Context
import android.content.SharedPreferences
import io.github.cobylinweiqi.fakeloc.App
import io.github.cobylinweiqi.fakeloc.core.ConfigCodec
import io.github.cobylinweiqi.fakeloc.core.Keys
import io.github.cobylinweiqi.fakeloc.core.SpoofConfig

/**
 * Reads and writes the shared [SpoofConfig].
 *
 * Writes go to **two** places on purpose:
 *
 *  1. the LSPosed *remote* preferences — the channel the module actually reads;
 *  2. a local preferences file — a mirror that survives the LSPosed service
 *     being unavailable.
 *
 * The mirror matters because the bound service is not always up (LSPosed not yet
 * started, module just installed, manager being updated). Without it the user
 * would open the app to a reset UI and could not even prepare a configuration
 * before enabling the module.
 *
 * Reads prefer the **mirror**. It is written before every remote write and the
 * write never fails, so it is the fresher copy by construction. Preferring the
 * remote copy had a sharp edge: a failed `commit()` left the old `playing=true`
 * blob on the remote side, and the next service rebind loaded it back — the UI
 * showed "off" while every hooked process was still spoofing. [syncPending]
 * re-pushes the mirror once the service is available again.
 *
 * On a fresh install the mirror is empty and the remote copy does not exist yet,
 * so the codec's defaults apply.
 */
class RemoteStore(context: Context) {

    private val local: SharedPreferences =
        context.getSharedPreferences(LOCAL_FILE, Context.MODE_PRIVATE)

    /** `true` while the LSPosed service is bound and the remote copy is writable. */
    val serviceAvailable: Boolean
        get() = App.service != null

    /**
     * A write failed while the service was down. The mirror holds the value the
     * user chose; the remote copy still holds an older one that the hooks read.
     */
    @Volatile
    private var pendingSync: Boolean = false

    private fun remote(): SharedPreferences? =
        runCatching { App.service?.getRemotePreferences(Keys.REMOTE_GROUP) }.getOrNull()

    /** Current configuration; never throws, never returns `null`. */
    fun load(): SpoofConfig {
        val mirror = local.getString(Keys.CONFIG, null)
        val remote = remote()?.getString(Keys.CONFIG, null)
        return ConfigCodec.decode(mirror ?: remote)
    }

    /**
     * Re-pushes a mirror that could not reach the hooks earlier.
     *
     * Called when the service binds, before the UI reloads. Without it a toggle
     * made during a service outage would stay a local-only preference forever:
     * the UI would read the mirror and look correct while the module kept using
     * the old blob, which is the worst possible shape for "I switched it off".
     *
     * @return `true` when the hooks will see the current configuration.
     */
    fun syncPending(): Boolean {
        if (!pendingSync) return true
        val json = local.getString(Keys.CONFIG, null) ?: return true
        val prefs = remote() ?: return false
        pendingSync = !runCatching {
            prefs.edit().putString(Keys.CONFIG, json).commit()
        }.getOrDefault(false)
        return !pendingSync
    }

    /**
     * Persists [config] locally and, when possible, remotely.
     *
     * @return `true` when the module will actually see the change. `false` means
     *   the update was only mirrored and the UI should tell the user to fix the
     *   LSPosed connection.
     */
    fun save(config: SpoofConfig): Boolean {
        val json = ConfigCodec.encode(config)
        local.edit().putString(Keys.CONFIG, json).apply()

        val prefs = remote() ?: run {
            pendingSync = true
            return false
        }
        // `commit()` rather than `apply()`: the module may read the value the
        // instant the user toggles the switch, and a background flush would race
        // it. Callers run this off the main thread.
        val written = runCatching {
            prefs.edit().putString(Keys.CONFIG, json).commit()
        }.getOrDefault(false)
        pendingSync = !written
        return written
    }

    /** Drops the mirror. Used by "reset" so the next load shows defaults. */
    fun clearMirror() {
        local.edit().clear().apply()
    }

    private companion object {
        const val LOCAL_FILE = "fakeloc_local"
    }
}
