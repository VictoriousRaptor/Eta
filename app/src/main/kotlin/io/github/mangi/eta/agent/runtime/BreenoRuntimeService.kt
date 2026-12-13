package io.github.mangi.eta.agent.runtime

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentWireText
import io.github.mangi.eta.core.ModuleConfig

/** 小布只通过这个入口访问属于自己的运行。实际 Runtime 服务仍是私有组件。 */
internal class BreenoRuntimeService : Service() {
    private val pending = ArrayDeque<Message>()
    private var runtime: Messenger? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val target = Messenger(service)
            runtime = target
            while (pending.isNotEmpty()) forward(target, pending.removeFirst())
        }

        override fun onServiceDisconnected(name: ComponentName) {
            runtime = null
        }

        override fun onBindingDied(name: ComponentName) = disconnect()
        override fun onNullBinding(name: ComponentName) = disconnect()
    }

    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (!isBreenoCommand(msg.what) || !isBreenoUid(msg.sendingUid)) {
                when (msg.what) {
                    AgentRuntimeWire.MSG_START_RUN -> AgentRuntimeWire.closeImageDescriptors(msg.data)
                    AgentRuntimeWire.MSG_STEER -> AgentWireText.close(msg.data)
                }
                return
            }
            val request = Message.obtain(msg)
            runtime?.let { target ->
                forward(target, request)
                return
            }
            pending.addLast(request)
            if (bound) return
            val intent = AgentRuntimeWire.serviceIntent().setAction(AgentRuntimeWire.ACTION_BIND_BREENO_RUNTIME)
            bound = bindService(
                intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT or Context.BIND_INCLUDE_CAPABILITIES,
            )
            if (!bound) disconnect()
        }
    })

    override fun onBind(intent: Intent): IBinder? =
        messenger.binder.takeIf { intent.action == AgentRuntimeWire.ACTION_BIND }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        runtime = null
        if (bound) unbindService(connection)
        bound = false
        while (pending.isNotEmpty()) fail(pending.removeFirst())
    }

    private fun forward(target: Messenger, request: Message) {
        try {
            target.send(request)
        } catch (_: RemoteException) {
            fail(request)
        }
    }

    private fun fail(request: Message) {
        if (request.what == AgentRuntimeWire.MSG_START_RUN) {
            AgentRuntimeWire.closeImageDescriptors(request.data)
            val result = AgentRuntimeWire.RunResult("", false, "", getString(R.string.runtime_err_bind_failed))
            runCatching {
                request.replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_RESULT).apply {
                    data = AgentRuntimeWire.toBundle(result)
                })
            }
        }
        request.recycle()
    }

    private fun isBreenoUid(uid: Int): Boolean = try {
        val app = packageManager.getApplicationInfo(ModuleConfig.BREENO_PACKAGE, PackageManager.ApplicationInfoFlags.of(0))
        app.uid == uid && (app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun isBreenoCommand(command: Int): Boolean = when (command) {
        AgentRuntimeWire.MSG_START_RUN, AgentRuntimeWire.MSG_CANCEL, AgentRuntimeWire.MSG_ACK_RESULT,
        AgentRuntimeWire.MSG_DRAIN_RESULTS, AgentRuntimeWire.MSG_READ_CONTEXT_RESULT -> true
        else -> false
    }
}
