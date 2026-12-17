package dev.lowlatency.remote.control;

import dev.lowlatency.remote.IPrivilegedOps;
import dev.lowlatency.remote.common.EventLog;
import dev.lowlatency.remote.common.Json;
import dev.lowlatency.remote.common.Store;
import dev.lowlatency.remote.device.DeviceControl;
import dev.lowlatency.remote.device.RootBridge;
import dev.lowlatency.remote.device.RootDisplay;
import dev.lowlatency.remote.device.ScreenCaptureService;

import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import org.json.*;
import org.webrtc.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 远控会话持有独立编码、媒体和控制通道。Root 纹理由采集服务与自动化共享，系统录屏只作会话备用。 */
final class RtcSession implements PeerConnection.Observer, DisplayManager.DisplayListener {
    private final AgentService service;
    private final String sid;
    private final boolean directOnly;
    private final boolean gatedRelay;
    private List<PeerConnection.IceServer> configuredServers;
    private final boolean relayDiagnosticsSupported;
    private volatile RelayDiagnostics relayDiagnostics;
    private boolean relayGathering;
    private final DeviceControl device;
    private final IceDiagnostics diagnostics;
    private volatile boolean closed;
    private boolean readyForCandidates,relayEnabled,usingRoot;
    private final ArrayList<IceCandidate> early=new ArrayList<>();
    private final Map<String,DataChannel> channels=new HashMap<>();
    private final AtomicInteger queued=new AtomicInteger();
    private RootDisplay display;
    private int width,height,generation,longEdge=800,bitrate=550000;
    private volatile int fps=15;
    private volatile boolean iceConnected;
    private volatile PeerConnection.IceConnectionState lastIce=PeerConnection.IceConnectionState.NEW;
    private boolean hadControl,controlClosedBeforeOpen;
    private int fileMaxBps=FileTransfer.UNLIMITED;
    private EglBase egl;
    private RefreshEncoderFactory encoders;
    private final AtomicLong sourceChanges=new AtomicLong();
    private final InputFrameWatch inputWatch=new InputFrameWatch();
    private final ShutdownRequest shutdown=new ShutdownRequest();
    private final Runnable inputTimer=this::queueInputCheck;
    private int mirrorRebuilds;
    private final Handler refreshTimers=new Handler(Looper.getMainLooper());
    private long lastRefresh=-3000, lastRebind=-15000;
    private int refreshSequence;
    private PeerConnectionFactory factory;
    private PeerConnection pc;
    private VideoSource source;
    private VideoTrack video;
    private RtpSender sender;
    private ScreenCaptureService shared;
    private volatile VideoReceiver capture;
    private SurfaceTextureHelper projectionTexture;
    private ScreenCapturerAndroid projection;
    private FileTransfer files;
    private static boolean warmAttempted;
    private static volatile long warmMs=-1;
    RtcSession(AgentService s,String id,boolean directOnly,boolean relayDiagnosticsSupported,boolean gatedRelay){service=s;sid=id;this.directOnly=directOnly;this.relayDiagnosticsSupported=relayDiagnosticsSupported;this.gatedRelay=gatedRelay;device=new DeviceControl(s,()->!closed && s.canOperate());diagnostics=new IceDiagnostics(s);}
    /** 每个进程最多预热一次 JNI 与编码能力清单；无采集、媒体线程工厂、Root 绑定或定时器。 */
    static synchronized void prewarm(Context context){
        if(warmAttempted)return;
        warmAttempted=true;
        long start=SystemClock.elapsedRealtime();
        try{
            ScreenCaptureService.initialize(context);
            boolean h264=RefreshEncoderFactory.prepareCapabilities();
            warmMs=SystemClock.elapsedRealtime()-start;
            android.util.Log.i("RemoteMedia","warm_ms="+warmMs+" h264_capability="+h264);
        }catch(RuntimeException|LinkageError unavailable){
            android.util.Log.w("RemoteMedia","warm_unavailable");
        }
    }
    private final Map<Integer,SystemTlsTurn> tlsRelays=new HashMap<>();
    /** 每次更换镜像后重新请求首个关键帧。时间戳和尾帧策略仅服务于远控。 */
    private final class VideoReceiver implements ScreenCaptureService.Video {
        final Handler tailTimer=new Handler(Looper.getMainLooper());
        final ScreenFrameClock clock=new ScreenFrameClock(source.getCapturerObserver(),sourceChanges,SystemClock::uptimeMillis,
            () -> capture==this ? tailDelayMs() : 0,tailTimer::postDelayed,() -> service.post(() -> {
                if(capture==this && !closed && iceConnected && service.canOperate()) forceFrame();
            }));
        volatile boolean receivedFrame;
        private long origin;

