package dev.lowlatency.remote.device;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/** 在 JVM 中用合成像素对照透明掩膜搜索、误差、去重和取消，不需要设备或业务素材。 */
final class MaskedTemplateTest {
    /** 执行所有用例，失败时由 JVM 返回非零状态。 */
    public static void main(String[] args) throws Exception {
        weighted();
        locations();
        fullFrame();
        compareWithExhaustive();
        validation();
        cancellation();
        System.out.println("PASS: masked RGB error, transparency, ROI, suppression, exhaustive comparison and cancellation");
    }

    /** 在竖屏末端定位笔画，验证局部色差可容忍，整幅反色时平方和不会溢出。 */
    private static void fullFrame() throws Exception {
        int width=1080,height=2400,w=121,h=30;
        int[] text=new int[w*h],frame=new int[width*height];
        Arrays.fill(frame,0xff000000);
        int ink=0;
        for(int y=0;y<h;y++) for(int x=0;x<w;x++) {
            if(x%7>1 && y%13>1) continue;
            text[y*w+x]=0xffffffff;
            frame[(height-h+y)*width+width-w+x]=0xffffffff;
            ink++;
        }
        frame[(height-h)*width+width-w]=0xffd3ffff;
        MaskedTemplate template=MaskedTemplate.prepare(text,w,h);
        List<MaskedTemplate.Match> matches=template.findAll(frame,width,height,0,0,width,height,16,2);
        check(matches.size()==1 && matches.get(0).x==width-w && matches.get(0).y==height-h,
            "missed lower-right glyph");
        check(matches.get(0).error==Math.sqrt(44.0*44/(3*ink)),"single-channel outlier");
        check(template.findAll(frame,width,height,0,0,w,h,255,1).get(0).error==255,"RGB sum overflow");
    }

    /** 对比透明背景、半透明边缘和不透明主体，验证误差边界及模板所有权。 */
    private static void weighted() throws Exception {
        int[] pixels={0x00ff00ff,0x80000000,0xff000000};
        MaskedTemplate template=MaskedTemplate.prepare(pixels,3,1);
        Arrays.fill(pixels,0);
        int[] image={0xffffff00,0xff101010,0xff000000};
        double error=Math.sqrt(16*16*128.0/(128+255));
        List<MaskedTemplate.Match> hits=template.findAll(image,3,1,0,0,3,1,error,1);
        check(hits.size()==1 && hits.get(0).error==error,"linear alpha weighting or inclusive threshold");
        check(template.findAll(image,3,1,0,0,3,1,Math.nextDown(error),1).isEmpty(),"exceeded threshold");
        image[1]=0xff000000;
        check(template.findAll(image,3,1,0,0,3,1,0,1).size()==1,"transparent background counted");
    }

    /** 验证最强候选压制邻近候选，两个独立行仍被识别，限制数量不会只取扫描到的首项。 */
    private static void locations() throws Exception {
        int white=0xffffffff;
        int[] line={white,white,white,white};
        MaskedTemplate template=MaskedTemplate.prepare(line,4,1);
        int[] image=new int[8*4];
        Arrays.fill(image,10,14,0xfff7f7f7);
        Arrays.fill(image,26,32,white);
        image[26]=0xfff0f0f0;
        image[27]=0xfff7f7f7;
        List<MaskedTemplate.Match> hits=template.findAll(image,8,4,2,1,8,4,16,9);
        check(hits.size()==2,"wrong number of distinct lines");
        check(hits.get(0).x==4 && hits.get(0).y==3 && hits.get(0).error==0,"wrong best match");
        check(hits.get(1).x==2 && hits.get(1).y==1 && hits.get(1).error==8,"wrong second match");
        check(template.findAll(image,8,4,2,1,8,4,16,1).get(0).y==3,"limit discarded best match");
        check(template.findAll(image,8,4,2,1,5,4,16,1).isEmpty(),"template crossed region boundary");
    }

