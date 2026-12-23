package com.byd.extend;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public final class ShellRecoveryReceiver extends BroadcastReceiver {
    private static final String TAG = "BydExtendRecovery";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !GuardRecovery.ACTION_SHELL_RECOVERY.equals(intent.getAction())) {
            return;
        }
        String id = GuardRecovery.readRequestId(intent);
        boolean periodic = intent.getBooleanExtra(GuardRecovery.EXTRA_AVAS_PERIODIC, false);
        AvasRecoveryJournal.event(context, "shell_recovery_receiver_entered",
                "request_id", id, "periodic", periodic);
        if (CameraHelperService.healthyForPeriodicWake(periodic)) {
            AvasRecoveryJournal.event(context, "shell_recovery_receiver_complete",
                    "request_id", id, "skipped", "healthy_service");
            return;
        }
        boolean accepted = GuardRecovery.startService(context, "shell_helper_wake", id);
        Log.i(TAG, "recovery_receiver_complete accepted=" + accepted);
        AvasRecoveryJournal.event(context, "shell_recovery_receiver_complete",
                "request_id", id, "accepted", accepted);
    }
}