        /** 在采集线程同步借用帧，换表面后旧帧不会覆盖新表面。 */
        @Override public void frame(VideoFrame frame,long sourceId) {
            if (closed || frame.getTimestampNs()<=0) return;
            if (origin!=sourceId || !receivedFrame) {
                origin=sourceId;
                encoders.requestKeyFrame();
                receivedFrame=true;
            }
            clock.onFrameCaptured(frame);
        }
    }

    /** 重送当前纹理，不改变真实帧计数。 */
    private void forceFrame() {
        if (usingRoot) shared.forceFrame();
        else if (projectionTexture!=null) projectionTexture.forceFrame();
    }
    private PeerConnection.RTCConfiguration config(JSONArray input,boolean allowRelay)throws Exception{
        List<PeerConnection.IceServer> servers=new ArrayList<>();
        for(int i=0;i<input.length();i++){
            JSONObject spec=input.getJSONObject(i);Object urls=spec.get("urls");List<String> values=new ArrayList<>();
            if(urls instanceof JSONArray){JSONArray array=(JSONArray)urls;for(int j=0;j<array.length();j++)values.add(array.getString(j));}else values.add((String)urls);
            String username=spec.optString("username"),credential=spec.optString("credential");
            values.removeIf(url->!RelaySetup.accepts(url,allowRelay,gatedRelay,username,credential));
            if (allowRelay) {
                java.net.URI origin=java.net.URI.create(Store.prefs(service).getString("origin",""));
                for (String url:new ArrayList<>(values)) {
                    int port=SystemTlsTurn.relayPort(origin,url);
                    if (port<0) continue;
                    SystemTlsTurn relay=tlsRelays.get(port);
                    if (relay==null) {
                        relay=new SystemTlsTurn(origin.getHost(),port);
                        tlsRelays.put(port,relay);
                    }
                    if (!values.contains(relay.localUrl())) values.add(0,relay.localUrl());
                }
            }
            if(!values.isEmpty())servers.add(PeerConnection.IceServer.builder(values).setUsername(username).setPassword(credential).createIceServer());
        }
        return RelaySetup.config(servers,gatedRelay);
    }
    /** 创建唯一的 PeerConnection。将已应用的端点和凭据保存在本次会话中，用于区分重复通知和续签。 */
    private void openPeer(JSONArray servers,boolean allowRelay)throws Exception{
        PeerConnection.RTCConfiguration initial;
        try{initial=config(servers,allowRelay);}
        catch(Exception invalid){if(allowRelay)throw new SessionEnd.Failure(SessionEnd.TURN_CONFIGURATION);throw invalid;}
        pc=factory.createPeerConnection(initial,this);
        if(pc==null)throw new SessionEnd.Failure(SessionEnd.DEVICE_SESSION_FAILED);
        configuredServers=initial.iceServers;
    }
    void open(JSONArray servers)throws Exception{
        shared=new ScreenCaptureService(service,true,()->!closed && service.canOperate());
        egl=EglBase.create(shared.eglContext());
        PeerConnectionFactory.Options opts=new PeerConnectionFactory.Options();
        opts.disableNetworkMonitor=IceDiagnostics.hotspotOnly(service);
        diagnostics.policy(opts.disableNetworkMonitor);
        encoders=new RefreshEncoderFactory(egl.getEglBaseContext(),()->service.post(()->stage("first-frame")));
        factory=PeerConnectionFactory.builder().setOptions(opts).setVideoEncoderFactory(encoders).setVideoDecoderFactory(new HardwareVideoDecoderFactory(egl.getEglBaseContext())).createPeerConnectionFactory();
        if(gatedRelay){
            enableRelay();
            // 候选池可在手机启动屏幕镜像期间使用系统 TLS 桥发起 TURN 分配。
            openPeer(servers,true);
        }
        source=factory.createVideoSource(true);source.setIsScreencast(true);
        readSize(); int[] bounds=bounds();
        capture=new VideoReceiver();
        capture.clock.onCapturerStarted(true);
        EventLog.Event rootFailure=EventLog.Event.ROOT_MIRROR_FAILED;
        try{usingRoot=shared.open(capture,longEdge);}
        catch(Exception failure){usingRoot=false;rootFailure=RootBridge.failureEvent(failure);}
        if(!usingRoot){
            capture.clock.onCapturerStopped();
            EventLog.record(service,rootFailure);
            android.util.Log.i("RemoteCapture", rootFailure.name());
            Intent permit=AgentService.projection;
            if(permit==null){
                SessionEnd reason=rootFailure==EventLog.Event.ROOT_UNAVAILABLE?SessionEnd.CAPTURE_PERMISSION:
                    rootFailure==EventLog.Event.ROOT_BIND_FAILED?SessionEnd.CAPTURE_BIND:SessionEnd.CAPTURE_MIRROR;
                throw new SessionEnd.Failure(reason);
            }
            projection=new ScreenCapturerAndroid(permit,new MediaProjection.Callback(){public void onStop(){if(!closed)service.post(()->service.failure(RtcSession.this,SessionEnd.CAPTURE_STOPPED));}});
            projectionTexture=SurfaceTextureHelper.create("RemoteProjection",egl.getEglBaseContext());
            if(projectionTexture==null)throw new IllegalStateException("设备无法创建备用采集");
            projection.initialize(projectionTexture,service,capture.clock);projection.startCapture(bounds[0],bounds[1],fps);
        }
        source.adaptOutputFormat(bounds[0],bounds[1],fps);
        video=factory.createVideoTrack("screen",source);
        if(!gatedRelay)openPeer(servers,false);
        sender=pc.addTrack(video,Collections.singletonList("screen"));
        service.getSystemService(DisplayManager.class).registerDisplayListener(this,new Handler(Looper.getMainLooper()));
    }
    /** 读取统一的物理坐标系和方向，改变代次后拒绝网页的旧触点。 */
    private void readSize(){
        display=RootDisplay.read(service);
        width=display.width;height=display.height;generation++;
    }
    /** 编码尺寸独立于自动化截图尺寸。 */
    private int[] bounds(){return display.bounds(longEdge,true);}
    /** 旋转时刷新共享镜像，普通画质调整不改变图检分辨率。 */
    private void resize(boolean geometry)throws Exception{
        int[] b=bounds();source.adaptOutputFormat(b[0],b[1],fps);
        if(usingRoot&&geometry){
            if(!shared.resize(longEdge,false))throw new IllegalStateException("镜像调整失败");
        }else if(projection!=null)projection.changeCaptureFormat(b[0],b[1],fps);
        applySender();
    }
    private void applySender(){
        if(sender==null)return;
        RtpParameters params=sender.getParameters();if(params.encodings.isEmpty())return;
        for(RtpParameters.Encoding e:params.encodings){e.maxBitrateBps=bitrate;e.maxFramerate=fps;}
        if(!sender.setParameters(params))throw new IllegalStateException("编码器未接受画质设置");
    }
    private void showDisplay(){sendControl(Json.of("type","display","width",width,"height",height,"generation",generation));}
    private int tailDelayMs() {
        if (closed || !iceConnected) return 0;
        return Math.max(320, (int)Math.ceil(1000.0/fps) + 32);
    }
    private void videoHealth() {
        sendControl(Json.of("type","video-health","sourceChanges",sourceChanges.get(),
            "encodedFrames",encoders.encodedFrames.get(),"keyFrames",encoders.keyFrames.get(),
            "mirrorRebuilds",mirrorRebuilds,"mirrorFrameReady",capture.receivedFrame));
    }
    private void queueInputCheck(){service.post(this::checkInputCapture);}
    private void scheduleInputCheck(long delay) {
        refreshTimers.removeCallbacks(inputTimer);
        refreshTimers.postDelayed(inputTimer,Math.max(0,delay));
    }
    private void checkInputCapture() {
        if(closed || !iceConnected || !usingRoot || !service.canOperate() ||
                !inputWatch.waitingForSource(sourceChanges.get()))return;
        long now=SystemClock.elapsedRealtime();
        long wait=inputWatch.remaining(now,lastRebind);
        if(wait>0){scheduleInputCheck(wait);return;}
        inputWatch.clear();
        refreshVideo(true);
    }
    /** 仅在所有使用者均无触点时更换镜像，失败继续使用原表面。 */
    private boolean rebuildMirror() {
        boolean previous=capture.receivedFrame;
        capture.receivedFrame=false;
        try {
            if(!shared.resize(longEdge,true)) {capture.receivedFrame=previous;return false;}
            mirrorRebuilds++;
            diagnostics.note("mirror_rebuilt");
            return true;
        } catch(android.os.RemoteException unavailable) {
            capture.receivedFrame=previous;
            diagnostics.note("mirror_refresh_unavailable");
            return false;
        }
    }
    private void refreshVideo(boolean rebind) {
        if (closed || capture==null || !service.canOperate()) return;
        long now=SystemClock.elapsedRealtime();
        boolean rebuilt=false;
        if(rebind && usingRoot && iceConnected && now-lastRebind>=4000) {
            lastRebind=now;
            try { rebuilt=rebuildMirror(); }
            catch(RuntimeException unavailable){diagnostics.note("mirror_refresh_unavailable");}
            if(rebuilt)inputWatch.clear();
        }
        if (!rebuilt && now-lastRefresh<1200) return;
        lastRefresh=now;
        int sequence=++refreshSequence;
        long previousKeys=encoders.keyFrames.get();
        encoders.requestKeyFrame();
        forceFrame();
        for (int delay:new int[]{180,520,1050}) {
            refreshTimers.postDelayed(() -> service.post(() -> {
                if (closed || refreshSequence!=sequence || !service.canOperate() ||
                    encoders.keyFrames.get()!=previousKeys) return;
                if (delay>=520) encoders.requestKeyFrame();
                forceFrame();
            }),delay);
        }
    }
    private void controlOpened() {
        hadControl=true;
        stage("control-open");sampleRelay();
        service.controlReady(this);
        sendControl(Json.of("type","capabilities","shutdown",RootBridge.connected()!=null));
        showDisplay();
        refreshVideo(false);
    }
    public void onDisplayAdded(int id){} public void onDisplayRemoved(int id){}
    /** 180 度旋转也要清理旧坐标并通知网页。 */
    public void onDisplayChanged(int id){
        if(id!=Display.DEFAULT_DISPLAY)return;
        service.post(()->{
            if(closed)return;
            try {
                RootDisplay previous=display;
                readSize();
                if(previous.same(display)){generation--;return;}
                device.release();resize(true);showDisplay();
            } catch(Exception e){service.failure(this,SessionEnd.CAPTURE_STOPPED);}
        });
    }
    private abstract class Description implements SdpObserver {
        public void onCreateSuccess(SessionDescription s){} public void onSetSuccess(){}
        public void onCreateFailure(String m){service.post(()->service.failure(RtcSession.this,SessionEnd.SDP_FAILED));}
        public void onSetFailure(String m){service.post(()->service.failure(RtcSession.this,SessionEnd.SDP_FAILED));}
    }
    void offer(String sdp){
        if(relayDiagnostics!=null)relayDiagnostics.candidate(false,sdp);
        readyForCandidates=false;
        pc.setRemoteDescription(new Description(){public void onSetSuccess(){
            service.post(()->{if(closed)return;readyForCandidates=true;for(IceCandidate c:early)pc.addIceCandidate(c);early.clear();
                pc.createAnswer(new Description(){public void onCreateSuccess(SessionDescription answer){service.post(()->{if(closed)return;pc.setLocalDescription(new Description(){
                    public void onSetSuccess(){service.post(()->{if(closed)return;service.send(Json.of("type","answer","sessionId",sid,"sdp",answer.description));if(relayDiagnostics!=null)relayDiagnostics.candidate(true,answer.description);try{applySender();}catch(Exception e){service.failure(RtcSession.this,SessionEnd.ENCODER_FAILED);}});}
                },answer);});}},new MediaConstraints());
            });
        }},new SessionDescription(SessionDescription.Type.OFFER,sdp));
    }
    void candidate(JSONObject json)throws Exception{
        String text=json.getString("candidate");if(text.isEmpty())return;
        if(!relayEnabled&&text.contains(" typ relay"))return;
        IceCandidate c=new IceCandidate(json.optString("sdpMid","0"),json.optInt("sdpMLineIndex",0),text);
        diagnostics.candidate(false,c);
        if(relayDiagnostics!=null)relayDiagnostics.candidate(false,text);
        if(readyForCandidates)pc.addIceCandidate(c);else if(early.size()<128)early.add(c);
    }
    /** 仅在实际采用中继配置时设置初始画质及阶段统计。 */
    private void enableRelay(){
        relayEnabled=true;readyForCandidates=false;longEdge=800;fps=12;bitrate=600000;
        if(relayDiagnosticsSupported&&relayDiagnostics==null){
            relayDiagnostics=new RelayDiagnostics((stage,value)->service.send(Json.of("type","relay-diag",
                "sessionId",sid,"stage",stage,"value",value)));
            if(warmMs>=0)relayDiagnostics.report("media-warm-ms",warmMs);
            // 只覆盖连接建立的有限窗口；会话关闭时移除所有回调，控制就绪后结束采样。
            for(int delay:new int[]{500,1800,4000,7500,12000,18000,25000,35000}){
                refreshTimers.postDelayed(()->service.post(()->{if(!closed&&!hadControl)sampleRelay();}),delay);
            }
        }
        fileMaxBps=0;if(files!=null)files.limit(0);
    }
    void relay(JSONArray servers)throws Exception{
        if(directOnly)throw new SessionEnd.Failure(SessionEnd.TURN_CONFIGURATION);
        PeerConnection.RTCConfiguration next;
        try{next=config(servers,true);}catch(Exception invalid){throw new SessionEnd.Failure(SessionEnd.TURN_CONFIGURATION);}
        // 兼容服务器在 ready 后重发首轮凭据：不要重置候选队列、编码参数或 ICE。
        if(gatedRelay&&RelaySetup.sameServers(configuredServers,next.iceServers))return;
        boolean changeSize=longEdge!=800;
        enableRelay();
        if(!pc.setConfiguration(next))throw new SessionEnd.Failure(SessionEnd.TURN_CONFIGURATION);
        configuredServers=next.iceServers;
        resize(changeSize);
    }
    public void onIceCandidate(IceCandidate c){diagnostics.candidate(true,c);service.post(()->{if(closed)return;service.send(Json.of("type","candidate","sessionId",sid,"candidate",Json.of("candidate",c.sdp,"sdpMid",c.sdpMid,"sdpMLineIndex",c.sdpMLineIndex)));if(relayDiagnostics!=null)relayDiagnostics.candidate(true,c.sdp);});}
    public void onSelectedCandidatePairChanged(CandidatePairChangeEvent e){diagnostics.pair(e.local,e.remote);}
    public void onIceCandidateError(IceCandidateErrorEvent e){
        diagnostics.note("candidateError="+e.errorCode);
        RelayDiagnostics observed=relayDiagnostics;
        if(observed!=null&&e.url!=null&&(e.url.startsWith("turn:")||e.url.startsWith("turns:")))
            service.post(()->{if(!closed)observed.candidateError(e.errorCode);});
    }
    /** 发送一次性里程碑，仅对协商了诊断的中继会话生效。 */
    private void stage(String stage){if(!closed&&relayDiagnostics!=null)relayDiagnostics.report(stage,1);}
    /** 异步读取原生候选对数据，结束会话后到达的回调直接丢弃。 */
    private void sampleRelay(){
        if(closed||pc==null||relayDiagnostics==null)return;
        pc.getStats(report->service.post(()->{if(!closed)relayDiagnostics.sample(report);}));
    }
    public void onDataChannel(DataChannel dc){service.post(()->{
        if(closed){dc.dispose();return;}String label=dc.label();
        if(!(label.equals("control")||label.equals("file")||label.equals("move"))||channels.containsKey(label)){dc.close();dc.dispose();return;}
        channels.put(label,dc);if(label.equals("file")){files=new FileTransfer(service,dc);files.limit(fileMaxBps);}
        dc.registerObserver(new DataChannel.Observer(){
            public void onBufferedAmountChange(long n){}
            public void onStateChange(){service.post(()->{
                if(closed||!label.equals("control"))return;
                DataChannel.State state=dc.state();
                if(state==DataChannel.State.OPEN)controlOpened();
                if(state==DataChannel.State.CLOSED&&!hadControl)controlClosedBeforeOpen=true;
                if(state==DataChannel.State.CLOSED&&hadControl)service.failure(RtcSession.this,SessionEnd.CONTROL_CLOSED);
            });}
            public void onMessage(DataChannel.Buffer b){
                if(closed||!service.canOperate())return;
                if(label.equals("file")){FileTransfer f=files;if(f!=null)f.receive(b);return;}
                if(b.binary||b.data.remaining()>16*1024)return;
                byte[] raw=new byte[b.data.remaining()];b.data.get(raw);
                if(queued.incrementAndGet()>256){queued.decrementAndGet();service.post(()->service.failure(RtcSession.this,SessionEnd.INPUT_OVERFLOW));return;}
                service.post(()->{try{if(!closed&&service.canOperate())command(new JSONObject(new String(raw,StandardCharsets.UTF_8)),label);}catch(Exception ignored){}finally{queued.decrementAndGet();}});
            }
        });
        if(label.equals("control")&&dc.state()==DataChannel.State.OPEN)controlOpened();
    });}
    private void sendControl(JSONObject msg){
        DataChannel control=channels.get("control");if(control!=null&&control.state()==DataChannel.State.OPEN)control.send(new DataChannel.Buffer(ByteBuffer.wrap(msg.toString().getBytes(StandardCharsets.UTF_8)),false));
    }
    private void command(JSONObject msg,String channel){
        String id=msg.optString("id");String type=msg.optString("type");
        try{
            if(channel.equals("move")&&!(type.equals("touch")&&msg.optString("action").equals("move")))throw new IllegalArgumentException("无效移动事件");
            if(type.equals("shutdown")){
                if(msg.length()!=2)throw new IllegalArgumentException("关机请求格式无效");
                DataChannel control=channels.get("control");
                IPrivilegedOps ops=RootBridge.connected();
                boolean activeControl="control".equals(channel) && !closed && hadControl && iceConnected
                    && control!=null && control.state()==DataChannel.State.OPEN && service.canControl(this);
                shutdown.submit(msg.opt("id"),activeControl,ops==null?null:()->{
                    EventLog.record(service,EventLog.Event.SHUTDOWN_REQUESTED);
                    boolean accepted=false;
                    try { accepted=ops.requestShutdown(); return accepted; }
                    finally { if(!accepted) EventLog.record(service,EventLog.Event.SHUTDOWN_FAILED); }
                });
                sendControl(Json.of("type","result","id",id,"ok",true,"message","Android 已接受关机请求"));
                return;
            }
            if(type.equals("video-health")){videoHealth();return;}
            if(type.equals("video-refresh")){
                long now=SystemClock.elapsedRealtime();
                if(usingRoot && iceConnected && inputWatch.afterRefresh(now,sourceChanges.get()))
                    scheduleInputCheck(inputWatch.remaining(now,lastRebind));
                refreshVideo(msg.optBoolean("rebind",false));videoHealth();return;
            }
            if(type.equals("quality")){
                int prev=longEdge,prevFps=fps,prevBitrate=bitrate;
                longEdge=Math.max(160,Math.min(1920,msg.getInt("longEdge")));
                fps=Math.max(1,Math.min(30,msg.getInt("fps")));
                bitrate=Math.max(64000,Math.min(4000000,msg.getInt("bitrate")));
                // 直连和中继一致。0 暂停文件发送，正值按协议限速，省略则恢复正常发送。
                fileMaxBps=Math.max(0,msg.optInt("fileMaxBps",FileTransfer.UNLIMITED));
                if(files!=null)files.limit(fileMaxBps);
                // 文件单独让行时保留当前采集和编码状态，避免造成额外的画面中断。
                if(longEdge!=prev||fps!=prevFps)resize(longEdge!=prev);
                else if(bitrate!=prevBitrate)applySender();
                sendControl(Json.of("type","result","id",id,"ok",true,"message","画质已设置"));
            }else{
                if(files!=null&&(type.equals("touch")||type.equals("key")||type.equals("text")||type.equals("app")))files.onInput();
                long before=sourceChanges.get();
                JSONObject result=device.command(msg,width,height,display.rotation,generation);
                if(result!=null){
                    sendControl(result);
                    boolean discrete=type.equals("key")||type.equals("text")||type.equals("app")||
                        (type.equals("touch") && msg.optString("action").equals("up"));
                    if(discrete && result.optBoolean("ok") && usingRoot && iceConnected){
                        long now=SystemClock.elapsedRealtime();
                        inputWatch.input(now,before);
                        scheduleInputCheck(inputWatch.remaining(now,lastRebind));
                    }
                }
            }
        }catch(Exception e){sendControl(Json.of("type","result","id",id,"ok",false,"message",e.getMessage()==null?"操作失败":e.getMessage()));}
    }
    public void onSignalingChange(PeerConnection.SignalingState s){}
    /** 正常恢复窗口用尽时区分原生 ICE 已失败与普通媒体失联。 */
    SessionEnd timeoutCause(SessionEnd fallback){
        if(controlClosedBeforeOpen&&!hadControl)return SessionEnd.CONTROL_CLOSED;
        return lastIce==PeerConnection.IceConnectionState.FAILED?SessionEnd.ICE_FAILED:fallback;
    }
    public void onIceConnectionChange(PeerConnection.IceConnectionState s){
        diagnostics.note("ice="+s.name());
        lastIce=s;
        iceConnected=s==PeerConnection.IceConnectionState.CONNECTED||s==PeerConnection.IceConnectionState.COMPLETED;
        boolean connected=iceConnected;
        service.post(()->{
            if(closed)return;
            if(s==PeerConnection.IceConnectionState.CHECKING)stage("ice-checking");
            if(s==PeerConnection.IceConnectionState.FAILED){stage("ice-failed");sampleRelay();}
            if(connected){
                stage("ice-connected");sampleRelay();
                service.mediaLink(this,true);refreshVideo(false);
            }else if(hadControl&&(s==PeerConnection.IceConnectionState.DISCONNECTED||s==PeerConnection.IceConnectionState.FAILED)){
                service.mediaLink(this,false);
            }
        });
    }
    public void onIceConnectionReceivingChange(boolean b){}
    public void onIceGatheringChange(PeerConnection.IceGatheringState s){
        RelayDiagnostics observed=relayDiagnostics;
        if(observed==null)return;
        service.post(()->{
            if(closed)return;
            if(s==PeerConnection.IceGatheringState.GATHERING)relayGathering=true;
            if(s==PeerConnection.IceGatheringState.COMPLETE&&relayGathering){
                relayGathering=false;observed.gatherDone();sampleRelay();
            }
        });
    }
    public void onIceCandidatesRemoved(IceCandidate[] c){} public void onAddStream(MediaStream s){} public void onRemoveStream(MediaStream s){} public void onRenegotiationNeeded(){}
    void close(boolean keepBinding){
        for(SystemTlsTurn relay:tlsRelays.values()) relay.close();
        tlsRelays.clear();
        if(closed)return;closed=true;refreshTimers.removeCallbacksAndMessages(null);service.getSystemService(DisplayManager.class).unregisterDisplayListener(this);
        try{device.release();}catch(Exception ignored){}
        if(files!=null)files.close();
        for(DataChannel dc:channels.values()){dc.unregisterObserver();dc.close();dc.dispose();}channels.clear();
        if(shared!=null)shared.close(keepBinding);
        else RootDisplay.stop(keepBinding);
        if(projection!=null){try{projection.stopCapture();}catch(Exception ignored){}projection.dispose();AgentService.projection=null;}
        if(projectionTexture!=null)projectionTexture.dispose();
        if(capture!=null)capture.tailTimer.removeCallbacksAndMessages(null);
        if(usingRoot&&source!=null)source.getCapturerObserver().onCapturerStopped();
        if(pc!=null){pc.close();pc.dispose();}if(video!=null)video.dispose();if(source!=null)source.dispose();
        if(factory!=null)factory.dispose();if(egl!=null)egl.release();
    }
}
