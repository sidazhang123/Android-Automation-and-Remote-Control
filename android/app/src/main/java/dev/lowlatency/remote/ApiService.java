package dev.lowlatency.remote;

import dev.lowlatency.remote.common.Store;
import dev.lowlatency.remote.control.AgentService;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
public class ApiService extends Service {
    private void check() {
        String[] pkgs = getPackageManager().getPackagesForUid(Binder.getCallingUid());
        // A shared UID cannot distinguish authorized and unauthorized code.
        if (pkgs != null && pkgs.length == 1) {
            try {
                String expected = Store.prefs(this).getString("caller." + pkgs[0], "");
                if (!expected.isEmpty() && expected.equals(Store.fingerprint(this, pkgs[0]))) return;
            } catch (Exception ignored) {}
        }
        throw new SecurityException("调用方未经本机主人授权");
    }
    private final IRemoteControl.Stub binder = new IRemoteControl.Stub() {
        public void start() {
            check();
            long identity = Binder.clearCallingIdentity();
            try { AgentService.enable(ApiService.this); }
            finally { Binder.restoreCallingIdentity(identity); }
        }
        public void stop() {
            check();
            long identity = Binder.clearCallingIdentity();
            try { AgentService.disable(ApiService.this); }
            finally { Binder.restoreCallingIdentity(identity); }
        }
        public String getStatus() {
            check();
            long identity=Binder.clearCallingIdentity();
            try{return AgentService.status(ApiService.this).toString();}
            finally{Binder.restoreCallingIdentity(identity);}
        }
    };
    @Override public IBinder onBind(Intent intent) { return binder; }
}
