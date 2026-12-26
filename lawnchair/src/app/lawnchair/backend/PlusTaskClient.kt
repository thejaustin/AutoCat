package app.lawnchair.backend

import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import app.lawnchair.shizuku.IUserService
import rikka.shizuku.Shizuku

/** The recent-task calls AutoCat needs, whichever privileged service hosts them. */
interface TaskOps {
    /** Recent tasks newest first: int[] "taskIds", String[] "components". Empty bundle on failure. */
    fun getRecentTasks(maxTasks: Int, userId: Int): Bundle
    fun getTaskThumbnail(taskId: Int): Bundle
    fun startTaskFromRecents(taskId: Int, options: Bundle?): Boolean
    fun removeTask(taskId: Int): Boolean
}

/** [TaskOps] served by AutoCat's own [IUserService] (root or Shizuku hosted). */
class UserServiceTaskOps(private val service: IUserService) : TaskOps {
    override fun getRecentTasks(maxTasks: Int, userId: Int): Bundle = service.getRecentTasks(maxTasks, userId)
    override fun getTaskThumbnail(taskId: Int): Bundle = service.getTaskThumbnail(taskId)
    override fun startTaskFromRecents(taskId: Int, options: Bundle?): Boolean = service.startTaskFromRecents(taskId, options)
    override fun removeTask(taskId: Int): Boolean = service.removeTask(taskId)
}

/** A change to the recent tasks, as reported by ShizukuPlus. */
sealed interface TaskEvent {
    /** The list may differ now; read it again. */
    data object ListChanged : TaskEvent

    data class SnapshotChanged(val taskId: Int) : TaskEvent
}

/** Receiving end of `af.shizuku.server.ITaskStackCallback`, a oneway interface with explicit ids 1 to 4. */
class PlusTaskListener(private val onEvent: (TaskEvent) -> Unit) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code !in TX_STACK_CHANGED..TX_SNAPSHOT_CHANGED) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(DESCRIPTOR)
        onEvent(if (code == TX_SNAPSHOT_CHANGED) TaskEvent.SnapshotChanged(data.readInt()) else TaskEvent.ListChanged)
        return true
    }

    private companion object {
        const val DESCRIPTOR = "af.shizuku.server.ITaskStackCallback"

        // 1: onTaskStackChanged, 2: onTaskMovedToFront, 3: onTaskRemoved, 4: onTaskSnapshotChanged
        const val TX_STACK_CHANGED = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TX_SNAPSHOT_CHANGED = IBinder.FIRST_CALL_TRANSACTION + 4
    }
}

/**
 * Hand-written client for ShizukuPlus's `af.shizuku.server.ITaskManagerPlus`, reached through
 * `IShizukuService.getTaskManagerPlus()` (AIDL id 130, transaction code 131) on the Shizuku binder.
 *
 * This exists because AutoCat pins stock `dev.rikka.shizuku:api`. It can be replaced by the
 * generated stub (and `ShizukuPlusAPI.Tasks`) once the Plus API artifact is published.
 * Transaction codes follow the declaration order in ITaskManagerPlus.aidl.
 */
class PlusTaskClient private constructor(private val binder: IBinder) : TaskOps {

    val isAlive get() = binder.pingBinder()

    fun linkToDeath(onDied: () -> Unit): Boolean = try {
        binder.linkToDeath({ onDied() }, 0)
        true
    } catch (_: Throwable) {
        false
    }

    /** The Plus server ignores [userId] and uses the calling app's user. */
    override fun getRecentTasks(maxTasks: Int, userId: Int): Bundle = callBundle(TX_GET_RECENT_TASKS) {
        writeInt(maxTasks)
        writeInt(0)
    }

    override fun getTaskThumbnail(taskId: Int): Bundle = callBundle(TX_GET_TASK_THUMBNAIL) { writeInt(taskId) }

    override fun startTaskFromRecents(taskId: Int, options: Bundle?): Boolean = callBoolean(TX_START_TASK_FROM_RECENTS) {
        writeInt(taskId)
        if (options != null) {
            writeInt(1)
            options.writeToParcel(this, 0)
        } else {
            writeInt(0)
        }
    }

    override fun removeTask(taskId: Int): Boolean = callBoolean(TX_REMOVE_TASK) { writeInt(taskId) }

