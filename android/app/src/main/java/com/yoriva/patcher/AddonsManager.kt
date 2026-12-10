package com.yoriva.patcher

import android.app.Application
import android.os.SystemClock
import com.yoriva.data.BundleProvider
import com.yoriva.data.ReleaseRepository
import com.yoriva.jobs.JobProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

class AddonsManager(
    private val app: Application,
    private val scope: CoroutineScope,
    private val bundleProvider: BundleProvider,
    private val repo: String,
    private val abiProvider: () -> String,
    private val unzipInto: (File, File) -> Int,
    private val patchMetamodConfig: (File, String) -> Unit,
    private val applyGamedataAbiPolicy: (File, String) -> Boolean,
) {

    private val _addons = MutableStateFlow<AddonsState>(AddonsState.None)
    val addons: StateFlow<AddonsState> = _addons.asStateFlow()


    private val defaultGameId = com.yoriva.patcher.PatcherViewModel.GAME_CSTRIKE

    private val _installed = MutableStateFlow(isInstalledOnDisk())
    val addonsInstalled: StateFlow<Boolean> = _installed.asStateFlow()

    // Freshness probes hit the network; compiles happen in bursts, so a
    // successful check is reused for a short window instead of probing
    // (and re-running gamedata policy) before every single compile.
    @Volatile private var lastFreshCheckElapsedMs = -1L
    private fun isInstalledOnDisk(): Boolean {
        val gameDir = File(gameDirFor(defaultGameId))
        return GameStorage.exists(app, gameDir, File(gameDir, "addons/amxmodx/configs/amxx.cfg"), false) ||
            GameStorage.exists(app, gameDir, File(gameDir, "addons/metamod/config.ini"), false)
    }

    internal fun resolveGameRoot(): String =
        GamePathStore.logicalRoot(app) ?: EngineProbe.resolveGameRoot(app, defaultGameId)

    fun setGameRoot(path: String?) {
        val root = GamePathStore.normalize(path) ?: path?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: resolveGameRoot()
        _installPath.value = "$root/$defaultGameId"
        _installed.value = isInstalledOnDisk()
    }

    private fun gameDirFor(gameId: String): String {
        val root = GamePathStore.logicalRoot(app) ?: resolveGameRoot()
        return "$root/$gameId"
    }

    private val _installPath = MutableStateFlow(gameDirFor(defaultGameId))
    val installPath: StateFlow<String> = _installPath.asStateFlow()
    val gameId: StateFlow<String> = MutableStateFlow(defaultGameId)

    internal fun installPathValue(): String = _installPath.value

    fun fetchAndInstallAddons(reportJob: Boolean = true) {
        scope.launch(Dispatchers.IO) { fetchAndInstallAddonsNow(reportJob) }
    }

    // Startup, patch and compile-triggered installs can overlap; serialize
    // them so two extracts never write the same files at the same time
    // (which could leave a half-written file, e.g. a missing .inc).
    private val installMutex = Mutex()

    suspend fun fetchAndInstallAddonsNow(reportJob: Boolean = true): Boolean =
        installMutex.withLock { fetchAndInstallLocked(reportJob) }

    private suspend fun fetchAndInstallLocked(reportJob: Boolean = true): Boolean {
        _addons.value = AddonsState.Downloading(0f, "Resolving latest release…")
        if (reportJob) {
            JobProgress.begin(app, PatcherViewModel.JOB_ADDONS, "Addons", "Resolving release…")
        }
        return try {
            val tag = PatcherViewModel.ASSETS_TAG
            val zip = File(bundleProvider.cacheDir(), "amxx-addons.zip")
            val url = ReleaseRepository.assetUrl(repo, tag, "amxx-addons.zip")
            val remote = ReleaseRepository.probe(url)
            if (!ReleaseRepository.isRemoteMatch(zip, remote)) {
                _addons.value = AddonsState.Downloading(0f, "Downloading addons…")
                ReleaseRepository.downloadFile(
                    url = url,
                    dest = zip,
                    expectedSize = remote?.size ?: 0L,
                ) { done, total ->
                    _addons.value = AddonsState.Downloading(
                        if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f,
                        "Downloading addons…",
                    )
                    if (reportJob) {
                        JobProgress.progress(app, PatcherViewModel.JOB_ADDONS, done, total, "Downloading addons…")
                    }
                }
                ReleaseRepository.writeFileStamp(zip, remote)
            }
            _addons.value = AddonsState.Downloading(1f, "Extracting into ${_installPath.value.substringAfterLast("/")}…")
            val target = File(_installPath.value)
            if (!StorageAccess.hasLegacyWriteAccess(app) && !GameStorage.hasTree(app)) {
                throw IOException("Storage access is required before extracting addons into ${target.path}")
            }
            val count = unzipInto(zip, target)
            patchMetamodConfig(target, abiProvider())
            val gamedataToggled = applyGamedataAbiPolicy(target, abiProvider())
            if (reportJob) {
                JobProgress.finish(app, PatcherViewModel.JOB_ADDONS, "Addons installed", notifyResult = false)
            }
            _addons.value = AddonsState.Done(
                buildString {
                    append("Installed $count addons files into ${target.path}")
                    if (gamedataToggled) {
                        val variant = if (abiProvider() == "arm64-v8a") "arm64" else "arm32"
                        append("\n$variant gamedata override selected for ${abiProvider()}")
                    }
                },
            )
            _installed.value = true
            lastFreshCheckElapsedMs = SystemClock.elapsedRealtime()
            true
        } catch (c: CancellationException) {
            _addons.value = AddonsState.None
            if (reportJob) JobProgress.clear(PatcherViewModel.JOB_ADDONS)
            throw c
        } catch (t: Throwable) {
            val target = File(_installPath.value)
            val msg = if (t is java.io.IOException) StorageAccess.explainWriteFailure(app, target, t) else (t.message ?: "Unknown error")
            _addons.value = AddonsState.Error(msg)
            if (reportJob) {
                JobProgress.finish(app, PatcherViewModel.JOB_ADDONS, msg, ok = false)
            }
            false
        }
    }

    fun refreshInstalled() {
        _installPath.value = gameDirFor(defaultGameId)
        _installed.value = isInstalledOnDisk()
    }

    fun reset() {
        _addons.value = AddonsState.None
        _installed.value = isInstalledOnDisk()
    }

    /**
     * Makes sure the game folder carries the current addons bundle before
     * anything reads includes/configs from it (startup, compile). The
     * cached bundle zip is compared against the published asset; if a newer
     * bundle was published since (e.g. new ReAPI includes), it is downloaded
     * and extracted over the game folder. Previously this only ran after a
     * successful patch, so compiling right after an app update kept using
     * the stale includes already sitting in the game folder.
     */
    suspend fun ensureAddonsFreshNow(): Boolean {
        val gameDir = File(_installPath.value)
        if (!GameStorage.isDirectory(app, gameDir, gameDir) && !GameStorage.hasTree(app)) return false
        if (!StorageAccess.hasLegacyWriteAccess(app) && !GameStorage.hasTree(app)) return false
        val zip = File(bundleProvider.cacheDir(), "amxx-addons.zip")
        // Bursts of compiles reuse the last successful freshness check
        // instead of probing the network (and re-applying gamedata policy)
        // before every single one.
        val lastCheck = lastFreshCheckElapsedMs
        if (lastCheck >= 0 &&
            SystemClock.elapsedRealtime() - lastCheck < FRESH_CHECK_TTL_MS &&
            _installed.value && zip.isFile
        ) {
            return true
        }
        val remote = ReleaseRepository.probeFresh(
            ReleaseRepository.assetUrl(repo, PatcherViewModel.ASSETS_TAG, "amxx-addons.zip"),
        )
        val installed = GameStorage.exists(app, gameDir, File(gameDir, "addons/amxmodx/configs/amxx.cfg"), false) &&
            GameStorage.exists(app, gameDir, File(gameDir, "addons/metamod/config.ini"), false)
        if (installed && ReleaseRepository.isRemoteMatch(zip, remote)) {
            _installed.value = true
            lastFreshCheckElapsedMs = SystemClock.elapsedRealtime()
            runCatching { applyGamedataAbiPolicy(gameDir, abiProvider()) }
            return true
        }
        return fetchAndInstallAddonsNow(reportJob = false)
    }

    fun autoInstallAddons() {
        scope.launch(Dispatchers.IO) { ensureAddonsFreshNow() }
    }

    private companion object {
        const val FRESH_CHECK_TTL_MS = 60_000L
    }
}
