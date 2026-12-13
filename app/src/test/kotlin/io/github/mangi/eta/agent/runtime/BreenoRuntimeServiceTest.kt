package io.github.mangi.eta.agent.runtime

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.core.ModuleConfig
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BreenoRuntimeServiceTest {
    @Test
    fun forwardsOnlySupportedCommandsFromTheSystemBreenoUid() {
        val controller = Robolectric.buildService(BreenoRuntimeService::class.java).create()
        val service = controller.get()
        val breenoUid = 10123
        shadowOf(service.packageManager).installPackage(PackageInfo().apply {
            packageName = ModuleConfig.BREENO_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = ModuleConfig.BREENO_PACKAGE
                flags = ApplicationInfo.FLAG_SYSTEM
                uid = breenoUid
            }
        })

        val received = mutableListOf<Pair<Int, Int>>()
        val target = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                received += msg.what to msg.sendingUid
            }
        })
        val scopedIntent = AgentRuntimeWire.serviceIntent().setAction(AgentRuntimeWire.ACTION_BIND_BREENO_RUNTIME)
        shadowOf(service.application).setComponentNameAndServiceForBindServiceForIntent(
            scopedIntent, requireNotNull(scopedIntent.component), target.binder,
        )
        val bridge = Messenger(requireNotNull(service.onBind(AgentRuntimeWire.serviceIntent(fromBreeno = true))))

        try {
            sendAs(bridge, breenoUid + 1, AgentRuntimeWire.MSG_DRAIN_RESULTS)
            sendAs(bridge, breenoUid, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS)
            sendAs(bridge, breenoUid, AgentRuntimeWire.MSG_DRAIN_RESULTS)
            sendAs(bridge, breenoUid, AgentRuntimeWire.MSG_ACK_RESULT)

            assertEquals(listOf(
                AgentRuntimeWire.MSG_DRAIN_RESULTS to Process.myUid(),
                AgentRuntimeWire.MSG_ACK_RESULT to Process.myUid(),
            ), received)
        } finally {
            controller.destroy()
        }
    }

    private fun sendAs(bridge: Messenger, uid: Int, command: Int) {
        ShadowBinder.setCallingUid(uid)
        try {
            bridge.send(Message.obtain(null, command))
        } finally {
            ShadowBinder.reset()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
