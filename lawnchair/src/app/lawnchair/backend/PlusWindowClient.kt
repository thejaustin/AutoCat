package app.lawnchair.backend

import android.os.IBinder
import android.os.Parcel
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Hand-written client for ShizukuPlus's `af.shizuku.server.IWindowManagerPlus`, reached through
 * `IShizukuService` transaction `FIRST_CALL_TRANSACTION + 110` on the Shizuku binder.
 */
class PlusWindowClient private constructor(private val binder: IBinder) {

    val isAlive get() = runCatching { binder.pingBinder() }.getOrDefault(false)

    fun linkToDeath(onDied: () -> Unit): Boolean = try {
        binder.linkToDeath({ onDied() }, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun forceResizable(packageName: String, enabled: Boolean): Boolean {
        val pkg = validated(packageName) ?: return false
        return callVoid(TX_FORCE_RESIZABLE) {
            writeString(pkg)
            writeInt(if (enabled) 1 else 0)
        }
    }

    fun setAsBubble(taskId: Int, enabled: Boolean): Boolean = callVoid(TX_SET_AS_BUBBLE) {
        writeInt(taskId)
        writeInt(if (enabled) 1 else 0)
    }

    fun setAlwaysOnTop(taskId: Int, enabled: Boolean): Boolean = callVoid(TX_SET_ALWAYS_ON_TOP) {
        writeInt(taskId)
        writeInt(if (enabled) 1 else 0)
    }

    /**
     * The window features this device has: "force_resizable", "bubble", "always_on_top" and others.
     * Null on servers that can't tell.
     */
    fun getSupportedFeatures(): Set<String>? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            if (!binder.transact(TX_GET_SUPPORTED_FEATURES, data, reply, 0)) return null
            reply.readException()
            reply.createStringArrayList()?.toSet()
        } catch (e: Throwable) {
            Log.w(TAG, "Couldn't read window features", e)
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private inline fun callVoid(code: Int, write: Parcel.() -> Unit): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            if (!binder.transact(code, data, reply, 0)) {
                Log.w(TAG, "Plus window call $code returned false")
                return false
            }
            reply.readException()
            true
        } catch (e: Throwable) {
            Log.w(TAG, "Plus window call $code failed", e)
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        private const val TAG = "PlusWindowClient"
        private const val DESCRIPTOR = "af.shizuku.server.IWindowManagerPlus"
        private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"

        private const val TX_GET_WINDOW_MANAGER_PLUS = IBinder.FIRST_CALL_TRANSACTION + 110
        private const val TX_FORCE_RESIZABLE = IBinder.FIRST_CALL_TRANSACTION + 0
        private const val TX_SET_AS_BUBBLE = IBinder.FIRST_CALL_TRANSACTION + 2
        private const val TX_SET_ALWAYS_ON_TOP = IBinder.FIRST_CALL_TRANSACTION + 4
        private const val TX_GET_SUPPORTED_FEATURES = IBinder.FIRST_CALL_TRANSACTION + 9

        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")

        private fun validated(packageName: String): String? = packageName.takeIf { it.matches(PACKAGE_NAME_REGEX) } ?: run {
            Log.e(TAG, "Invalid package name rejected: $packageName")
            null
        }

        /** Asks the Shizuku server for its Plus window binder. Null when stock, disabled or on any failure. */
        fun obtain(): PlusWindowClient? {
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
                if (!shizukuBinder.transact(TX_GET_WINDOW_MANAGER_PLUS, data, reply, 0)) return null
                reply.readException()
                val binder = reply.readStrongBinder()
                if (binder == null) Log.i(TAG, "Plus server returned no window binder (feature off or stock server)")
                binder?.takeIf { it.interfaceDescriptor == DESCRIPTOR }?.let(::PlusWindowClient)
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't get the Plus window binder", e)
                null
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
