package dev.lowlatency.remote;

import android.content.Context;
import android.content.Intent;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import org.json.*;
import org.webrtc.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** All WebRTC lifecycle changes are serialized by AgentService; native callbacks only enqueue work. */
final class RtcSession implements PeerConnection.Observer, DisplayManager.DisplayListener {
    private final AgentService service;
    private final String sid;
    private final boolean directOnly;
    private final DeviceControl device;
    private final IceDiagnostics diagnostics;
    private volatile boolean closed;
    private boolean readyForCandidates,relayBudget,usingRoot;
    private final ArrayList<IceCandidate> early=new ArrayList<>();
    private final Map<String,DataChannel> channels=new HashMap<>();
    private final AtomicInteger queued=new AtomicInteger();
    private int width,height,generation,longEdge=800,fps=15,bitrate=550000;
    private int fileMaxBps=Integer.MAX_VALUE;
    private EglBase egl;
    private PeerConnectionFactory factory;
    private PeerConnection pc;
    private VideoSource source;
    private VideoTrack video;
    private RtpSender sender;
    private SurfaceTextureHelper texture;
    private Surface surface;
    private ScreenCapturerAndroid projection;
    private FileTransfer files;
    private static boolean initialized;
    RtcSession(AgentService s,String id,boolean directOnly){service=s;sid=id;this.directOnly=directOnly;device=new DeviceControl(s);diagnostics=new IceDiagnostics(s);}
    private static synchronized void init(Context c){
        if(!initialized){PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(c).createInitializationOptions());initialized=true;}
    }
    private PeerConnection.RTCConfiguration config(JSONArray input,boolean allowRelay)throws Exception{
        List<PeerConnection.IceServer> servers=new ArrayList<>();
        for(int i=0;i<input.length();i++){
            JSONObject spec=input.getJSONObject(i);Object urls=spec.get("urls");List<String> values=new ArrayList<>();
            if(urls instanceof JSONArray){JSONArray array=(JSONArray)urls;for(int j=0;j<array.length();j++)values.add(array.getString(j));}else values.add((String)urls);
            values.removeIf(url->!(url.startsWith("stun:")||url.startsWith("stuns:")||(allowRelay&&(url.startsWith("turn:")||url.startsWith("turns:")))));
            if(!values.isEmpty())servers.add(PeerConnection.IceServer.builder(values).setUsername(spec.optString("username")).setPassword(spec.optString("credential")).createIceServer());
        }
        PeerConnection.RTCConfiguration cfg=new PeerConnection.RTCConfiguration(servers);
        cfg.sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN;
        return cfg;
    }
    void open(JSONArray servers)throws Exception{
        init(service);egl=EglBase.create();
        PeerConnectionFactory.Options opts=new PeerConnectionFactory.Options();
        opts.disableNetworkMonitor=IceDiagnostics.hotspotOnly(service);
        diagnostics.policy(opts.disableNetworkMonitor);
        factory=PeerConnectionFactory.builder().setOptions(opts).setVideoEncoderFactory(new HardwareVideoEncoderFactory(egl.getEglBaseContext(),true,false)).setVideoDecoderFactory(new HardwareVideoDecoderFactory(egl.getEglBaseContext())).createPeerConnectionFactory();
        source=factory.createVideoSource(true);source.setIsScreencast(true);
        texture=SurfaceTextureHelper.create("RemoteCapture",egl.getEglBaseContext());
        if(texture==null)throw new IllegalStateException("设备无法创建纹理采集");
        readSize(); int[] bounds=bounds();
        texture.setTextureSize(bounds[0],bounds[1]);surface=new Surface(texture.getSurfaceTexture());
        try{usingRoot=RootDisplay.start(service,surface,bounds[0],bounds[1]);}catch(Exception ignored){usingRoot=false;}
        if(usingRoot){
            CapturerObserver observer=source.getCapturerObserver();observer.onCapturerStarted(true);
            texture.startListening(observer::onFrameCaptured);
        }else{
            Intent permit=AgentService.projection;
            if(permit==null){
                EventLog.record(service,EventLog.Event.CAPTURE_PERMISSION_MISSING);
                throw new IllegalStateException("需要本机 Root 采集授权或系统录屏许可");
            }
            projection=new ScreenCapturerAndroid(permit,new MediaProjection.Callback(){public void onStop(){if(!closed)service.post(()->service.failure(RtcSession.this,"系统录屏许可已结束"));}});
            projection.initialize(texture,service,source.getCapturerObserver());projection.startCapture(bounds[0],bounds[1],fps);
        }
        source.adaptOutputFormat(bounds[0],bounds[1],fps);
        video=factory.createVideoTrack("screen",source);
        pc=factory.createPeerConnection(config(servers,false),this);if(pc==null)throw new IllegalStateException("WebRTC 初始化失败");
        sender=pc.addTrack(video,Collections.singletonList("screen"));
        service.getSystemService(DisplayManager.class).registerDisplayListener(this,new Handler(Looper.getMainLooper()));
    }
    private void readSize(){
        Display d=service.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);Point p=new Point();d.getRealSize(p);width=p.x;height=p.y;generation++;
    }
    private int[] bounds(){double f=Math.min(1.0,(double)longEdge/Math.max(width,height));return new int[]{Math.max(2,((int)(width*f)/2)*2),Math.max(2,((int)(height*f)/2)*2)};}
    private void resize(boolean geometry)throws Exception{
        int[] b=bounds();source.adaptOutputFormat(b[0],b[1],fps);
        if(usingRoot&&geometry){
            texture.setTextureSize(b[0],b[1]);
            if(!RootDisplay.start(service,surface,b[0],b[1])) throw new IllegalStateException("旋转后采集失败");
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
    public void onDisplayAdded(int id){} public void onDisplayRemoved(int id){}
    public void onDisplayChanged(int id){if(id!=Display.DEFAULT_DISPLAY)return;service.post(()->{if(closed)return;int w=width,h=height,previous=generation;readSize();if(w==width&&h==height){generation=previous;return;}try{device.release();resize(true);showDisplay();}catch(Exception e){service.failure(this,"旋转后采集失败");}});}
    private abstract class Description implements SdpObserver {
        public void onCreateSuccess(SessionDescription s){} public void onSetSuccess(){}
        public void onCreateFailure(String m){service.post(()->service.failure(RtcSession.this,"SDP 创建失败"));}
        public void onSetFailure(String m){service.post(()->service.failure(RtcSession.this,"SDP 协商失败"));}
    }
    void offer(String sdp){
        readyForCandidates=false;
        pc.setRemoteDescription(new Description(){public void onSetSuccess(){
            service.post(()->{if(closed)return;readyForCandidates=true;for(IceCandidate c:early)pc.addIceCandidate(c);early.clear();
                pc.createAnswer(new Description(){public void onCreateSuccess(SessionDescription answer){service.post(()->{if(closed)return;pc.setLocalDescription(new Description(){
                    public void onSetSuccess(){service.post(()->{if(closed)return;service.send(Json.of("type","answer","sessionId",sid,"sdp",answer.description));try{applySender();}catch(Exception e){service.failure(RtcSession.this,"无法设置视频码率");}});}
                },answer);});}},new MediaConstraints());
            });
        }},new SessionDescription(SessionDescription.Type.OFFER,sdp));
    }
    void candidate(JSONObject json)throws Exception{
        String text=json.getString("candidate");if(text.isEmpty())return;
        if(!relayBudget&&text.contains(" typ relay"))return;
        IceCandidate c=new IceCandidate(json.optString("sdpMid","0"),json.optInt("sdpMLineIndex",0),text);
        diagnostics.candidate(false,c);
        if(readyForCandidates)pc.addIceCandidate(c);else if(early.size()<128)early.add(c);
    }
    void relay(JSONArray servers)throws Exception{
        if(directOnly)throw new IllegalStateException("仅允许直连");
        relayBudget=true;readyForCandidates=false;longEdge=800;fps=12;bitrate=600000;
        fileMaxBps=0;if(files!=null)files.limit(0);
        if(!pc.setConfiguration(config(servers,true)))throw new IllegalStateException("TURN 配置失败");
        resize(true);
    }
    public void onIceCandidate(IceCandidate c){diagnostics.candidate(true,c);service.post(()->{if(!closed)service.send(Json.of("type","candidate","sessionId",sid,"candidate",Json.of("candidate",c.sdp,"sdpMid",c.sdpMid,"sdpMLineIndex",c.sdpMLineIndex)));});}
    public void onSelectedCandidatePairChanged(CandidatePairChangeEvent e){diagnostics.pair(e.local,e.remote);}
    public void onIceCandidateError(IceCandidateErrorEvent e){diagnostics.note("candidateError="+e.errorCode);}
    public void onDataChannel(DataChannel dc){service.post(()->{
        if(closed){dc.dispose();return;}String label=dc.label();
        if(!(label.equals("control")||label.equals("file")||label.equals("move"))||channels.containsKey(label)){dc.close();dc.dispose();return;}
        channels.put(label,dc);if(label.equals("file")){files=new FileTransfer(service,dc);files.limit(fileMaxBps);}
        dc.registerObserver(new DataChannel.Observer(){
            public void onBufferedAmountChange(long n){}
            public void onStateChange(){service.post(()->{if(!closed&&dc.state()==DataChannel.State.OPEN&&label.equals("control"))showDisplay();});}
            public void onMessage(DataChannel.Buffer b){
                if(closed||!service.canOperate())return;
                if(label.equals("file")){FileTransfer f=files;if(f!=null)f.receive(b);return;}
                if(b.binary||b.data.remaining()>16*1024)return;
                byte[] raw=new byte[b.data.remaining()];b.data.get(raw);
                if(queued.incrementAndGet()>256){queued.decrementAndGet();service.post(()->service.failure(RtcSession.this,"输入积压"));return;}
                service.post(()->{try{if(!closed&&service.canOperate())command(new JSONObject(new String(raw,StandardCharsets.UTF_8)),label);}catch(Exception ignored){}finally{queued.decrementAndGet();}});
            }
        });
        if(label.equals("control")&&dc.state()==DataChannel.State.OPEN)showDisplay();
    });}
    private void sendControl(JSONObject msg){
        DataChannel control=channels.get("control");if(control!=null&&control.state()==DataChannel.State.OPEN)control.send(new DataChannel.Buffer(ByteBuffer.wrap(msg.toString().getBytes(StandardCharsets.UTF_8)),false));
    }
    private void command(JSONObject msg,String channel){
        String id=msg.optString("id");String type=msg.optString("type");
        try{
            if(channel.equals("move")&&!(type.equals("touch")&&msg.optString("action").equals("move")))throw new IllegalArgumentException("无效移动事件");
            if(type.equals("quality")){
                int prev=longEdge;longEdge=Math.max(160,Math.min(1920,msg.getInt("longEdge")));fps=Math.max(1,Math.min(30,msg.getInt("fps")));bitrate=Math.max(64000,Math.min(4000000,msg.getInt("bitrate")));
                boolean reportedRelay="relay".equals(msg.optString("path",relayBudget?"relay":"direct"));
                int available=reportedRelay?Math.max(0,3200000-bitrate):Integer.MAX_VALUE;
                fileMaxBps=Math.max(0,Math.min(available,msg.optInt("fileMaxBps",available)));
                if(files!=null)files.limit(fileMaxBps);
                resize(longEdge!=prev);sendControl(Json.of("type","result","id",id,"ok",true,"message","画质已设置"));
            }else{JSONObject result=device.command(msg,width,height,generation);if(result!=null)sendControl(result);}
        }catch(Exception e){sendControl(Json.of("type","result","id",id,"ok",false,"message",e.getMessage()==null?"操作失败":e.getMessage()));}
    }
    public void onSignalingChange(PeerConnection.SignalingState s){}
    public void onIceConnectionChange(PeerConnection.IceConnectionState s){
        diagnostics.note("ice="+s.name());
        if(s==PeerConnection.IceConnectionState.CONNECTED||s==PeerConnection.IceConnectionState.COMPLETED)
            service.post(()->{if(!closed&&texture!=null)texture.forceFrame();});
    }
    public void onIceConnectionReceivingChange(boolean b){} public void onIceGatheringChange(PeerConnection.IceGatheringState s){}
    public void onIceCandidatesRemoved(IceCandidate[] c){} public void onAddStream(MediaStream s){} public void onRemoveStream(MediaStream s){} public void onRenegotiationNeeded(){}
    void close(){
        if(closed)return;closed=true;service.getSystemService(DisplayManager.class).unregisterDisplayListener(this);
        try{device.release();}catch(Exception ignored){}
        if(files!=null)files.close();
        for(DataChannel dc:channels.values()){dc.unregisterObserver();dc.close();dc.dispose();}channels.clear();
        try{RootDisplay.stop();}catch(Exception ignored){}
        if(projection!=null){try{projection.stopCapture();}catch(Exception ignored){}projection.dispose();AgentService.projection=null;}
        if(usingRoot&&texture!=null){texture.stopListening();source.getCapturerObserver().onCapturerStopped();}
        if(pc!=null){pc.close();pc.dispose();}if(video!=null)video.dispose();if(source!=null)source.dispose();
        if(surface!=null)surface.release();if(texture!=null)texture.dispose();if(factory!=null)factory.dispose();if(egl!=null)egl.release();
    }
}
