package dev.lowlatency.remote.device;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

/** 不依赖设备验证多来源触点合并、局部释放、图像容差与取消。 */
final class ScreenToolsTest {
    /** 执行所有用例，任何断言失败均以非零状态退出。 */
    public static void main(String[] args) throws Exception {
        contacts();
        patterns();
        similar();
        System.out.println("PASS: concurrent touch ownership, cancellation, template search, color and change thresholds");
    }

    /** 指针号在不同来源可相同，代次变化及退出只释放各自的指针。 */
    private static void contacts() throws Exception {
        List<String> events=new ArrayList<>();
        ContactSet table=new ContactSet((action,fingers,index,cancelled)->{
            ContactSet.Finger affected=fingers.get(index);
            events.add(action+"/"+affected.owner+"/"+affected.slot+"/"+fingers.size()+"/"+cancelled);
        });
        table.update(1,0,1,1,ContactSet.Action.DOWN,0,0);
        table.update(2,0,1,1,ContactSet.Action.DOWN,1,1);
        table.update(1,1,1,2,ContactSet.Action.DOWN,1,1);
        table.update(2,0,1,0,ContactSet.Action.UP,1,1);
        check(events.size()==3,"stale up removed a live finger");
        table.cancel(1);
        check(events.get(3).equals("UP/1/2/3/true") && events.get(4).equals("UP/1/0/2/true"),
            "partial cancellation wiped another user's finger");
        table.update(2,0,1,2,ContactSet.Action.MOVE,0,0);
        check(events.get(5).equals("MOVE/2/1/1/false"),"physical slot changed");
        table.update(1,0,1,4,ContactSet.Action.DOWN,0,0);
        table.update(1,0,2,1,ContactSet.Action.DOWN,1,1);
        check(events.get(7).equals("UP/1/0/2/true"),"new generation reset other users");
        table.cancel(2);
        table.cancel(1);
        check(!table.active() && events.get(events.size()-1).equals("CANCEL/1/0/1/true"),"exclusive cancel failed");
        for (int i=0;i<10;i++) table.update(1,i,1,1,ContactSet.Action.DOWN,0,0);
        try {
            table.update(2,1,1,1,ContactSet.Action.DOWN,0,0);
            throw new AssertionError("accepted 11 fingers");
        } catch (IllegalArgumentException expected) {}
        table.reset();
        check(!table.active(),"rotation cleanup missed a finger");
    }

    /** 检查右下角模板、透明通配符、颜色上下界、变化比例、无效输入和扫描中止。 */
    private static void patterns() throws Exception {
        PixelPattern.Guard allowed=()->{};
        int red=0xffff0000, green=0xff00ff00, blue=0xff0000ff;
        PixelPattern image=new PixelPattern(new int[]{0,0,0,0,0,0,red,blue,0,0,green,blue},4,3);
        PixelPattern template=new PixelPattern(new int[]{red,0,green,blue},2,2);
        check(image.find(template,0,allowed)==6,"corner match missed");
        check(template.find(image,0,allowed)<0,"oversized template matched");
        check(PixelPattern.near(0x112233,0xff102334,1) && !PixelPattern.near(0x112233,0xff102335,1),
            "RGB threshold incorrect");
        PixelPattern changed=new PixelPattern(new int[]{red,0,green,red},2,2);
        check(template.changed(changed,10,0.25,allowed) && !template.changed(changed,10,0.26,allowed),"change ratio");
        try {
            image.find(new PixelPattern(new int[]{0},1,1),0,allowed);
            throw new AssertionError("transparent template matched");
        } catch (IllegalArgumentException expected) {}
        try {
            image.find(template,0,()->{throw new CancellationException();});
            throw new AssertionError("cancelled search returned");
        } catch (CancellationException expected) {}
    }

    /** 在纯色底上绘制相互分离的两枚标识，第二枚只差一横，附带小幅亮度波动。 */
    private static PixelPattern symbols(int size,boolean edit,boolean dark){
        int w=4*size,h=2*size;
        int[] pixels=new int[w*h];
        for(int y=0;y<h;y++)for(int x=0;x<w;x++){
            int u=x% (2*size)-size/2,v=y-size/2;
            int t=Math.max(2,size/8);
            boolean edge=u<t||v<t||u>=size-t||v>=size-t;
            boolean extra=(x<2*size||edit)&&Math.abs(v-size/2)<t/2;
            boolean ink=u>=0&&u<size&&v>=0&&v<size&&(edge||extra);
            int tone=((ink==dark)?241:16)+((x*31+y*17)%13);
            pixels[y*w+x]=0xff000000|tone*0x10101;
        }
        return new PixelPattern(pixels,w,h);
    }

    /** 12 像素高的日与目，一横分成相距两像素的两横，所有笔画仍在彼此的一像素邻域中。 */
    private static PixelPattern tiny(boolean edited) {
        int[] pixels=new int[20*20];
        java.util.Arrays.fill(pixels,0xffffffff);
        for(int y=4;y<16;y++)for(int x=6;x<14;x++){
            if(x==6||x==13||y==4||y==15||(edited?(y==8||y==10):y==9))
                pixels[y*20+x]=0xff000000;
        }
        return new PixelPattern(pixels,20,20);
    }

    /** 验证明暗底、尺度、缺失笔画、无特征区域、透明度和中断。 */
    private static void similar() throws Exception {
        PixelPattern.Guard ok=()->{};
        for(boolean dark:new boolean[]{false,true}){
            SimilarPattern pattern=new SimilarPattern(symbols(32,false,dark),ok);
            for(int size:new int[]{30,32,34}){
                check(pattern.matches(symbols(size,false,dark),ok),"missed scaling");
                check(!pattern.matches(symbols(size,true,dark),ok),"accepted an extra stroke");
                check(!new SimilarPattern(symbols(size,true,dark),ok).matches(symbols(32,false,dark),ok),
                    "missed a removed stroke");
            }
            check(!pattern.matches(symbols(52,false,dark),ok),"excessive scale");
        }
        SimilarPattern small=new SimilarPattern(tiny(false),ok);
        check(small.matches(tiny(false),ok),"small glyph mismatch");
        check(!small.matches(tiny(true),ok),"missed small glyph difference");
        int[] pixels=new int[200];
        java.util.Arrays.fill(pixels,0xff404040);
        PixelPattern empty=new PixelPattern(pixels,20,10);
        check(!new SimilarPattern(empty,ok).matches(empty,ok),"empty region accepted");
        try{
            new SimilarPattern(new PixelPattern(new int[]{0x7f000000},1,1),ok);
            throw new AssertionError("non-opaque input accepted");
        }catch(IllegalArgumentException expected){}
        int[] calls={0};
        try{
            new SimilarPattern(symbols(64,false,false),ok).matches(symbols(64,false,false),()->{
                if(++calls[0]>5)throw new CancellationException();
            });
            throw new AssertionError("cancelled feature scan");
        }catch(CancellationException expected){}
    }

    /** 失败时标注测试原因。 */
    private static void check(boolean ok,String message) { if (!ok) throw new AssertionError(message); }
}
