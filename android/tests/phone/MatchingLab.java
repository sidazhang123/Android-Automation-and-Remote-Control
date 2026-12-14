package dev.lowlatency.rclab;

import dev.lowlatency.rclab.common.Json;
import dev.lowlatency.rclab.device.ImageInspector;
import dev.lowlatency.rclab.device.ScreenController;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;
import java.io.PrintWriter;
import org.json.JSONObject;

/** 真机配对测试。两种生产图检调用看到完全相同的帧与模板，只输出标签和数值。 */
final class MatchingLab {
    private static final String[] CASES={"same","move","fontUp","fontDown","scaleUp","scaleDown"};
    private static final int PAGES=12;

    /** 获取独立绘制的整页，调用者负责释放。 */
    interface Frames { Bitmap get(int page,int mode) throws Exception; }

    /** 窗口与离屏运行共用样本标签、区域和统计方式。第九页开始使用留出样本。 */
    static void run(ImageInspector vision,PrintWriter log,int left,int top,Frames frames) throws Exception {
        long start=SystemClock.elapsedRealtimeNanos();
        for(int page=0;page<PAGES;page++){
            Bitmap base=frames.get(page,0);
            try{
                for(int i=0;i<VisionLab.MATCH_MODES.length;i++){
                    Bitmap frame=frames.get(page,VisionLab.MATCH_MODES[i]);
                    try{
                        for(int row=0;row<VisionLab.ROWS;row++){
                            int x=left+108,y=top+170+row*VisionLab.STEP;
                            Bitmap ref=Bitmap.createBitmap(base,x,y,VisionLab.WIDTH,VisionLab.HEIGHT);
                            Rect area=new Rect(x-20,y-15,x+950,y+115);
                            try{
                                Pair pair=new Pair(vision,log,frame,area,page,row,i);
                                pair.measure(ref,CASES[i/2]);
                                if(i<2){
                                    pair.jpeg(ref,80,"jpeg80");
                                    pair.jpeg(ref,55,"jpeg55");
                                    Bitmap scaled=Bitmap.createScaledBitmap(ref,791,92,true);
                                    try{pair.jpeg(scaled,70,"resampleJpeg");}
                                    finally{scaled.recycle();}
                                }else if(i/2==2)pair.jpeg(ref,70,"fontJpeg");
                            }finally{ref.recycle();}
                        }
                    }finally{frame.recycle();}
                    log.flush();
                }
            }finally{base.recycle();}
        }
        log.println(Json.of("type","done","totalUs",(SystemClock.elapsedRealtimeNanos()-start)/1000L));
        log.flush();
    }

    /** 一个原始行帧可复用于多种模板编码，标签只取决于绘制指令。 */
    private static final class Pair {
        final ImageInspector vision;
        final PrintWriter log;
        final Bitmap frame;
        final Rect area;
        final int page,row;
        final boolean edit,exactFirst;
        /** 按页、行和变换平衡先后顺序，不让第二种方法总享受预热。 */
        Pair(ImageInspector vision,PrintWriter log,Bitmap frame,Rect area,int page,int row,int index){
            this.vision=vision;this.log=log;this.frame=frame;this.area=area;
            this.page=page;this.row=row;edit=index%2==1;exactFirst=(page+row+index)%2==0;
        }

        /** 先用 Android 的 JPEG 编解码处理模板，编解码及回收时间均在计时区间外。 */
        void jpeg(Bitmap ref,int quality,String name) throws Exception {
            Bitmap copy=VisionLab.compressed(ref,quality);
            try{measure(copy,name);}
            finally{copy.recycle();}
        }

        /** 只计公开接口耗时，含像素提取和权限检查，两次调用之间不回收图片。 */
        void measure(Bitmap ref,String name) throws Exception {
            JSONObject result=Json.of("type","row","mode",name,"group",VisionLab.TYPES[row],
                "page",page,"row",row,"edit",edit,"first",exactFirst?"exact":"robust");
            for(int k=0;k<2;k++){
                boolean exact=(k==0)==exactFirst;
                long start=SystemClock.elapsedRealtimeNanos();
                boolean hit=exact?vision.findTemplate(frame,ref,area,VisionLab.TOL)!=null
                    :vision.matchesSimilar(frame,ref,area);
                long elapsed=(SystemClock.elapsedRealtimeNanos()-start)/1000L;
                String key=exact?"exact":"robust";
                result.put(key,hit).put(key+"Us",elapsed);
            }
            log.println(result);
        }
    }

    /**
     * 独立 ART 测试入口。仅使用系统预装字体与进程内 Canvas，不安装应用，不连接服务，
     * 不获取设备画面。命令行进程没有应用上下文，只为图检提供不访问系统服务的 Context。
     */
    static Context setup() throws Exception {
        if(android.os.Looper.getMainLooper()==null)android.os.Looper.prepareMainLooper();
        if(Typeface.DEFAULT==null)Typeface.class.getMethod("loadPreinstalledSystemFontMap").invoke(null);
        return new ContextWrapper(null){
            /** 此实例仅用于构建不打开屏幕源的控制器。 */
            @Override public Context getApplicationContext(){return this;}
        };
    }

    /** 软件 Canvas 基线，使用与硬件渲染相同的配对检查。 */
    public static void main(String[] args) throws Exception {
        Context context=setup();
        Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.SUBPIXEL_TEXT_FLAG);
        try(ScreenController screen=new ScreenController(context,()->true)){
            PrintWriter log=new PrintWriter(System.out);
            run(screen.vision(),log,0,0,(page,mode)->{
                long begin=SystemClock.elapsedRealtimeNanos();
                Bitmap bitmap=Bitmap.createBitmap(1080,2168,Bitmap.Config.ARGB_8888);
                Canvas canvas=new Canvas(bitmap);
                canvas.drawColor(0xfff1f4f6);
                VisionLab.drawRows(canvas,ink,page,mode);
                log.println(Json.of("type","capture","page",page,"mode",VisionLab.MODES[mode],
                    "us",(SystemClock.elapsedRealtimeNanos()-begin)/1000L,"retry",0));
                return bitmap;
            });
        }
    }
}
