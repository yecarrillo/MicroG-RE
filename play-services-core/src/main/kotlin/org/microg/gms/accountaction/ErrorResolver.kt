package org.microg.gms.accountaction

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.common.Constants
import org.microg.gms.cryptauth.isLockscreenConfigured
import org.microg.gms.cryptauth.sendDeviceScreenlockState
import org.microg.gms.gcm.GcmDatabase
import org.microg.gms.gcm.GcmPrefs
import org.microg.gms.settings.SettingsContract
import java.io.IOException


/**
 * High-level resolution: tell server that user has configured a lock screen
 */
const val DEVICE_MANAGEMENT_SCREENLOCK_REQUIRED = "DeviceManagementScreenlockRequired"

/**
 * Indicates that the user is using an enterprise account that is set up to use Advanced
 * device management features, for which it is required to install a device manager.
 * This is not supported by microG.
 */
const val DEVICE_MANAGEMENT_REQUIRED = "DeviceManagementRequired"

/**
 * Indicates that the user is using an enterprise account that is set up to use Advanced
 * device management features, for which it is required to install a device manager,
 * and that the device also needs manual admin approval.
 * This is not supported by microG.
 */
const val DEVICE_MANAGEMENT_ADMIN_PENDING_APPROVAL = "DeviceManagementAdminPendingApproval"

/**
 * Indicates that the user's account requires third-party device management or supervision
 * (for example, a Google Family Link supervised account with ErrorCode=SupervisionDM).
 * This is not supported by microG.
 */
const val THIRD_PARTY_DEVICE_MANAGEMENT_REQUIRED = "ThirdPartyDeviceManagementRequired"

const val ERROR_CODE_SUPERVISION_DM = "SupervisionDM"

/**
 * Indicates that the token stored on the device is no longer valid.
 */
const val BAD_AUTHENTICATION = "BadAuthentication"

const val SERVER_ERROR = "Error 500"

const val TAG = "GmsAccountErrorResolve"

data class AuthErrorDetails(val error: String?, val errorCode: String?)

/**
 * Extracts `Error` and `ErrorCode` values from a key-value auth error response body.
 */
fun parseAuthErrorResponse(message: String): AuthErrorDetails {
    var error: String? = null
    var errorCode: String? = null
    for (rawLine in message.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty()) continue
        val parts = line.split("=", limit = 2)
        if (parts.size == 2) {
            val key = parts[0].trim()
            val value = parts[1].trim()
            when (key) {
                "Error" -> if (error == null && value.isNotEmpty()) error = value
                "ErrorCode" -> if (errorCode == null && value.isNotEmpty()) errorCode = value
            }
        }
    }
    return AuthErrorDetails(error, errorCode)
}

/**
 * Limits cryptauth sync keys calls, as apps keep requesting tokens while the server keeps
 * rejecting them, which would otherwise loop until the server rate limits us.
 */
private object CryptAuthAttempts {
    private const val MAX_ATTEMPTS = 3
    private const val WINDOW_MILLIS = 60 * 60 * 1000L

    private val attempts = mutableMapOf<String, MutableList<Long>>()

    @Synchronized
    fun tryAcquire(accountName: String): Boolean {
        val now = System.currentTimeMillis()
        val recent = attempts.getOrPut(accountName) { mutableListOf() }
        recent.removeAll { now - it > WINDOW_MILLIS }
        if (recent.size >= MAX_ATTEMPTS) return false
        recent.add(now)
        return true
    }
}

/**
 * Caches recent unresolvable auth errors per account to stop tight client retry loops
 * from hammering Google's auth endpoint and to rate-limit user notifications.
 */
internal object NoResolutionState {
    const val BACKOFF_WINDOW_MILLIS = 5 * 60 * 1000L
    const val NOTIFICATION_COOLDOWN_MILLIS = 24 * 60 * 60 * 1000L

    internal data class Entry(
        val rawMessage: String,
        val errorName: String,
        val reason: NoResolutionReason,
        val recordedAtMillis: Long
    )

    private val entries = mutableMapOf<String, Entry>()
    private val lastNotifiedAt = mutableMapOf<String, Long>()

