package com.yoriva.patcher
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yoriva.data.BundleProvider
import com.yoriva.data.YORIVA_ROOT
import com.yoriva.lib.ApkPatcher
import com.yoriva.lib.Bundle
import com.yoriva.lib.SigningKeystore
import com.yoriva.lib.ZipAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
data class SourceInfo(
    val name: String,
    val sizeBytes: Long,
    val entryCount: Int,
    val abis: List<String> = emptyList(),
)
sealed interface SourceDownloadState {
    data object Fetching : SourceDownloadState
    data class Downloading(val downloaded: Long, val total: Long) : SourceDownloadState
    data class Done(val name: String) : SourceDownloadState
    data class Failed(val message: String) : SourceDownloadState
    data class Outdated(
        val name: String,
        val localSize: Long,
        val remoteSize: Long,
        val reason: String,
    ) : SourceDownloadState
    data class Corrupt(val name: String, val reason: String) : SourceDownloadState
}
sealed interface BundleState {
    data object None : BundleState
    data object Loaded : BundleState
    data class Ready(val bundleName: String, val entries: Int, val version: String) : BundleState
    data class Downloading(
        val percent: Float,
        val tagName: String = "",
        val currentFile: String = "",
        val fileIndex: Int = 0,
        val fileTotal: Int = 0,
    ) : BundleState
    data class DownloadError(val message: String) : BundleState
}
sealed interface AddonsState {
    data object None : AddonsState
    data class Downloading(val percent: Float, val step: String) : AddonsState
    data class Done(val message: String) : AddonsState
    data class Error(val message: String) : AddonsState
}
sealed interface PatchUiState {
    data object Idle : PatchUiState
    data class Running(
        val step: ApkPatcher.Step,
        val progress: Float,
        val detail: String = "",
        val index: Int = 0,
        val total: Int = 0,
        val log: List<String> = emptyList(),
        val counters: Map<String, String> = emptyMap(),
    ) : PatchUiState
    data class Done(
        val report: ApkPatcher.PatchReport,
        val log: List<String> = emptyList(),
    ) : PatchUiState
    data class Failed(val message: String) : PatchUiState
}
sealed interface CleanupState {
    data object Idle : CleanupState
    data object Running : CleanupState
    data class Done(val removed: Int) : CleanupState
    data class Failed(val message: String) : CleanupState
}
enum class LibSource { CORE, PLUGIN }
data class LibInfo(
    val name: String,
    val localSize: Long,
    val releaseSize: Long,
    val upToDate: Boolean,
    val downloading: Boolean = false,
    val downloadProgress: Float = -1f,
    val source: LibSource = LibSource.CORE,
)
class PatcherViewModel(app: Application) : AndroidViewModel(app) {
    private val bundleProvider = BundleProvider(app)
    private val app: Application = app
    val source: StateFlow<SourceInfo?> get() = sourceManager.source
    val sourceDownload: StateFlow<SourceDownloadState?> get() = sourceManager.sourceDownload
    val bundle: StateFlow<BundleState> get() = bundleManager.bundle
    private val deviceAbi: String = when {
        "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS -> "arm64-v8a"
        "arm64-v8a" in Build.SUPPORTED_ABIS -> "arm64-v8a"
        Build.SUPPORTED_ABIS.any { it in SUPPORTED_ABIS } ->
            Build.SUPPORTED_ABIS.first { it in SUPPORTED_ABIS }
        else -> Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
    }
    private val _abi = MutableStateFlow(deviceAbi)
    val abi: StateFlow<String> = _abi.asStateFlow()

    private fun chooseSupportedAbi(
        supported: List<String>,
        fileName: String,
        engineAbi: String?,
    ): String? {
        if (supported.isEmpty()) return null
        if (supported.size == 1) return supported.first()
        if (engineAbi != null && engineAbi in supported) return engineAbi
        if (deviceAbi in supported) return deviceAbi
        val nameLower = fileName.lowercase()
        if (nameLower.contains("arm64") || nameLower.contains("aarch64") || nameLower.contains("v8a")) {
            return "arm64-v8a"
        }
        if (nameLower.contains("arm32") || nameLower.contains("v7a") || nameLower.contains("armeabi")) {
            return "armeabi-v7a"
        }
        return supported.first()
    }