    /** 使用固定种子的多种尺度、透明度和阈值，对照所有候选的独立全量计算。 */
    private static void compareWithExhaustive() throws Exception {
        Random random=new Random(39043);
        for(int test=0;test<160;test++) {
            int w=1+random.nextInt(19),h=1+random.nextInt(11),stride=w+12,rows=h+10;
            int[] text=new int[w*h],frame=new int[stride*rows];
            for(int i=0;i<text.length;i++) text[i]=random.nextInt()%3==0?0:random.nextInt();
            text[0]|=0xff000000;
            for(int i=0;i<frame.length;i++) frame[i]=random.nextInt();
            int limit=1+random.nextInt(8);
            double threshold=new double[]{16,95,109,255}[test%4];
            List<MaskedTemplate.Match> expected=new ArrayList<>();
            for(int y=2;y<=rows-h;y++) for(int x=3;x<=stride-w;x++) {
                double score=reference(frame,stride,x,y,text,w);
                if(score<=threshold) expected.add(new MaskedTemplate.Match(x,y,w,h,score));
            }
            expected.sort(Comparator.comparingDouble(item->item.error));
            List<MaskedTemplate.Match> found=MaskedTemplate.prepare(text,w,h)
                .findAll(frame,stride,rows,3,2,stride,rows,threshold,limit);
            int n=0;
            while(!expected.isEmpty() && n<limit) {
                MaskedTemplate.Match next=expected.get(0);
                check(n<found.size(),"missing candidate");
                MaskedTemplate.Match actual=found.get(n++);
                check(next.x==actual.x && next.y==actual.y && next.error==actual.error,"incorrect ranking");
                expected.removeIf(m->Math.abs(m.x-next.x)<=w/2 && Math.abs(m.y-next.y)<=h/2);
            }
            check(n==found.size(),"extra candidate");
        }
    }

    /** 逐通道累计模板所有像素的加权平方差，返回未做筛选的精确参考分数。 */
    private static double reference(int[] frame,int stride,int x,int y,int[] text,int width) {
        long total=0,weights=0;
        for(int i=0;i<text.length;i++) {
            int target=frame[(y+i/width)*stride+x+i%width],weight=text[i]>>>24;
            for(int shift=0;shift<24;shift+=8) {
                int diff=((text[i]>>>shift)&255)-((target>>>shift)&255);
                total+=weight*diff*diff;
                weights+=weight;
            }
        }
        return Math.sqrt((double)total/weights);
    }

    /** 验证完全透明、尺寸错误、非法阈值、空区域和无效上限均遭拒绝。 */
    private static void validation() throws Exception {
        int[] pixels={0xff000000};
        MaskedTemplate template=MaskedTemplate.prepare(pixels,1,1);
        try { MaskedTemplate.prepare(new int[]{0x00ffffff},1,1); throw new AssertionError("empty mask"); }
        catch(IllegalArgumentException expected) {}
        try { MaskedTemplate.prepare(pixels,65537,65537); throw new AssertionError("invalid dimensions"); }
        catch(IllegalArgumentException expected) {}
        for(double e:new double[]{-1,256,Double.NaN,Double.POSITIVE_INFINITY}) {
            try { template.findAll(pixels,1,1,0,0,1,1,e,1); throw new AssertionError("invalid threshold"); }
            catch(IllegalArgumentException expected) {}
        }
        try { template.findAll(pixels,1,1,0,0,1,0,0,1); throw new AssertionError("invalid region"); }
        catch(IllegalArgumentException expected) {}
        try { template.findAll(pixels,1,1,0,0,1,1,0,0); throw new AssertionError("invalid limit"); }
        catch(IllegalArgumentException expected) {}
    }

    /** 在一次长匹配内部中断，并确保公共接口响应预先设置的中断标志。 */
    private static void cancellation() throws Exception {
        int[] pixels=new int[256*256];
        Arrays.fill(pixels,0xffffffff);
        MaskedTemplate template=MaskedTemplate.prepare(pixels,256,256);
        int[] calls={0};
        try {
            template.findAll(pixels,256,256,0,0,256,256,16,1,()->{
                if(++calls[0]==7) throw new InterruptedException();
            });
            throw new AssertionError("guard ignored");
        } catch(InterruptedException expected) {}
        Thread.currentThread().interrupt();
        try {
            template.findAll(pixels,256,256,0,0,256,256,16,1);
            throw new AssertionError("interruption ignored");
        } catch(InterruptedException expected) {
            check(Thread.interrupted(),"interrupt status was lost");
        }
    }

    /** 断言失败时打印可定位的用例信息。 */
    private static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
}
