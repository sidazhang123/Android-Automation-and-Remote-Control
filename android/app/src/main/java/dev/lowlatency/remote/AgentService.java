package dev.lowlatency.remote;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.*;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

public class AgentService extends Service {
    static volatile Intent projection;
    static volatile boolean configurationOpen;
    static volatile AgentService current;
    private volatile boolean online, active;
    private static long startPendingUntil;
    private static final String CHANNEL="visible-control-v1";
    private static final int NOTE=31;
    private final ScheduledThreadPoolExecutor serial=new ScheduledThreadPoolExecutor(1);
    private volatile boolean dying;
    private volatile boolean stopping;
    private volatile boolean wakePrepared;
    private volatile WebSocketClient socket;
    private RtcSession peer;
    private volatile String sid="",endedSid="";
    private int failures;
    private long lastRx, lastPing;
    private ScheduledFuture<?> heartbeat;
    private ScheduledFuture<?> retry;
    private ScheduledFuture<?> handshakeTimeout;
    private BroadcastReceiver unlockReceiver;
    private PowerManager.WakeLock activeScreen;
    @SuppressWarnings("deprecation")
    private void keepActiveScreen(){
        if(!active||!canOperate())return;
        // OwnerScreen protects settings before it releases this lock. Never acquire its monitor
        // while holding the service monitor, or a settings-open can deadlock a heartbeat.
        synchronized(this){
            if(dying||stopping||!active||configurationOpen||!allowed(this))return;
            if(activeScreen==null){
                activeScreen=getSystemService(PowerManager.class).newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK,"remote-control:visible-session");
                activeScreen.setReferenceCounted(false);
            }
            activeScreen.acquire(20000);
        }
    }
    private synchronized void releaseScreen(){
        if(activeScreen!=null && activeScreen.isHeld())activeScreen.release();
        activeScreen=null;
    }
    static boolean allowed(Context c){return Store.prefs(c).getBoolean("enabled",false);}
    static boolean autoStartOnBoot(Context c){return ServicePreferences.auto(c);}
    static synchronized void setAutoStartOnBoot(Context c,boolean enabled){
        if(ServicePreferences.auto(c)==enabled)return;
        ServicePreferences.setAuto(c,enabled);
        EventLog.record(c,enabled?EventLog.Event.BOOT_OPTION_ON:EventLog.Event.BOOT_OPTION_OFF);
    }
    private static boolean notificationsAllowed(Context c){
        NotificationManager manager=c.getSystemService(NotificationManager.class);
        NotificationChannel channel=manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled()&&(channel==null||channel.getImportance()!=NotificationManager.IMPORTANCE_NONE);
    }
    private static class StartRequirement extends IllegalStateException {
        StartRequirement(String message){super(message);}
    }
    private static void checkStart(Context c){
        try {Enrollment.origin(c);} catch(Exception ex){throw new StartRequirement("请先设置有效的 HTTPS 服务地址");}
        if(Build.VERSION.SDK_INT>=33 && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) throw new StartRequirement("请在手机端允许服务通知");
        if(!notificationsAllowed(c))throw new StartRequirement("请在手机端允许远控运行状态通知");
    }
    private static boolean requestStart(Context c,boolean retryConnection){
        AgentService service=current;
        if(service!=null&&!service.dying&&!service.stopping){
            if(retryConnection)service.post(()->{if(service.socket==null)service.connect();});
            return false;
        }
        long now=SystemClock.elapsedRealtime();
        if(now<startPendingUntil)return false;
        c.startForegroundService(new Intent(c,AgentService.class));
        startPendingUntil=now+10000;return true;
    }
    private static String recordStartFailure(Context context,RuntimeException failure,EventLog.Event event){
        if(Build.VERSION.SDK_INT>=31 && failure instanceof ForegroundServiceStartNotAllowedException)
            event=EventLog.Event.BACKGROUND_START_REJECTED;
        String reason=failure instanceof StartRequirement?failure.getMessage():event.label;
        Store.prefs(context).edit().putString("lastError",reason).apply();
        EventLog.record(context,event);
        return reason;
    }
    static synchronized void enable(Context c){
        boolean before=ServicePreferences.reconcile(c,false);
        boolean openBefore=ServicePreferences.resumeOnOpen(c);
        try{checkStart(c);ServicePreferences.runtime(c,true);requestStart(c,true);EventLog.record(c,EventLog.Event.ENABLE_REQUESTED);}
        catch(RuntimeException failure){
            ServicePreferences.runtime(c,before,openBefore);
            recordStartFailure(c,failure,EventLog.Event.START_FAILED);throw failure;
        }
    }
    static synchronized void onBootEvent(Context c,String action){
        try{
            if(!ServicePreferences.reconcile(c,true))return;
            checkStart(c);
            if(requestStart(c,true))EventLog.record(c,EventLog.Event.BOOT_START);
        }catch(RuntimeException restricted){
            recordStartFailure(c,restricted,EventLog.Event.BOOT_BLOCKED);
        }
    }
    static synchronized String restore(Context c,boolean opened){
        boolean changed=false;
        try{
            if(!ServicePreferences.shouldRestore(c,opened))return null;
            checkStart(c);
            AgentService service=current;
            if(service!=null&&!service.dying&&!service.stopping)return null;
            if(!allowed(c)){
                ServicePreferences.runtime(c,true);
                changed=true;
            }
            if(requestStart(c,false))
                EventLog.record(c,opened?EventLog.Event.APP_OPEN_RESTORE:EventLog.Event.UPDATE_RESTORE);
            return null;
        }catch(RuntimeException failure){
            if(changed)ServicePreferences.runtime(c,false,true);
            return recordStartFailure(c,failure,EventLog.Event.START_FAILED);
        }
    }
    static synchronized void disable(Context c){
        ServicePreferences.runtime(c,false);startPendingUntil=0;
        AgentService service=current;
        if(service!=null){service.stopping=true;if(service.active){WakeGate.cancel();service.releaseScreen();}}
        c.stopService(new Intent(c,AgentService.class));projection=null;
        EventLog.record(c,EventLog.Event.STOP_REQUESTED);
    }
    static JSONObject status(Context c){
        AgentService s=current;boolean alive=s!=null&&!s.dying&&!s.stopping,enabled=allowed(c);
        return Json.of("version",1,"enabled",enabled,"autoStartOnBoot",autoStartOnBoot(c),"running",alive,
            "coordinatorConnected",alive&&s.online,"sessionActive",alive&&s.active,
            "readyForConnection",enabled&&alive&&!s.active&&s.authenticatedLink()&&!OwnerScreen.protectedOwner(c),
            "lastError",Store.prefs(c).getString("lastError",""));
    }
    private void error(String s){Store.prefs(this).edit().putString("lastError",s).apply();}
    private boolean secureLocked(){KeyguardManager keyguard=getSystemService(KeyguardManager.class);return keyguard.isDeviceSecure()&&(keyguard.isKeyguardLocked()||keyguard.isDeviceLocked());}
    private boolean authenticatedLink(){WebSocketClient s=socket;return !dying&&!stopping&&allowed(this)&&online&&s!=null&&s.isOpen()&&(sid.isEmpty()||!sid.equals(endedSid))&&getSystemService(NotificationManager.class).areNotificationsEnabled();}
    boolean canOperate(){return authenticatedLink()&&!configurationOpen&&!OwnerScreen.protectedOwner(this)&&(!wakePrepared||!secureLocked());}
    static void localConfiguration(){
        configurationOpen=true;WakeGate.cancel();
        AgentService service=current;
        if(service!=null)service.releaseScreen();
        if(service!=null) service.post(()->{if(service.peer!=null)service.end("手机主人正在配置");});
    }
    void post(Runnable f){if(!dying)try{serial.execute(()->{if(!dying)f.run();});}catch(RejectedExecutionException ignored){}}
    private void notifyState(){
        if(dying||current!=this)return;
        PendingIntent open=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,2,new Intent(this,AgentService.class).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE);
        Notification note=new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle(active?"正在远程控制本机":"本人设备远控服务").setContentText(active?"正在共享屏幕；可随时停止":online?"已连接协调服务器":"正在等待网络").setOngoing(true).setContentIntent(open).addAction(0,"停止",stop).build();
        startForeground(NOTE,note);
    }
    public void onCreate(){
        super.onCreate();current=this;serial.setRemoveOnCancelPolicy(true);
        synchronized(AgentService.class){startPendingUntil=0;}
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL,"远控运行状态",NotificationManager.IMPORTANCE_LOW));
        try{notifyState();}catch(RuntimeException restricted){
            error("系统未允许显示远控前台服务");EventLog.record(this,EventLog.Event.START_FAILED);
            dying=true;stopSelf();return;
        }
        EventLog.record(this,EventLog.Event.SERVICE_STARTED);
        watchFirstUnlock();
        post(this::scheduleHeartbeat);
    }
    private void watchFirstUnlock(){
        UserManager user=getSystemService(UserManager.class);
        if(user.isUserUnlocked())return;
        unlockReceiver=new BroadcastReceiver(){
            @Override public void onReceive(Context c,Intent i){
                if(Intent.ACTION_USER_UNLOCKED.equals(i.getAction())&&user.isUserUnlocked()){
                    stopWatchingUnlock();
                    if(!stopping&&allowed(c))post(()->{if(socket==null)connect();});
                }
            }
        };
        // Android sends USER_UNLOCKED only to dynamically registered receivers.
        if(Build.VERSION.SDK_INT>=33)registerReceiver(unlockReceiver,new IntentFilter(Intent.ACTION_USER_UNLOCKED),Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(unlockReceiver,new IntentFilter(Intent.ACTION_USER_UNLOCKED));
        if(user.isUserUnlocked())stopWatchingUnlock();
    }
    private void stopWatchingUnlock(){
        if(unlockReceiver!=null){unregisterReceiver(unlockReceiver);unlockReceiver=null;}
    }
    public int onStartCommand(Intent i,int flags,int startId){
        if(dying){stopSelf();return START_NOT_STICKY;}
        if(i!=null&&"STOP".equals(i.getAction())){disable(this);stopSelf();return START_NOT_STICKY;}
        if(!ServicePreferences.reconcile(this,false)){stopSelf();return START_NOT_STICKY;}
        stopping=false;
        post(()->{if(socket==null)connect();});return START_STICKY;
    }
    private void connect(){
        if(dying||stopping||!allowed(this)||socket!=null)return;
        if(retry!=null){retry.cancel(false);retry=null;}
        try {
            Enrollment.ensure(this);
            if(dying||!allowed(this))return;
            String origin=Enrollment.origin(this);String auth=DeviceKey.token(this);
            java.util.concurrent.atomic.AtomicBoolean rejected=new java.util.concurrent.atomic.AtomicBoolean();
            WebSocketClient client=new WebSocketClient(URI.create("wss"+origin.substring(5)+"/ws"),new DeviceHandshake(rejected),Collections.singletonMap("Authorization","Bearer "+auth),10000) {
                @Override public void onOpen(ServerHandshake h){post(()->{if(socket!=this)return;cancelHandshakeTimeout();online=true;failures=0;lastRx=SystemClock.elapsedRealtime();lastPing=lastRx;error("");EventLog.record(AgentService.this,EventLog.Event.COORDINATOR_ONLINE);notifyState();});}
                @Override public void onMessage(String data){
                    if(data.length()>256*1024){close();return;}
                    try{JSONObject m=new JSONObject(data);if(socket==this&&"end".equals(m.optString("type"))){endedSid=m.optString("sessionId");if(endedSid.equals(sid)){WakeGate.cancel();releaseScreen();}}}catch(JSONException ignored){}
                    post(()->{if(socket!=this)return;lastRx=SystemClock.elapsedRealtime();handle(data);});
                }
                @Override public void onClose(int code,String reason,boolean remote){if(socket==this){WakeGate.cancel();releaseScreen();}post(()->{
                    if(socket!=this)return;
                    if(rejected.get()&&allowed(AgentService.this)){
                        EventLog.record(AgentService.this,EventLog.Event.IDENTITY_ERROR);
                        try{if(!Enrollment.recover(AgentService.this,auth))error("旧版设备凭据已失效，请在本机重新配对");}
                        catch(Exception e){error("设备身份恢复失败，将自动重试");}
                    }
                    dropped();
                });}
                @Override public void onError(Exception ex){post(()->{if(socket==this)error("协调连接异常，请检查网络和设备授权");});}
            };
            client.setConnectionLostTimeout(0);socket=client;client.connect();
            handshakeTimeout=serial.schedule(()->{
                if(socket!=client||online)return;
                abortTransport(client);dropped();
            },20,TimeUnit.SECONDS);
        }catch(Exception e){
            if(!getSystemService(UserManager.class).isUserUnlocked()){
                error("系统首次解锁前暂不可用，将自动重试");EventLog.record(this,EventLog.Event.WAITING_UNLOCK);
            }else error(Store.prefs(this).contains("sealed")?"暂时连不上协调服务，将自动重试":"暂时无法创建设备身份，将自动重试");
            dropped();
        }
    }
    private void dropped(){
        cancelHandshakeTimeout();
        if(online)EventLog.record(this,EventLog.Event.COORDINATOR_OFFLINE);
        socket=null;online=false;endLocal();notifyState();
        int delay=BootPolicy.backoffSeconds(failures);
        if(!dying&&!stopping&&allowed(this)&&failures==0)EventLog.record(this,EventLog.Event.NETWORK_RETRY);
        failures=Math.min(6,failures+1);
        if(retry!=null)retry.cancel(false);
        if(!dying&&allowed(this))retry=serial.schedule(this::connect,delay,TimeUnit.SECONDS);
    }
    private void cancelHandshakeTimeout(){if(handshakeTimeout!=null){handshakeTimeout.cancel(false);handshakeTimeout=null;}}
    private static void abortTransport(WebSocketClient client){
        try{client.close();}catch(RuntimeException ignored){}
        try{java.net.Socket stream=client.getSocket();if(stream!=null)stream.close();}catch(java.io.IOException ignored){}
    }
    private void tick(){
        if(dying)return;
        if(!allowed(this)){stopSelf();return;}
        if(socket!=null&&socket.isOpen()){
            long t=SystemClock.elapsedRealtime();
            if(!canOperate()&&peer!=null){end(secureLocked()?"local_unlock_required":"local-permission");return;}
            if(t-lastRx>(active?20000:90000)){abortTransport(socket);dropped();return;}
            if(active)keepActiveScreen();
            if(t-lastPing>=(active?5000:30000)){send(Json.of("type","ping"));lastPing=t;}
        }
    }
    private void scheduleHeartbeat(){
        if(heartbeat!=null)heartbeat.cancel(false);
        if(dying)return;
        heartbeat=serial.schedule(()->{
            try{tick();}catch(Exception e){error("信令维护失败");}
            if(!dying)scheduleHeartbeat();
        },active?5:30,TimeUnit.SECONDS);
    }
    void send(JSONObject msg){if(socket!=null&&socket.isOpen()) try{socket.send(msg.toString());} catch(RuntimeException ignored){}}
    void failure(RtcSession who,String reason){if(peer==who)end(reason);}
    void end(String reason){
        if(!sid.isEmpty())send(Json.of("type","end","sessionId",sid,"reason",reason));
        error(reason);endLocal();notifyState();
    }
    private void endLocal(){
        boolean accepted=!sid.isEmpty();
        if(accepted){WakeGate.cancel();releaseScreen();EventLog.record(this,EventLog.Event.SESSION_ENDED);}
        wakePrepared=false;
        RtcSession previous=peer;peer=null;sid="";active=false;
        if(previous!=null)previous.close();else if(accepted)RootDisplay.stop();
        scheduleHeartbeat();
    }
    private void handle(String data){
        try{
            JSONObject msg=new JSONObject(data);String type=msg.getString("type");
            if(type.equals("ping")){send(Json.of("type","pong"));return;}
            if(type.equals("pong"))return;
            if(type.equals("session")){
                String newId=msg.getString("sessionId");
                if(newId.equals(endedSid)||!msg.getString("deviceId").equals(Store.prefs(this).getString("id",""))||peer!=null||!authenticatedLink()
                        ||!OwnerScreen.prepare(this)||newId.equals(endedSid)||!canOperate()){send(Json.of("type","end","sessionId",newId,"reason","device-unavailable"));return;}
                sid=newId;active=true;EventLog.record(this,EventLog.Event.SESSION_STARTED);scheduleHeartbeat();notifyState();
                try{WakeGate.prepare(this);}catch(Exception wake){
                    String code=String.valueOf(wake.getMessage());
                    if("local_unlock_required".equals(code))EventLog.record(this,EventLog.Event.WAITING_UNLOCK);
                    else EventLog.record(this,"wake_timeout".equals(code)?EventLog.Event.WAKE_TIMEOUT:EventLog.Event.WAKE_FAILED);
                    end(Arrays.asList("local_unlock_required","wake_failed","wake_timeout").contains(code)?code:"wake_failed");return;
                }
                wakePrepared=true;
                if(!canOperate()||!newId.equals(sid))throw new IllegalStateException("本地授权状态已改变");
                keepActiveScreen();
                peer=new RtcSession(this,sid,msg.optBoolean("directOnly",false));
                peer.open(msg.getJSONArray("iceServers"));
                if(!canOperate()) {end("authorization-ended");return;}
                EventLog.record(this,EventLog.Event.MEDIA_READY);
                send(Json.of("type","ready","sessionId",sid));return;
            }
            if(type.equals("error")){error(msg.optString("code","signaling-error"));return;}
            if(peer==null||!sid.equals(msg.optString("sessionId")))return;
            if(type.equals("end")){endLocal();notifyState();return;}
            if(!canOperate()){end("local-permission");return;}
            if(type.equals("offer"))peer.offer(msg.getString("sdp"));
            else if(type.equals("candidate"))peer.candidate(msg.getJSONObject("candidate"));
            else if(type.equals("relay"))peer.relay(msg.getJSONArray("iceServers"));
        }catch(Exception e){end("设备端会话失败："+(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()));}
    }
    public void onDestroy(){
        stopWatchingUnlock();
        dying=true;if(active){WakeGate.cancel();releaseScreen();}if(current==this)current=null;
        online=false;active=false;projection=null;EventLog.record(this,EventLog.Event.SERVICE_STOPPED);
        serial.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        serial.execute(()->{cancelHandshakeTimeout();if(socket!=null)abortTransport(socket);socket=null;endLocal();});
        serial.shutdown();stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();
    }
    public IBinder onBind(Intent i){return null;}
}
