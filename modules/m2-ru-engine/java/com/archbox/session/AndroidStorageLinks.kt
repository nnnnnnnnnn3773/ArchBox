package com.archbox.session

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.annotation.StringRes
import com.archbox.app.R
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths

/** Result of [AndroidStorageLinks.prepareAndroidLink]. */
sealed interface AndroidLinkResult {
    /** Symlink did not exist and was created. */
    object Created : AndroidLinkResult

    /** Symlink already existed and points at the expected guest target. */
    object AlreadyCorrect : AndroidLinkResult

    /** A stale symlink pointing elsewhere was replaced. */
    object RecreatedStaleLink : AndroidLinkResult

    /**
     * A real file/directory (not a symlink) occupies the link path.
     * Nothing was deleted or modified — the caller must resolve this.
     */
    data class Conflict(val path: File) : AndroidLinkResult

    /**
     * Symlink creation failed (e.g. filesystem without symlink support).
     * [error] is the EN fallback (unchanged); [errorRes]/[errorArgs] carry
     * the localizable form when the failure originated here (`0` = pass-through).
     */
    data class Failed(
        val path: File,
        val error: String,
        @StringRes val errorRes: Int = 0,
        val errorArgs: List<Any?> = emptyList(),
    ) : AndroidLinkResult
}

/**
 * Prepares `~/Android` inside the guest home as a symlink to
 * `/storage/emulated/0` (the shared external storage root as seen by
 * guest processes) and provides the host permission checks/helpers the
 * guest needs to actually read through it.
 *
 * The symlink target is stored verbatim as a *guest* path: it is not
 * resolved or validated on the host. The native launcher resolves it
 * inside the guest view (rootfs + bind of /storage/emulated/0).
 * Creation happens in the app-private rootfs (internal storage), which
 * supports symlinks; if a build reports [AndroidLinkResult.Failed]
 * (e.g. EPERM on an exotic mount), fall back to a native bind-mount in
 * the launcher instead of forcing this path.
 */
object AndroidStorageLinks {

    /** Guest-absolute target of the `~/Android` symlink. */
    const val EXTERNAL_STORAGE_GUEST_PATH = "/storage/emulated/0"

    const val ANDROID_LINK_NAME = "Android"

    const val PERMISSION_READ_EXTERNAL_STORAGE = "android.permission.READ_EXTERNAL_STORAGE"

    /** Host-side guest home; mirrors GuestEnv.homeOnHost(). Keep normalization in sync. */
    fun guestHomeOnHost(rootfs: File, homeInsideGuest: String = GuestEnv.DEFAULT_HOME_INSIDE_GUEST): File {
        val normalized = homeInsideGuest.trim().trimStart('/', '\\')
        return if (normalized.isEmpty()) rootfs else File(rootfs, normalized)
    }

    fun androidLinkPath(
        rootfs: File,
        homeInsideGuest: String = GuestEnv.DEFAULT_HOME_INSIDE_GUEST,
    ): File = File(guestHomeOnHost(rootfs, homeInsideGuest), ANDROID_LINK_NAME)

    /**
     * Idempotently ensures `<guest-home>/Android` is a symlink to
     * [EXTERNAL_STORAGE_GUEST_PATH]. Creates the guest home directories
     * when missing. Never deletes a real file/directory: that yields
     * [AndroidLinkResult.Conflict] instead. A pre-existing symlink to a
     * different target is replaced ([AndroidLinkResult.RecreatedStaleLink]).
     */
    fun prepareAndroidLink(
        rootfs: File,
        homeInsideGuest: String = GuestEnv.DEFAULT_HOME_INSIDE_GUEST,
    ): AndroidLinkResult {
        val home = guestHomeOnHost(rootfs, homeInsideGuest)
        val link = File(home, ANDROID_LINK_NAME)
        val target = Paths.get(EXTERNAL_STORAGE_GUEST_PATH)
        return try {
            if (Files.isSymbolicLink(link.toPath())) {
                val existing = Files.readSymbolicLink(link.toPath()).toString()
                if (existing == EXTERNAL_STORAGE_GUEST_PATH) {
                    AndroidLinkResult.AlreadyCorrect
                } else {
                    Files.delete(link.toPath())
                    Files.createSymbolicLink(link.toPath(), target)
                    AndroidLinkResult.RecreatedStaleLink
                }
            } else if (link.exists()) {
                AndroidLinkResult.Conflict(link)
            } else {
                if (!home.exists()) {
                    home.mkdirs()
                    if (!home.exists()) {
                        return AndroidLinkResult.Failed(
                            link,
                            "could not create guest home: $home",
                            errorRes = R.string.engine_storage_home_create_failed,
                            errorArgs = listOf(home.toString()),
                        )
                    }
                }
                Files.createSymbolicLink(link.toPath(), target)
                AndroidLinkResult.Created
            }
        } catch (e: IOException) {
            AndroidLinkResult.Failed(link, e.message ?: e.javaClass.simpleName)
        } catch (e: SecurityException) {
            AndroidLinkResult.Failed(link, e.message ?: e.javaClass.simpleName)
        }
    }

    // ---- Host permission helpers -------------------------------------------

    /**
     * True when this app has been granted All Files Access
     * (Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, API 30+).
     * Below API 30 there is no such concept, so this degrades to the
     * legacy READ_EXTERNAL_STORAGE grant — that is the maximum any app
     * could hold there.
     */
    @SuppressLint("InlinedApi")
    fun hasAllFilesAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            hasLegacyExternalStoragePermission(context)
        }
    }

    /**
     * True when READ_EXTERNAL_MEDIA (API 33+) / READ_EXTERNAL_STORAGE
     * (below) is granted. Note: on API 33+, scoped storage means this
     * alone does not expose arbitrary paths under /storage/emulated/0 to
     * the guest — prefer All Files Access when the user opts in.
     */
    fun hasReadMediaPermission(context: Context): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            "android.permission.READ_EXTERNAL_MEDIA"
        } else {
            PERMISSION_READ_EXTERNAL_STORAGE
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    fun hasLegacyExternalStoragePermission(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION_READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Runtime permissions to request for media read access on this API level. */
    fun readMediaPermissionsToRequest(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf("android.permission.READ_EXTERNAL_MEDIA")
        } else {
            arrayOf(PERMISSION_READ_EXTERNAL_STORAGE)
        }

    /**
     * Intent for the All Files Access settings screen scoped to this app
     * (API 30+); below that, the app-details screen as a graceful fallback.
     * Pair with [openAllFilesAccessSettings] or start it from an Activity
     * result flow so you can re-check [hasAllFilesAccess] on return.
     */
    @SuppressLint("InlinedApi")
    fun allFilesAccessIntent(context: Context): Intent {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        }
        return intent.setData(Uri.parse("package:${context.packageName}"))
    }

    /** Opens [allFilesAccessIntent]; returns false if no activity handles it. */
    fun openAllFilesAccessSettings(context: Context): Boolean = try {
        val intent = allFilesAccessIntent(context)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
