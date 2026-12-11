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
    static final String CHANNEL="visible-control-v1";
    private static final int NOTE=31;
    private final ScheduledThreadPoolExecutor serial=new ScheduledThreadPoolExecutor(1);
    private volatile boolean dying;
    private volatile boolean stopping;
    private volatile boolean stoppedByOwner;
    private volatile boolean wakePrepared;
    private volatile WebSocketClient socket;
    private RtcSession peer;
    private volatile String sid="",endedSid="";
    private int failures;
    private long lastRx, lastPing;
    private ScheduledFuture<?> heartbeat;
    private ScheduledFuture<?> retry;
    private ScheduledFuture<?> handshakeTimeout;
    // Session and timers are exclusively mutated on serial. An idle signaling retry may
    // call endLocal again and must leave the original disconnect deadline intact.
    private ScheduledFuture<?> standbyTimer, mediaTimeout;
    private ScheduledFuture<?> firstControlTimeout;
    private long standbyGeneration, mediaLostAt = -1, lastSessionEnd = -1;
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
    private synchronized void holdForReconnect(long millis){
        if(!dying&&!stopping&&!configurationOpen&&activeScreen!=null&&millis>0)
            activeScreen.acquire(millis+2000);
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
            if(StandbyAlarm.restoreSleeping(c,false))return;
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
            if(!opened&&StandbyAlarm.restoreSleeping(c,true))return null;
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
        StandbyAlarm.cancel(c);
        AgentService service=current;
        if(service!=null){service.stoppedByOwner=true;service.stopping=true;if(service.active)WakeGate.cancel();service.releaseScreen();}
        c.stopService(new Intent(c,AgentService.class));projection=null;
        StandbyAlarm.reportStop(c);
        EventLog.record(c,EventLog.Event.STOP_REQUESTED);
    }
    static JSONObject status(Context c){
        AgentService s=current;boolean alive=s!=null&&!s.dying&&!s.stopping,enabled=allowed(c);
        return Json.of("version",1,"enabled",enabled,"autoStartOnBoot",autoStartOnBoot(c),"running",alive,
            "coordinatorConnected",alive&&s.online,"sessionActive",alive&&s.active,"deepStandby",enabled&&StandbyAlarm.ticket(c)>0,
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
        if(service!=null) service.post(()->{
            if(service.standbyTimer!=null&&service.lastSessionEnd>=0){
                // 保护本机操作，保留原定的网络休眠时刻。
                service.lastSessionEnd=-1;
                service.releaseScreen();
                RootBridge.close();
            }
            if(service.peer!=null)service.end(SessionEnd.LOCAL_PERMISSION);
        });
    }
    void post(Runnable f){if(!dying)try{serial.execute(()->{if(!dying)f.run();});}catch(RejectedExecutionException ignored){}}
    private void notifyState(){
        if(dying||current!=this)return;
        PendingIntent open=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,2,new Intent(this,AgentService.class).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE);
        Notification note=new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle(active?"正在远程控制本机":"远程协助待连接").setContentText(active?"正在共享屏幕；可随时停止":online?"已连接协调服务器":"正在等待网络").setOngoing(true).setContentIntent(open).addAction(0,"停止",stop).build();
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
        // 系统在服务退出与进程回收的交界重建时，继续已登记的深待机。
        if(i==null&&StandbyAlarm.ticket(this)>0){stopSelf();return START_NOT_STICKY;}
        stopping=false;stoppedByOwner=false;
        post(()->{
            if(!active&&standbyTimer==null)armFastWindow(-1);
            if(socket==null)connect();
        });return START_STICKY;
    }
    private void connect(){
        if(dying||stopping||!allowed(this)||socket!=null)return;
        if(retry!=null){retry.cancel(false);retry=null;}
        try {
            Enrollment.ensure(this);
            String origin=Enrollment.origin(this);String auth=DeviceKey.token(this);
            final long revision;
            synchronized(AgentService.class){
                if(dying||stopping||current!=this||!allowed(this))return;
                revision=ServicePreferences.nextStandbyRevision(this);
            }
            java.util.concurrent.atomic.AtomicBoolean rejected=new java.util.concurrent.atomic.AtomicBoolean();
            WebSocketClient client=new WebSocketClient(URI.create("wss"+origin.substring(5)+"/ws?standbyRevision="+revision),new DeviceHandshake(rejected),Collections.singletonMap("Authorization","Bearer "+auth),10000) {
                @Override public void onOpen(ServerHandshake h){post(()->{if(socket!=this)return;cancelHandshakeTimeout();online=true;failures=0;lastRx=SystemClock.elapsedRealtime();lastPing=lastRx;error("");EventLog.record(AgentService.this,EventLog.Event.COORDINATOR_ONLINE);notifyState();});}
                @Override public void onMessage(String data){
                    if(data.length()>256*1024){close();return;}
                    try{JSONObject m=new JSONObject(data);if(socket==this&&"end".equals(m.optString("type"))){endedSid=m.optString("sessionId");if(endedSid.equals(sid))WakeGate.cancel();}}catch(JSONException ignored){}
                    post(()->{if(socket!=this)return;lastRx=SystemClock.elapsedRealtime();handle(data);});
                }
                @Override public void onClose(int code,String reason,boolean remote){if(socket==this)WakeGate.cancel();post(()->{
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
            synchronized(AgentService.class){
                if(dying||stopping||current!=this||!allowed(this)||ServicePreferences.standbyRevision(this)!=revision)return;
                client.setConnectionLostTimeout(0);socket=client;client.connect();
            }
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
            if(!canOperate()&&peer!=null){end(secureLocked()?SessionEnd.LOCAL_UNLOCK:SessionEnd.LOCAL_PERMISSION);return;}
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
    void failure(RtcSession who,SessionEnd reason){if(peer==who)end(reason);}
    boolean canControl(RtcSession who){return active && peer==who && canOperate();}
    void controlReady(RtcSession who){
        if(peer==who&&firstControlTimeout!=null){
            firstControlTimeout.cancel(false);
            firstControlTimeout=null;
        }
    }
    private void clearMediaTimeout(){
        if(mediaTimeout!=null)mediaTimeout.cancel(false);
        mediaTimeout=null;mediaLostAt=-1;
    }
    void mediaLink(RtcSession who,boolean connected){
        if(peer!=who)return;
        if(connected){clearMediaTimeout();return;}
        if(mediaLostAt>=0)return;
        mediaLostAt=SystemClock.uptimeMillis();
        mediaTimeout=serial.schedule(()->{
            if(peer==who)end(who.timeoutCause(SessionEnd.MEDIA_DISCONNECTED));
        },ScreenStandby.MEDIA_LOSS_MS,TimeUnit.MILLISECONDS);
    }
    private void cancelStandby(boolean closeBinding){
        standbyGeneration++;
        if(standbyTimer!=null)standbyTimer.cancel(false);
        standbyTimer=null;
        releaseScreen();
        if(closeBinding)RootBridge.close();
    }
    private boolean canEnterStandby(){
        return !dying&&!stopping&&!active&&current==this&&allowed(this)
            &&!configurationOpen&&!OwnerScreen.protectedOwner(this);
    }
    /** 为开机、收到待机请求或结束会话建立一次五分钟窗口；普通重连不延长这个期限。 */
    private void armFastWindow(long endedAt){
        synchronized(AgentService.class){
            if(dying||stopping||active||!allowed(this))return;
            if(standbyTimer!=null)standbyTimer.cancel(false);
            long delay=endedAt<0?ScreenStandby.GRACE_MS:ScreenStandby.remaining(endedAt,SystemClock.uptimeMillis());
            lastSessionEnd=endedAt;
            StandbyAlarm.cancel(this);
            long ticket=StandbyAlarm.schedule(this,false,delay);
            ++standbyGeneration;
            standbyTimer=serial.schedule(()->fastWindowExpired(this,ticket),delay,TimeUnit.MILLISECONDS);
            // 入队后先让 connect() 发起异步 WSS。深待机闹钟的空检查不会走这个入口。
            post(()->{
                if(!active&&!stopping&&allowed(this)&&current==this&&StandbyAlarm.ticket(this)==ticket
                    &&SystemClock.elapsedRealtime() < -ticket)RtcSession.prewarm(getApplicationContext());
            });
        }
    }
    /** 两个时钟共享一个代次。进程已被回收时由系统闹钟直接接管待机。 */
    static synchronized void fastWindowExpired(Context context,long ticket){
        if(StandbyAlarm.ticket(context)!=ticket||ticket>=0||!allowed(context))return;
        AgentService service=current;
        if(service!=null&&!service.dying&&!service.stopping){
            service.post(()->{
                if(!service.active&&StandbyAlarm.ticket(service)==ticket)
                    service.finishStandby(service.standbyGeneration,service.lastSessionEnd);
            });
        }else{
            StandbyAlarm.enter(context);
        }
    }
    /** 只有同一轮检查仍有效，才能在手机保持息屏时短暂重建信令。 */
    static synchronized void startPendingWake(Context context,long ticket,long revision){
        if(ticket!=StandbyAlarm.ticket(context)||ServicePreferences.standbyRevision(context)!=revision||!allowed(context))return;
        try{checkStart(context);requestStart(context,true);}
        catch(RuntimeException failure){recordStartFailure(context,failure,EventLog.Event.START_FAILED);}
    }
    /** 安排下一次系统检查后，停掉前台服务及所有连接和执行器。 */
    private void sleepTransport(){
        synchronized(AgentService.class){
            if(dying||stopping||active||current!=this||!allowed(this))return;
            stopping=true;
            StandbyAlarm.enter(this);
            WebSocketClient previous=socket;socket=null;online=false;
            if(previous!=null)abortTransport(previous);
            stopSelf();
        }
    }
    private void finishStandby(long generation,long endedAt){
        if(generation!=standbyGeneration)return;
        PowerManager power=getSystemService(PowerManager.class);
        IPrivilegedOps ops=RootBridge.connected();
        long activity=-1;
        if(endedAt>=0&&canEnterStandby()&&ops!=null&&power.isInteractive()){
            try{activity=ops.lastUserActivity();}catch(RemoteException ignored){}
        }
        final long lastActivity=activity;
        // A reconnect or local settings action arriving during the power-state read goes first.
        post(()->{
            if(generation!=standbyGeneration)return;
            try{
                if(endedAt<0||!canEnterStandby()||!power.isInteractive())return;
                if(lastActivity>endedAt){
                    EventLog.record(this,EventLog.Event.STANDBY_LOCAL_USE);return;
                }
                // Releasing a dim lock can immediately let the ordinary screen timeout fire.
                // Still ask Android to lock explicitly even if it just went to sleep.
                releaseScreen();
                boolean slept=lastActivity>=0&&ops!=null&&ops.sleepAndLock();
                EventLog.record(this,slept?EventLog.Event.STANDBY_SLEEP:EventLog.Event.STANDBY_FAILED);
            }catch(RemoteException failure){EventLog.record(this,EventLog.Event.STANDBY_FAILED);}
            finally{cancelStandby(lastSessionEnd>=0);sleepTransport();}
        });
    }
    /** 只让当前会话的首个本机结束原因上行；远端已结束时不回报清理产生的错误。 */
    private void reportEnd(SessionEnd reason){
        if(sid.isEmpty()||endedSid.equals(sid))return;
        endedSid=sid;
        android.util.Log.i("RemoteSession","end_cause="+reason.code);
        send(Json.of("type","end","sessionId",sid,"reason",reason.code));
    }
    void end(SessionEnd reason){
        reportEnd(reason);error(reason.label);endLocal();notifyState();
    }
    private void endLocal(){
        boolean accepted=!sid.isEmpty();
        long endedAt=mediaLostAt>=0?mediaLostAt:SystemClock.uptimeMillis();
        clearMediaTimeout();
        if(firstControlTimeout!=null){firstControlTimeout.cancel(false);firstControlTimeout=null;}
        boolean grace=accepted&&wakePrepared&&!dying&&!stopping&&!configurationOpen&&allowed(this);
        if(accepted){
            WakeGate.cancel();
            if(grace)holdForReconnect(ScreenStandby.remaining(endedAt,SystemClock.uptimeMillis()));
            else releaseScreen();
            EventLog.record(this,EventLog.Event.SESSION_ENDED);
        }
        wakePrepared=false;
        RtcSession previous=peer;peer=null;sid="";active=false;
        try{
            if(previous!=null)previous.close(grace);else if(accepted)RootDisplay.stop(grace);
        }finally{
            if(accepted)armFastWindow(grace?endedAt:-1);
            scheduleHeartbeat();
        }
    }
    private void handle(String data){
        try{
            JSONObject msg=new JSONObject(data);String type=msg.getString("type");
            if(type.equals("ping")){send(Json.of("type","pong"));return;}
            if(type.equals("pong"))return;
            if(type.equals("session")){
                String newId=msg.getString("sessionId");
                if(newId.equals(endedSid)||!msg.getString("deviceId").equals(Store.prefs(this).getString("id",""))||peer!=null||!authenticatedLink()
                        ||!OwnerScreen.prepare(this)||newId.equals(endedSid)||!canOperate()){
                    if(!newId.equals(endedSid))send(Json.of("type","end","sessionId",newId,"reason",SessionEnd.DEVICE_UNAVAILABLE.code));return;
                }
                if(standbyTimer!=null)cancelStandby(false);
                synchronized(AgentService.class){StandbyAlarm.cancel(this);}
                sid=newId;active=true;EventLog.record(this,EventLog.Event.SESSION_STARTED);scheduleHeartbeat();notifyState();
                try{WakeGate.prepare(this);}catch(Exception wake){
                    String code=String.valueOf(wake.getMessage());
                    if("local_unlock_required".equals(code))EventLog.record(this,EventLog.Event.WAITING_UNLOCK);
                    else EventLog.record(this,"wake_timeout".equals(code)?EventLog.Event.WAKE_TIMEOUT:EventLog.Event.WAKE_FAILED);
                    end(stoppedByOwner?SessionEnd.DEVICE_STOPPED:SessionEnd.wake(code));return;
                }
                wakePrepared=true;
                if(!canOperate()||!newId.equals(sid))throw new SessionEnd.Failure(SessionEnd.LOCAL_PERMISSION);
                keepActiveScreen();
                boolean directOnly=msg.optBoolean("directOnly",false);
                boolean gatedRelay=RelaySetup.gated(msg.optBoolean("relayGate",false),msg.optBoolean("relayOnly",false),directOnly);
                peer=new RtcSession(this,sid,directOnly,msg.optBoolean("relayDiagnostics",false),gatedRelay);
                peer.open(msg.getJSONArray("iceServers"));
                if(!canOperate()) {end(SessionEnd.LOCAL_PERMISSION);return;}
                EventLog.record(this,EventLog.Event.MEDIA_READY);
                // Browser direct-only diagnosis has the longest normal setup window (65 s).
                // A suspended or abandoned client must not keep capture and the screen alive forever.
                RtcSession waiting=peer;
                firstControlTimeout=serial.schedule(()->failure(waiting,waiting.timeoutCause(SessionEnd.CONTROL_TIMEOUT)),75,TimeUnit.SECONDS);
                send(Json.of("type","ready","sessionId",sid));return;
            }
            if(type.equals("error")){error(msg.optString("code","signaling-error"));return;}
            if(peer==null||!sid.equals(msg.optString("sessionId")))return;
            if(type.equals("end")){endLocal();notifyState();return;}
            if(!canOperate()){end(SessionEnd.LOCAL_PERMISSION);return;}
            if(type.equals("offer"))peer.offer(msg.getString("sdp"));
            else if(type.equals("candidate"))peer.candidate(msg.getJSONObject("candidate"));
            else if(type.equals("relay"))peer.relay(msg.getJSONArray("iceServers"));
        }catch(SessionEnd.Failure known){end(known.cause);}
        catch(Exception failure){end(SessionEnd.DEVICE_SESSION_FAILED);}
    }
    public void onDestroy(){
        stopWatchingUnlock();
        dying=true;if(active)WakeGate.cancel();releaseScreen();if(current==this)current=null;
        online=false;active=false;projection=null;EventLog.record(this,EventLog.Event.SERVICE_STOPPED);
        serial.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        serial.execute(()->{cancelHandshakeTimeout();
            if(stoppedByOwner&&!sid.isEmpty())reportEnd(SessionEnd.DEVICE_STOPPED);
            if(socket!=null){
                if(stoppedByOwner&&socket.isOpen())socket.close();
                else abortTransport(socket);
            }
            socket=null;
            if(standbyTimer!=null)cancelStandby(true);endLocal();});
        serial.shutdown();stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();
    }
    public IBinder onBind(Intent i){return null;}
}
