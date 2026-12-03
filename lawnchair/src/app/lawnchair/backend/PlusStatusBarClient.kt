package app.lawnchair.backend

import android.os.IBinder
import android.os.Parcel
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Hand-written client for ShizukuPlus's `af.shizuku.server.IStatusBarGovernorPlus`, reached through
 * `IShizukuService` transaction `FIRST_CALL_TRANSACTION + 122` on the Shizuku binder.
 */
class PlusStatusBarClient private constructor(private val binder: IBinder) {

    val isAlive get() = runCatching { binder.pingBinder() }.getOrDefault(false)

    fun linkToDeath(onDied: () -> Unit): Boolean = try {
        binder.linkToDeath({ onDied() }, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun clickTile(component: String): Boolean {
        if (component.isBlank()) {
            Log.e(TAG, "Blank tile component rejected")
            return false
        }
        return callBoolean(TX_CLICK_TILE) { writeString(component) }
    }

    fun collapse(): Boolean = callBoolean(TX_COLLAPSE) {}

    fun expandSettings(): Boolean = callBoolean(TX_EXPAND_SETTINGS) {}

    private inline fun callBoolean(code: Int, write: Parcel.() -> Unit): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            if (!binder.transact(code, data, reply, 0)) {
                Log.w(TAG, "Plus statusbar call $code returned false")
                return false
            }
            reply.readException()
            reply.readInt() != 0
        } catch (e: Throwable) {
            Log.w(TAG, "Plus statusbar call $code failed", e)
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    companion object {
        private const val TAG = "PlusStatusBarClient"
        private const val DESCRIPTOR = "af.shizuku.server.IStatusBarGovernorPlus"
        private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"

        private const val TX_GET_STATUS_BAR_GOVERNOR_PLUS = IBinder.FIRST_CALL_TRANSACTION + 122

        // Method declaration order in af.shizuku.server.IStatusBarGovernorPlus:
        // 0: disableExpansion, 1: enableExpansion, 2: clickTile, 3: getCurrentTiles,
        // 4: setTiles, 5: collapse, 6: expandSettings
        private const val TX_CLICK_TILE = IBinder.FIRST_CALL_TRANSACTION + 2
        private const val TX_COLLAPSE = IBinder.FIRST_CALL_TRANSACTION + 5
        private const val TX_EXPAND_SETTINGS = IBinder.FIRST_CALL_TRANSACTION + 6

        /** Asks the Shizuku server for its Plus status bar governor binder. Null when stock, disabled or on any failure. */
        fun obtain(): PlusStatusBarClient? {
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
                if (!shizukuBinder.transact(TX_GET_STATUS_BAR_GOVERNOR_PLUS, data, reply, 0)) return null
                reply.readException()
                val binder = reply.readStrongBinder()
                if (binder == null) Log.i(TAG, "Plus server returned no statusbar binder (feature off or stock server)")
                binder?.takeIf { it.interfaceDescriptor == DESCRIPTOR }?.let(::PlusStatusBarClient)
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't get the Plus statusbar binder", e)
                null
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
