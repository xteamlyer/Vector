package org.matrix.vector.daemon.data

import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SELinux
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import hidden.HiddenApiBridge
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import org.lsposed.lspd.models.PreLoadedApk
import org.matrix.vector.daemon.BuildConfig
import org.matrix.vector.daemon.utils.ObfuscationManager

private const val TAG = "VectorFileSystem"
private const val PRIVATE_FILE_MODE = 0x180 // 0600
private const val PRIVATE_DIR_MODE = 0x1C0 // 0700
private const val SYSTEM_FILE_CONTEXT = "u:object_r:system_file:s0"
private const val FRAMEWORK_API_VERSION = 102
private const val MIN_SUPPORTED_MODERN_MODULE_API = 101
private const val LEGACY_MAX_API_VERSION = 94

private enum class ModuleLoadStrategy {
  LEGACY,
  MODERN,
  UNSUPPORTED,
}

private data class ModuleApiVersions(
    val minApiVersion: Int,
    val targetApiVersion: Int,
)

object FileSystem {
  val basePath: Path = Paths.get("/data/adb/lspd")
  val logDirPath: Path = basePath.resolve("log")
  val oldLogDirPath: Path = basePath.resolve("log.old")
  val modulePath: Path = basePath.resolve("modules")
  val socketPath: Path = basePath.resolve(".cli_sock")
  val daemonApkPath: Path = Paths.get(System.getProperty("java.class.path", ""))
  val managerApkPath: Path = daemonApkPath.parent.resolve("manager.apk")
  val configDirPath: Path = basePath.resolve("config")
  val dbPath: File = configDirPath.resolve("modules_config.db").toFile()

  @Volatile private var preloadDex: SharedMemory? = null

  private val formatter = DateTimeFormatter.ISO_LOCAL_DATE_TIME.withZone(ZoneId.systemDefault())
  private val lockPath: Path = basePath.resolve("lock")

  init {
    runCatching {
          Files.createDirectories(basePath)
          Os.chmod(basePath.toString(), PRIVATE_DIR_MODE)
          SELinux.setFileContext(basePath.toString(), SYSTEM_FILE_CONTEXT)
          Files.createDirectories(configDirPath)
        }
        .onFailure { Log.e(TAG, "Failed to initialize directories", it) }
    ensureManagerApkLabel()
  }

  /**
   * Reasserts the installer label on manager.apk when /data/adb has been restorecon'd.
   *
   * The manager APK is transferred as a file descriptor to the parasitic shell host (and to an
   * installed Manager during self-update), so SELinux checks the receiver's ability to read the
   * file. A system-image update can relabel the module tree back to adb_data_file even though the
   * daemon itself remains able to open it as root. Holding manager.apk at system_file keeps the
   * Binder FD transfer readable by shell/app domains without changing the SR metadata labels.
   */
  private fun ensureManagerApkLabel() {
    if (!managerApkPath.exists()) return
    val path = managerApkPath.toString()
    runCatching {
          if (SELinux.getFileContext(path) == SYSTEM_FILE_CONTEXT) return@runCatching
          if (!SELinux.setFileContext(path, SYSTEM_FILE_CONTEXT)) {
            Log.w(TAG, "Failed to relabel $path as $SYSTEM_FILE_CONTEXT")
          }
        }
        .onFailure { Log.e(TAG, "Failed to relabel $path", it) }
  }

  fun setupCli(): String {
    val cliSource = daemonApkPath.parent.resolve("cli").toFile()
    val cliDest = basePath.resolve("cli").toFile()
    if (cliSource.exists()) {
      runCatching {
            cliSource.copyTo(cliDest, overwrite = true)
            Os.chmod(cliDest.absolutePath, "700".toInt(8))
          }
          .onFailure { Log.e(TAG, "Failed to deploy CLI script", it) }
    }

    val cliSocket: String = socketPath.toString()
    cleanupSocketFile(cliSocket)

    return cliSocket
  }

