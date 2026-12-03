package app.lawnchair.backend

import android.os.IBinder
import android.os.Parcel
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Hand-written client for ShizukuPlus's `af.shizuku.server.IActivityManagerPlus`, reached through
 * `IShizukuService` transaction `FIRST_CALL_TRANSACTION + 115` on the Shizuku binder.
 *
 * Intentionally omits destructive operations such as `clearAppData`.
 */
class PlusActivityClient private constructor(private val binder: IBinder) {

    val isAlive get() = runCatching { binder.pingBinder() }.getOrDefault(false)

    fun linkToDeath(onDied: () -> Unit): Boolean = try {
        binder.linkToDeath({ onDied() }, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun deepForceStop(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_DEEP_FORCE_STOP) { writeString(pkg) }
    }

    fun killAllBackgroundProcesses(): Boolean = callBoolean(TX_KILL_ALL_BACKGROUND_PROCESSES) {}

    fun freezeApp(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_FREEZE_APP) { writeString(pkg) }
    }

    fun unfreezeApp(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_UNFREEZE_APP) { writeString(pkg) }
    }

    fun isAppFrozen(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_IS_APP_FROZEN) { writeString(pkg) }
    }

    fun clearAppCache(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_CLEAR_APP_CACHE) { writeString(pkg) }
    }

    private inline fun callBoolean(code: Int, write: Parcel.() -> Unit): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            if (!binder.transact(code, data, reply, 0)) {
                Log.w(TAG, "Plus activity call $code returned false")
                return false
            }
            reply.readException()
            reply.readInt() != 0
        } catch (e: Throwable) {
            Log.w(TAG, "Plus activity call $code failed", e)
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        private const val TAG = "PlusActivityClient"
        private const val DESCRIPTOR = "af.shizuku.server.IActivityManagerPlus"
        private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"

        private const val TX_GET_ACTIVITY_MANAGER_PLUS = IBinder.FIRST_CALL_TRANSACTION + 115
        private const val TX_DEEP_FORCE_STOP = IBinder.FIRST_CALL_TRANSACTION + 0
        private const val TX_KILL_ALL_BACKGROUND_PROCESSES = IBinder.FIRST_CALL_TRANSACTION + 2
        private const val TX_FREEZE_APP = IBinder.FIRST_CALL_TRANSACTION + 3
        private const val TX_UNFREEZE_APP = IBinder.FIRST_CALL_TRANSACTION + 4
        private const val TX_IS_APP_FROZEN = IBinder.FIRST_CALL_TRANSACTION + 5
        private const val TX_CLEAR_APP_CACHE = IBinder.FIRST_CALL_TRANSACTION + 8

        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")

        private fun validated(packageName: String): String? = packageName.takeIf { it.matches(PACKAGE_NAME_REGEX) } ?: run {
            Log.e(TAG, "Invalid package name rejected: $packageName")
            null
        }

        /** Asks the Shizuku server for its Plus activity binder. Null when stock, disabled or on any failure. */
        fun obtain(): PlusActivityClient? {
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
                if (!shizukuBinder.transact(TX_GET_ACTIVITY_MANAGER_PLUS, data, reply, 0)) return null
                reply.readException()
                val binder = reply.readStrongBinder()
                if (binder == null) Log.i(TAG, "Plus server returned no activity binder (feature off or stock server)")
                binder?.takeIf { it.interfaceDescriptor == DESCRIPTOR }?.let(::PlusActivityClient)
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't get the Plus activity binder", e)
                null
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
