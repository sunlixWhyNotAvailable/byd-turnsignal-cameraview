package com.byd.extend

import android.os.Parcel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.lang.reflect.InvocationTargetException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class AdasInstallTest {
    @Test @Config(sdk = [26])
    fun android8RejectsAdasBeforeReadingSigningInfo() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        val failure = assertThrows(AdasFailure::class.java) { AdasPackage.manifestKey(pm) }
        assertEquals(AdasProblem.Unsupported, failure.problem)
    }

    @Test fun helperProtectionAllowsInspectionWithoutRepeatingUninstall() {
        val pkg = AdasIdentity(AdasKind.Compatible, 103, 3, token = "unchanged")
        val refused = AdasUi(pkg, AdasAction.Uninstall, AdasStep.Error, AdasProblem.Protected)
        assertTrue(refused.retryInspection)
        assertNull(AdasInstaller.nextAction(false, pkg, pkg, null, null))
        assertFalse(refused.copy(installed = pkg.copy(system = true)).retryInspection)
        assertFalse(refused.copy(installed = AdasIdentity(AdasKind.Unknown)).retryInspection)
    }

    @Test fun uninstallRequiresFreshConsentWithoutAnIncomingApk() {
        val installed = AdasIdentity(AdasKind.Compatible, 103, 3, token = "confirmed")
        val uninstall = AdasAction.Uninstall
        assertFalse(AdasRequest.Prepare.needsManifest(uninstall))
        assertFalse(AdasRequest.Apply.needsManifest(uninstall))
        assertEquals(uninstall, AdasInstaller.nextAction(false, installed, installed, uninstall, null))
        assertThrows(AdasFailure::class.java) {
            AdasInstaller.nextAction(false, installed, installed.copy(token = "changed"), uninstall, null)
        }
        assertThrows(AdasFailure::class.java) {
            AdasInstaller.nextAction(false, installed, installed, null, uninstall)
        }
        assertThrows(AdasFailure::class.java) {
            AdasInstaller.nextAction(true, installed, installed, uninstall, null)
        }
        assertThrows(AdasFailure::class.java) {
            AdasInstaller.nextAction(false, installed, installed, uninstall, AdasAction.Update)
        }
    }

    @Test fun manualInstallReconcilesWithoutSavedActionOrApplyingAgain() {
        val installed = AdasIdentity(AdasKind.Compatible, 103, 3, token = "verified")
        for (saved in listOf(null, AdasAction.Update)) {
            assertEquals(AdasAction.Recover, AdasInstaller.nextAction(true, installed, installed, null, saved))
        }
        assertNull(AdasInstaller.nextAction(false, installed, installed, null, null))
        fun blocked(actual: AdasIdentity, reason: AdasProblem, inspected: AdasIdentity = actual) {
            val error = assertThrows(AdasFailure::class.java) {
                AdasInstaller.nextAction(true, actual, inspected, null, null)
            }
            assertEquals(reason, error.problem)
        }
        blocked(installed, AdasProblem.Changed, installed.copy(token = "new"))
        blocked(installed.copy(system = true), AdasProblem.Protected)
        blocked(installed.copy(kind = AdasKind.Unknown), AdasProblem.Unknown)
        blocked(AdasIdentity(AdasKind.Missing), AdasProblem.Interrupted)
    }

    @Test fun android12LParsesSingleApkForUpdateAndRestore() {
        // Exercise Android's actual option parser, stopping before it creates an install session.
        val app = RuntimeEnvironment.getApplication()
        val type = Class.forName("com.android.server.pm.PackageManagerShellCommand")
        val parser = type.declaredConstructors.single().apply { isAccessible = true }.newInstance(null, app, null)
        val init = type.methods.single { it.name == "init" && it.parameterCount == 6 }
        val parse = type.getDeclaredMethod("makeInstallParams").apply { isAccessible = true }
        fun params(args: Array<String>): Any {
            init.invoke(parser, null, null, null, null, args, 1)
            return parse.invoke(parser)
        }
        val base = File(app.applicationInfo.sourceDir)
        assertTrue(base.isFile && base.length() > 0)
        val snapshot = AdasStore.Snapshot(AdasStore.INCOMING, listOf(base))
        for (replace in listOf(true, false)) {
            val result = params(snapshot.installArgs(replace))
            val session = ReflectionHelpers.getField<Any>(result, "sessionParams")
            assertEquals(base.length(), ReflectionHelpers.getField<Long>(session, "sizeBytes"))
            assertEquals(0, ReflectionHelpers.getField<Int>(result, "userId"))
            assertNull(type.getMethod("peekNextArg").invoke(parser))
        }

        // Reproduce the rejected legacy command and carry its real exception through the reply.
        val failure = assertThrows(InvocationTargetException::class.java) {
            params(snapshot.installArgs(true) + "-")
        }
        val problem = adasInstallProblem(failure.targetException.stackTraceToString())
        assertEquals(AdasProblem.InstallOption, problem)
        for (reason in listOf(problem, AdasProblem.Install, AdasProblem.ScenePause)) {
            val report = AdasReport(step = AdasStep.Error, problem = reason, backup = true)
            val reply = Parcel.obtain()
            try {
                report.send(reply)
                reply.setDataPosition(0)
                assertEquals(report, AdasReport.read(reply))
            } finally {
                reply.recycle()
            }
        }
    }
}
