package com.faisel.installkit.privileged

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import java.io.FileDescriptor

object Forwarding {
    const val DESCRIPTOR = "com.faisel.installkit.privileged.Forwarding"
    const val CODE = IBinder.FIRST_CALL_TRANSACTION + 7
}

class ForwardingBinder(private val allowedUid: Int) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != Forwarding.CODE) return super.onTransact(code, data, reply, flags)
        val caller = Binder.getCallingUid()
        if (caller != allowedUid) throw SecurityException("caller $caller is not allowed")
        data.enforceInterface(Forwarding.DESCRIPTOR)
        val target = data.readStrongBinder()
        val innerCode = data.readInt()
        val innerFlags = data.readInt()
        val inner = Parcel.obtain()
        try {
            inner.appendFrom(data, data.dataPosition(), data.dataAvail())
            val oneway = innerFlags and IBinder.FLAG_ONEWAY != 0
            target.transact(innerCode, inner, if (oneway) null else reply, innerFlags)
        } finally {
            inner.recycle()
        }
        return true
    }
}

class ForwardedBinder(private val target: IBinder, private val remote: IBinder) : IBinder {

    override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        val outer = Parcel.obtain()
        try {
            outer.writeInterfaceToken(Forwarding.DESCRIPTOR)
            outer.writeStrongBinder(target)
            outer.writeInt(code)
            outer.writeInt(flags)
            outer.appendFrom(data, 0, data.dataSize())
            return remote.transact(Forwarding.CODE, outer, reply, 0)
        } finally {
            outer.recycle()
        }
    }

    override fun getInterfaceDescriptor(): String? = target.interfaceDescriptor

    override fun pingBinder(): Boolean = target.pingBinder() && remote.pingBinder()

    override fun isBinderAlive(): Boolean = target.isBinderAlive && remote.isBinderAlive

    override fun queryLocalInterface(descriptor: String): IInterface? = null

    override fun dump(fd: FileDescriptor, args: Array<out String>?) = target.dump(fd, args)

    override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = target.dumpAsync(fd, args)

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = target.linkToDeath(recipient, flags)

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = target.unlinkToDeath(recipient, flags)
}
