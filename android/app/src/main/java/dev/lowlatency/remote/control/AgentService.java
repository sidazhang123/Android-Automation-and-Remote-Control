package dev.lowlatency.remote.control;

import dev.lowlatency.remote.AutomationAlarm;
import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.MainActivity;
import dev.lowlatency.remote.automation.AutomationActivity;
import dev.lowlatency.remote.automation.AutomationScheduler;
import dev.lowlatency.remote.automation.AutomationSync;
import dev.lowlatency.remote.automation.PowerCoordinator;
import dev.lowlatency.remote.common.DeviceKey;
import dev.lowlatency.remote.common.Enrollment;
import dev.lowlatency.remote.common.EventLog;
import dev.lowlatency.remote.common.Json;
import dev.lowlatency.remote.common.Store;
import dev.lowlatency.remote.device.RootBridge;
import dev.lowlatency.remote.device.ScreenStandby;
import dev.lowlatency.remote.device.WakeGate;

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

/** 前台远控与自动化的生命周期入口，统一维护信令和待机转换。 */
public class AgentService extends Service {
    private static final String AUTOMATION="dev.lowlatency.remote.AUTOMATION";
    private static final String BOOT_START="dev.lowlatency.remote.BOOT_START";
    private Thread hotspotWorker;
    private static final String PULL="pull";
    private volatile PowerCoordinator power;
    private volatile boolean initialized;