    fun autoDetectAbi(): String {
        val engineAbi = runCatching { EngineProbe.installedEngineAbi(app) }.getOrNull()
        try {
            sourceManager.receivedFile()?.let { file ->
                val info = ZipAnalyzer.analyze(file)
                val supported = info.abis.filter { it in SUPPORTED_ABIS }
                chooseSupportedAbi(supported, file.name, engineAbi)?.let { return it }
            }
        } catch (_: Throwable) {
        }
        try {
            val cachedSource = cachedClientApk()
            if (cachedSource != null && cachedSource.isFile) {
                val info = ZipAnalyzer.analyze(cachedSource)
                val supported = info.abis.filter { it in SUPPORTED_ABIS }
                chooseSupportedAbi(supported, cachedSource.name, engineAbi)?.let { return it }
            }
        } catch (_: Throwable) {
        }
        if (engineAbi != null) return engineAbi
        val path = try { addonsManager.installPathValue() } catch (_: Throwable) { null }
        val detectedRoot = runCatching { addonsManager.resolveGameRoot() }.getOrNull()
        val gameDir = File(path ?: ((detectedRoot ?: "/storage/emulated/0/.xash") + "/cstrike"))
        val potentialLibFiles = buildList {
            add(File(gameDir, "cl_dlls/client.so"))
            add(File(gameDir, "dlls/cs.so"))
            add(File(gameDir, "libxash.so"))
            if (detectedRoot != null) {
                add(File(detectedRoot, "cstrike/cl_dlls/client.so"))
                add(File(detectedRoot, "cstrike/dlls/cs.so"))
                add(File(detectedRoot, "libxash.so"))
            }
            add(File("/sdcard/xash/cstrike/cl_dlls/client.so"))
            add(File("/sdcard/xash/libxash.so"))
            add(File("/sdcard/.xash/cstrike/cl_dlls/client.so"))
            add(File("/sdcard/.xash/cstrike/dlls/cs.so"))
        }
        var gameArm64 = false
        var gameArm32 = false
        for (libFile in potentialLibFiles) {
            if (libFile.isFile && libFile.length() >= 20) {
                try {
                    libFile.inputStream().use { stream ->
                        val header = ByteArray(20)
                        if (stream.read(header) == 20 &&
                            header[0] == 0x7F.toByte() && header[1] == 'E'.code.toByte() &&
                            header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
                        ) {
                            val elfClass = header[4].toInt()
                            val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
                            if (elfClass == 2 || machine == 183) gameArm64 = true
                            if (elfClass == 1 || machine == 40) gameArm32 = true
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
        if (gameArm64) return "arm64-v8a"
        if (gameArm32) return "armeabi-v7a"
        try {
            val root = externalRoot
            val arm64Dir = File(root, "libs/arm64-v8a")
            val arm32Dir = File(root, "libs/armeabi-v7a")
            val arm64Count = arm64Dir.listFiles { f -> f.isFile && f.extension.equals("so", ignoreCase = true) }?.size ?: 0
            val arm32Count = arm32Dir.listFiles { f -> f.isFile && f.extension.equals("so", ignoreCase = true) }?.size ?: 0
            if (arm64Count > 0 && (arm32Count == 0 || deviceAbi == "arm64-v8a")) return "arm64-v8a"
            if (arm32Count > 0 && arm64Count == 0) return "armeabi-v7a"
        } catch (_: Throwable) {
        }
        return deviceAbi
    }
    fun runAutoDetectAbi() {
        val detected = autoDetectAbi()
        if (detected in SUPPORTED_ABIS && _abi.value in SUPPORTED_ABIS && detected != _abi.value) {
            setAbi(detected)
        }
    }
    val supportedAbis: List<String> = SUPPORTED_ABIS
    val patchableAbis: List<String> = SUPPORTED_ABIS

    fun setAbi(abi: String) {
        if (abi !in SUPPORTED_ABIS || abi == _abi.value) return
        _abi.value = abi
        val b = bundleManager.loadedBundle
        if (b != null && b.manifest.abi.isNotBlank() && b.manifest.abi != abi) {
            bundleManager.clearLoadedBundle()
        }
        viewModelScope.launch(Dispatchers.IO) {
            applyGamedataAbiPolicy(File(addonsManager.installPathValue()), abi)
            if (bundleManager.loadedBundle == null) useCachedBundle()
            refreshAbiStatus()
        }
        scanLibs(autoLoad = true)
    }
    val addons: StateFlow<AddonsState> get() = addonsManager.addons
    fun installAddons() = addonsManager.fetchAndInstallAddons()
    data class AbiStatus(
        val abi: String,
        val inSource: Boolean,
        val libCount: Int,
        val hasBundle: Boolean,
        val selected: Boolean,
        val downloading: Boolean,
        val downloadPercent: Float,
    ) {
        val installed: Boolean get() = hasBundle && libCount > 0
    }
    private val _abiStatus = MutableStateFlow<List<AbiStatus>>(emptyList())
    val abiStatus: StateFlow<List<AbiStatus>> = _abiStatus.asStateFlow()
    private val downloadingAbi: String? get() = bundleManager.downloadingAbi
    fun refreshAbiStatus() {
        val sourceAbis = sourceManager.source.value?.abis ?: emptyList()
        val selected = _abi.value
        _abiStatus.value = supportedAbis.map { a ->
            val dir = File(libsDir, a)
            val count = if (dir.isDirectory) {
                dir.listFiles()?.count { it.isFile && it.name.endsWith(".so") } ?: 0
            } else 0
            AbiStatus(
                abi = a,
                inSource = sourceAbis.isEmpty() || a in sourceAbis,
                libCount = count,
                hasBundle = count > 0 || bundleProvider.hasCachedBundle(a) || bundleManager.loadedBundle?.manifest?.abi == a,
                selected = a == selected,
                downloading = downloadingAbi == a,
                downloadPercent = if (downloadingAbi == a) {
                    (bundleManager.bundle.value as? BundleState.Downloading)?.percent ?: 0f
                } else 0f,
            )
        }
    }
    private val sourceManager: SourceManager by lazy {
        SourceManager(
            app = app,
            scope = viewModelScope,
            externalRoot = externalRoot,
            deviceAbi = deviceAbi,
            abiProvider = { _abi.value },
            setAbi = { abi -> setAbi(abi) },
            runAutoDetectAbi = { runAutoDetectAbi() },
            refreshAbiStatus = { refreshAbiStatus() },
            failPatch = { msg -> patchManager.failPatch(msg) },
        )
    }
    private val _engineInstalled = MutableStateFlow(EngineProbe.isEngineInstalled(getApplication()))
    val engineInstalled: StateFlow<Boolean> = _engineInstalled.asStateFlow()
    private val _clientInstalled = MutableStateFlow(EngineProbe.isClientInstalled(getApplication()))
    val clientInstalled: StateFlow<Boolean> = _clientInstalled.asStateFlow()
    private val _gameInstalled = MutableStateFlow(EngineProbe.isGameInstalled(getApplication()) && EngineProbe.gameDataPresent(getApplication()))
    val gameInstalled: StateFlow<Boolean> = _gameInstalled.asStateFlow()
    private val _cstrikeReady = MutableStateFlow(EngineProbe.cstrikePresent(getApplication()))
    val cstrikeReady: StateFlow<Boolean> = _cstrikeReady.asStateFlow()
    fun refreshGameInstalled() {
        _engineInstalled.value = EngineProbe.isEngineInstalled(getApplication())
        _clientInstalled.value = EngineProbe.isClientInstalled(getApplication())
        _gameInstalled.value = EngineProbe.isGameInstalled(getApplication()) && EngineProbe.gameDataPresent(getApplication())
        _cstrikeReady.value = EngineProbe.cstrikePresent(getApplication())
        addonsManager.refreshInstalled()
        refreshCleanupAvailability()
    }
    private val bundleManager: BundleManager by lazy {
        BundleManager(
            app = app,
            bundleProvider = bundleProvider,
            scope = viewModelScope,
            abiProvider = { _abi.value },
            appliedBuilds = { abi -> updateManager.appliedBuilds(abi) },
            recordAppliedBuilds = { abi, assets -> updateManager.recordAppliedBuilds(abi, assets) },
            markBundleTagKnown = { tag -> updateManager.markBundleTagKnown(tag) },
            refreshAbiStatus = { refreshAbiStatus() },
            externalRoot = externalRoot(app),
        )
    }
    private val libsDir = bundleManager.libsDir
    val libs: StateFlow<List<LibInfo>> get() = bundleManager.libs
    val customLibs: StateFlow<List<CustomLib>> get() = bundleManager.customLibs
    val libsChecking: StateFlow<Boolean> get() = bundleManager.libsChecking
    val libsError: StateFlow<String?> get() = bundleManager.libsError
    val pluginsDownloading: StateFlow<Boolean> get() = bundleManager.pluginsDownloading
    val coreOutdatedCount: StateFlow<Int> get() = bundleManager.coreOutdatedCount
    val coreMissingCount: StateFlow<Int> get() = bundleManager.coreMissingCount
    val gameAssetsOutdated: StateFlow<Boolean> get() = patchManager.gameAssetsOutdated
    fun dismissLibsError() = bundleManager.dismissLibsError()
    fun refreshLibStatus(force: Boolean = true) = bundleManager.refreshLibStatus(force)
    fun downloadOptionalPlugins() = bundleManager.downloadOptionalPlugins()
    fun cancelPluginsDownload() = bundleManager.cancelPluginDownloads()
    fun cancelBundleDownload() = bundleManager.cancelBundleDownload()
    fun cancelSingleLib(libName: String) = bundleManager.cancelSingleLib(libName)

    fun checkAllAssetsStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            sourceManager.refreshSourceApkStatus()
            bundleManager.scanLibs(autoLoad = true, checkRemote = true)
            patchManager.checkGameAssetsStatus(sourceManager.receivedFile())
        }
    }
    private val updateManager: UpdateManager by lazy {
        UpdateManager(
            app = app,
            scope = viewModelScope,
            workFile = { name -> workFile(name) },
        )
    }
    private val addonsManager: AddonsManager by lazy {
        AddonsManager(
            app = app,
            scope = viewModelScope,
            bundleProvider = bundleProvider,
            repo = repo,
            abiProvider = { _abi.value },
            unzipInto = { zip, target -> patchManager.unzipInto(zip, target) },
            patchMetamodConfig = { gameDir, abi -> patchManager.patchMetamodConfig(gameDir, abi) },
            applyGamedataAbiPolicy = { gameDir, abi -> patchManager.applyGamedataAbiPolicy(gameDir, abi) },
        )
    }
    private val patchManager: PatchManager by lazy {
        PatchManager(
            app = app,
            scope = viewModelScope,
            bundleManager = bundleManager,
            bundleProvider = bundleProvider,
            repo = repo,
            sourceProvider = { sourceManager.receivedFile() },
            installPathProvider = { addonsManager.installPathValue() },
            abiProvider = { _abi.value },
            loadSigningKeystore = { loadSigningKeystore() },
            workFile = { name -> workFile(name) },
            installAddons = { addonsManager.fetchAndInstallAddons(reportJob = false) },
        )
    }
    val patchWorkers: StateFlow<Int> get() = patchManager.patchWorkers
    fun maxPatchWorkers(): Int = patchManager.maxPatchWorkers()
    fun effectivePatchWorkers(): Int = patchManager.effectivePatchWorkers()
    fun setPatchWorkers(count: Int) = patchManager.setPatchWorkers(count)
    val patch: StateFlow<PatchUiState> get() = patchManager.patch
    val patchLog: StateFlow<List<String>> get() = patchManager.patchLog
        private val compilerManager = CompilerManager(
        app = app,
        bundleProvider = bundleProvider,
        scope = viewModelScope,
        abiProvider = { _abi.value },
        loadedBundleProvider = { bundleManager.loadedBundle },
        installPathProvider = { addonsManager.installPathValue() },
    )
    private val musicManager = MusicManager(app, viewModelScope)
    val musicEnabled: StateFlow<Boolean> get() = musicManager.enabled
    val musicPlaying: StateFlow<Boolean> get() = musicManager.playing
    val musicCover: StateFlow<android.graphics.Bitmap?> get() = musicManager.cover
    fun setMusicEnabled(value: Boolean) = musicManager.setEnabled(value)
    fun toggleMusicPlayback() = musicManager.togglePlayback()
    fun onAppForeground() = musicManager.onForeground()
    fun onAppBackground() = musicManager.onBackground()

    override fun onCleared() {
        musicManager.release()
        super.onCleared()
    }

    val scripts: StateFlow<List<SmaSource>> get() = compilerManager.scripts
    val scriptRoot: StateFlow<String?> get() = compilerManager.scriptRoot
    val outputRoot: StateFlow<String?> get() = compilerManager.outputRoot
    val compile: StateFlow<CompileState> get() = compilerManager.compile
    val compileWorkers: StateFlow<Int> get() = compilerManager.compileWorkers
    fun maxCompileWorkers(): Int = compilerManager.maxCompileWorkers()
    fun effectiveCompileWorkers(): Int = compilerManager.effectiveCompileWorkers()
    fun setCompileWorkers(count: Int) = compilerManager.setCompileWorkers(count)
    fun refreshScripts() {
        viewModelScope.launch(Dispatchers.IO) {
            compilerManager.autoFindAmxxFolder(false)
            compilerManager.autoFindAmxxFolder(true)
            compilerManager.refreshScripts()
        }
    }
    fun startScriptWatcher() = compilerManager.startScriptWatcher()
    fun stopScriptWatcher() = compilerManager.stopScriptWatcher()
    private suspend fun ensureAddonsFreshBeforeCompile() {
        try {
            addonsManager.ensureAddonsFreshNow()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
        }
    }

    fun compile(source: SmaSource) {
        viewModelScope.launch(Dispatchers.IO) {
            ensureAddonsFreshBeforeCompile()
            compilerManager.compile(source)
        }
    }

    fun compileAll(sources: List<SmaSource>) {
        viewModelScope.launch(Dispatchers.IO) {
            ensureAddonsFreshBeforeCompile()
            compilerManager.compileAll(sources)
        }
    }
    fun addPluginSource(uri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val root = compilerManager.scriptRoot.value
            if (root == null) {
                compilerManager.failCompile(
                    "Plugin folder not detected yet. Install addons first, then try again.",
                )
                return@launch
            }
            val resolver = getApplication<Application>().contentResolver
            val name = runCatching {
                resolver.query(
                    uri,
                    arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                    null, null, null,
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) c.getString(idx) else null
                    } else null
                }
            }.getOrNull()
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "plugin-${System.currentTimeMillis()}.sma"
            if (!name.endsWith(".sma", ignoreCase = true)) {
                compilerManager.failCompile("The picked file is not a .sma file: $name")
                return@launch
            }
            val dest = File(File(root), name)
            val copied = runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { out -> input.copyTo(out) }
                }
            }.isSuccess
            if (!copied) {
                compilerManager.failCompile("Could not copy $name to $root")
                return@launch
            }
            compilerManager.autoFindAmxxFolder(true)
            compilerManager.refreshScripts()
            val includeDir = File(File(root), "include").isDirectory()
            ensureAddonsFreshBeforeCompile()
            compilerManager.compile(SmaSource(dest.absolutePath, name, includeDir))
        }
    }
    val hasCachedBundle: Boolean get() = bundleManager.hasCachedBundle
    val repo: String get() = APP_RELEASE_REPO