  fun cleanupSocketFile(path: String) {
    runCatching {
          val socketFile = File(path)
          if (socketFile.exists()) {
            Log.d(TAG, "Existing socket $path deleted")
            socketFile.delete()
          }
        }
        .onFailure { Log.w(TAG, "Failed to cleanup stale socket $path", it) }
  }

  /** Tries to lock the daemon lockfile. Returns false if another daemon is running. */
  fun tryLock(): Boolean {
    return runCatching {
          preparePrivateFile(lockPath)
          val channel =
              FileChannel.open(lockPath, setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE))
          var retained = false
          try {
            val lock = channel.tryLock() ?: return@runCatching false
            if (!lock.isValid) return@runCatching false

            // The VM retains the hook and its captured references even in an R8 release build.
            Runtime.getRuntime()
                .addShutdownHook(
                    Thread {
                      runCatching { lock.release() }
                      runCatching { channel.close() }
                    })
            retained = true
            true
          } finally {
            if (!retained) channel.close()
          }
        }
        .getOrDefault(false)
  }

  /** Clears all special file attributes (like immutable) on a directory. */
  fun chattr0(path: Path): Boolean {
    return runCatching {
          val fd = Os.open(path.toString(), OsConstants.O_RDONLY, 0)
          // 0x40086602 for 64-bit, 0x40046602 for 32-bit (FS_IOC_SETFLAGS)
          val req = if (Process.is64Bit()) 0x40086602 else 0x40046602
          HiddenApiBridge.Os_ioctlInt(fd, req, 0)
          Os.close(fd)
          true
        }
        .recover { e -> if (e is ErrnoException && e.errno == OsConstants.ENOTSUP) true else false }
        .getOrDefault(false)
  }

  /** Recursively sets SELinux context. Crucial for modules to read their data. */
  fun setSelinuxContextRecursive(path: Path, context: String) {
    runCatching {
          SELinux.setFileContext(path.toString(), context)
          if (path.isDirectory()) {
            Files.list(path).use { stream ->
              stream.forEach { setSelinuxContextRecursive(it, context) }
            }
          }
        }
        .onFailure { Log.e(TAG, "Failed to set SELinux context for $path", it) }
  }

  /**
   * Lazily loads resources from the daemon's APK path via reflection. This allows FakeContext to
   * access strings/drawables without a real application context.
   */
  val resources: Resources by lazy {
    val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
    val addAssetPath =
        AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java).apply {
          isAccessible = true
        }
    addAssetPath.invoke(am, daemonApkPath.toString())
    @Suppress("DEPRECATION") Resources(am, null, null)
  }

  /** Loads a single DEX file into SharedMemory, optionally applying obfuscation. */
  private fun readDex(inputStream: InputStream, size: Long, obfuscate: Boolean): SharedMemory {
    require(size in 1..Int.MAX_VALUE) { "Invalid dex size: $size" }

    var memory = SharedMemory.create(null, size.toInt())
    try {
      val byteBuffer = memory.mapReadWrite()
      try {
        Channels.newChannel(inputStream).use { channel ->
          while (byteBuffer.hasRemaining()) {
            if (channel.read(byteBuffer) < 0) {
              throw java.io.EOFException("Unexpected EOF while reading dex")
            }
          }
        }
      } finally {
        SharedMemory.unmap(byteBuffer)
      }

      if (obfuscate) {
        val newMemory = ObfuscationManager.obfuscateDex(memory)
        if (memory !== newMemory) {
          memory.close()
          memory = newMemory
        }
      }
      memory.setProtect(OsConstants.PROT_READ)
      return memory
    } catch (t: Throwable) {
      memory.close()
      throw t
    }
  }

  /** Parses the module APK, extracts init lists, and loads DEXes into SharedMemory. */
  fun loadModule(
      apkPath: String,
      obfuscate: Boolean,
      fallbackMinApiVersion: Int = 0,
  ): PreLoadedApk? {
    val file = File(apkPath)
    if (!file.exists()) return null

    val preLoadedApk = PreLoadedApk()
    val preLoadedDexes = mutableListOf<SharedMemory>()
    val moduleClassNames = mutableListOf<String>()
    val moduleLibraryNames = mutableListOf<String>()
    var isLegacy = false

    runCatching {
          ZipFile(file).use { zip ->
            val apiVersions = readModuleApiVersions(zip, fallbackMinApiVersion)
            val hasModernEntry =
                zip.getEntry("META-INF/xposed/java_init.list") != null ||
                    zip.getEntry("META-INF/xposed/native_init.list") != null
            val hasLegacyEntry =
                zip.getEntry("assets/xposed_init") != null ||
                    zip.getEntry("assets/native_init") != null

            val strategy =
                determineModuleLoadStrategy(apiVersions, hasModernEntry, hasLegacyEntry)

            when (strategy) {
              ModuleLoadStrategy.MODERN -> {
                isLegacy = false
                readZipList(zip, "META-INF/xposed/java_init.list", moduleClassNames)
                readZipList(zip, "META-INF/xposed/native_init.list", moduleLibraryNames)
              }
              ModuleLoadStrategy.LEGACY -> {
                isLegacy = true
                readZipList(zip, "assets/xposed_init", moduleClassNames)
                readZipList(zip, "assets/native_init", moduleLibraryNames)
              }
              ModuleLoadStrategy.UNSUPPORTED -> {
                Log.w(TAG, "Module $apkPath uses an unsupported Xposed API version.")
                return null
              }
            }

            if (moduleClassNames.isEmpty()) return null

            // Read DEX files
            var secondary = 1
            while (true) {
              val entryName = if (secondary == 1) "classes.dex" else "classes$secondary.dex"
              val dexEntry = zip.getEntry(entryName) ?: break
              zip.getInputStream(dexEntry).use {
                preLoadedDexes.add(readDex(it, dexEntry.size, obfuscate))
              }
              secondary++
            }
          }
        }
        .onFailure {
          Log.e(TAG, "Failed to load module $apkPath", it)
          return null
        }

    if (preLoadedDexes.isEmpty()) return null

    // Apply obfuscation
    if (obfuscate) {
      val signatures = ObfuscationManager.getSignatures()
      for (i in moduleClassNames.indices) {
        val s = moduleClassNames[i]
        signatures.entries
            .firstOrNull { s.startsWith(it.key) }
            ?.let { moduleClassNames[i] = s.replace(it.key, it.value) }
      }
    }

    preLoadedApk.apply {
      this.preLoadedDexes = preLoadedDexes
      this.moduleClassNames = moduleClassNames
      this.moduleLibraryNames = moduleLibraryNames
      this.legacy = isLegacy
    }

    return preLoadedApk
  }

  private fun readModuleApiVersions(
      zip: ZipFile,
      fallbackMinApiVersion: Int,
  ): ModuleApiVersions {
    val props = Properties()
    zip.getEntry("META-INF/xposed/module.prop")?.let { entry ->
      zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { props.load(it) }
    }

    val minApiVersion =
        props.getProperty("minApiVersion")?.trim()?.toIntOrNull() ?: fallbackMinApiVersion
    val targetApiVersion =
        props.getProperty("targetApiVersion")?.trim()?.toIntOrNull() ?: minApiVersion
    return ModuleApiVersions(minApiVersion, targetApiVersion)
  }

  private fun determineModuleLoadStrategy(
      apiVersions: ModuleApiVersions,
      hasModernEntry: Boolean,
      hasLegacyEntry: Boolean,
  ): ModuleLoadStrategy {
    return when {
      hasModernEntry &&
          apiVersions.minApiVersion <= FRAMEWORK_API_VERSION &&
          apiVersions.targetApiVersion in
              MIN_SUPPORTED_MODERN_MODULE_API..FRAMEWORK_API_VERSION -> ModuleLoadStrategy.MODERN
      hasLegacyEntry && apiVersions.minApiVersion <= LEGACY_MAX_API_VERSION ->
          ModuleLoadStrategy.LEGACY
      else -> ModuleLoadStrategy.UNSUPPORTED
    }
  }

  private fun readZipList(zip: ZipFile, name: String, dest: MutableList<String>) {
    zip.getEntry(name)?.let { entry ->
      zip.getInputStream(entry).bufferedReader().useLines { lines ->
        lines
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { dest.add(it) }
      }
    }
  }

  /** Safely creates the log directory. If a file exists with the same name, it deletes it first. */
  private fun createLogDirPath() {
    if (!Files.isDirectory(logDirPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      logDirPath.toFile().deleteRecursively()
    }
    Files.createDirectories(logDirPath)
  }

  /**
   * Rotates the log directory by clearing file attributes (chattr 0), deleting the old backup, and
   * renaming the current log directory to the backup.
   */
  fun moveLogDir() {
    runCatching {
          if (Files.exists(logDirPath)) {
            if (chattr0(logDirPath)) {
              // Kotlin's deleteRecursively replaces the verbose Java SimpleFileVisitor
              oldLogDirPath.toFile().deleteRecursively()
              Files.move(logDirPath, oldLogDirPath)
            }
          }
          Files.createDirectories(logDirPath)
        }
        .onFailure { Log.e(TAG, "Failed to move log directory", it) }
  }

  fun getPropsPath(): File {
    createLogDirPath()
    return logDirPath.resolve("props.txt").toFile()
  }

  fun getKmsgPath(): File {
    createLogDirPath()
    return logDirPath.resolve("kmsg.log").toFile()
  }

  @Synchronized
  fun getPreloadDex(obfuscate: Boolean): SharedMemory? {
    if (preloadDex == null) {
      runCatching {
            val preloadFile = File("framework/lspd.dex")
            FileInputStream(preloadFile).use {
              preloadDex = readDex(it, preloadFile.length(), obfuscate)
            }
          }
          .onFailure { Log.e(TAG, "Failed to load framework dex", it) }
    }
    return preloadDex
  }

  fun ensureModuleFilePath(path: String?) {
    if (path == null || path.contains(File.separatorChar) || path == "." || path == "..") {
      throw RemoteException("Invalid path: $path")
    }
  }

  fun resolveModuleDir(packageName: String, dir: String, userId: Int, uid: Int): Path {
    val path = modulePath.resolve(userId.toString()).resolve(packageName).resolve(dir).normalize()
    path.toFile().mkdirs()

    if (SELinux.getFileContext(path.toString()) != "u:object_r:xposed_data:s0") {
      runCatching {
            setSelinuxContextRecursive(path, "u:object_r:xposed_data:s0")
            if (uid != -1) Os.chown(path.toString(), uid, uid)
            Os.chmod(path.toString(), "755".toInt(8))
          }
          .onFailure { throw RemoteException("Failed to set SELinux context: ${it.message}") }
    }
    return path
  }

  fun toGlobalNamespace(path: String): File {
    return if (path.startsWith("/")) File("/proc/1/root", path) else File("/proc/1/root/$path")
  }

  fun getLogs(zipFd: ParcelFileDescriptor) {
    runCatching {
          ZipOutputStream(java.io.FileOutputStream(zipFd.fileDescriptor)).use { os ->
            val comment =
                "Vector ${BuildConfig.BUILD_TYPE} ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            os.setComment(comment)
            os.setLevel(java.util.zip.Deflater.BEST_COMPRESSION)

            fun addFile(name: String, file: File) {
              if (!file.exists() || !file.isFile) return
              runCatching {
                    os.putNextEntry(ZipEntry(name))
                    file.inputStream().use { it.copyTo(os) }
                    os.closeEntry()
                  }
                  .onFailure { Log.e(TAG, "Failed to export $file as $name", it) }
            }

            fun addDir(basePath: String, dir: File) {
              if (!dir.exists() || !dir.isDirectory) return
              dir.walkTopDown()
                  .filter { it.isFile }
                  .forEach { file ->
                    val relativePath = dir.toPath().relativize(file.toPath()).toString()
                    val entryName =
                        if (basePath.isEmpty()) relativePath else "$basePath/$relativePath"
                    addFile(entryName, file)
                  }
            }

            fun addProcOutput(name: String, vararg cmd: String) {
              runCatching {
                val proc = ProcessBuilder(*cmd).start()
                os.putNextEntry(ZipEntry(name))
                proc.inputStream.use { it.copyTo(os) }
                os.closeEntry()
              }
            }

            // Gather system crash traces
            addDir("tombstones", File("/data/tombstones"))
            addDir("anr", File("/data/anr"))
            addDir(
                "crash_shell",
                File("/data/data/${BuildConfig.MANAGER_INJECTED_PKG_NAME}/cache/crash"))
            addDir(
                "crash_manager",
                File("/data/data/${BuildConfig.DEFAULT_MANAGER_PACKAGE_NAME}/cache/crash"))

            // Gather system logs directly via shell
            addProcOutput("full.log", "logcat", "-b", "all", "-d")
            addProcOutput("dmesg.log", "dmesg")

            // Gather system module states safely
            val magiskDataDir = File("/data/adb/modules")
            if (magiskDataDir.exists() && magiskDataDir.isDirectory) {
              magiskDataDir.listFiles()?.forEach { moduleDir ->
                val modName = moduleDir.name
                listOf("module.prop", "remove", "disable", "update", "sepolicy.rule").forEach {
                  addFile("modules/$modName/$it", File(moduleDir, it))
                }
              }
            }

            // Gather memory/mount info for daemon and caller
            val proc = File("/proc")
            arrayOf("self", Binder.getCallingPid().toString()).forEach { pid ->
              val pidPath = File(proc, pid)
              listOf("maps", "mountinfo", "status").forEach {
                addFile("proc/$pid/$it", File(pidPath, it))
              }
            }

            // Gather Database and Scopes
            addFile("modules_config.db", dbPath)
            runCatching {
                  val scopes = ConfigCache.state.scopes
                  Log.d(TAG, "Exporting scopes for ${scopes.size} targets")
                  os.putNextEntry(ZipEntry("scopes.txt"))
                  scopes.forEach { (scope, modules) ->
                    os.write("${scope.processName}/${scope.uid}\n".toByteArray())
                    modules.forEach { mod ->
                      os.write("\t${mod.packageName}\n".toByteArray())
                      mod.file?.moduleClassNames?.forEach { cn ->
                        os.write("\t\t$cn\n".toByteArray())
                      }
                      mod.file?.moduleLibraryNames?.forEach { ln ->
                        os.write("\t\t$ln\n".toByteArray())
                      }
                    }
                  }
                  os.closeEntry()
                }
                .onFailure { Log.e(TAG, "Failed to export module scopes", it) }

            // Gather daemon logs
            addDir("log", logDirPath.toFile())
            addDir("log.old", oldLogDirPath.toFile())
          }
        }
        .onFailure { Log.e(TAG, "Failed to export logs", it) }
        .also { runCatching { zipFd.close() } }
  }

  private fun getNewLogFileName(prefix: String): String {
    return "${prefix}_${formatter.format(Instant.now())}.log"
  }

  fun getNewVerboseLogPath(): File {
    createLogDirPath()
    return logDirPath.resolve(getNewLogFileName("verbose")).toFile()
  }

  fun getNewModulesLogPath(): File {
    createLogDirPath()
    return logDirPath.resolve(getNewLogFileName("modules")).toFile()
  }

  private fun preparePrivateFile(path: Path) {
    runCatching {
          val parent = path.parent
          if (parent != null && !parent.exists()) {
            Files.createDirectories(parent)
            Os.chmod(parent.toString(), PRIVATE_DIR_MODE)
            SELinux.setFileContext(parent.toString(), SYSTEM_FILE_CONTEXT)
          }

          val file = path.toFile()
          if (!file.exists()) {
            file.createNewFile()
          }

          Os.chmod(path.toString(), PRIVATE_FILE_MODE)
          if (SELinux.getFileContext(path.toString()) != SYSTEM_FILE_CONTEXT) {
            SELinux.setFileContext(path.toString(), SYSTEM_FILE_CONTEXT)
          }
        }
        .onFailure { Log.w(TAG, "Failed to prepare private file $path", it) }
  }
}
