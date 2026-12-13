package tv.cleanyour.core.engine

import kotlinx.coroutines.test.runTest
import tv.cleanyour.core.model.EnabledState
import tv.cleanyour.core.model.Op
import tv.cleanyour.core.probe.InstalledApk
import tv.cleanyour.core.session.InstallOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

// Issue #19305 (Philips Google TV TA7, Android 14): an older upstream build of com.gathin.tvhome
// (versionCode 19) was left behind on an inactive secondary user (User 10) while User 0 had
// installed=false. Streaming the bundled launcher (versionCode 9) failed with
// INSTALL_FAILED_VERSION_DOWNGRADE. On INSTALL_FAILED_VERSION_DOWNGRADE and
// INSTALL_FAILED_UPDATE_INCOMPATIBLE, the engine reuses InstalledApkReader once so the diagnostics
// log and report's step line name the per-user state without touching other install refusals.
class Issue19305InstallConflictTest {
    private fun user(id: Int, installed: Boolean) = InstalledApk.UserState(id, installed, hidden = false, suspended = false, stopped = true, enabled = 0)
    private val orphanInUser10 = InstalledApk(basePaths = 0, hashExit = 1, currentUser = 0, users = listOf(user(0, false), user(10, true)))
    private val installedInUser0 = InstalledApk(basePaths = 1, hashExit = 0, currentUser = 0, users = listOf(user(0, true)))

    @Test fun issue19305DowngradeWithOrphanUserNamesTheCauseAndSkipsSwitch() = runTest(timeout = TEST_TIMEOUT) {
        val h = Harness(this)
        h.tv.installOutcome = InstallOutcome.Failed(
            "INSTALL_FAILED_VERSION_DOWNGRADE",
            "Downgrade detected: Update version code 9 is older than current 19",
        )
        h.prober.installedApkState = orphanInUser10
        val lines = mutableListOf<String>()
        val engine = h.engine(log = { lines += it })
        val plan = h.setupPlan(takeover = true)
        engine.start(plan, h.tv, plan.hash, h.pass())
        h.settle(engine)

        val fin = assertIs<RunState.Finished>(engine.runState(h.tv.tvId).value)
        assertEquals(RunStatus.COMPLETED_WITH_SKIPS, fin.status)
        assertEquals(HomeOutcome.VERIFY_FAILED, fin.home)
        assertTrue(h.records(plan).none { it is JournalRecord.Section }, "the section was never armed")
        assertEquals(h.stock, h.tv.home)
        val stock = h.tv.packages[h.stock.pkg]?.enabled
        assertTrue(stock != EnabledState.DISABLED_USER && stock != EnabledState.DISABLED, "the TV's own home screen stays on: $stock")

        val install = plan.steps.first { it.op is Op.InstallStream && (it.op as Op.InstallStream).pkg == h.launcher.pkg }.index
        val failed = h.records(plan).filterIsInstance<JournalRecord.Failed>().single { it.i == install }
        assertEquals(
            "INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected: Update version code 9 is older than current 19 " +
                "(on the TV but not installed for user 0, installed for 1 other user)",
            failed.stderrHead,
        )
        assertTrue("installedApk ${h.launcher.pkg.value}" in h.prober.calls)
        val line = lines.single { it.startsWith("engine: install check of ${h.launcher.pkg.value}: ") }
        assertEquals(
            "engine: install check of com.gathin.tvhome: pm path base.apk lines 0, hash exit 1, current user 0, user 0 installed no, " +
                "hidden no, suspended no, stopped yes, enabled 0, 2 users listed, installed for 1 other",
            line,
        )
    }

    @Test fun updateIncompatibleInstalledOnUser0LogsStateWithoutUnknownSuffix() = runTest(timeout = TEST_TIMEOUT) {
        val h = Harness(this)
        h.tv.installOutcome = InstallOutcome.Failed(
            "INSTALL_FAILED_UPDATE_INCOMPATIBLE",
            "Existing package com.gathin.tvhome signatures do not match newer version",
        )
        h.prober.installedApkState = installedInUser0
        val lines = mutableListOf<String>()
        val engine = h.engine(log = { lines += it })
        val plan = h.setupPlan(takeover = false)
        engine.start(plan, h.tv, plan.hash, h.pass())
        h.settle(engine)

        val install = plan.steps.first { it.op is Op.InstallStream }.index
        val failed = h.records(plan).filterIsInstance<JournalRecord.Failed>().single { it.i == install }
        assertEquals(
            "INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package com.gathin.tvhome signatures do not match newer version",
            failed.stderrHead,
        )
        assertTrue(lines.any { it.startsWith("engine: install check of ${h.launcher.pkg.value}: ") }, lines.toString())
    }

    @Test fun aStateReadFailureKeepsTheRefusalText() = runTest(timeout = TEST_TIMEOUT) {
        val h = Harness(this)
        h.tv.installOutcome = InstallOutcome.Failed("INSTALL_FAILED_VERSION_DOWNGRADE", "Downgrade detected")
        val lines = mutableListOf<String>()
        val engine = h.engine(log = { lines += it })
        val plan = h.setupPlan(takeover = false)
        engine.start(plan, h.tv, plan.hash, h.pass())
        h.settle(engine)

        val install = plan.steps.first { it.op is Op.InstallStream }.index
        val failed = h.records(plan).filterIsInstance<JournalRecord.Failed>().single { it.i == install }
        assertEquals("INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected", failed.stderrHead)
        assertTrue(
            lines.any { it == "engine: install check of ${(plan.steps[install].op as Op.InstallStream).pkg.value}: its state could not be read (launcher)" },
            lines.toString(),
        )
    }

    @Test fun otherInstallRefusalsDoNotReadInstalledApkState() = runTest(timeout = TEST_TIMEOUT) {
        val h = Harness(this)
        h.tv.installOutcome = InstallOutcome.Failed("INSTALL_FAILED_INSUFFICIENT_STORAGE", "no space")
        h.prober.installedApkState = orphanInUser10
        val engine = h.engine()
        val plan = h.setupPlan(takeover = false)
        engine.start(plan, h.tv, plan.hash, h.pass())
        h.settle(engine)

        assertTrue(h.prober.calls.none { it.startsWith("installedApk ") })
    }
}