private val externalRoot: File = externalRoot(app)
private fun externalRoot(app: Application): File {
        val base = app.getExternalFilesDir(null) ?: app.cacheDir
        val newRoot = File(base, YORIVA_ROOT)
        com.yoriva.data.migrateLegacyYorivaRoot(File(Environment.getExternalStorageDirectory(), YORIVA_ROOT), newRoot)
        newRoot.mkdirs()
        return newRoot
}
    private val workDir = File(externalRoot, "patcher")
    private fun workFile(name: String): File {
        workDir.mkdirs()
        return File(workDir, name)
    }
    init {
        scanLibs()
        useCachedBundle()
        scanCustomLibs()
        runAutoDetectAbi()
    }
    private fun loadSigningKeystore(): SigningKeystore {
        val assets = getApplication<Application>().assets
        val keyPem = runCatching {
            assets.open("keystore/debug_key.pem").use { it.readBytes().decodeToString() }
        }.getOrNull()
        val certPem = runCatching {
            assets.open("keystore/debug_cert.pem").use { it.readBytes().decodeToString() }
        }.getOrNull()
        if (keyPem != null && certPem != null) {
            return SigningKeystore.loadPem(keyPem, certPem)
        }
        val candidates = listOf("keystore/debug.p12", "keystore/client-debug.p12", "keystore/patcher-release.p12")
        for (candidate in candidates) {
            val p12 = runCatching {
                assets.open(candidate).use { it.readBytes() }
            }.getOrNull()
            if (p12 != null && p12.isNotEmpty()) {
                return SigningKeystore.loadBytes(p12)
            }
        }
        throw IllegalStateException("Signing keystore assets (debug_key.pem or debug.p12) could not be loaded")
    }
    private fun cachedClientApk(): File? = sourceManager.cachedClientApk()
    fun useCachedBundle() = bundleManager.useCachedBundle()
    fun scanLibs(autoLoad: Boolean = false, checkRemote: Boolean = false) = bundleManager.scanLibs(autoLoad, checkRemote)
    fun refreshSingleLib(libName: String) = bundleManager.refreshSingleLib(libName)
    fun fetchAndDownloadBundle() = bundleManager.fetchAndDownloadBundle()
    val libExcluded: StateFlow<Set<String>> get() = bundleManager.libExcluded
    fun setLibExcluded(name: String, excluded: Boolean) = bundleManager.setLibExcluded(name, excluded)
    private var downloadAllJob: Job? = null
    private val _downloadAll = MutableStateFlow(false)
    val downloadAllRunning: StateFlow<Boolean> = _downloadAll.asStateFlow()
    private val _assetsSyncStage = MutableStateFlow<String?>(null)
    val assetsSyncStage: StateFlow<String?> = _assetsSyncStage.asStateFlow()
    private val _gameAssetsProgress = MutableStateFlow<Pair<Long, Long>?>(null)
    val gameAssetsProgress: StateFlow<Pair<Long, Long>?> = _gameAssetsProgress.asStateFlow()
    private val _assetsSyncError = MutableStateFlow<String?>(null)
    val assetsSyncError: StateFlow<String?> = _assetsSyncError.asStateFlow()

    fun cancelDownloadAll() {
        downloadAllJob?.cancel()
        downloadAllJob = null
        bundleManager.cancelAllDownloads()
        _gameAssetsProgress.value = null
        _assetsSyncStage.value = null
        _assetsSyncError.value = null
        _downloadAll.value = false
        com.yoriva.jobs.JobProgress.clear(JOB_ASSETS)
        sourceManager.refreshSourceApkStatus()
        bundleManager.scanLibs()
        bundleManager.useCachedBundle()
    }

    /**
     * Incrementally checks each required asset against GitHub (`CS16Client-Android.apk`,
     * each core `.so` via SHA-256/size, and `game-assets.zip`) and downloads only missing or
     * updated files. Supports immediate cancellation via [cancelDownloadAll].
     */
    fun downloadAll() {
        if (downloadAllJob?.isActive == true) return
        _downloadAll.value = true
        _assetsSyncError.value = null
        _gameAssetsProgress.value = null
        _assetsSyncStage.value = "Checking installed assets…"
        downloadAllJob = viewModelScope.launch(Dispatchers.IO) {
            com.yoriva.jobs.JobProgress.begin(app, JOB_ASSETS, "Assets", "Checking installed files…")
            try {
                _assetsSyncStage.value = "Checking client APK…"
                com.yoriva.jobs.JobProgress.detail(app, JOB_ASSETS, "Checking client APK…")
                val apkOk = sourceManager.ensureSourceApkNow(reportJob = false) { done, total ->
                    _assetsSyncStage.value = "Downloading client APK…"
                    com.yoriva.jobs.JobProgress.progress(app, JOB_ASSETS, done, total, "Client APK…")
                }
                if (!apkOk) {
                    val reason = (sourceManager.sourceDownload.value as? SourceDownloadState.Failed)?.message
                        ?: "Client APK download failed"
                    throw IllegalStateException(reason)
                }

                _assetsSyncStage.value = "Checking core libraries…"
                com.yoriva.jobs.JobProgress.progress(app, JOB_ASSETS, 0L, 100L, "Checking core libraries…")
                val bundleOk = bundleManager.fetchAndDownloadBundleNow(reportJob = false) { done, total ->
                    _assetsSyncStage.value = "Downloading mod libraries…"
                    if (total > 0L) {
                        com.yoriva.jobs.JobProgress.progress(app, JOB_ASSETS, done, total, "Libraries…")
                    }
                }
                if (!bundleOk) {
                    val reason = (bundleManager.bundle.value as? BundleState.DownloadError)?.message
                        ?: "Libraries download failed"
                    throw IllegalStateException(reason)
                }

                val sourceApk = sourceManager.receivedFile()
                if (sourceApk != null && !patchManager.sourceApkShipsAssets(sourceApk)) {
                    _assetsSyncStage.value = "Checking game content…"
                    com.yoriva.jobs.JobProgress.detail(app, JOB_ASSETS, "Checking game content…")
                    patchManager.checkGameAssetsStatus(sourceApk)
                    if (patchManager.needsGameAssetsDownload(sourceApk)) {
                        patchManager.ensureGameAssetsArchive(
                            onStatus = { msg ->
                                _assetsSyncStage.value = msg
                                com.yoriva.jobs.JobProgress.detail(app, JOB_ASSETS, msg)
                            },
                            onProgress = { done, total ->
                                _gameAssetsProgress.value = done to total
                                com.yoriva.jobs.JobProgress.progress(app, JOB_ASSETS, done, total, "Game content…")
                            },
                        )
                    }
                }

                com.yoriva.jobs.JobProgress.finish(app, JOB_ASSETS, "All required assets are ready", notifyResult = true)
            } catch (_: kotlinx.coroutines.CancellationException) {
                com.yoriva.jobs.JobProgress.clear(JOB_ASSETS)
            } catch (t: Throwable) {
                val msg = t.message ?: "Asset sync failed"
                _assetsSyncError.value = msg
                com.yoriva.jobs.JobProgress.finish(app, JOB_ASSETS, msg, ok = false)
            } finally {
                _gameAssetsProgress.value = null
                _assetsSyncStage.value = null
                _downloadAll.value = false
            }
        }
    }
    data class CustomLib(
        val name: String,
        val file: File,
        val machineName: String,
        val shadows: String?,
    ) {
        override fun equals(other: Any?): Boolean = other is CustomLib && other.name == name
        override fun hashCode(): Int = name.hashCode()
    }
    fun addCustomLibs(uris: List<android.net.Uri>) = bundleManager.addCustomLibs(uris)
    val customLibProblem: StateFlow<String?> get() = bundleManager.customLibProblem
    fun dismissCustomLibProblem() = bundleManager.dismissCustomLibProblem()
    fun removeCustomLib(name: String) = bundleManager.removeCustomLib(name)
    private fun scanCustomLibs() = bundleManager.scanCustomLibs()
    fun customLibEntries(bundle: Bundle, selected: Set<String>) = bundleManager.customLibEntries(bundle, selected)
    fun staleCustomLibs() = bundleManager.staleCustomLibs()
    fun fetchAndInstallAddons() = addonsManager.fetchAndInstallAddons()
    private fun unzipInto(zip: File, target: File): Int = patchManager.unzipInto(zip, target)
    private fun patchMetamodConfig(gameDir: File, abi: String) = patchManager.patchMetamodConfig(gameDir, abi)
    private fun applyGamedataAbiPolicy(gameDir: File, abi: String): Boolean = patchManager.applyGamedataAbiPolicy(gameDir, abi)
    val pendingInstall: StateFlow<Intent?> get() = patchManager.pendingInstall
    val pendingUninstall: StateFlow<Intent?> get() = patchManager.pendingUninstall
    fun consumePendingInstall() = patchManager.consumePendingInstall()
    fun consumePendingUninstall() = patchManager.consumePendingUninstall()
    fun startPatch(selectedComponentKeys: Set<String>? = null) = patchManager.startPatch(selectedComponentKeys)
    fun requestInstall() = patchManager.requestInstall()
    fun onUninstallFinished() = patchManager.onUninstallFinished()
    fun installIntentFor(apk: File): Intent? = patchManager.installIntentFor(apk)
    fun reset() = patchManager.reset()

    private val launchPrefs = app.getSharedPreferences("yoriva_launcher", Context.MODE_PRIVATE)
    private val _launchArgs = MutableStateFlow(
        launchPrefs.getString("launch_argv", "-dev 2 -log") ?: "-dev 2 -log"
    )
    val launchArgs: StateFlow<String> = _launchArgs.asStateFlow()

    fun setLaunchArgs(value: String) {
        _launchArgs.value = value
        launchPrefs.edit().putString("launch_argv", value.trim()).apply()
    }

    fun launchGame(): Boolean {
        val app = getApplication<Application>()
        val pm = app.packageManager
        val clientPkg = EngineProbe.findInstalledClient(app)
        val enginePkg = EngineProbe.findInstalledEngine(app) ?: "su.xash.engine"
        val userArgs = _launchArgs.value.trim().ifEmpty { "-dev 2 -log" }
        val fullArgv = if (userArgs.contains("-dll")) userArgs else "$userArgs -dll @metadroid"

        if (clientPkg != null) {
            val clientAppInfo = runCatching { pm.getApplicationInfo(clientPkg, 0) }.getOrNull()
            if (clientAppInfo != null) {
                val directIntent = Intent().apply {
                    component = android.content.ComponentName(enginePkg, "$enginePkg.XashActivity")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra("gamedir", "cstrike")
                    putExtra("gamelibdir", clientAppInfo.nativeLibraryDir)
                    putExtra("argv", fullArgv)
                    putExtra("package", clientPkg)
                }
                if (directIntent.resolveActivity(pm) != null) {
                    val launched = runCatching {
                        app.startActivity(directIntent)
                        true
                    }.getOrDefault(false)
                    if (launched) return true
                }
            }

            val bridgeCandidates = listOfNotNull(
                Intent().setComponent(android.content.ComponentName(clientPkg, "su.xash.cs16client.MainActivity")),
                Intent("su.xash.engine.MOD").setPackage(clientPkg),
                pm.getLaunchIntentForPackage(clientPkg),
            )
            for (bridgeIntent in bridgeCandidates) {
                if (bridgeIntent.resolveActivity(pm) == null) continue
                bridgeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                bridgeIntent.putExtra("auto_launch", true)
                bridgeIntent.putExtra("argv", fullArgv)
                val launched = runCatching {
                    app.startActivity(bridgeIntent)
                    true
                }.getOrDefault(false)
                if (launched) return true
            }
        }

        val engineLaunch = pm.getLaunchIntentForPackage(enginePkg)
        if (engineLaunch != null) {
            engineLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            engineLaunch.putExtra("argv", fullArgv)
            val launched = runCatching {
                app.startActivity(engineLaunch)
                true
            }.getOrDefault(false)
            if (launched) return true
        }

        return false
    }
    val appUpdate: StateFlow<AppUpdate> get() = updateManager.appUpdate
    val availableRelease: StateFlow<AppUpdate.Available?> get() = updateManager.availableRelease
    val lastAppUpdateCheckAtMillis: StateFlow<Long> get() = updateManager.lastCheckedAtMillis
    val recentCommits: StateFlow<List<com.yoriva.data.ReleaseRepository.CommitDetails>> get() = updateManager.recentCommits
    val commitsLoading: StateFlow<Boolean> get() = updateManager.commitsLoading
    val installedAppVersion: String get() = updateManager.currentVersionName
    val installedAppSizeBytes: Long get() = updateManager.currentApkSizeBytes
    fun checkAppUpdate(manual: Boolean = true) = updateManager.checkAppUpdate(manual)
    fun loadRecentCommits(force: Boolean = false) = updateManager.loadRecentCommits(force)
    fun onResumeAppUpdate() = updateManager.onAppResumed()
    fun downloadAppUpdate() = updateManager.downloadAppUpdate()
    val pendingUpdateInstallIntent: StateFlow<Intent?> get() = updateManager.pendingInstallIntent
    fun consumePendingUpdateInstallIntent() = updateManager.consumePendingInstallIntent()
    fun installAppUpdate(file: File) = updateManager.installAppUpdate(file)
    fun retryInstallUpdate() = updateManager.retryInstallUpdate()
    fun redownloadAppUpdate() = updateManager.redownloadAppUpdate()
    fun dismissUpdate() = updateManager.dismissUpdate()
    fun markBundleTagKnown(tag: String) = updateManager.markBundleTagKnown(tag)
    private val pluginIniManager = PluginIniManager(
        app = app,
        scope = viewModelScope,
        installPathProvider = { addonsManager.installPathValue() },
    )
    val pluginInis: StateFlow<List<ConfigFileInfo>> get() = pluginIniManager.pluginInis
    val iniText: StateFlow<String> get() = pluginIniManager.iniText
    val iniDirty: StateFlow<Boolean> get() = pluginIniManager.iniDirty
    val iniSavedAt: StateFlow<Long> get() = pluginIniManager.iniSavedAt
    fun openPluginIni(file: File) = pluginIniManager.openPluginIni(file)
    fun editIniText(text: String) = pluginIniManager.editIniText(text)
    fun savePluginIni(file: File) = pluginIniManager.savePluginIni(file)
    fun revertPluginIni(file: File) = pluginIniManager.revertPluginIni(file)
    fun loadPluginInis() = pluginIniManager.loadPluginInis()
    suspend fun buildLogShareText(): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        val pm = getApplication<Application>().packageManager
        val pkg = getApplication<Application>().packageName
        val ver = try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(pkg, android.content.pm.PackageManager.PackageInfoFlags.of(0)).versionName
            } else {
                @Suppress("DEPRECATION") pm.getPackageInfo(pkg, 0).versionName
            }
        } catch (_: Throwable) {
            "unknown"
        }
        sb.append("Yoriva ").append(ver).append("\n")
        sb.append("Game dir: ").append(addonsManager.installPathValue()).append("\n\n")
        fun tail(f: File, max: Int = 60): List<String> = try {
            if (!f.exists()) return listOf("(missing: ${f.path})")
            val lines = f.readLines()
            lines.takeLast(max)
        } catch (t: Throwable) {
            listOf("(unreadable: ${t.message})")
        }
        val base = File(addonsManager.installPathValue())
        sb.append("=== crash.log ===\n")
        tail(File(base, "crash.log"), 40).forEach { sb.append(it).append("\n") }
        sb.append("\n=== engine.log (tail) ===\n")
        tail(File(File(base, "").parent ?: "", "engine.log"), 40).forEach { sb.append(it).append("\n") }
        val logDir = File(base, "addons/amxmodx/logs")
        val latest = logDir.listFiles { f -> f.isFile && f.name.startsWith("L") }
            ?.maxByOrNull { it.lastModified() }
        if (latest != null) {
            sb.append("\n=== ${latest.name} (tail) ===\n")
            tail(latest, 60).forEach { sb.append(it).append("\n") }
        }
        sb.toString()
    }
    companion object {
        const val JOB_ASSETS = "assets"
        const val JOB_CLIENT_APK = "client-apk"
        const val JOB_LIBS = "libs"
        const val JOB_ADDONS = "addons"
        const val JOB_PATCH = "patch"
        const val GAME_CSTRIKE = "cstrike"
        val SUPPORTED_ABIS = listOf("arm64-v8a", "armeabi-v7a")
        const val ASSET_DATE_SLOP = 5 * 60 * 1000L
        const val GAMEDATA_DISABLED_SUFFIX = ".disabled"
        val GAMEDATA_VARIANT = Regex("offsets-cstrike-replugged\\.(arm64|arm32)\\.txt")
        const val LEGACY_GAMEDATA_NAME = "offsets-cstrike-replugged.txt"
        const val APP_RELEASE_REPO = "Yoriva/patcher"
        const val CLIENT_APK_REPO = APP_RELEASE_REPO
        const val CLIENT_APK_ASSET = "CS16Client-Android.apk"
        const val GAME_CLIENT_PACKAGE = "su.xash.cs16client.nexora"
        const val CONTINUOUS_TAG = "continuous"
        const val ASSETS_TAG = "assets"
        const val CONTINUOUS_APK = "yoriva_continuous.apk"
        const val RELEASE_APK = "yoriva.apk"
        const val VERSION_FILE = "version.txt"
        val PROTECTED_ADDON_CONFIGS = setOf(
            "addons/amxmodx/configs/modules.ini",
            "addons/amxmodx/configs/amxx.cfg",
            "addons/amxmodx/configs/cvars.ini",
            "addons/amxmodx/configs/maps.ini",
            "addons/amxmodx/configs/plugins.ini",
            "addons/amxmodx/configs/sql.cfg",
            "addons/amxmodx/configs/users.ini",
        )
    }
    fun autoInstallAddons() = addonsManager.autoInstallAddons()
    private val _cleanup = MutableStateFlow<CleanupState>(CleanupState.Idle)
    val cleanup: StateFlow<CleanupState> = _cleanup.asStateFlow()
    private val _cleanupAvailable = MutableStateFlow(false)
    val cleanupAvailable: StateFlow<Boolean> = _cleanupAvailable.asStateFlow()
    private fun cleanupTargets(gameDir: File): List<File> = listOf(
        workDir,
        File(externalRoot, "libs"),
        File(externalRoot, "apk-source"),
        File(externalRoot, "downloads"),
        File(app.filesDir, "compiler"),
        File(app.filesDir, "apk-source"),
        File(app.filesDir, "custom-libs"),
        File(gameDir, "addons"),
        File(gameDir, "dlls"),
        File(gameDir, "cl_dlls"),
        File(gameDir, "patch-history.json"),
    )
    private fun hasCleanupTargets(): Boolean {
        if (EngineProbe.isClientInstalled(app)) return true
        val gameDir = File(addonsManager.installPathValue())
        return cleanupTargets(gameDir).any { target ->
            target.isFile || (target.isDirectory && target.listFiles()?.isNotEmpty() == true)
        }
    }
    fun refreshCleanupAvailability() {
        viewModelScope.launch(Dispatchers.IO) {
            _cleanupAvailable.value = hasCleanupTargets()
        }
    }
    fun cleanAll() {
        if (_cleanup.value is CleanupState.Running) return
        if (!hasCleanupTargets()) {
            _cleanupAvailable.value = false
            _cleanup.value = CleanupState.Done(0)
            return
        }
        _cleanup.value = CleanupState.Running
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val gameDir = File(addonsManager.installPathValue())
                val targets = cleanupTargets(gameDir)
                var removed = 0
                targets.forEach { target ->
                    if (!target.exists()) return@forEach
                    val ok = if (target.isDirectory) target.deleteRecursively() else target.delete()
                    if (ok) removed++
                }
                bundleManager.resetAll()
                addonsManager.reset()
                patchManager.reset()
                listOf(JOB_ASSETS, JOB_PATCH, JOB_ADDONS, JOB_LIBS, JOB_CLIENT_APK).forEach {
                    com.yoriva.jobs.JobProgress.clear(it)
                }
                _assetsSyncError.value = null
                _gameAssetsProgress.value = null
                _assetsSyncStage.value = null
                scanCustomLibs()
                scanLibs()
                refreshAbiStatus()
                refreshGameInstalled()
                patchManager.requestCleanupUninstall()
                _cleanupAvailable.value = false
                _cleanup.value = CleanupState.Done(removed)
            } catch (t: Throwable) {
                _cleanupAvailable.value = hasCleanupTargets()
                _cleanup.value = CleanupState.Failed(t.message ?: "Cleanup failed")
            }
        }
    }
    fun dismissCleanup() {
        _cleanup.value = CleanupState.Idle
    }
    val installPath: StateFlow<String> get() = addonsManager.installPath
    val addonsInstalled: StateFlow<Boolean> get() = addonsManager.addonsInstalled

    private val gamePathManager = GamePathManager(app)
    val gamePath: StateFlow<String?> get() = gamePathManager.root
    val gamePathLabel: StateFlow<String?> get() = gamePathManager.label
    private val _gamePathError = MutableStateFlow<String?>(null)
    val gamePathError: StateFlow<String?> = _gamePathError.asStateFlow()

    fun setGamePathFromUri(uri: android.net.Uri, initialUri: android.net.Uri? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            val candidates = GamePathResolver.resolveCandidates(
                uri,
                EngineProbe.gameDataRootCandidates(context),
                initialUri,
            )
            val normalized = candidates.firstNotNullOfOrNull { GamePathStore.normalize(it) }
            val fallbackPath = candidates.firstOrNull { File(it).exists() } ?: candidates.firstOrNull()
            val label = GamePathResolver.displayLabel(context, uri)
            val gameRel = GamePathResolver.gameRelativePath(context, uri)
            GamePathResolver.persist(context, uri)
            gamePathManager.setSelection(
                rootPath = normalized,
                treeUri = uri.toString(),
                treePath = fallbackPath,
                label = label,
                gameRel = gameRel,
            )
            _gamePathError.value = null
            onGamePathChanged()
        }
    }

    fun clearGamePath() {
        gamePathManager.clearRoot()
        _gamePathError.value = null
        onGamePathChanged()
    }

    fun dismissGamePathError() {
        _gamePathError.value = null
    }

    private fun onGamePathChanged() {
        compilerManager.clearAutoFoundRoots()
        compilerManager.autoFindAmxxFolder(false)
        compilerManager.autoFindAmxxFolder(true)
        addonsManager.setGameRoot(gamePathManager.activeRoot())
        addonsManager.refreshInstalled()
        refreshGameInstalled()
        refreshScripts()
        runAutoDetectAbi()
    }
}
