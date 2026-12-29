package com.byd.extend

import android.graphics.SurfaceTexture
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.util.Log
import android.view.Surface
import com.byd.extend.sr.SrWire

/** One consumer, possibly reused across several renderer attachments. Never wait on the UI thread. */
internal class SrTextureOwner : Binder() {
    private val pending = mutableSetOf<Long>()
    private var closed = false
    private var drained: (() -> Unit)? = null

    @Synchronized private fun update(epoch: Long, retain: Boolean): Boolean {
        require(epoch > 0)
        if (retain) return !closed && pending.add(epoch)
        if (!pending.remove(epoch)) return false
        if (pending.isEmpty()) drained?.invoke()
        return true
    }

    // TextureView must release the buffer itself when no negotiated attachment has claimed it.
    @Synchronized fun close(buffer: SurfaceTexture, output: Surface?): Boolean {
        closed = true
        if (pending.isEmpty()) {
            output?.release()
            return true
        }
        // The distance thread can quit before the renderer on helper shutdown.
        val owner = Handler(Looper.getMainLooper())
        val release = Runnable {
            synchronized(this) {
                if (drained == null) return@Runnable
                drained = null
                if (pending.isNotEmpty()) Log.e("SrTextureOwner", "SR detach timeout epochs=$pending")
            }
            output?.release()
            buffer.release()
        }
        drained = {
            owner.removeCallbacks(release)
            owner.post(release)
        }
        owner.postDelayed(release, SrWire.STALL_MS.toLong())
        return false
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != RETAIN && code != DROP) return super.onTransact(code, data, reply, flags)
        if (getCallingUid() != 2000) throw SecurityException("SR texture requires shell owner")
        data.enforceInterface(SrWire.TOKEN)
        val accepted = update(data.readLong(), code == RETAIN)
        reply?.writeNoException()
        reply?.writeInt(if (accepted) 1 else 0)
        return true
    }

    companion object {
        private const val RETAIN = IBinder.FIRST_CALL_TRANSACTION
        private const val DROP = RETAIN + 1

        // The floating widget lives in the helper. Editor textures live in the application.
        fun update(owner: IBinder, epoch: Long, retain: Boolean): Boolean {
            if (owner is SrTextureOwner) return owner.update(epoch, retain)
            val data = Parcel.obtain()
            val reply = if (retain) Parcel.obtain() else null
            try {
                data.writeInterfaceToken(SrWire.TOKEN)
                data.writeLong(epoch)
                check(owner.transact(if (retain) RETAIN else DROP, data, reply,
                    if (retain) 0 else IBinder.FLAG_ONEWAY)) { "SR texture transaction rejected epoch=$epoch" }
                reply?.readException()
                return reply == null || reply.readInt() == 1
            } finally { data.recycle(); reply?.recycle() }
        }
    }
}
