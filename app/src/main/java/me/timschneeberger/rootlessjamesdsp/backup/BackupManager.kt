package me.timschneeberger.rootlessjamesdsp.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.hippo.unifile.UniFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.preference.FileLibraryPreference
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.broadcastPresetLoadEvent
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.reloadPreferenceFiles
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import okio.buffer
import okio.gzip
import okio.sink
import okio.source
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupManager(private val context: Context): KoinComponent {
    private val preferences: Preferences.App by inject()
    var job: Job? = null

    /**
     * Create backup file from database
     *
     * @param uri path of Uri
     * @param isAutoBackup backup called from scheduled backup job
     */
    fun createBackup(uri: Uri, isAutoBackup: Boolean): String {
        Timber.d("Creating backup (auto=$isAutoBackup) to $uri")

        var file: UniFile? = null
        try {
            val deviceProfiles = preferences.get<Boolean>(R.string.key_device_profiles_enable)
            val sources = backupSources(deviceProfiles)

            var autoDir: UniFile? = null
            var fingerprint: String? = null
            if (isAutoBackup) {
                fingerprint = BackupFingerprint.of(
                    sources,
                    listOf(BuildConfig.VERSION_CODE.toString(), BuildConfig.FLAVOR, deviceProfiles.toString())
                )
                // Get dir of file and create
                autoDir = UniFile.fromUri(context, uri).createDirectory("automatic")
                    ?: throw Exception("Couldn't create backup folder")

                // The newest backup, when it is the one written for exactly what
                // is there now and is still whole: skip the run. (Port 53100903.)
                runCatching { unchangedBackup(autoDir, uri, fingerprint) }.getOrNull()?.let { last ->
                    Timber.d("Automatic backup skipped: nothing changed since ${last.name}")
                    trimBackups(autoDir, last.name)
                    return last.uri.toString()
                }

                // Create new file to place backup
                file = autoDir.createFile(getBackupFilename())
            } else {
                file = UniFile.fromUri(context, uri)
            }
            file ?: throw Exception("Couldn't create backup file")

            if (!file.isFile) {
                throw IllegalStateException("Failed to get handle on file")
            }

            Tar.Composer(file.openOutputStream().sink().gzip().buffer().outputStream()).use { c ->
                c.metadata = mutableMapOf(
                    META_MIN_VERSION_CODE to BuildConfig.VERSION_CODE.toString(),
                    META_FLAVOR to BuildConfig.FLAVOR,
                    META_IS_BACKUP to true.toString(),
                    META_HAS_DEVICE_PROFILES to deviceProfiles.toString(),
                    META_HAS_APP_STATE to true.toString()
                )

                sources.forEach { c.add(it.file, it.entryPath) }
            }

            if (autoDir != null && fingerprint != null) {
                rememberBackup(uri, fingerprint, file)
                // Old backups go only after the new one is safely on disk
                trimBackups(autoDir, file.name)
            }

            return file.uri.toString()
        } catch (e: Exception) {
            Timber.e(e)
            file?.delete()
            throw e
        }
    }

    /** Every file a backup holds, with the name it has inside the archive. */
    private fun backupSources(deviceProfiles: Boolean): List<BackupFingerprint.Source> {
        val out = mutableListOf<BackupFingerprint.Source>()

        File(context.applicationInfo.dataDir + "/shared_prefs")
            .listFiles()
            ?.filter { it.name.startsWith("dsp_") }
            ?.filter { it.extension == "xml" }
            ?.forEach { out.add(BackupFingerprint.Source("shared_prefs/${it.name}", it)) }

        if (deviceProfiles) {
            File(context.applicationInfo.dataDir + "/files/profiles").let { root ->
                root
                    .walkTopDown()
                    .filter { it.isFile }
                    .forEach { out.add(BackupFingerprint.Source("profiles/${it.toRelativeString(root)}", it)) }
            }
        }

        FileLibraryPreference.types.entries.forEach { entry ->
            File(context.getExternalFilesDir(null), "/${entry.key}")
                .listFiles()
                ?.filter { entry.value.any { ext -> it.absolutePath.endsWith(ext) } }
                ?.forEach { out.add(BackupFingerprint.Source("${entry.key}/${it.name}", it)) }
        }

        out.addAll(appStateSources())
        return out
    }

    private val appStateDir get() = File(context.cacheDir, "backup-app-state")

    private val blocklistDao get() =
        AppBlocklistDatabase.getDatabase(context, CoroutineScope(Dispatchers.IO)).appBlocklistDao()

    /**
     * The app settings and the excluded apps, written as files so they go into
     * the archive (and the unchanged check) like everything else.
     * (Port 18ee32dc.)
     */
    private fun appStateSources(): List<BackupFingerprint.Source> {
        val dir = appStateDir.apply { deleteRecursively(); mkdirs() }
        val out = mutableListOf<BackupFingerprint.Source>()

        val settings = File(dir, "settings.json")
        settings.writeText(AppStateBackup.encodeSettings(
            context.getSharedPreferences(Constants.PREF_APP, Context.MODE_PRIVATE).all,
            AppStateBackup.localKeyNames(context)
        ))
        out.add(BackupFingerprint.Source(AppStateBackup.FILE_SETTINGS, settings))

        runCatching { runBlocking { blocklistDao.getAll().first() } }
            .onFailure { Timber.w(it, "Could not read the excluded apps") }
            .getOrNull()
            ?.let { apps ->
                val excluded = File(dir, "excluded_apps.json")
                excluded.writeText(AppStateBackup.encodeExcludedApps(apps))
                out.add(BackupFingerprint.Source(AppStateBackup.FILE_EXCLUDED_APPS, excluded))
            }
        return out
    }

    private val stateFile get() = context.getSharedPreferences("backup_state", Context.MODE_PRIVATE)

    /**
     * The newest automatic backup, when it is the one written for exactly
     * what is there now and is still whole; null if a new one is due.
     */
    private fun unchangedBackup(dir: UniFile, location: Uri, fingerprint: String): UniFile? {
        val state = stateFile
        if (state.getString("auto_fingerprint", null) != fingerprint) return null
        if (state.getString("auto_location", null) != location.toString()) return null
        val name = state.getString("auto_name", null) ?: return null
        val size = state.getLong("auto_size", -1L)
        if (size <= 0L) return null

        val newest = dir.listFiles { _, filename -> backupRegex.matches(filename) }
            .orEmpty()
            .maxByOrNull { it.name.orEmpty() }
        return newest?.takeIf { it.name == name && it.length() == size }
    }

    private fun rememberBackup(location: Uri, fingerprint: String, written: UniFile) {
        stateFile.edit()
            .putString("auto_fingerprint", fingerprint)
            .putString("auto_location", location.toString())
            .putString("auto_name", written.name)
            .putLong("auto_size", written.length())
            .apply()
    }

    /** Keeps as many of the newest backups as the setting allows; the one just written always stays. */
    private fun trimBackups(dir: UniFile, justWritten: String?) {
        try {
            val keep = preferences.get<String>(R.string.key_backup_maximum).toIntOrNull() ?: 2
            val backups = dir.listFiles { _, filename -> backupRegex.matches(filename) }.orEmpty()
            val remove = BackupFingerprint.expired(backups.mapNotNull { it.name }, keep, justWritten).toSet()
            backups.filter { it.name in remove }.forEach { it.delete() }
        } catch (e: Exception) {
            // The new backup is good; an old one left behind is the lesser problem
            Timber.w(e, "Could not clear older backups")
        }
    }

    fun restoreBackup(uri: Uri, dirty: Boolean) {
        Timber.d("Restoring backup from $uri")

        val staging = File(context.cacheDir, "restore_staging")
        val rollback = File(context.cacheDir, "restore_rollback")
        try {
            context.contentResolver.openInputStream(uri)!!.source().gzip().buffer().inputStream().use { stream ->
                val metadata = Tar.Reader(stream, ::isKnownFile).extract(staging)
                if(metadata == null) {
                    throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_format))
                }

                if(BuildConfig.VERSION_CODE < (metadata[META_MIN_VERSION_CODE]?.toIntOrNull() ?: 0)) {
                    throw UnsupportedOperationException(context.getString(R.string.backup_restore_error_version_too_new))
                }

                // Clean restore: move existing data aside first so a failure
                // mid-restore can roll back instead of leaving the user
                // without their previous settings.
                if(!dirty) {
                    rollback.deleteRecursively()
                    moveExistingDataAside(rollback)
                }

                try {
                    var enableDeviceProfiles = false
                    staging.listFiles()?.forEach { file ->
                        if(file.isDirectory && file.name == "shared_prefs")
                            file.copyRecursively(File(context.applicationInfo.dataDir + "/shared_prefs"), true)
                        else if(file.isDirectory && file.name == "profiles") {
                            enableDeviceProfiles = true
                            file.copyRecursively(
                                File(context.applicationInfo.dataDir + "/files/profiles"),
                                true
                            )
                        }
                        else if(file.isDirectory && file.name in FileLibraryPreference.types.keys) {
                            file.copyRecursively(File(context.getExternalFilesDir(null)!!.absolutePath + "/" + file.name), true)
                        }
                    }

                    // The copied settings files must win over any stale
                    // in-memory preference copy before the cards are rebuilt.
                    // (Port 5fa00815.)
                    restoreAppState(staging, dirty)
                    context.reloadPreferenceFiles()
                    context.broadcastPresetLoadEvent()
                    context.sendLocalBroadcast(Intent(Constants.ACTION_BACKUP_RESTORED))

                    if(enableDeviceProfiles)
                        preferences.set(R.string.key_device_profiles_enable, true)
                } catch (e: Exception) {
                    if(!dirty) {
                        Timber.e(e, "Restore failed; rolling back to previous data")
                        restoreRollbackData(rollback)
                    }
                    throw e
                }
            }
        } finally {
            staging.deleteRecursively()
            rollback.deleteRecursively()
        }
    }

    /** Moves the data a clean restore would overwrite into [rollbackDir]. */
    private fun moveExistingDataAside(rollbackDir: File) {
        val sharedPrefs = File(context.applicationInfo.dataDir, "shared_prefs")
        sharedPrefs.listFiles { file: File ->
            file.name.startsWith("dsp_") && file.extension == "xml"
        }?.forEach { moveToRollback(it, File(rollbackDir, "shared_prefs")) }

        moveToRollback(File(context.applicationInfo.dataDir, "files/profiles"), File(rollbackDir, "profiles"))

        context.getExternalFilesDir(null)?.listFiles()?.forEach {
            moveToRollback(it, File(rollbackDir, "ext"))
        }
    }

    private fun moveToRollback(source: File, rollbackSub: File) {
        if (!source.exists()) return
        val destination = File(rollbackSub, source.name)
        if (source.renameTo(destination)) return
        try {
            // Cross-filesystem fallback (e.g. external storage on adoptable media)
            source.copyRecursively(destination, overwrite = true)
            source.deleteRecursively()
        } catch (e: Exception) {
            Timber.w(e, "Failed to move ${source.absolutePath} aside for rollback")
        }
    }

    /**
     * Puts back the app settings and the excluded apps, when the backup holds
     * them (backups from before they were included do not). A clean restore
     * replaces the excluded apps; a dirty one adds to them. (Port 18ee32dc.)
     */
    private fun restoreAppState(targetFolder: File, dirty: Boolean) {
        File(targetFolder, AppStateBackup.FILE_SETTINGS).takeIf { it.isFile }?.let { file ->
            runCatching {
                val values = AppStateBackup.decodeSettings(file.readText())
                val editor = context.getSharedPreferences(Constants.PREF_APP, Context.MODE_PRIVATE).edit()
                AppStateBackup.applySettings(editor, values, AppStateBackup.localKeyNames(context))
                editor.commit()
                // The schedule follows the restored frequency
                BackupCreatorJob.setupTask(context)
            }.onFailure { Timber.e(it, "Could not restore the app settings") }
        }

        File(targetFolder, AppStateBackup.FILE_EXCLUDED_APPS).takeIf { it.isFile }?.let { file ->
            runCatching {
                // A uid differs between phones; look each app up again and
                // leave out the ones that are not installed here.
                val apps = AppStateBackup.decodeExcludedApps(file.readText()).mapNotNull { app ->
                    val uid = runCatching {
                        context.packageManager.getApplicationInfo(app.packageName!!, 0).uid
                    }.getOrNull() ?: return@mapNotNull null
                    app.copy(uid = uid)
                }
                runBlocking {
                    if (!dirty) blocklistDao.deleteAll()
                    if (apps.isNotEmpty()) blocklistDao.insertAll(*apps.toTypedArray())
                }
            }.onFailure { Timber.e(it, "Could not restore the excluded apps") }
        }
    }

    /** Copies the pre-restore snapshot back into place after a failed restore. */
    private fun restoreRollbackData(rollbackDir: File) {
        File(rollbackDir, "shared_prefs").listFiles()?.forEach {
            it.copyRecursively(File(context.applicationInfo.dataDir, "shared_prefs/${it.name}"), overwrite = true)
        }
        File(rollbackDir, "profiles").listFiles()?.forEach {
            it.copyRecursively(File(context.applicationInfo.dataDir, "files/profiles/${it.name}"), overwrite = true)
        }
        val external = context.getExternalFilesDir(null)
        File(rollbackDir, "ext").listFiles()?.forEach {
            external?.let { dir -> it.copyRecursively(File(dir, it.name), overwrite = true) }
        }
    }

    companion object {
        private val backupRegex = Regex("""jamesdsp_backup_\d+-\d+-\d+_\d+-\d+.tar.gz""")
        private const val META_MIN_VERSION_CODE = "min_version_code"
        private const val META_HAS_APP_STATE = "has_app_state"
        private const val META_FLAVOR = "flavor"
        private const val META_HAS_DEVICE_PROFILES = "has_device_profiles"
        const val META_IS_BACKUP = "is_backup"

        /**
         * Strict allowlist matching the layout [createBackup] produces:
         * `shared_prefs/dsp_*.xml` (flat), any path under `profiles/`, and
         * `<LibraryDir>/<file with known extension>` (flat). Everything else —
         * including `profiles/../../…`-style names — is rejected here and by
         * the canonical-path check in [Tar.Reader.extract].
         */
        internal fun isKnownFile(name: String): Boolean {
            val normalized = name.replace('\\', '/')
            if (normalized.isEmpty() || normalized.startsWith("/")) return false
            // Never allow parent-directory segments under any backup root;
            // Tar.Reader re-checks this, but the allowlist must be exact too.
            if (normalized.split('/').any { it == ".." }) return false

            if (normalized.startsWith("shared_prefs/")) {
                val fileName = normalized.removePrefix("shared_prefs/")
                return fileName.startsWith("dsp_") && fileName.endsWith(".xml") &&
                        !fileName.contains('/')
            }

            if (normalized == "profiles" || normalized.startsWith("profiles/")) {
                return normalized.removePrefix("profiles/").isNotEmpty()
            }

            if (normalized == AppStateBackup.FILE_SETTINGS || normalized == AppStateBackup.FILE_EXCLUDED_APPS)
                return true

            return FileLibraryPreference.types.any { (dir, extensions) ->
                if (normalized == dir) return@any false
                if (!normalized.startsWith("$dir/")) return@any false
                val fileName = normalized.removePrefix("$dir/")
                !fileName.contains('/') && extensions.any { fileName.endsWith(it) }
            }
        }

        fun getBackupFilename(): String {
            val date = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.getDefault()).format(Date())
            return "jamesdsp_backup_$date.tar.gz"
        }
    }
}
