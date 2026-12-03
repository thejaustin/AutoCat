package app.lawnchair.backend

import android.os.IBinder
import android.os.Parcel
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Hand-written client for ShizukuPlus's `af.shizuku.server.INetworkGovernorPlus`, reached through
 * `IShizukuService` transaction `FIRST_CALL_TRANSACTION + 114` on the Shizuku binder.
 */
class PlusNetworkClient private constructor(private val binder: IBinder) {

    val isAlive get() = runCatching { binder.pingBinder() }.getOrDefault(false)

    fun linkToDeath(onDied: () -> Unit): Boolean = try {
        binder.linkToDeath({ onDied() }, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun setPrivateDns(mode: String?, hostname: String?): Boolean = callBoolean(TX_SET_PRIVATE_DNS) {
        writeString(mode)
        writeString(hostname)
    }

    fun restrictAppNetwork(packageName: String, restricted: Boolean): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_RESTRICT_APP_NETWORK) {
            writeString(pkg)
            writeInt(if (restricted) 1 else 0)
        }
    }

    fun isAppNetworkRestricted(packageName: String): Boolean {
        val pkg = validated(packageName) ?: return false
        return callBoolean(TX_IS_APP_NETWORK_RESTRICTED) { writeString(pkg) }
    }

    private inline fun callBoolean(code: Int, write: Parcel.() -> Unit): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            if (!binder.transact(code, data, reply, 0)) {
                Log.w(TAG, "Plus network call $code returned false")
                return false
            }
            reply.readException()
            reply.readInt() != 0
        } catch (e: Throwable) {
            Log.w(TAG, "Plus network call $code failed", e)
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        private const val TAG = "PlusNetworkClient"
        private const val DESCRIPTOR = "af.shizuku.server.INetworkGovernorPlus"
        private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"

        private const val TX_GET_NETWORK_GOVERNOR_PLUS = IBinder.FIRST_CALL_TRANSACTION + 114

        // Method declaration order in af.shizuku.server.INetworkGovernorPlus:
        // 0: setPrivateDns, 1: restrictAppNetwork, 2: isAppNetworkRestricted
        private const val TX_SET_PRIVATE_DNS = IBinder.FIRST_CALL_TRANSACTION + 0
        private const val TX_RESTRICT_APP_NETWORK = IBinder.FIRST_CALL_TRANSACTION + 1
        private const val TX_IS_APP_NETWORK_RESTRICTED = IBinder.FIRST_CALL_TRANSACTION + 2

        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")

        private fun validated(packageName: String): String? = packageName.takeIf { it.matches(PACKAGE_NAME_REGEX) } ?: run {
            Log.e(TAG, "Invalid package name rejected: $packageName")
            null
        }

        /** Asks the Shizuku server for its Plus network governor binder. Null when stock, disabled or on any failure. */
        fun obtain(): PlusNetworkClient? {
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
                if (!shizukuBinder.transact(TX_GET_NETWORK_GOVERNOR_PLUS, data, reply, 0)) return null
                reply.readException()
                val binder = reply.readStrongBinder()
                if (binder == null) Log.i(TAG, "Plus server returned no network binder (feature off or stock server)")
                binder?.takeIf { it.interfaceDescriptor == DESCRIPTOR }?.let(::PlusNetworkClient)
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't get the Plus network binder", e)
                null
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
