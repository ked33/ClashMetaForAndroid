package com.github.kr328.clash.service.root;

import android.os.IBinder;
import android.os.Process;
import android.system.Os;
import android.system.StructPollfd;
import android.util.Log;

import androidx.annotation.Keep;

import com.github.kr328.clash.service.R;

import java.io.FileDescriptor;
import java.lang.reflect.Method;

/** Runs under app_process for the lifetime of one ready Root session. */
@Keep
public final class RootStatusIcon {
    private static final String TAG = "CMFA-Root";
    private static final String SERVICE = "com.android.internal.statusbar.IStatusBarService";

    public static void main(String[] args) {
        if (Process.myUid() != 0 || (args.length != 2 && args.length != 3)) return;
        try {
            String pkg = args[0];
            String slot = pkg + ".cmfa_root_" + Integer.parseInt(args[1]);
            IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "statusbar");
            if (binder == null) throw new IllegalStateException("No status bar service");
            Object bar = Class.forName(SERVICE + "$Stub").getMethod("asInterface", IBinder.class)
                    .invoke(null, binder);
            // Use the platform's own AIDL proxy. Transaction numbers vary by Android version.
            Class<?> api = Class.forName(SERVICE);
            Method remove = api.getMethod("removeIcon", String.class);
            if (args.length == 3) {
                if ("remove".equals(args[2])) remove.invoke(bar, slot);
                return;
            }
            Method set = api.getMethod("setIcon", String.class, String.class,
                    int.class, int.class, String.class);

            // Avoid publishing a late icon if the helper stopped during VM startup.
            StructPollfd pipe = new StructPollfd();
            pipe.fd = FileDescriptor.in;
            if (Os.poll(new StructPollfd[] {pipe}, 0) != 0) return;
            try {
                set.invoke(bar, slot, pkg, R.drawable.ic_root_status_key, 0, "Clash Root");
                System.in.read(); // No data, only EOF when the session ends.
            } finally {
                remove.invoke(bar, slot);
            }
        } catch (Exception | LinkageError e) {
            Log.w(TAG, "Root status icon unavailable", e);
            System.exit(1);
        }
    }
}
