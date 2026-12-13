package com.byd.extend;

import org.junit.Test;
import static org.junit.Assert.*;

/** Controlled Android 10 dumpsys text into the real filter; no system result is fabricated as success. */
public class AccessibilityDumpStateTest {
    // Layout of the DiLink 3 AccessibilityManagerService.dump: UiAutomation sits inside the user
    // attributes; only windows follow "Binding services".
    private static final String DUMP = "ACCESSIBILITY MANAGER (dumpsys accessibility)\n\n"
            + "User state[attributes:{id=0, currentUser=true, installedServiceCount=3, "
            + "Ui Automation[eventTypes=TYPES_ALL_MASK]\n"
            + "}\n"
            + "     Bound services:{}\n"
            + "     Enabled services:{com.byd.extend/.WeatherRefreshAccessibilityService}\n"
            + "     Binding services:{com.byd.extend/.WeatherRefreshAccessibilityService}]\n\n"
            + "Window[AccessibilityWindowInfo[title=Private chat with Alice, displayId=0]],\n"
            + "Window[AccessibilityWindowInfo[title=Home Automation, displayId=0]]\n";

    @Test public void keepsBindingStateAndUiAutomationButDropsWindowTitles() {
        String state = AccessibilitySettingsWriter.serviceBindingState(DUMP);
        assertTrue(state.contains("Binding services:{com.byd.extend/.WeatherRefreshAccessibilityService}"));
        assertTrue(state.contains("Bound services:{}"));
        assertTrue(state.contains("Ui Automation[eventTypes"));
        assertFalse(state.contains("Private chat"));
        assertFalse(state.contains("Home Automation"));
    }

    @Test public void retainsCrashedServicesWithoutFollowingWindows() {
        String state = AccessibilitySettingsWriter.serviceBindingState(DUMP.replace("}]\n\nWindow[",
                "}\n    Crashed services:{{com.example/.Other}}]\n\nWindow[").replace("Ui Automation[", "UiAutomation["));
        assertTrue(state.contains("UiAutomation["));
        assertTrue(state.contains("Crashed services:{{com.example/.Other}}"));
        assertFalse(state.contains("Window["));
        assertEquals("", AccessibilitySettingsWriter.serviceBindingState(
                "User state[\nWindow[title=Private chat]\nBinding services:{}"));
    }

    @Test public void android12AutomationAfterClientListKeepsOnlyMarkerForRequestedUser() {
        String dump = "User state[\n attributes:{id=10, value=true}\n Bound services:{foreign}\n Binding services:{}\n"
                + "User state[\n attributes:{id=0, value=true}\n Bound services:{}\n Binding services:{}\n"
                + " Crashed services:{}\n Client list info:{sensitive}\nUi Automation[eventTypes=ALL]\n"
                + "Window[title=private]\n";
        String state = AccessibilitySettingsWriter.serviceBindingState(dump, 0);
        assertTrue(state.contains("Ui Automation[present]"));
        assertFalse(state.contains("foreign"));
        assertFalse(state.contains("private"));
        assertFalse(state.contains("sensitive"));
        assertEquals("", AccessibilitySettingsWriter.serviceBindingState(dump, 11));
    }

    @Test public void incidentOnlyReportsComponentsAndKnownAutomationProcesses() {
        assertEquals("a/.One:b/b.Two:[invalid]", AccessibilitySettingsWriter.componentList(
                "a/.One:b/b.Two:secret value"));
        assertEquals("unset", AccessibilitySettingsWriter.componentList(null));
        assertEquals("41/uiautomator,42/io.appium.uiautomator2.server",
                AccessibilitySettingsWriter.automationProcesses(" PID NAME\n 41 uiautomator\n"
                        + "42 io.appium.uiautomator2.server\n43 private.app\n44 uiautomator --password=secret"));
    }

    @Test public void snapshotsKeepTheirOwnDisconnectWhenRepairWinsOrFails() {
        AccessibilityIncident.Incident first = new AccessibilityIncident.Incident("first", 1);
        first.writing(300);
        first.writing(600);
        first.connected = 1100;
        AccessibilityIncident.Incident second = new AccessibilityIncident.Incident("second", 5000);
        second.writing(5300);
        assertEquals("before_repair", first.phaseAt(290));
        assertEquals("repair_started", first.phaseAt(301));
        assertEquals("reconnected", first.phaseAt(1200));
        assertEquals("before_repair", second.phaseAt(5100));
        assertEquals("repair_started", second.phaseAt(7000));
    }

    @Test public void unknownFormatKeepsNoWindowContent() {
        assertEquals("", AccessibilitySettingsWriter.serviceBindingState(
                "Window[title=Private chat]\nsomething else"));
        assertEquals("", AccessibilitySettingsWriter.serviceBindingState(null));
    }

    @Test public void restartRequiresUnboundOwnComponentInCurrentUser() {
        // Packet 9, helper-service-20261118-153042. Keep only the state used by the parser.
        String state = "ACCESSIBILITY MANAGER (dumpsys accessibility)\n"
                + "User state[attributes:{id=0, currentUser=true, installedServiceCount=6}\n"
                + "     Bound services:{Service[label=.custom.StatusBarAcces…]}\n"
                + "     Enabled services:{{com.byd.extend/com.byd.extend.WeatherRefreshAccessibilityService}}\n"
                + "     Binding services:{{com.byd.extend/com.byd.extend.WeatherRefreshAccessibilityService}}]\n";
        String services = "ACTIVITY MANAGER SERVICES (dumpsys activity services)\n"
                + "  User 0 active services:\n"
                + "  * ServiceRecord{9bde72f u0 com.byd.extend/.RecoveryNotificationListener}\n"
                + "  * ServiceRecord{ec9f241 u0 com.byd.extend/.CameraHelperService}\n"
                + "  * ConnectionRecord{e847ae8 u0 CR FGSA DEAD com.byd.extend/.WeatherRefreshAccessibilityService:@5371c0b}\n";
        assertTrue(LegacyAccessibilityRecovery.hasStrandedBinding(state, services, 0));
        assertFalse(LegacyAccessibilityRecovery.hasStrandedBinding(state, services, 10));
        assertFalse(LegacyAccessibilityRecovery.hasStrandedBinding(DUMP, services, 0));
        assertFalse(LegacyAccessibilityRecovery.hasStrandedBinding(
                state.substring(0, state.indexOf("Binding services:")), services, 0));
        assertFalse(LegacyAccessibilityRecovery.hasStrandedBinding(state,
                services + "  * ServiceRecord{a535 u0 com.byd.extend/.WeatherRefreshAccessibilityService}\n", 0));
    }

    @Test public void appOpReadbackDistinguishesDeniedDefaultAndAllowed() {
        assertTrue(LegacyAccessibilityRecovery.deniedAppOp("BIND_ACCESSIBILITY_SERVICE: ignore; time=+5s"));
        assertFalse(LegacyAccessibilityRecovery.deniedAppOp("No operations.\nDefault mode: allow"));
        assertTrue(LegacyAccessibilityRecovery.allowedAppOp("BIND_ACCESSIBILITY_SERVICE: allow"));
        assertFalse(LegacyAccessibilityRecovery.allowedAppOp(
                "Uid mode: BIND_ACCESSIBILITY_SERVICE: ignore\nBIND_ACCESSIBILITY_SERVICE: allow"));
    }
}