    /** 在进程内请求重新评估调度；深待机中仅可执行的任务才需要拉起服务。 */
    public static synchronized void automationChanged(Context context){
        Context app=context.getApplicationContext();
        if(!allowed(app))return;
        AutomationSync.request(app);
        AgentService s=current;
        if(s!=null&&s.power!=null&&!s.stopping&&!s.dying){s.power.refresh();return;}
        if(AutomationScheduler.enabled(app)&&AutomationScheduler.hasReady(app))startAutomation(app,false);
    }
    /** 由系统精确闹钟、周期检查或本机运行入口调用，不额外赠送五分钟窗口。 */
    public static synchronized void startAutomation(Context c,boolean pull){
        if(!allowed(c)||!AutomationScheduler.enabled(c))return;
        AgentService s=current;
        if(s!=null&&!s.stopping&&!s.dying&&s.power!=null){
            if(pull)s.power.pull();
            s.power.refresh();return;
        }
        try {
            checkStart(c);
            if(SystemClock.elapsedRealtime()>=startPendingUntil){
                c.startForegroundService(new Intent(c,AgentService.class).setAction(AUTOMATION).putExtra(PULL,pull));
                startPendingUntil=SystemClock.elapsedRealtime()+10000;
            }
        } catch(RuntimeException failure){recordStartFailure(c,failure,EventLog.Event.START_FAILED);}
    }
    /** 指令按运行实例取消，停止当前流程不影响人工会话。 */
    public static void stopAutomation(Context context,String id){
        AgentService s=current;
        if(s!=null&&s.power!=null&&!s.dying&&!s.stopping)s.power.stop(id);
        else AutomationScheduler.cancelQueued(context,id);
    }
    /** 自动化仅依赖本机已授权的运行意愿，网络不可用时仍能执行本地计划。 */
    public boolean automationAllowed(){
        return !dying&&!stopping&&current==this&&allowed(this)&&AutomationScheduler.enabled(this)
            &&!configurationOpen&&!OwnerScreen.protectedOwner(this)&&!AutomationActivity.protectedPage()
            &&getSystemService(UserManager.class).isUserUnlocked()&&!secureLocked()&&notificationsAllowed(this);
    }
    /** 供屏幕采集和状态页独立查询执行情况。 */
    boolean automationActive(){return power!=null&&power.executing();}
    /** 本机权限页、人工使用及快速重连的屏幕锁优先。 */
    public boolean automationMaySleep(){
        return !active&&!configurationOpen&&!OwnerScreen.protectedOwner(this)&&!AutomationActivity.protectedPage()
            &&!dying&&!stopping&&lastSessionEnd<0;
    }
    /** 仅归还本次唤亮的屏幕，重新检查本机活动后才请求锁屏。 */
    public void restoreAutomationScreen(long lastInput){
        IPrivilegedOps ops=RootBridge.connected();
        if(ops==null)return;
        try{
            long activity=ops.lastUserActivity();
            if(activity>=0&&activity<=lastInput&&automationMaySleep()&&getSystemService(PowerManager.class).isInteractive())
                ops.sleepAndLock();
        }catch(RemoteException ignored){}
    }
    /** 回到信令串行线程做最终裁决，保障仍有效的远控窗口不被自动化清理。 */
    public void automationEvaluated(){
        post(()->{
            if(!initialized||dying||stopping||current!=this)return;
            boolean running=automationActive();
            if(running!=lastAutomation){lastAutomation=running;notifyState();}
            if(power.maySleep(active,standbyTimer!=null))sleepTransport();
        });
    }
    private boolean lastAutomation;
    static volatile Intent projection;
    public static void setProjection(Intent permission) { projection=permission; }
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
    private long lastRx, lastPing, lastReportCheck;
    private ScheduledFuture<?> heartbeat;
    private ScheduledFuture<?> retry;
    private ScheduledFuture<?> handshakeTimeout;
    // Session and timers are exclusively mutated on serial. An idle signaling retry may
    // call endLocal again and must leave the original disconnect deadline intact.
    private ScheduledFuture<?> standbyTimer, mediaTimeout;
    private ScheduledFuture<?> firstControlTimeout;
    private long standbyGeneration, mediaLostAt = -1;
    private volatile long lastSessionEnd = -1;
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
    public static boolean allowed(Context c){return Store.prefs(c).getBoolean("enabled",false);}
    public static boolean autoStartOnBoot(Context c){return ServicePreferences.auto(c);}
    public static synchronized void setAutoStartOnBoot(Context c,boolean enabled){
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
        return requestStart(c,retryConnection,false);
    }
    private static boolean requestStart(Context c,boolean retryConnection,boolean boot){
        AgentService service=current;
        if(service!=null&&!service.dying&&!service.stopping){
            if(retryConnection)service.post(()->{if(service.socket==null)service.connect();});
            return false;
        }
        long now=SystemClock.elapsedRealtime();
        if(now<startPendingUntil)return false;
        Intent start=new Intent(c,AgentService.class);
        if(boot)start.setAction(BOOT_START);
        c.startForegroundService(start);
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
    public static synchronized void enable(Context c){
        boolean before=ServicePreferences.reconcile(c,false);
        boolean openBefore=ServicePreferences.resumeOnOpen(c);
        try{checkStart(c);ServicePreferences.runtime(c,true);requestStart(c,true);EventLog.record(c,EventLog.Event.ENABLE_REQUESTED);}
        catch(RuntimeException failure){
            ServicePreferences.runtime(c,before,openBefore);
            recordStartFailure(c,failure,EventLog.Event.START_FAILED);throw failure;
        }
    }
    public static synchronized void onBootEvent(Context c,String action){
        try{
            if(!ServicePreferences.reconcile(c,true))return;
            checkStart(c);
            if(StandbyAlarm.restoreSleeping(c,false))return;
            boolean auto=ServicePreferences.auto(c);
            if(requestStart(c,true,auto)){
                if(auto)AutomationScheduler.boot(c);
                EventLog.record(c,EventLog.Event.BOOT_START);
            }
        }catch(RuntimeException restricted){
            recordStartFailure(c,restricted,EventLog.Event.BOOT_BLOCKED);
        }
    }
    public static synchronized String restore(Context c,boolean opened){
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
    public static synchronized void disable(Context c){
        ServicePreferences.runtime(c,false);startPendingUntil=0;
        AutomationAlarm.schedule(c,0,false);
        AutomationScheduler.stop(c);
        StandbyAlarm.cancel(c);
        AgentService service=current;
        if(service!=null){service.stoppedByOwner=true;service.stopping=true;if(service.power!=null)service.power.close();if(service.active)WakeGate.cancel();service.releaseScreen();}
        c.stopService(new Intent(c,AgentService.class));projection=null;
        StandbyAlarm.reportStop(c);
        EventLog.record(c,EventLog.Event.STOP_REQUESTED);
    }
    public static JSONObject status(Context c){
        AgentService s=current;boolean alive=s!=null&&!s.dying&&!s.stopping,enabled=allowed(c);
        return Json.of("version",1,"enabled",enabled,"autoStartOnBoot",autoStartOnBoot(c),"running",alive,
            "coordinatorConnected",alive&&s.online,"sessionActive",alive&&s.active,"automationRunning",alive&&s.automationActive(),"deepStandby",enabled&&StandbyAlarm.ticket(c)>0,
            "readyForConnection",enabled&&alive&&!s.active&&s.authenticatedLink()&&!OwnerScreen.protectedOwner(c)&&!AutomationActivity.protectedPage(),
            "lastError",Store.prefs(c).getString("lastError",""));
    }
    private void error(String s){Store.prefs(this).edit().putString("lastError",s).apply();}
    private boolean secureLocked(){KeyguardManager keyguard=getSystemService(KeyguardManager.class);return keyguard.isDeviceSecure()&&(keyguard.isKeyguardLocked()||keyguard.isDeviceLocked());}
    private boolean authenticatedLink(){WebSocketClient s=socket;return !dying&&!stopping&&allowed(this)&&online&&s!=null&&s.isOpen()&&(sid.isEmpty()||!sid.equals(endedSid))&&getSystemService(NotificationManager.class).areNotificationsEnabled();}
    boolean canOperate(){return authenticatedLink()&&!AutomationActivity.protectedPage()&&!configurationOpen&&!OwnerScreen.protectedOwner(this)&&(!wakePrepared||!secureLocked());}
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
        Notification note=new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle(automationActive()?(active?"远程控制及自动化运行中":"自动化流程运行中"):active?"正在远程控制本机":"远程协助待连接").setContentText(active?"正在共享屏幕；可随时停止":online?"已连接协调服务器":"正在等待网络").setOngoing(true).setContentIntent(open).addAction(0,"停止",stop).build();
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
        power=new PowerCoordinator(this);
        AutomationScheduler.recover(this);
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
                    power.refresh();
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
        if(i!=null&&BOOT_START.equals(i.getAction())){
            hotspotWorker=new Thread(()->BootHotspot.run(this,()->current==this&&!dying&&!stopping),"boot-hotspot");
            hotspotWorker.start();
        }
        boolean automation=i==null?AutomationScheduler.enabled(this):AUTOMATION.equals(i.getAction());
        if(automation&&i!=null&&i.getBooleanExtra(PULL,false))power.pull();
        power.refresh();
        post(()->{
            if(!active&&standbyTimer==null){
                if(!automation)armFastWindow(-1);
                else synchronized(AgentService.class){
                    long previous=StandbyAlarm.ticket(this);
                    if(previous<0&&-previous>SystemClock.elapsedRealtime())armFastWindow(-1,-previous-SystemClock.elapsedRealtime());
                    else StandbyAlarm.cancel(this);
                }
            }
            initialized=true;
            if(socket==null)connect();
            automationEvaluated();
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
                @Override public void onOpen(ServerHandshake h){post(()->{if(socket!=this)return;cancelHandshakeTimeout();online=true;failures=0;lastRx=SystemClock.elapsedRealtime();lastPing=lastRx;error("");EventLog.record(AgentService.this,EventLog.Event.COORDINATOR_ONLINE);notifyState();AutomationSync.request(AgentService.this);});}
                @Override public void onMessage(String data){
                    if(data.length()>256*1024){close();return;}
                    try{JSONObject m=new JSONObject(data);if(socket==this&&"end".equals(m.optString("type"))){endedSid=m.optString("sessionId");if(endedSid.equals(sid))WakeGate.cancel();}}catch(JSONException ignored){}
                    if(socket==this&&data.contains("automation-pending")){
                        try {if("automation-pending".equals(new JSONObject(data).optString("type"))){power.pull();return;}}
                        catch(JSONException ignored){}
                    }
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
            if(t-lastReportCheck>=30000){
                lastReportCheck=t;
                if(AutomationSync.pending(this))AutomationSync.request(this);
            }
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
        armFastWindow(endedAt,endedAt<0?ScreenStandby.GRACE_MS:ScreenStandby.remaining(endedAt,SystemClock.uptimeMillis()));
    }
    /** 进程恢复时使用剩余时长，不因自动化启动而重置重连窗口。 */
    private void armFastWindow(long endedAt,long delay){
        synchronized(AgentService.class){
            if(dying||stopping||active||!allowed(this))return;
            if(standbyTimer!=null)standbyTimer.cancel(false);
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
            AutomationScheduler.recover(context);
            AutomationScheduler.check(context);
            if(AutomationScheduler.enabled(context)&&(AutomationScheduler.nextBoot(context)>SystemClock.elapsedRealtime()||AutomationScheduler.hasReady(context))){
                startAutomation(context,false);
                if(startPendingUntil>SystemClock.elapsedRealtime())return;
            }
            StandbyAlarm.enter(context);
        }
    }
    /** 深待机检查仅更新本机计划，未启用时不请求 Root、唤屏或连接网络。 */
    static boolean localTaskReady(Context c){
        if(!AutomationScheduler.enabled(c))return false;
        AutomationScheduler.recover(c);
        AutomationScheduler.check(c);
        KeyguardManager lock=c.getSystemService(KeyguardManager.class);
        return AutomationScheduler.hasReady(c)&&c.getSystemService(UserManager.class).isUserUnlocked()
            &&!(lock.isDeviceSecure()&&(lock.isDeviceLocked()||lock.isKeyguardLocked()));
    }
    /** 旧广播不得在停用或手动上线后再启动自动化服务。 */
    static synchronized void startPendingAutomation(Context c,long ticket,long revision,boolean pull){
        if(StandbyAlarm.ticket(c)==ticket&&ServicePreferences.standbyRevision(c)==revision)startAutomation(c,pull);
    }
    /** 借用既有待机检查补发，不建立新的系统闹钟。 */
    static void retryReports(Context c){AutomationSync.flushOnce(c);}
    /** 只有同一轮检查仍有效，才能在手机保持息屏时短暂重建信令。 */
    static synchronized void startPendingWake(Context context,long ticket,long revision){
        if(ticket!=StandbyAlarm.ticket(context)||ServicePreferences.standbyRevision(context)!=revision||!allowed(context))return;
        try{checkStart(context);requestStart(context,true);}
        catch(RuntimeException failure){recordStartFailure(context,failure,EventLog.Event.START_FAILED);}
    }
    /** 安排下一次系统检查后，停掉前台服务及所有连接和执行器。 */
    private void sleepTransport(){
        synchronized(AgentService.class){
            if(dying||stopping||current!=this||!allowed(this)||!initialized||!power.maySleep(active,standbyTimer!=null))return;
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
        if(endedAt>=0&&!automationActive()&&canEnterStandby()&&ops!=null&&power.isInteractive()){
            try{activity=ops.lastUserActivity();}catch(RemoteException ignored){}
        }
        final long lastActivity=activity;
        // A reconnect or local settings action arriving during the power-state read goes first.
        post(()->{
            if(generation!=standbyGeneration)return;
            try{
                if(endedAt<0||automationActive()||!canEnterStandby()||!power.isInteractive())return;
                if(lastActivity>endedAt){
                    EventLog.record(this,EventLog.Event.STANDBY_LOCAL_USE);return;
                }
                // Releasing a dim lock can immediately let the ordinary screen timeout fire.
                // Still ask Android to lock explicitly even if it just went to sleep.
                releaseScreen();
                boolean slept=lastActivity>=0&&ops!=null&&ops.sleepAndLock();
                EventLog.record(this,slept?EventLog.Event.STANDBY_SLEEP:EventLog.Event.STANDBY_FAILED);
            }catch(RemoteException failure){EventLog.record(this,EventLog.Event.STANDBY_FAILED);}
            finally{
                cancelStandby(lastSessionEnd>=0);lastSessionEnd=-1;
                synchronized(AgentService.class){if(StandbyAlarm.ticket(this)<0)StandbyAlarm.cancel(this);}
                sleepTransport();
            }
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
            if(previous!=null)previous.close(grace);else if(accepted&&!grace)RootBridge.close();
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
        dying=true;if(power!=null)power.close();if(active)WakeGate.cancel();releaseScreen();if(current==this)current=null;
        if(hotspotWorker!=null)hotspotWorker.interrupt();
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
