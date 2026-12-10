package com.yoriva.patcher

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Environment
import com.yoriva.data.BundleProvider
import com.yoriva.lib.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlinx.coroutines.sync.Semaphore

data class SmaSource(val path: String, val name: String, val hasInclude: Boolean) {
    val scriptDir: String get() = File(path).parentFile?.absolutePath.orEmpty()
}

sealed interface CompileState {
    data object Idle : CompileState
    data class Compiling(val source: String) : CompileState
    data class Done(
        val log: String,
        val failures: Map<String, String> = emptyMap(),
        val ok: Int = 0,
        val total: Int = 0,
    ) : CompileState
    data class Failed(val message: String) : CompileState
}

class CompilerManager(
    private val app: Application,
    private val bundleProvider: BundleProvider,
    private val scope: CoroutineScope,
    private val abiProvider: () -> String,
    private val loadedBundleProvider: () -> Bundle?,
    private val installPathProvider: () -> String,
) {

    private val compilerPrefs = app.getSharedPreferences("compiler_prefs", Context.MODE_PRIVATE)

    private val _scripts = MutableStateFlow<List<SmaSource>>(emptyList())
    val scripts: StateFlow<List<SmaSource>> = _scripts.asStateFlow()

    private val _scriptRoot = MutableStateFlow<String?>(null)
    val scriptRoot: StateFlow<String?> = _scriptRoot.asStateFlow()

    private val _outputRoot = MutableStateFlow<String?>(null)
    val outputRoot: StateFlow<String?> = _outputRoot.asStateFlow()

    private val _compile = MutableStateFlow<CompileState>(CompileState.Idle)
    val compile: StateFlow<CompileState> = _compile.asStateFlow()

    private val _compileWorkers = MutableStateFlow(initialCompileWorkers())
    val compileWorkers: StateFlow<Int> = _compileWorkers.asStateFlow()

    private var scriptWatchJob: Job? = null



    init {
        autoFindAmxxFolder(false)
        autoFindAmxxFolder(true)
    }

    private fun initialCompileWorkers(): Int {
        val saved = compilerPrefs.getInt("compile_workers", 0)
        return if (saved > 0) saved.coerceIn(1, maxCompileWorkers()) else maxCompileWorkers()
    }

    fun maxCompileWorkers(): Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)

    fun effectiveCompileWorkers(): Int = _compileWorkers.value.coerceIn(1, maxCompileWorkers())

    fun setCompileWorkers(count: Int) {
        val clamped = count.coerceIn(1, maxCompileWorkers())
        if (clamped == _compileWorkers.value) return
        _compileWorkers.value = clamped
        compilerPrefs.edit().putInt("compile_workers", clamped).apply()
    }

    fun autoFindAmxxFolder(forOutput: Boolean): Boolean {
        val sub = if (forOutput) "plugins" else "scripting"
        val found = findAmxxFolder(sub) ?: return false
        if (forOutput) {
            _outputRoot.value = found.absolutePath
            compilerPrefs.edit().putString("output_root", found.absolutePath).apply()
        } else {
            _scriptRoot.value = found.absolutePath
            compilerPrefs.edit().putString("script_root", found.absolutePath).apply()
            _compile.value = CompileState.Idle
            refreshScripts()
        }
        return true
    }

    fun clearAutoFoundRoots() {
        _scriptRoot.value = null
        _outputRoot.value = null
        _scripts.value = emptyList()
        compilerPrefs.edit().remove("script_root").remove("output_root").apply()
    }

    private fun findAmxxRoots(): List<File> {
        val selected = GamePathStore.logicalRoot(app)
        if (selected != null) return listOf(File(selected))
        return EngineProbe.gameDataRootCandidates(app).map(::File).filter { it.isDirectory }
    }

    private fun findAmxxFolder(sub: String): File? {
        for (gamesRoot in findAmxxRoots()) {
            val gameDir = File(gamesRoot, GAME_CSTRIKE)
            val dir = File(File(gameDir, "addons/amxmodx"), sub)
            if (GameStorage.isDirectory(app, gameDir, dir)) return dir
        }
        return null
    }


    fun failCompile(message: String) {
        _compile.value = CompileState.Failed(message)
    }

    fun refreshScripts() {
        scope.launch(Dispatchers.IO) {
            val dir = _scriptRoot.value?.let { File(it) } ?: run {
                _scripts.value = emptyList()
                return@launch
            }
            _scripts.value = readScriptFolder(dir)
        }
    }

    private fun readScriptFolder(dir: File): List<SmaSource> {
        val gameDir = File(installPathProvider())
        if (!GameStorage.isDirectory(app, gameDir, dir)) return emptyList()
        val hasInclude = GameStorage.isDirectory(app, gameDir, File(dir, "include"))
        return GameStorage.listNames(app, gameDir, dir)
            .filter { it.endsWith(".sma", ignoreCase = true) }
            .sorted()
            .map { name ->
                SmaSource(
                    path = File(dir, name).absolutePath,
                    name = name,
                    hasInclude = hasInclude,
                )
            }
    }

    fun startScriptWatcher() {
        scriptWatchJob?.cancel()
        scriptWatchJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(SCRIPT_POLL_MS)
                if (_scriptRoot.value == null) continue
                val dir = File(_scriptRoot.value!!)
                val updated = readScriptFolder(dir)
                if (updated != _scripts.value) {
                    _scripts.value = updated
                }
            }
        }
    }

    fun stopScriptWatcher() {
        scriptWatchJob?.cancel()
        scriptWatchJob = null
    }

    /**
     * Per-batch preparation shared by every worker. Resolving the include
     * cache and the output directory through SAF costs far more than a
     * single compile, so [compileAll] does it once and workers reuse the
     * result; workers that each re-walked the include tree stalled in
     * lockstep batches of exactly the worker count.
     */
    private data class BatchContext(
        val compiler: File?,
        val scriptDirPath: String?,
        /** Cached include dir for [scriptDirPath]'s scripting folder (null: direct-FS or no include dir). */
        val include: File?,
        /** Output dir for [scriptDirPath], already ensured to exist. */
        val compiledDir: File?,
    )

    private fun compiledDirFor(scriptDir: File, gameDir: File): File {
        val scriptIsShipped = scriptDir.name == "scripting" &&
            scriptDir.parentFile?.name == "amxmodx" &&
            (GameStorage.isDirectory(app, gameDir, gameDir) || GameStorage.hasTree(app))
        val outputRoot = _outputRoot.value?.let { File(it) }?.takeIf { GameStorage.isDirectory(app, gameDir, it) }
        return outputRoot
            ?: if (scriptIsShipped) File(gameDir, "addons/amxmodx/plugins") else File(scriptDir, "compiled")
    }

    fun compile(source: SmaSource) = compileAll(listOf(source))

    fun compileAll(sources: List<SmaSource>) {
        if (sources.isEmpty()) return
        if (_compile.value is CompileState.Compiling) return
        scope.launch(Dispatchers.IO) {
            val total = sources.size
            val scriptFolder = File(sources.first().path).parentFile
            val logDir = if (scriptFolder != null) File(scriptFolder, "logs") else null
            logDir?.mkdirs()
            val parallelism = effectiveCompileWorkers().coerceAtMost(total)
            val gate = Semaphore(parallelism)
            val finished = AtomicInteger(0)
            val results = arrayOfNulls<Pair<Boolean, String>>(total)
            _compile.value = CompileState.Compiling("Preparing compiler…")
            val preparedCompiler = try {
                prepareCompiler(scriptFolder ?: File("."))
            } catch (_: Throwable) {
                null
            }
            // Resolve everything SAF-expensive once for the whole batch:
            // the include-cache walk/fill and the output directory.
            val batchGameDir = File(installPathProvider())
            val batchCompiledDir = scriptFolder?.let { sd ->
                runCatching {
                    val cd = compiledDirFor(sd, batchGameDir)
                    GameStorage.ensureDirectory(app, batchGameDir, cd)
                    cd
                }.getOrNull()
            }
            val batchInclude = scriptFolder?.let { sd ->
                val inc = File(sd, "include")
                // A direct-FS include dir is used in place by the workers;
                // only the SAF case needs the cached copy, resolved here.
                if (inc.isDirectory) null
                else runCatching { cachedIncludeDir(batchGameDir, inc) }.getOrNull()
            }
            val batch = BatchContext(
                compiler = preparedCompiler,
                scriptDirPath = scriptFolder?.absolutePath,
                include = batchInclude,
                compiledDir = batchCompiledDir,
            )
            _compile.value = CompileState.Compiling("0/$total · ${sources.first().name}")
            kotlinx.coroutines.coroutineScope {
                sources.mapIndexed { index, source ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val outcome = try {
                                compileOne(source, batch)
                            } catch (t: Throwable) {
                                false to (t.message ?: "Compile error")
                            }
                            results[index] = outcome
                            val done = finished.incrementAndGet()
                            _compile.value = CompileState.Compiling(
                                "$done/$total · ${source.name}"
                            )
                        }
                    }
                }.awaitAll()
            }
            val log = StringBuilder()
            val failures = LinkedHashMap<String, String>()
            var failed = 0
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            for ((i, source) in sources.withIndex()) {
                val (ok, body) = results[i] ?: (false to "Compile did not run.")
                log
                    .append("── ${source.name} ──\n")
                    .append(body.trim().ifEmpty { if (ok) "Done." else "Compile failed." })
                    .append('\n')
                    .append('\n')
                val entry = "── ${source.name} ──\n${body.trim()}\n\n"
                val target = if (ok) {
                    logDir?.let { File(it, "compiler.log") }
                } else {
                    logDir?.let { File(it, "error.log") }
                }
                if (target != null) {
                    try {
                        target.appendText(
                            if (ok) entry
                            else "===== ${stamp.format(java.util.Date())} ${source.name} =====\n$entry"
                        )
                    } catch (_: Throwable) {
                    }
                }
                if (!ok) {
                    failed++
                    failures[source.path] = body.trim().ifEmpty { "Compile failed." }
                }
            }
            val okCount = total - failed
            val summary = "\n=== $okCount ok, $failed failed ($parallelism at a time) ==="
            _compile.value = CompileState.Done(
                log = log.toString() + summary,
                failures = failures,
                ok = okCount,
                total = total,
            )
        }
    }

    private fun compileOne(
        source: SmaSource,
        batch: BatchContext? = null,
    ): Pair<Boolean, String> {
        val f = File(source.path)
        val gameDir = File(installPathProvider())
        val directSource = f.isFile
        val sourceText = if (directSource) null else GameStorage.readText(app, gameDir, f)
        if (!directSource && sourceText == null) error("Source not found: ${source.name}")
        val scriptDir = f.parentFile ?: error("Bad source path")
        val includeDir = File(scriptDir, "include")
        val useBatch = batch != null && batch.scriptDirPath != null &&
            batch.scriptDirPath == scriptDir.absolutePath
        val amxxpc = batch?.compiler ?: prepareCompiler(scriptDir) ?: error(
            "Compiler (amxxpc) is missing from this build.\n" +
                "Install the latest Yoriva APK from the Releases page — it bundles the on-device compiler — then try again.\n" +
                "Alternatively, place an amxxpc binary next to your .sma files."
        )
        val batchCompiledDir = if (useBatch) batch?.compiledDir else null
        val compiledDir = batchCompiledDir ?: compiledDirFor(scriptDir, gameDir)
        if (batchCompiledDir == null) {
            runCatching { GameStorage.ensureDirectory(app, gameDir, compiledDir) }
        }
        val needsTemp = !directSource || !compiledDir.isDirectory
        val tempDir = if (needsTemp) File(app.cacheDir, "amxxc-${System.nanoTime()}").apply { mkdirs() } else null
        try {
            val compileSource = if (tempDir != null) {
                File(tempDir, f.name).apply { writeText(sourceText ?: f.readText()) }
            } else {
                f
            }
            val includeOnDisk = if (tempDir != null) {
                (if (useBatch) batch?.include else null)
                    ?: cachedIncludeDir(gameDir, includeDir) ?: if (GameStorage.isDirectory(app, gameDir, includeDir)) {
                    val tempInclude = File(tempDir, "include")
                    tempInclude.mkdirs()
                    materializeDirectory(gameDir, includeDir, tempInclude)
                    tempInclude
                } else {
                    null
                }
            } else {
                includeDir.takeIf { it.isDirectory }
            }
            val outTarget = File(compiledDir, f.nameWithoutExtension + ".amxx")
            val outPath = tempDir?.let { File(it, outTarget.name) } ?: outTarget
            val cmd = mutableListOf(amxxpc.absolutePath)
            if (includeOnDisk != null) cmd.add("-i${includeOnDisk.absolutePath}")
            cmd.add("-o${outPath.absolutePath}")
            cmd.add(compileSource.absolutePath)
            val compilerDir = amxxpc.parentFile
            val workDir = when {
                compilerDir != null && compilerDir.isDirectory -> compilerDir
                tempDir != null -> tempDir
                else -> scriptDir
            }
            val kernelBesideDriver = if (compilerDir != null) File(compilerDir, "amxxpc32.so") else null
            val filesKernel = File(compilerHome(), "amxxpc32.so")
            val kernelFound = (kernelBesideDriver != null && kernelBesideDriver.exists()) ||
                (filesKernel.exists() && matchesDeviceAbi(filesKernel))
            if (!kernelFound) {
                error(
                    "Compiler kernel missing.\n" +
                        "Driver: ${amxxpc.absolutePath} (${amxxpc.length()} bytes)\n" +
                        "Looked in: ${kernelBesideDriver?.absolutePath ?: "(unknown)"} and ${filesKernel.absolutePath}\n" +
                        "Reinstall the app or re-download the bundle, then retry."
                )
            }
            val pb = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true)
            val ldDirs = listOfNotNull(
                compilerDir?.takeIf { it.isDirectory }?.absolutePath,
                compilerHome().takeIf { it.isDirectory }?.absolutePath,
            ).distinct()
            if (ldDirs.isNotEmpty()) {
                val oldLd = pb.environment()["LD_LIBRARY_PATH"]
                pb.environment()["LD_LIBRARY_PATH"] = (ldDirs + listOfNotNull(oldLd?.takeIf { it.isNotEmpty() })).joinToString(":")
            }
            if (!amxxpc.canExecute()) {
                try { Runtime.getRuntime().exec(arrayOf("chmod", "755", amxxpc.absolutePath)).waitFor() } catch (_: Throwable) {}
                amxxpc.setExecutable(true, false)
            }
            val process = pb.start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exit = process.waitFor()
            var ok = exit == 0
            // The SAF write itself reports success; re-checking existence
            // through SAF would cost another full path resolution per
            // compile (and could pass on a stale .amxx from an earlier run).
            val outputReady = if (tempDir != null) {
                if (exit == 0 && outPath.exists()) {
                    runCatching {
                        GameStorage.writeBytes(app, gameDir, outTarget, outPath.readBytes())
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
            } else {
                outTarget.exists()
            }
            val body = buildString {
                append(output.trim().ifEmpty { if (ok) "Done." else "Compile failed." })
                if (output.isBlank() && exit != 0) {
                    val kernel = amxxpc.parentFile?.let { File(it, "amxxpc32.so") }
                    append("\n[no output, exit=$exit, driver=${amxxpc.length()} bytes" +
                        (if (kernel != null && kernel.exists()) ", kernel=${kernel.length()} bytes" else ", no kernel") +
                        "]")
                }
                if (exit != 0 || !outputReady) {
                    ok = false
                    append("\nCompile failed.")
                }
            }
            return ok to body
        } finally {
            tempDir?.deleteRecursively()
        }
    }

    private fun materializeDirectory(gameDir: File, sourceDir: File, targetDir: File) {
        for (entry in GameStorage.walkEntries(app, gameDir, sourceDir)) {
            val dst = File(targetDir, entry.relPath)
            if (entry.isDirectory) {
                dst.mkdirs()
                continue
            }
            val bytes = runCatching {
                app.contentResolver.openInputStream(entry.uri)?.use { it.readBytes() }
            }.getOrNull() ?: continue
            dst.parentFile?.mkdirs()
            dst.writeBytes(bytes)
        }
    }

    private val includeCacheLock = Any()

    private data class IncludeSnapshot(
        val entries: List<GameStorage.Entry>,
        /** Addons-zip identity (size/mtime/stamp) the snapshot was taken against. */
        val zipStamp: String,
        /** Cache key: hash of zip stamp + every entry's rel/size/mtime. */
        val fingerprint: String,
    )

    private fun addonsZipStamp(): String {
        val zip = File(bundleProvider.cacheDir(), "amxx-addons.zip")
        val sb = StringBuilder()
        sb.append(zip.length()).append(':').append(zip.lastModified()).append(':')
        runCatching {
            sb.append(File(zip.parentFile, "amxx-addons.zip.stamp").readText().trim())
        }
        return sb.toString()
    }

    /**
     * One listing walk of the whole include tree (single document resolve +
     * one SAF query per directory) plus the addons-zip stamp. The walk
     * doubles as the cache key source and as the fill manifest, so a cache
     * hit costs a listing only — no per-file SAF copies.
     */
    private fun includeSnapshot(gameDir: File, includeDir: File): IncludeSnapshot? {
        if (!GameStorage.isDirectory(app, gameDir, includeDir)) return null
        val entries = GameStorage.walkEntries(app, gameDir, includeDir).sortedBy { it.relPath }
        val zipStamp = addonsZipStamp()
        val sb = StringBuilder(zipStamp)
        sb.append('|').append(includeDir.absolutePath)
        for (e in entries) {
            sb.append('\n').append(e.relPath).append('|')
                .append(e.size).append('|').append(e.lastModified).append('|').append(e.isDirectory)
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val fingerprint = digest.digest(sb.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(32)
        return IncludeSnapshot(entries, zipStamp, fingerprint)
    }

    /**
     * Local baseline of the include files as last filled into the cache
     * (relPath -> size/mtime, tagged with the zip stamp it was recorded
     * against). A game file whose size+mtime still match the baseline is
     * unchanged since the fill, so the cached addons zip (the very bundle
     * those files were installed from) can be trusted for it verbatim.
     * Same-size edits change mtime and are therefore always re-read
     * through SAF instead of silently serving stale zip content.
     */
    private fun readIncludeBaseline(base: File): Pair<String?, Map<String, Pair<Long, Long>>> {
        val f = File(base, "baseline.txt")
        if (!f.isFile) return null to emptyMap()
        return runCatching {
            val lines = f.readLines()
            val stamp = lines.firstOrNull().orEmpty()
            val map = lines.drop(1).mapNotNull { line ->
                val p = line.split('\t')
                if (p.size != 3) null
                else runCatching { p[0] to (p[1].toLong() to p[2].toLong()) }.getOrNull()
            }.toMap()
            stamp to map
        }.getOrDefault(null to emptyMap())
    }

    private fun writeIncludeBaseline(base: File, zipStamp: String, entries: List<GameStorage.Entry>) {
        runCatching {
            base.mkdirs()
            val sb = StringBuilder(zipStamp)
            for (e in entries) {
                if (!e.isDirectory) {
                    sb.append('\n').append(e.relPath).append('\t').append(e.size).append('\t').append(e.lastModified)
                }
            }
            File(base, "baseline.txt").writeText(sb.toString())
        }
    }

    private fun relativePathUnder(base: File, target: File): String? {
        val b = base.absoluteFile.path.trimEnd('/')
        val t = target.absoluteFile.path.trimEnd('/')
        if (t == b) return ""
        if (!t.startsWith("$b/")) return null
        return t.removePrefix("$b/").replace(File.separatorChar, '/')
    }

    /**
     * Fills [staging] with the include tree. Files that are still
     * byte-identical to the cached addons bundle (same size as the zip
     * entry, and unchanged mtime vs the baseline — or no baseline yet for
     * this zip) are extracted straight from the local zip, which is fast.
     * Everything else (custom files, edits, no zip available) is overlaid
     * from SAF. Only files actually present in the game listing are ever
     * taken from the zip, so deleted includes stay deleted.
     */
    private fun fillIncludeStaging(
        gameDir: File,
        includeDir: File,
        staging: File,
        snapshot: IncludeSnapshot,
    ) {
        val base = File(app.cacheDir, "include-cache")
        val entries = snapshot.entries
        val gameByRel = entries.associateBy { it.relPath }
        val zip = File(bundleProvider.cacheDir(), "amxx-addons.zip")
        val extracted = mutableSetOf<String>()

        val gameRel = relativePathUnder(gameDir, includeDir)
        if (gameRel != null && zip.isFile) {
            val prefix = "$gameRel/"
            runCatching {
                ZipFile(zip).use { zf ->
                    for (ze in zf.entries().asSequence()) {
                        if (ze.isDirectory || !ze.name.startsWith(prefix)) continue
                        val rel = ze.name.removePrefix(prefix)
                        val gameEntry = gameByRel[rel] ?: continue
                        if (gameEntry.isDirectory) continue
                        if (ze.size >= 0 && gameEntry.size >= 0 && ze.size != gameEntry.size) continue
                        val dst = File(staging, rel)
                        dst.parentFile?.mkdirs()
                        zf.getInputStream(ze).use { input ->
                            dst.outputStream().use { out -> input.copyTo(out) }
                        }
                        extracted += rel
                    }
                }
            }
        }

        val (baselineStamp, baseline) = readIncludeBaseline(base)
        // No baseline for this exact zip yet (first fill after install or
        // after a bundle update): the game include tree was installed from
        // this very zip, so unchanged-size files are trusted from it. Once
        // a baseline exists, only files with untouched size+mtime are.
        val trustZip = baselineStamp != snapshot.zipStamp
        for (entry in entries) {
            val dst = File(staging, entry.relPath)
            if (entry.isDirectory) {
                dst.mkdirs()
                continue
            }
            val unchanged = baseline[entry.relPath] == (entry.size to entry.lastModified)
            if (entry.relPath in extracted && (trustZip || unchanged)) continue
            val bytes = runCatching {
                app.contentResolver.openInputStream(entry.uri)?.use { it.readBytes() }
            }.getOrNull() ?: continue
            dst.parentFile?.mkdirs()
            dst.writeBytes(bytes)
        }
        writeIncludeBaseline(base, snapshot.zipStamp, entries)
    }

    private fun cachedIncludeDir(gameDir: File, includeDir: File): File? {
        val snapshot = includeSnapshot(gameDir, includeDir) ?: return null
        val key = snapshot.fingerprint
        val base = File(app.cacheDir, "include-cache")
        val dir = File(base, key)
        if (File(dir, ".complete").isFile) return dir
        // Parallel compiles share one cache build; never fill concurrently.
        synchronized(includeCacheLock) {
            if (File(dir, ".complete").isFile) return dir
            val staging = File(base, "staging-$key")
            staging.deleteRecursively()
            staging.mkdirs()
            fillIncludeStaging(gameDir, includeDir, staging, snapshot)
            File(staging, ".complete").writeText("ok")
            dir.deleteRecursively()
            if (!staging.renameTo(dir)) {
                dir.mkdirs()
                staging.copyRecursively(dir, overwrite = true)
                staging.deleteRecursively()
                File(dir, ".complete").writeText("ok")
            }
            runCatching {
                base.listFiles()?.forEach { if (it.isDirectory && it.name != key) it.deleteRecursively() }
            }
            return dir.takeIf { File(it, ".complete").isFile }
        }
    }

    private fun elfMachine(file: File): Int? = try {
        file.inputStream().use { ins ->
            val hdr = ByteArray(20)
            if (ins.read(hdr) < 20) return null
            if (!(hdr[0] == 0x7F.toByte() && hdr[1] == 'E'.code.toByte() &&
                    hdr[2] == 'L'.code.toByte() && hdr[3] == 'F'.code.toByte())
            ) return null
            ((hdr[19].toInt() and 0xFF) shl 8) or (hdr[18].toInt() and 0xFF)
        }
    } catch (_: Throwable) {
        null
    }

    private fun matchesDeviceAbi(file: File): Boolean {
        val machine = elfMachine(file) ?: return false
        val want64 = Build.SUPPORTED_ABIS.firstOrNull()?.contains("64") == true
        return if (want64) machine == 183 else machine == 40
    }

    private fun compilerHome(): File = File(app.filesDir, "compiler")

    private fun readCompilerStamp(): String? = try {
        File(compilerHome(), ".stamp").takeIf { it.exists() }?.readText()?.trim()
    } catch (_: Throwable) {
        null
    }

    private fun writeCompilerStamp(s: String) {
        try {
            compilerHome().mkdirs()
            File(compilerHome(), ".stamp").writeText(s)
        } catch (_: Throwable) {
        }
    }

    private fun appVersionCode(): Long = try {
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Throwable) {
        0L
    }

    private fun prepareCompiler(fallbackDir: File): File? {
        try {
            val nativeDir = File(app.applicationInfo.nativeLibraryDir)
            val nativeAmxxpc = File(nativeDir, "libamxxpc.so")
            val nativeKernel = File(nativeDir, "libamxxpc32.so")
            if (nativeAmxxpc.exists() && nativeAmxxpc.canExecute()) {
                try {
                    val dir = compilerHome()
                    dir.mkdirs()
                    val kernelCopy = File(dir, "amxxpc32.so")
                    val stamp = "native:${appVersionCode()}:${if (nativeKernel.exists()) nativeKernel.length() else -1}"
                    if (nativeKernel.exists() && (readCompilerStamp() != stamp || !matchesDeviceAbi(kernelCopy))) {
                        kernelCopy.delete()
                        kernelCopy.writeBytes(nativeKernel.readBytes())
                        try { Runtime.getRuntime().exec(arrayOf("chmod", "644", kernelCopy.absolutePath)).waitFor() } catch (_: Throwable) {}
                        kernelCopy.setReadable(true, false)
                        writeCompilerStamp(stamp)
                    }
                    if (!nativeKernel.exists() && !matchesDeviceAbi(kernelCopy)) {
                        val kb = try {
                            (loadedBundleProvider() ?: bundleProvider.loadCachedBundle(abiProvider()))
                                ?.files?.get("compiler/amxxpc32.so")
                        } catch (_: Throwable) {
                            null
                        }
                        if (kb != null && kb.isNotEmpty()) {
                            kernelCopy.delete()
                            kernelCopy.writeBytes(kb)
                            if (matchesDeviceAbi(kernelCopy)) {
                                try { Runtime.getRuntime().exec(arrayOf("chmod", "644", kernelCopy.absolutePath)).waitFor() } catch (_: Throwable) {}
                                kernelCopy.setReadable(true, false)
                                writeCompilerStamp("bundled-kernel:${kb.size}")
                            } else {
                                kernelCopy.delete()
                            }
                        }
                    }
                    return nativeAmxxpc
                } catch (_: Throwable) {
                }
            }
            val file = File(compilerHome(), "amxxpc")
            if (file.exists() && file.canExecute() && matchesDeviceAbi(file)) {
                return file
            }
            try {
                val b = loadedBundleProvider() ?: bundleProvider.loadCachedBundle(abiProvider()) ?: return null
                val driver = b.files["compiler/amxxpc"]
                val kernel = b.files["compiler/amxxpc32.so"]
                if (driver == null || kernel == null) return null
                val dir = compilerHome()
                dir.mkdirs()
                val driverOut = File(dir, "amxxpc")
                val kernelOut = File(dir, "amxxpc32.so")
                val driverStamp = "bundle:${driver.size}"
                if (readCompilerStamp() == driverStamp && driverOut.exists() && driverOut.canExecute() && matchesDeviceAbi(driverOut)) {
                    return driverOut
                }
                driverOut.delete()
                driverOut.writeBytes(driver)
                kernelOut.delete()
                kernelOut.writeBytes(kernel)
                try { Runtime.getRuntime().exec(arrayOf("chmod", "755", driverOut.absolutePath)).waitFor() } catch (_: Throwable) {}
                driverOut.setExecutable(true, false)
                writeCompilerStamp(driverStamp)
                return driverOut
            } catch (_: Throwable) {
                return null
            }
        } catch (_: Throwable) {
            return null
        }
    }

    companion object {
        private const val GAME_CSTRIKE = "cstrike"
            private const val SCRIPT_POLL_MS = 3_000L
    }
}
