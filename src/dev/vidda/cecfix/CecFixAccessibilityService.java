package dev.vidda.cecfix;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

public class CecFixAccessibilityService extends AccessibilityService {
    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Intent svc = new Intent(this, CecFixService.class);
        svc.setAction(CecFixService.ACTION_START);
        startForegroundService(svc);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Not used; keeps the :daemon process alive across Hisense STR sleep and cold boot.
    }

    @Override
    public void onInterrupt() {
    }
}