    @Synchronized
    fun recordFailure(
        accountName: String,
        rawMessage: String,
        errorName: String,
        reason: NoResolutionReason,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val existing = entries[accountName]
        if (existing != null &&
            existing.rawMessage == rawMessage &&
            nowMillis >= existing.recordedAtMillis &&
            nowMillis - existing.recordedAtMillis < BACKOFF_WINDOW_MILLIS
        ) {
            return
        }
        entries[accountName] = Entry(rawMessage, errorName, reason, nowMillis)
    }

    @Synchronized
    fun getActiveFailure(
        accountName: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Entry? {
        val entry = entries[accountName] ?: return null
        if (nowMillis < entry.recordedAtMillis || nowMillis - entry.recordedAtMillis >= BACKOFF_WINDOW_MILLIS) {
            entries.remove(accountName)
            return null
        }
        return entry
    }

    @Synchronized
    fun shouldNotify(
        accountName: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val last = lastNotifiedAt[accountName]
        if (last != null && nowMillis >= last && nowMillis - last < NOTIFICATION_COOLDOWN_MILLIS) {
            return false
        }
        lastNotifiedAt[accountName] = nowMillis
        return true
    }

    @Synchronized
    fun clear(accountName: String) {
        entries.remove(accountName)
        lastNotifiedAt.remove(accountName)
    }
}

fun recordNoResolutionFailure(
    accountName: String,
    rawMessage: String,
    errorName: String,
    reason: NoResolutionReason
) {
    NoResolutionState.recordFailure(accountName, rawMessage, errorName, reason)
}

fun getActiveNoResolutionRawMessage(accountName: String): String? =
    NoResolutionState.getActiveFailure(accountName)?.rawMessage

fun clearNoResolutionState(accountName: String) {
    NoResolutionState.clear(accountName)
}

/**
 * @return `null` if it is unknown how to resolve the problem, an
 * appropriate `Resolution` otherwise
 */
fun Context.resolveAuthErrorMessage(s: String): Resolution? {
    val details = parseAuthErrorResponse(s)
    val errorName = details.error ?: s.trim()
    val resolution = resolveAuthErrorDetails(errorName, details.errorCode, s)
    val codeSuffix = details.errorCode?.let { " (errorCode=$it)" } ?: ""
    Log.d(TAG, "Error was: $errorName$codeSuffix. Diagnosis: $resolution.")
    return resolution
}

internal fun Context.resolveAuthErrorDetails(
    errorName: String,
    errorCode: String?,
    rawMessage: String = errorName
): Resolution? = if (rawMessage.contains(SERVER_ERROR)) {
    Reauthenticate
} else when (errorName) {
    DEVICE_MANAGEMENT_SCREENLOCK_REQUIRED -> listOf(
        Requirement.ENABLE_CHECKIN,
        Requirement.ENABLE_GCM,
        Requirement.ALLOW_MICROG_GCM,
        Requirement.ENABLE_LOCKSCREEN
    )
        .associateWith { checkRequirementSatisfied(it) }
        .filterValues { satisfied -> !satisfied }.let {
            if (it.isEmpty()) {
                // all requirements are satisfied, crypt auth sync keys can be run
                CryptAuthSyncKeys
            } else {
                // prompt user to satisfy missing requirements
                UserSatisfyRequirements(it.keys)
            }
        }

    DEVICE_MANAGEMENT_ADMIN_PENDING_APPROVAL, DEVICE_MANAGEMENT_REQUIRED ->
        NoResolution(NoResolutionReason.ADVANCED_DEVICE_MANAGEMENT_NOT_SUPPORTED)

    THIRD_PARTY_DEVICE_MANAGEMENT_REQUIRED ->
        if (errorCode == ERROR_CODE_SUPERVISION_DM) {
            NoResolution(NoResolutionReason.SUPERVISION_DEVICE_MANAGEMENT_NOT_SUPPORTED)
        } else {
            NoResolution(NoResolutionReason.THIRD_PARTY_DEVICE_MANAGEMENT_NOT_SUPPORTED)
        }

    BAD_AUTHENTICATION -> Reauthenticate

    else -> null
}

fun Context.checkRequirementSatisfied(requirement: Requirement): Boolean = when (requirement) {
    Requirement.ENABLE_CHECKIN -> isCheckinEnabled()
    Requirement.ENABLE_GCM -> isGcmEnabled()
    Requirement.ALLOW_MICROG_GCM -> isMicrogAppGcmAllowed()
    Requirement.ENABLE_LOCKSCREEN -> isLockscreenConfigured()
}

fun Context.isCheckinEnabled(): Boolean {
    val settingsProjection = arrayOf(
        SettingsContract.CheckIn.ENABLED,
        SettingsContract.CheckIn.LAST_CHECK_IN
    )
    return SettingsContract.getSettings(this, SettingsContract.CheckIn.getContentUri(this), settingsProjection) { cursor ->
        val checkInEnabled = cursor.getInt(0) != 0
        val lastCheckIn = cursor.getLong(1)

        // user is also asked to enable checkin if there had never been a successful checkin (network errors?)
        lastCheckIn > 0 && checkInEnabled
    }
}

fun Context.isGcmEnabled(): Boolean = GcmPrefs.get(this).isEnabled

fun Context.isMicrogAppGcmAllowed(): Boolean {
    val gcmPrefs = GcmPrefs.get(this)
    val gcmDatabaseEntry = GcmDatabase(this).use {
        it.getApp(Constants.GMS_PACKAGE_NAME)
    }
    return !(gcmDatabaseEntry != null &&
            !gcmDatabaseEntry.allowRegister ||
            gcmDatabaseEntry == null &&
            gcmPrefs.confirmNewApps)

}

fun <T> Resolution.initiateFromBackgroundBlocking(context: Context, account: Account, retryFunction: RetryFunction<T>): T? {
    when (this) {
        CryptAuthSyncKeys -> {
            if (!CryptAuthAttempts.tryAcquire(account.name)) {
                Log.w(TAG, "Not performing cryptauth sync keys call, too many attempts recently.")
                return null
            }
            Log.d(TAG, "Resolving account error by performing cryptauth sync keys call.")
            runBlocking {
                context.sendDeviceScreenlockState(account)
            }
            return retryFunction.run()
        }
        is NoResolution -> {
            handleNoResolution(context, account, this)
            return null
        }
        is UserSatisfyRequirements -> {
            Log.w(TAG, "User intervention required! You need to ${actions.joinToString(", ")}.")
            if (SDK_INT >= 21) {
                context.sendAccountActionNotification(account, this)
            }
            return null
        }
        Reauthenticate -> {
            Log.w(TAG, "Your account credentials have expired! Please remove the account, then sign in again.")
            if (SDK_INT >= 21) {
                context.sendAccountReAuthNotification(account)
            }
            return null
        }
    }
}

fun <T> Resolution.initiateFromForegroundBlocking(context: Context, account: Account, retryFunction: RetryFunction<T>): T? {
    when (this) {
        CryptAuthSyncKeys -> {
            if (!CryptAuthAttempts.tryAcquire(account.name)) {
                Log.w(TAG, "Not performing cryptauth sync keys call, too many attempts recently.")
                return null
            }
            Log.d(TAG, "Resolving account error by performing cryptauth sync keys call.")
            runBlocking {
                context.sendDeviceScreenlockState(account)
            }
            return retryFunction.run()
        }
        is NoResolution -> {
            handleNoResolution(context, account, this)
            return null
        }
        is UserSatisfyRequirements -> {
            Log.w(TAG, "User intervention required! You need to ${actions.joinToString(", ")}.")
            if (SDK_INT >= 21) {
                AccountActionActivity.createIntent(context, account, this).let {
                    context.startActivity(it)
                }
            }
            return null
        }
        Reauthenticate -> {
            Log.w(TAG, "Your account credentials have expired! Please remove the account, then sign in again.")
            Intent(context, LoginActivity::class.java).apply {
                putExtra(LoginActivity.EXTRA_RE_AUTH_ACCOUNT, account)
            }.let {
                context.startActivity(it)
            }
            return null
        }
    }
}

private fun handleNoResolution(context: Context, account: Account, resolution: NoResolution) {
    if (NoResolutionState.shouldNotify(account.name)) {
        Log.w(TAG, "This account cannot be used with microG due to ${resolution.reason}")
        if (SDK_INT >= 21) {
            context.sendAccountUnsupportedNotification(account, resolution.reason)
        }
    } else {
        Log.d(TAG, "Suppressing repeated unsupported-account notification for ${resolution.reason}")
    }
}

interface RetryFunction<T> {
    @Throws(IOException::class)
    fun run(): T
}