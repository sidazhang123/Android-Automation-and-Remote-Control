package dev.lowlatency.rclab;

import dev.lowlatency.rclab.automation.AutomationScheduler;
import dev.lowlatency.rclab.common.Json;
import dev.lowlatency.rclab.control.AgentService;
import dev.lowlatency.rclab.control.TestSession;
import dev.lowlatency.rclab.device.ImageInspector;
import dev.lowlatency.rclab.device.PixelPattern;
import dev.lowlatency.rclab.device.ScreenController;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** 真机图检。使用系统字体绘制可复现的内容，独立帧序号与四角颜色确认方向和帧新鲜度。 */
final class VisionLab {
    static final int PAGES=8, ROWS=12, STEP=148, WIDTH=860, HEIGHT=100;
    static final int TOL=12;
    static final String[] TYPES={"han","han","digits","decimal","punctuation","latin",
        "small","mixed","table","icon","dot","dense"};
    static final String[] MODES={"source","same","edit","move","moveEdit","tint","tintEdit","size","sizeEdit",
        "smaller","smallerEdit","largerCard","largerCardEdit","smallerCard","smallerCardEdit"};
    static final int[] MATCH_MODES={1,2,3,4,7,8,9,10,11,12,13,14};
    private static final int[] TAGS={0xffe03545,0xff19a274,0xff284fc8,0xfffab214};
    private static final String[] HAN={"未末","日目","土士","人入","己已","千干","牛午","大犬",
        "木本","白百","王玉","口囗","工干","晴睛","问间","天夫",
        "乌鸟","由甲","刀力","休体","贝见","候侯","杭抗","住往"};
    private final PhoneLab activity;
    private final Board board;
    private PrintWriter out;
    private int seq,attempts;
    private boolean live,stable;
    private final int[] xy=new int[2];

    /** 画面仅属于本测试包。 */
    VisionLab(PhoneLab page){activity=page;board=new Board();}
    /** 在主线程安装测试画面，后台等待并执行真实采集。 */
    void start(boolean settle){
        stable=settle;
        activity.setContentView(board);
        board.postDelayed(()->{
            board.getLocationOnScreen(xy);
            new Thread(this::run,"phone-vision").start();
        },800);
    }

    /** 一行一个预先标注的差异，负对照仅替换目标字符或极小图形。 */
    static void row(Canvas c,Paint ink,int page,int mode,int i){
        boolean edit=mode>0&&mode%2==0;
        float size=(mode==7||mode==8)?1.04f:(mode==9||mode==10)?.94f:1;
        int color=mode==5||mode==6?0xff202d40:0xff182538;
        int k=page*ROWS+i;
        String code="  "+(17382+k);
        String han=HAN[page*2+i%2].substring(edit?1:0,edit?2:1);
        int digit=(page+3+(edit?1:0))%10;
        ink.setTypeface(Typeface.DEFAULT);
        ink.setColor(0xffffffff);c.drawRect(0,0,WIDTH,HEIGHT,ink);
        ink.setColor(color);ink.setTextSize(42*size);
        String s;
        switch(i){
            case 0: s="状态记录"+code+"     "+han+"    等待核对";break;
            case 1: s="任务编号"+code+"   复核 → "+han+" → 确认";break;
            case 2: s="本期应付     ¥ "+(3112+page)+".7"+digit;break;
            case 3: s="结算金额 "+(86751+page); c.drawText(s,24,65,ink);
                if(!edit)c.drawText(".",487,65,ink);
                c.drawText("00 元",512,65,ink);return;
            case 4: s="备注"+code+"     同意"+(edit?"，":"。")+"已登记";break;
            case 5: ink.setTypeface(Typeface.MONOSPACE);s="Ref. "+(10308+page)+"  AX"+(edit?"O":"0")+"1-7L";break;
            case 6: ink.setTextSize(24*size);
                s="今日累计 "+(512+page)+" 件  |  最新编号 SN-7510"+digit+"     2026-12-14";break;
            case 7: ink.setTextSize(34*size);
                s="批次 BX-"+(81+page)+"  ·  广州 / 深圳  "+(edit?"已":"己")+"  08:52";break;
            case 8:
                ink.setTextSize(30*size);c.drawText("交易单号            费率              本级合计",24,38,ink);
                ink.setColor(0xffe3e7ec);c.drawRect(14,52,840,54,ink);
                ink.setColor(color);s="A-"+(981+page)+"               3.1"+digit+"%            2,178.64";break;
            case 9:
                ink.setColor(0xff167661);c.drawCircle(55,50,30,ink);
                ink.setColor(0xffffffff);ink.setStrokeWidth(5);c.drawLine(40,50,70,50,ink);
                if(edit)c.drawLine(55,35,55,65,ink);
                ink.setColor(color);s="        展开详情  /  订单"+code;break;
            case 10:
                s="更新标志 · 版本 "+(357+page);if(edit)c.drawRect(785,44,788,47,ink);break;
            default:
                ink.setTextSize(27*size);c.drawText("编号"+code+"，已完成云端同步。请在周五前核对本期凭证。",18,38,ink);
                s="本地权限已确认，客户端回执于 10:3"+digit+" 收到，等待下次检查。";
        }
        c.drawText(s,22,(i==8||i==11)?86:65,ink);
    }

