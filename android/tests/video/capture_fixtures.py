"""隔离 JVM 镜像生命周期测试所需的 Android、libsu 和 WebRTC 替身。"""
CAPTURE_FIXTURES = {
    "android/content/ComponentName.java": "package android.content; public class ComponentName {}",
    "android/content/Context.java": """package android.content;
        public class Context {
            public Context getApplicationContext(){return this;}
            public <T> T getSystemService(Class<T> k){ return k.cast(new android.hardware.display.DisplayManager()); }
        }""",
    "android/content/Intent.java": """package android.content;
        public class Intent { public Intent(Context c,Class<?> k){} }""",
    "android/content/ServiceConnection.java": """package android.content;
        public interface ServiceConnection {
            void onServiceConnected(ComponentName name,android.os.IBinder binder);
            void onServiceDisconnected(ComponentName name);
            void onNullBinding(ComponentName name);
        }""",
    "android/graphics/Rect.java": """package android.graphics;
        public class Rect {
            public int left,top,right,bottom;
            public Rect(int l,int t,int r,int b){left=l;top=t;right=r;bottom=b;}
            public Rect(Rect r){this(r.left,r.top,r.right,r.bottom);}
            public boolean isEmpty(){return width()<=0||height()<=0;}
            public int width(){return right-left;} public int height(){return bottom-top;}
            public boolean contains(Rect b){return b.left>=left&&b.right<=right&&b.top>=top&&b.bottom<=bottom;}
        }""",
    "android/graphics/Bitmap.java": """package android.graphics;
        public class Bitmap {
            public boolean recycled;
            private int width,height;
            public Bitmap(){this(16,8);}
            public Bitmap(int w,int h){width=w;height=h;}
            public int getWidth(){return width;} public int getHeight(){return height;}
            public static boolean drawSymbol;
            // 图检成功用例返回独立深色块，其他用例保持逐点递增的颜色。
            public int getPixel(int x,int y){
                if(drawSymbol)return x>=3&&x<11&&y>=2&&y<6?0xff102030:0xffefefef;
                return 0xff000000|y*width+x;
            }
            public void getPixels(int[] out,int start,int stride,int x,int y,int w,int h){
                for(int i=0;i<h;i++)for(int j=0;j<w;j++)out[start+i*stride+j]=getPixel(x+j,y+i);
            }
            public static Bitmap createBitmap(Bitmap b,int x,int y,int w,int h){
                return w==b.width&&h==b.height?b:new Bitmap(w,h);
            }
            public void recycle(){if(recycled)throw new AssertionError("double recycle");recycled=true;}
        }""",
    "org/json/JSONArray.java": "package org.json; public class JSONArray {}",
    "org/json/JSONObject.java": """package org.json;
        public class JSONObject extends java.util.HashMap<String,Object> {
            public JSONArray getJSONArray(String key){return (JSONArray)get(key);}
            public boolean optBoolean(String key){return Boolean.TRUE.equals(get(key));}
            public String optString(String key,String fallback){return (String)getOrDefault(key,fallback);}
        }""",
    "android/graphics/Point.java": "package android.graphics; public class Point { public int x,y; }",
    "android/hardware/display/DisplayManager.java": """package android.hardware.display;
        public class DisplayManager { public android.view.Display getDisplay(int id){return new android.view.Display();} }""",
    "android/view/Display.java": """package android.view;
        public class Display {
            public static final int DEFAULT_DISPLAY=0;
            public static int angle;
            public int getRotation(){return angle;}
            public void getRealSize(android.graphics.Point p){
                p.x=angle%2==0?1080:2400; p.y=angle%2==0?2400:1080;
            }
        }""",
    "android/view/Surface.java": """package android.view;
        public class Surface { public Surface(Object texture){} public void release(){} }""",
    "android/os/RemoteException.java": "package android.os; public class RemoteException extends Exception {}",
    "android/os/IBinder.java": "package android.os; public interface IBinder {}",
    "android/os/Handler.java": """package android.os;
        public class Handler {public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;}}""",
    "android/os/Looper.java": """package android.os;
        public class Looper {
            public static Looper getMainLooper(){return new Looper();} public static Looper myLooper(){return null;}
        }""",
    "android/os/SystemClock.java": """package android.os;
        public class SystemClock {public static long uptimeMillis(){return elapsedRealtime();} public static long elapsedRealtime(){return System.nanoTime()/1000000;}}""",
    "android/util/Log.java": "package android.util; public class Log {public static int i(String k,String v){return 0;}}",
    "com/topjohnwu/superuser/Shell.java": """package com.topjohnwu.superuser;
        public class Shell implements AutoCloseable {
            public interface Task {}
            public static final java.util.concurrent.Executor EXECUTOR=Runnable::run;
            public boolean isRoot(){return true;} public void close(){} public void execTask(Task t){}
            public static class Builder {
                public static Builder create(){return new Builder();}
                public Builder setContext(android.content.Context c){return this;}
                public Builder setTimeout(int t){return this;}
                public Shell build(){return new Shell();}
            }
        }""",
    "com/topjohnwu/superuser/ipc/RootService.java": """package com.topjohnwu.superuser.ipc;
        import android.content.*;
        public class RootService {
            public static int active;
            public static void unbind(ServiceConnection c){active--;}
            public static com.topjohnwu.superuser.Shell.Task bindOrTask(Intent i,java.util.concurrent.Executor e,ServiceConnection c){
                active++; c.onServiceConnected(null,null);return null;
            }
        }""",
    "org/webrtc/EglBase.java": """package org.webrtc;
        public class EglBase {
            public static class Context {}
            public static int active;
            public static EglBase create(){active++;return new EglBase();}
            public void release(){active--;}
            public Context getEglBaseContext(){return new Context();}
        }""",
    "org/webrtc/PeerConnectionFactory.java": """package org.webrtc;
        public class PeerConnectionFactory {
            public static void initialize(Object options){}
            public static class InitializationOptions {
                public static InitializationOptions builder(Object context){return new InitializationOptions();}
                public Object createInitializationOptions(){return this;}
            }
        }""",
    "org/webrtc/ThreadUtils.java": """package org.webrtc;
        public class ThreadUtils { public static void invokeAtFrontUninterruptibly(Object o,Runnable r){r.run();} }""",
    "org/webrtc/VideoFrame.java": """package org.webrtc;
        public class VideoFrame { public static long stamp=100; public long getTimestampNs(){return stamp;} }""",
    "org/webrtc/SurfaceTextureHelper.java": """package org.webrtc;
        public class SurfaceTextureHelper {
            public static int active;
            private java.util.function.Consumer<VideoFrame> sink;
            public static SurfaceTextureHelper create(String name,EglBase.Context c){active++;return new SurfaceTextureHelper();}
            public Object getSurfaceTexture(){return this;}
            public void setTextureSize(int w,int h){}
            public void startListening(java.util.function.Consumer<VideoFrame> listener){sink=listener;}
            public void forceFrame(){sink.accept(new VideoFrame());}
            public void stopListening(){sink=null;}
            public Object getHandler(){return this;}
            public void dispose(){active--;}
        }""",
    "CaptureDependencies.java": """package dev.lowlatency.remote.device;
        import dev.lowlatency.remote.common.Json;
        import org.json.*;
        class ScreenPixels {
            static int reads;
            static android.graphics.Bitmap last;
            android.graphics.Bitmap read(org.webrtc.VideoFrame frame){reads++;return last=new android.graphics.Bitmap();}
            void release(){}
        }
        class DeviceControl {
            static JSONObject last;
            static int releases,commands;
            static String rejection;
            static final JSONArray apps=new JSONArray();
            DeviceControl(android.content.Context c,java.util.function.BooleanSupplier allowed){}
            JSONObject command(JSONObject msg,int w,int h,int rotation,int generation){
                last=msg;
                commands++;
                if(rejection!=null)return Json.of("ok",false,"message",rejection);
                return Json.of("ok",true,"items",apps);
            }
            void release(){releases++;}
        }
        class PrivilegedOps {}""",
    "Json.java": """package dev.lowlatency.remote.common;
        import org.json.*;
        public class Json {
            public static JSONObject of(Object... kv){
                JSONObject obj=new JSONObject();
                for(int i=0;i<kv.length;i+=2)obj.put((String)kv[i],kv[i+1]);
                return obj;
            }
        }""",
    "EventLog.java": """package dev.lowlatency.remote.common;
        public class EventLog { public enum Event { ROOT_UNAVAILABLE, ROOT_BIND_FAILED } }""",
    "IPrivilegedOps.java": """package dev.lowlatency.remote;
        import android.view.Surface;
        import android.os.RemoteException;
        public class IPrivilegedOps {
            public static final IPrivilegedOps INSTANCE=new IPrivilegedOps();
            public static class Stub { public static IPrivilegedOps asInterface(android.os.IBinder b){return INSTANCE;} }
            public int stopped,mirrors,width,height;
            public boolean touches;
            public int testPages;
            public boolean showTestActivity(){testPages++;return true;}
            public boolean mirror(Surface s,int w,int h) throws RemoteException {width=w;height=h;mirrors++;return true;}
            public boolean refreshMirrorIfIdle(Surface s,int w,int h) throws RemoteException {return !touches&&mirror(s,w,h);}
            public void stopMirror() throws RemoteException {stopped++;}
        }""",
}
