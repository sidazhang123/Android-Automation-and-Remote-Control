package dev.lowlatency.rclab;

import dev.lowlatency.rclab.common.Json;
import dev.lowlatency.rclab.device.ImageInspector;
import dev.lowlatency.rclab.device.PixelPattern;
import dev.lowlatency.rclab.device.ScreenController;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.HardwareRenderer;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RenderNode;
import android.media.Image;
import android.media.ImageReader;
import android.os.SystemClock;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import org.json.JSONObject;

/** 设备 HWUI 渲染至测试进程自己的缓冲区，对比模板并单测所有数字对。无需访问物理屏幕。 */
final class HardwareMatchingLab implements AutoCloseable {
    private static final int W=1080,H=2168;
    private final HardwareRenderer renderer=new HardwareRenderer();
    private final RenderNode node=new RenderNode("matching");
    private final ImageReader reader=ImageReader.newInstance(W,H,PixelFormat.RGBA_8888,2);
    private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.SUBPIXEL_TEXT_FLAG);
    private final PrintWriter log=new PrintWriter(System.out);
    private int seq;

    /** 创建一块独立测试画布，整个试次复用渲染器。 */
    HardwareMatchingLab(){
        node.setPosition(0,0,W,H);
        renderer.setSurface(reader.getSurface());
        renderer.setContentRoot(node);
    }

    /** 开始录制一张合成页面，绘制左上角色标供读回验证。 */
    Canvas begin(){
        Canvas c=node.beginRecording();
        c.drawColor(0xfff1f4f6);
        ink.setColor(0xff000000|((++seq*1585531)&0xffffff));
        c.drawRect(0,0,24,24,ink);
        return c;
    }

    /** 用行跨度读取 RGBA，核验色标、帧序和方向，未绘制完成的帧直接终止试次。 */
    Bitmap finish(){
        node.endRecording();
        int status=renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw();
        if(status!=HardwareRenderer.SYNC_OK)throw new IllegalStateException("HWUI 返回 "+status);
        try(Image image=reader.acquireNextImage()){
            if(image==null)throw new IllegalStateException("没有渲染帧");
            Image.Plane plane=image.getPlanes()[0];
            if(plane.getPixelStride()!=4)throw new IllegalStateException("非 RGBA8888 格式");
            ByteBuffer pixels=plane.getBuffer();
            if(plane.getRowStride()!=W*4){
                ByteBuffer packed=ByteBuffer.allocateDirect(W*H*4);
                for(int y=0;y<H;y++){
                    int at=plane.getRowStride()*y;
                    pixels.limit(at+W*4).position(at);
                    packed.put(pixels);
                }
                packed.flip();pixels=packed;
            }
            Bitmap frame=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);
            frame.copyPixelsFromBuffer(pixels);
            if(!PixelPattern.near(frame.getPixel(12,12),0xff000000|((seq*1585531)&0xffffff),1))
                throw new IllegalStateException("色标错误");
            return frame;
        }
    }

    /** 绘制与旧版测试相同的内容，变换和负样本均在渲染前确定。 */
    private Bitmap page(int page,int mode){
        long start=SystemClock.elapsedRealtimeNanos();
        Canvas canvas=begin();
        VisionLab.drawRows(canvas,ink,page,mode);
        Bitmap frame=finish();
        log.println(Json.of("type","capture","page",page,"mode",VisionLab.MODES[mode],
            "us",(SystemClock.elapsedRealtimeNanos()-start)/1000L,"retry",0));
        return frame;
    }

    /** 一帧内生成 0 到 9 共十种金额末位，负样本只改一个数字。 */
    private Bitmap digits(float size){
        Canvas canvas=begin();
        ink.setColor(0xff192432);
        ink.setTextSize(size);
        for(int d=0;d<10;d++)canvas.drawText("结算金额  123.4"+d+" 元",36,72+64*d,ink);
        return finish();
    }

    /** 以 10 × 10 矩阵分别测试原尺寸、JPEG 及叠加字号变化，记录所有失败和耗时。 */
    private void sweep(ImageInspector vision) throws Exception {
        for(int px:new int[]{14,16,18,20,22,24,28,32}){
            Bitmap base=digits(px);
            try{
                for(int transform=0;transform<3;transform++){
                    Bitmap frame=digits(transform==2?px*1.04f:px);
                    try{
                        for(int a=0;a<10;a++){
                            Bitmap crop=Bitmap.createBitmap(base,24,24+64*a,320,64);
                            Bitmap ref=transform==0?crop:VisionLab.compressed(crop,55);
                            try{
                                for(int b=0;b<10;b++){
                                    Rect area=new Rect(24,24+64*b,344,88+64*b);
                                    JSONObject obj=Json.of("type","digit","px",px,"transform",transform,"a",a,"b",b);
                                    for(int k=0;k<2;k++){
                                        boolean exact=(a+b+k+transform)%2==0;
                                        long begin=SystemClock.elapsedRealtimeNanos();
                                        boolean hit=exact?vision.findTemplate(frame,ref,area,VisionLab.TOL)!=null
                                            :vision.matchesSimilar(frame,ref,area);
                                        long us=(SystemClock.elapsedRealtimeNanos()-begin)/1000L;
                                        String name=exact?"exact":"robust";
                                        obj.put(name,hit).put(name+"Us",us);
                                    }
                                    log.println(obj);
                                }
                            }finally{if(ref!=crop)ref.recycle();crop.recycle();}
                        }
                    }finally{frame.recycle();}
                }
            }finally{base.recycle();}
            log.flush();
        }
    }

    /** 释放离屏图形资源。 */
    @Override public void close(){renderer.destroy();reader.close();}

    /** 使用独立测试环境运行，输出两套可分离的数值记录。 */
    public static void main(String[] args)throws Exception {
        Context context=MatchingLab.setup();
        try(HardwareMatchingLab hw=new HardwareMatchingLab();
            ScreenController screen=new ScreenController(context,()->true)){
            MatchingLab.run(screen.vision(),hw.log,0,0,hw::page);
            hw.sweep(screen.vision());
        }
        // 独立 app_process 没有 Activity 生命周期，结束已回收图形资源的测试进程。
        System.exit(0);
    }
}