    /** 在窗口和离屏 Canvas 上使用相同的排版与字号变化。 */
    static void drawRows(Canvas c,Paint ink,int page,int mode){
        for(int i=0;i<ROWS;i++){
            c.save();
            c.translate(108+(mode==3||mode==4?6:0),170+i*STEP+(mode==3||mode==4?3:0));
            float scale=mode>=13?.92f:mode>=11?1.08f:1;
            if(scale!=1)c.scale(scale,scale);
            row(c,ink,page,mode,i);
            c.restore();
        }
    }

    /** 模拟用户名、账单、图标和密集文案，标记本轮渲染的真实参数。 */
    private final class Board extends View {
        final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.SUBPIXEL_TEXT_FLAG);
        int page,mode,marker;
        CountDownLatch drawn;
        /** 使用原始像素，保证页面和屏幕上坐标一致。 */
        Board(){super(activity);setBackgroundColor(0xfff1f4f6);}
        /** 行外序号每帧改变，四角为红、绿、蓝、黄，排除残帧、翻转和通道顺序错误。 */
        @Override protected void onDraw(Canvas c) {
            int w=getWidth(),h=getHeight();
            ink.setStyle(Paint.Style.FILL);
            ink.setTextSize(38);ink.setColor(0xff174356);
            c.drawText("RC 图像检查    "+(page+1)+" / "+PAGES+"    "+MODES[mode],96,100,ink);
            drawRows(c,ink,page,mode);
            for(int j=0;j<4;j++){
                int x=j%2==0?38:w-38,y=j<2?42:h-42;
                ink.setColor(TAGS[j]);c.drawRect(x-18,y-18,x+18,y+18,ink);
            }
            ink.setColor(marker);c.drawRect(38,86,74,122,ink);
            if(drawn!=null)drawn.countDown();
        }
    }

    /** 逐行记录数值，保留到最后一个完整样本。 */
    private void record(JSONObject obj){out.println(obj.toString());}
    /** 使用单调纳秒时钟，统计区间内不做磁盘写入。 */
    private static long us(long begin){return (SystemClock.elapsedRealtimeNanos()-begin)/1000L;}
    /** 每次渲染都需要新序号，遇到旧帧重新取图。只有验证通过的帧可作为样本。 */
    private Bitmap capture(ScreenController screen,int page,int mode)throws Exception{
        int marker=0xff000000|((++seq*1585531)&0xffffff);
        CountDownLatch drawn=new CountDownLatch(1);
        activity.runOnUiThread(()->{
            board.page=page;board.mode=mode;board.marker=marker;board.drawn=drawn;board.invalidate();
        });
        if(!drawn.await(2,TimeUnit.SECONDS))throw new IllegalStateException("未渲染");
        long started=SystemClock.elapsedRealtimeNanos();
        for(int retry=0;retry<30;retry++){
            Thread.sleep(24);
            long begin=SystemClock.elapsedRealtimeNanos();
            Bitmap frame=screen.capture();
            long elapsed=us(begin);
            attempts++;
            int color=frame.getPixel(xy[0]+56,xy[1]+104);
            if(!PixelPattern.near(color,marker,4)){frame.recycle();continue;}
            for(int j=0;j<4;j++){
                int x=xy[0]+(j%2==0?38:board.getWidth()-38), y=xy[1]+(j<2?42:board.getHeight()-42);
                if(!PixelPattern.near(frame.getPixel(x,y),TAGS[j],4))throw new IllegalStateException("角标不匹配 "+j);
            }
            record(Json.of("type","capture","page",page,"mode",MODES[mode],"us",elapsed,
                "freshUs",us(started),"retry",retry,"w",frame.getWidth(),"h",frame.getHeight()));
            return frame;
        }
        throw new IllegalStateException("未获得带新标记的有效帧");
    }

    /** JPEG 压缩模拟报表图片回流，分别测试与无损模板的差距。 */
    static Bitmap compressed(Bitmap src,int quality){
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        src.compress(Bitmap.CompressFormat.JPEG,quality,data);
        byte[] bytes=data.toByteArray();
        return BitmapFactory.decodeByteArray(bytes,0,bytes.length);
    }

    /** 独立计算逐像素变化个数，避免把图检返回值当成真值。 */
    private static int countDiff(Bitmap base,Bitmap sample,Rect r){
        int[] a=new int[r.width()*r.height()],b=new int[a.length];
        base.getPixels(a,0,r.width(),r.left,r.top,r.width(),r.height());
        sample.getPixels(b,0,r.width(),r.left,r.top,r.width(),r.height());
        int n=0;
        for(int i=0;i<a.length;i++) {
            int dr=Math.abs(((a[i]>>16)&255)-((b[i]>>16)&255));
            int dg=Math.abs(((a[i]>>8)&255)-((b[i]>>8)&255));
            int db=Math.abs((a[i]&255)-(b[i]&255));
            if(Math.max(dr,Math.max(dg,db))>TOL)n++;
        }
        return n;
    }

    /** 测量公开接口的完整调用，含参数检查与 Bitmap 像素提取，不含上游截图。 */
    private void compare(ImageInspector vision,Bitmap source,Bitmap sample,int page,int row,int mode)throws Exception{
        int x=108+xy[0],y=170+xy[1]+row*STEP;
        Rect roi=new Rect(x,y,x+WIDTH,y+HEIGHT);
        Rect search=new Rect(x-20,y-15,x+WIDTH+20,y+HEIGHT+15);
        boolean moved=mode==3||mode==4;
        Rect expected=new Rect(roi);
        if(moved)expected.offset(6,3);
        Bitmap template=Bitmap.createBitmap(source,x,y,WIDTH,HEIGHT);
        try{
            boolean edit=mode%2==0;
            JSONObject r=Json.of("type","row","page",page,"row",row,"group",TYPES[row],"mode",MODES[mode],"edit",edit);
            long start=SystemClock.elapsedRealtimeNanos();
            Rect found=vision.findTemplate(sample,template,search,TOL);
            r.put("findUs",us(start)).put("hit",found!=null).put("position",expected.equals(found));
            if(stable&&mode<=2&&(row==3||row==10)){
                // 事先从绘制坐标确定 28 × 28 的小数点或标记区域，不用测得的差异反推区域。
                int left=x+(row==3?478:773),top=y+(row==3?48:32);
                Rect local=new Rect(left,top,left+28,top+28);
                start=SystemClock.elapsedRealtimeNanos();
                boolean focus=vision.changed(source,sample,local,TOL,.01);
                r.put("focusUs",us(start)).put("focusChanged",focus).put("focusPixels",countDiff(source,sample,local));
            }
            if(mode<=2){
                start=SystemClock.elapsedRealtimeNanos();
                Rect full=vision.findTemplate(sample,template,null,TOL);
                r.put("fullUs",us(start)).put("fullHit",full!=null).put("fullPosition",expected.equals(full));
                Bitmap jpeg=compressed(template,80);
                try{
                    for(int tol:new int[]{12,48,96}){
                        start=SystemClock.elapsedRealtimeNanos();
                        Rect again=vision.findTemplate(sample,jpeg,search,tol);
                        r.put("jpegUs"+tol,us(start)).put("jpeg"+tol,again!=null).put("jpegPos"+tol,expected.equals(again));
                    }
                }finally{jpeg.recycle();}
            }
            if(mode<=2||mode==5||mode==6){
                for(int limit:new int[]{1,10,100}){
                    start=SystemClock.elapsedRealtimeNanos();
                    boolean diff=vision.changed(source,sample,roi,TOL,limit/10000.0);
                    r.put("diffUs"+limit,us(start)).put("changed"+limit,diff);
                }
                r.put("pixels",countDiff(source,sample,roi));
            }
            if(mode==5||mode==6)r.put("exact",vision.findTemplate(sample,template,search,0)!=null);
            record(r);
        }finally{template.recycle();}
    }

    /** 深待机时直接在可见测试 Activity 内做图检，不启动远控或重置其定时器。 */
    private boolean mayRead(){
        if(!live||!activity.ready()||!AgentService.allowed(activity)||!AutomationScheduler.enabled(activity))return false;
        return TestSession.allowsAutomation();
    }

    /** 使用生产 ScreenController 建立 Root 镜像。仅在测试页有焦点且仍有本机授权时取图。 */
    private void run(){
        try(FileOutputStream file=activity.openFileOutput("vision.jsonl",0);
            PrintWriter log=new PrintWriter(file);
            ScreenController screen=new ScreenController(activity,this::mayRead)){
            out=log;
            live=true;
            if(board.getWidth()<1010||board.getHeight()<1980)throw new IllegalStateException("测试页面尺寸不足");
            long start=SystemClock.elapsedRealtimeNanos();
            screen.open();
            record(Json.of("type","open","us",us(start),"viewW",board.getWidth(),"viewH",board.getHeight()));
            if(stable){
                // 留出系统短提示消退的时间，随后所有阴阳性样本保留，避免按结果筛样。
                Thread.sleep(4000);
                screen.check();
                record(Json.of("type","stabilized","delayMs",4000));
            }
            for(int p=0;p<PAGES;p++){
                Bitmap base=capture(screen,p,0);
                try{
                    for(int mode=1;mode<=8;mode++){
                        Bitmap sample=capture(screen,p,mode);
                        try{
                            if(stable&&mode==1){
                                int left=108+xy[0],top=170+xy[1]+(p%ROWS)*STEP;
                                Bitmap line=Bitmap.createBitmap(base,left,top,WIDTH,HEIGHT);
                                try{
                                    Rect region=new Rect(left-20,top-15,left+WIDTH+20,top+HEIGHT+15);
                                    long t=SystemClock.elapsedRealtimeNanos();
                                    Rect match=screen.vision().waitForTemplate(line,region,TOL,3000);
                                    record(Json.of("type","wait","us",us(t),"ok",match.left==left&&match.top==top));
                                }finally{line.recycle();}
                            }
                            for(int row=0;row<ROWS;row++)compare(screen.vision(),base,sample,p,row,mode);
                        }finally{sample.recycle();}
                        log.flush();
                    }
                }finally{base.recycle();}
                android.util.Log.i(PhoneLab.TAG,"VISION page "+(p+1)+" / "+PAGES);
            }
            record(Json.of("type","done","attempts",attempts,"totalUs",us(start)));
            log.flush();
            activity.info("VISION complete "+attempts);
        }catch(Exception|LinkageError e){android.util.Log.e(PhoneLab.TAG,"VISION failed",e);}
        finally{live=false;}
    }
}
