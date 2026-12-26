package app.lawnchair.backend

import android.os.IBinder
import android.os.Parcel
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Hand-written client for ShizukuPlus's `af.shizuku.server.IPackageGovernorPlus`, reached through
 * `IShizukuService` transaction `FIRST_CALL_TRANSACTION + 123` on the Shizuku binder.
 */
class PlusPackageClient private constructor(private val binder: IBinder) {

    val isAlive get() = runCatching { binder.pingBinder() }.getOrDefault(false)

    fun linkToDeath(onDied: () -> Unit): Boolean = try {
        binder.linkToDeath({ onDied() }, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun uninstallForUser(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_UNINSTALL_FOR_USER) { writeString(pkg) }
    }

    fun suspendApp(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_SUSPEND_APP) { writeString(pkg) }
    }

    fun unsuspendApp(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_UNSUSPEND_APP) { writeString(pkg) }
    }

    fun isAppSuspended(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_IS_APP_SUSPENDED) { writeString(pkg) }
    }

    /**
     * Suspends an app until [maxDurationMs] passes, AutoCat is uninstalled or, with [clearOnBoot],
     * the next boot; the server does this even when AutoCat isn't running. Calling again replaces
     * the lease. A duration of 0 means no time limit and needs [clearOnBoot].
     *
     * False on servers without leases, and when something else already suspended the app.
     */
    fun suspendAppWithLease(packageName: String, maxDurationMs: Long, clearOnBoot: Boolean): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_SUSPEND_APP_WITH_LEASE) {
            writeString(pkg)
            writeLong(maxDurationMs)
            writeInt(if (clearOnBoot) 1 else 0)
        }
    }

    /** Apps AutoCat holds a lease on. Null when the server has no leases or the call failed. */
    fun heldLeases(): List<String>? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            if (!binder.transact(TX_GET_SUSPENDED_APPS_BY_CALLER, data, reply, 0)) return null
            reply.readException()
            reply.createStringArrayList()
        } catch (e: Throwable) {
            Log.w(TAG, "Couldn't read suspension leases", e)
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun installApk(apkPath: String): Boolean {
        if (apkPath.isBlank()) {
            Log.e(TAG, "Blank APK path rejected")
            return false
        }
        return callBoolean(TX_INSTALL_APK) { writeString(apkPath) }
    }

    private inline fun callBoolean(code: Int, write: Parcel.() -> Unit): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            if (!binder.transact(code, data, reply, 0)) {
                Log.w(TAG, "Plus package call $code returned false")
                return false
            }
            reply.readException()
            reply.readInt() != 0
        } catch (e: Throwable) {
            Log.w(TAG, "Plus package call $code failed", e)
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        private const val TAG = "PlusPackageClient"
        private const val DESCRIPTOR = "af.shizuku.server.IPackageGovernorPlus"
        private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"

        private const val TX_GET_PACKAGE_GOVERNOR_PLUS = IBinder.FIRST_CALL_TRANSACTION + 123
        private const val TX_UNINSTALL_FOR_USER = IBinder.FIRST_CALL_TRANSACTION + 3
        private const val TX_SUSPEND_APP = IBinder.FIRST_CALL_TRANSACTION + 5
        private const val TX_UNSUSPEND_APP = IBinder.FIRST_CALL_TRANSACTION + 6
        private const val TX_IS_APP_SUSPENDED = IBinder.FIRST_CALL_TRANSACTION + 7
        private const val TX_INSTALL_APK = IBinder.FIRST_CALL_TRANSACTION + 8
        private const val TX_SUSPEND_APP_WITH_LEASE = IBinder.FIRST_CALL_TRANSACTION + 12
        private const val TX_GET_SUSPENDED_APPS_BY_CALLER = IBinder.FIRST_CALL_TRANSACTION + 14

        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")

        private fun validated(packageName: String): String? = packageName.takeIf { it.matches(PACKAGE_NAME_REGEX) } ?: run {
            Log.e(TAG, "Invalid package name rejected: $packageName")
            null
        }

        /** Asks the Shizuku server for its Plus package governor binder. Null when stock, disabled or on any failure. */
        fun obtain(): PlusPackageClient? {
            val shizukuBinder = try {
                if (!Shizuku.pingBinder()) return null
                Shizuku.getBinder() ?: return null
            } catch (_: Throwable) {
                return null
            }
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
                if (!shizukuBinder.transact(TX_GET_PACKAGE_GOVERNOR_PLUS, data, reply, 0)) return null
                reply.readException()
                val binder = reply.readStrongBinder()
                if (binder == null) Log.i(TAG, "Plus server returned no package binder (feature off or stock server)")
                binder?.takeIf { it.interfaceDescriptor == DESCRIPTOR }?.let(::PlusPackageClient)
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't get the Plus package binder", e)
                null
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
