package com.badoo.automation.deviceserver.agent.apps

import com.badoo.automation.deviceserver.errors.AgentErrorCode
import com.badoo.automation.deviceserver.errors.AgentException
import com.badoo.automation.deviceserver.agent.LeaseTarget
import com.badoo.automation.deviceserver.artifacts.AppSource
import com.badoo.automation.deviceserver.artifacts.InstallableApp
import com.badoo.automation.deviceserver.data.DeviceDTO
import com.badoo.automation.deviceserver.data.SimulatorStatusDTO
import com.badoo.automation.deviceserver.deviceDTOStub
import com.badoo.automation.deviceserver.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.io.File
import java.net.URI

class LeaseProvisionerTest {
    private val ref = "ref-host"
    private val device: DeviceDTO = deviceDTOStub(ref)
    private val target = LeaseTarget(ref, "UDID-1", URI("http://127.0.0.1:43000/"))
    private val installFlow = mock<AppInstallFlow>()
    private val apps = mock<AppService>()
    private val released = mutableListOf<String>()
    private val states = ArrayDeque(listOf("creating", "created"))
    private val provisioner = LeaseProvisioner(
        targets = { target },
        state = { SimulatorStatusDTO(false, false, if (states.size > 1) states.removeFirst() else states.first(), null) },
        release = { released += it },
        installFlow = installFlow,
        apps = apps,
        sleep = {}
    )
    private val app = InstallableApp("a".repeat(64), 1, true, "com.example.app", "1", "2", "teamcity:1/a.zip", File("x"))

    @Test
    fun withoutAppReturnsPlainDevice() {
        val result = provisioner.create(json("""{"model":"iPhone SE (3rd generation)","os":"iOS 26.5"}""")) { device }

        assertSame(device, result)
        verifyNoInteractions(installFlow)
    }

    @Test
    fun withAppWaitsForBootThenInstallsAndLaunches() {
        val launch = AppService.LaunchResult("com.example.app", 42, running = true)
        whenever(installFlow.install(any(), any(), anyOrNull())).thenReturn(InstallResult(app, 10, launch))

        val result = provisioner.create(json("""{"model":"m","os":"o","app":{"teamcity_build_id":1},"launch":{}}""")) { device } as ProvisionedLease

        assertEquals(launch, result.launch)
        assertEquals(null, result.app?.launch)
        assertTrue(states.single() == "created")
        verify(installFlow).install(target, AppSource(teamcityBuildId = 1), AppService.LaunchRequest())
    }

    @Test
    fun failedInstallReleasesTheLease() {
        whenever(installFlow.install(any(), any(), anyOrNull())).thenThrow(AgentException(AgentErrorCode.NotSimulatorBuild, "device build"))

        val e = runCatching { provisioner.create(json("""{"model":"m","os":"o","app":{"teamcity_build_id":1}}""")) { device } }.exceptionOrNull()

        assertTrue(e is AgentException)
        assertEquals(listOf(ref), released)
    }

    @Test
    fun launchWithoutAppNeedsBundleId() {
        val e = runCatching { provisioner.create(json("""{"model":"m","os":"o","launch":{}}""")) { device } }.exceptionOrNull() as AgentException

        assertEquals(AgentErrorCode.InvalidArgument, e.errorCode)
        assertEquals(emptyList<String>(), released)
    }
}
