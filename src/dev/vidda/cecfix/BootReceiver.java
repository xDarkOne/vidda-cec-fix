package dev.vidda.cecfix;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();
        Intent svc = new Intent(context, CecFixService.class);
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            svc.setAction(CecFixService.ACTION_START);
        } else {
            svc.setAction(action);
            if (intent.getExtras() != null) {
                svc.putExtras(intent.getExtras());
            }
        }
        context.startForegroundService(svc);
    }
}
