package dev.lowlatency.sample;
import android.app.Activity;
import android.content.*;
import android.os.*;
import android.widget.*;
import dev.lowlatency.remote.IRemoteControl;

public class SampleActivity extends Activity {
    private IRemoteControl api;
    private boolean bindAttempted;
    private RemoteStarter pending;
    private TextView output;
    private final ServiceConnection conn = new ServiceConnection() {
        public void onServiceConnected(ComponentName n, IBinder i) { api=IRemoteControl.Stub.asInterface(i); status(); }
        public void onServiceDisconnected(ComponentName n) { api=null; output.setText("已断开"); }
    };
    private void status() { try { output.setText(api==null?"未连接":api.getStatus()); } catch(Exception e) { output.setText(e.toString()); } }
    private void startRemote() {
        if (pending != null) return;
        output.setText("正在等待远控服务就绪");
        pending = RemoteStarter.startAndAwaitReady(this, 30000, (outcome, detail) -> {
            pending = null;
            if (outcome == RemoteStarter.Outcome.CANCELLED) return;
            if (outcome == RemoteStarter.Outcome.READY || outcome == RemoteStarter.Outcome.BUSY)
                output.setText(detail);
            else output.setText(outcome + "  " + detail);
        });
    }
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout view=new LinearLayout(this); view.setOrientation(1); setContentView(view);
        output=new TextView(this); view.addView(output);
        for(String action:new String[]{"启动","停止","查询"}) {
            Button button=new Button(this); button.setText(action); view.addView(button);
            button.setOnClickListener(v->{ try {
                if(action.equals("启动")) {startRemote(); return;}
                if(api==null) { output.setText("未连接"); return; }
                if(action.equals("停止")) {
                    if(pending!=null) pending.cancel();
                    api.stop();
                }
                status();
            } catch(Exception e) {output.setText(e.toString());} });
        }
    }
    protected void onStart() {
        super.onStart();
        bindAttempted = true;
        try {
            if (!bindService(RemoteStarter.intent(), conn, BIND_AUTO_CREATE))
                output.setText("BIND_REJECTED  系统返回 bindService=false");
        } catch (RuntimeException e) { output.setText("BIND_REJECTED  " + e); }
    }
    protected void onStop() {
        if (pending != null) pending.cancel();
        if (bindAttempted) {
            try { unbindService(conn); } catch (IllegalArgumentException notRegistered) { }
        }
        bindAttempted = false;
        api = null;
        super.onStop();
    }
}