    /** The optional features that work on this device. Empty on older servers. */
    fun getSupportedFeatures(): List<String> {
        var result = emptyList<String>()
        try {
            transact(TX_GET_SUPPORTED_FEATURES, {}) { result = createStringArrayList().orEmpty() }
        } catch (e: Throwable) {
            Log.w(TAG, "Couldn't read task features", e)
        }
        return result
    }

    fun registerTaskStackCallback(listener: PlusTaskListener): Boolean = callBoolean(TX_REGISTER_TASK_STACK_CALLBACK) {
        writeStrongBinder(listener)
    }

    fun unregisterTaskStackCallback(listener: PlusTaskListener): Boolean = callBoolean(TX_UNREGISTER_TASK_STACK_CALLBACK) {
        writeStrongBinder(listener)
    }

    /** False on older servers and on devices where the server has no way to do it. */
    fun startTaskInSplitScreen(taskId: Int, side: Int): Boolean = callBoolean(TX_START_TASK_IN_SPLIT_SCREEN) {
        writeInt(taskId)
        writeInt(side)
    }

    /** True when the server answers with a real result rather than an empty failure bundle. */
    fun probe(): Boolean = getRecentTasks(1, 0).containsKey(KEY_TASK_IDS)

    private inline fun transact(code: Int, write: Parcel.() -> Unit, read: Parcel.() -> Unit) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.write()
            // False for a call this server doesn't have yet
            if (!binder.transact(code, data, reply, 0)) return
            reply.readException()
            reply.read()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private inline fun callBundle(code: Int, crossinline write: Parcel.() -> Unit): Bundle {
        var result = Bundle.EMPTY
        try {
            transact(code, { write() }) {
                if (readInt() != 0) {
                    val bundle = Bundle.CREATOR.createFromParcel(this)
                    bundle.classLoader = PlusTaskClient::class.java.classLoader
                    // Unparcel now: the reply parcel is recycled when this returns
                    bundle.keySet()
                    result = bundle
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Plus task call $code failed", e)
            return Bundle.EMPTY
        }
        return result
    }

    private inline fun callBoolean(code: Int, crossinline write: Parcel.() -> Unit): Boolean {
        var result = false
        try {
            transact(code, { write() }) { result = readInt() != 0 }
        } catch (e: Throwable) {
            Log.w(TAG, "Plus task call $code failed", e)
            return false
        }
        return result
    }

    companion object {
        const val FEATURE_TASK_EVENTS = "task_events"
        const val FEATURE_SPLIT_SCREEN = "split_screen"
        private const val TAG = "PlusTaskClient"
        private const val DESCRIPTOR = "af.shizuku.server.ITaskManagerPlus"
        private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"

        // AIDL transaction code is FIRST_CALL_TRANSACTION + the explicit id (130); a bare 130 hits getDeviceControlPlus.
        private const val TX_GET_TASK_MANAGER_PLUS = IBinder.FIRST_CALL_TRANSACTION + 130
        private const val TX_GET_RECENT_TASKS = IBinder.FIRST_CALL_TRANSACTION
        private const val TX_GET_TASK_THUMBNAIL = IBinder.FIRST_CALL_TRANSACTION + 1
        private const val TX_START_TASK_FROM_RECENTS = IBinder.FIRST_CALL_TRANSACTION + 2
        private const val TX_REMOVE_TASK = IBinder.FIRST_CALL_TRANSACTION + 3
        private const val TX_REGISTER_TASK_STACK_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 5
        private const val TX_UNREGISTER_TASK_STACK_CALLBACK = IBinder.FIRST_CALL_TRANSACTION + 6
        private const val TX_START_TASK_IN_SPLIT_SCREEN = IBinder.FIRST_CALL_TRANSACTION + 7
        private const val TX_GET_SUPPORTED_FEATURES = IBinder.FIRST_CALL_TRANSACTION + 8
        private const val KEY_TASK_IDS = "taskIds"

        /** Asks the Shizuku server for its Plus task binder. Null when stock, disabled or on any failure. */
        fun obtain(): PlusTaskClient? {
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
                if (!shizukuBinder.transact(TX_GET_TASK_MANAGER_PLUS, data, reply, 0)) return null
                reply.readException()
                val binder = reply.readStrongBinder()
                if (binder == null) Log.i(TAG, "Plus server returned no task binder (feature off or stock server)")
                binder?.takeIf { it.interfaceDescriptor == DESCRIPTOR }?.let(::PlusTaskClient)
            } catch (e: Throwable) {
                Log.w(TAG, "Couldn't get the Plus task binder", e)
                null
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
