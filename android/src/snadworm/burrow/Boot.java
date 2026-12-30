package snadworm.burrow;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts Burrow with the phone and after an update, unless the owner had stopped it. */
public class Boot extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if ((Intent.ACTION_BOOT_COMPLETED.equals(i.getAction()) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) && Burrow.settings(c).getBoolean("run", false)) Burrow.wake(c);
    }
}
