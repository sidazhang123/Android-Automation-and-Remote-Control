package dev.lowlatency.remote.device;

import java.util.ArrayList;
import java.util.List;

/**
 * 轮廓匹配，适合纯色底上的深色或浅色文字、小图标。先按投影对齐行和局部字块，
 * 再双向检查归一化笔画覆盖。原则参考 Leptonica 的窗口 Hausdorff 检验，见 docs/IMAGE-MATCHING.md。
 * 不识别文字语义，也不在背景中搜寻多个候选。
 */
final class SimilarPattern {
    // 色差的三个门限分别用于定位、判定可靠笔画、接纳邻域中的抗锯齿边缘。
    private static final int INK=96, CORE=144, EDGE=56;
    // 小字由近邻覆盖产生的歧义，用校准样本中笔画投影的相关性再筛一次。
    private static final double MIN_CORRELATION=.915;
    private final int stride,background;
    private final byte[] contrast;
    private final List<Line> lines=new ArrayList<>();

    /** 用像素主色估计底色，提取各行及笔画强度，不持有 Bitmap 或输入数组。 */
    SimilarPattern(PixelPattern image,PixelPattern.Guard guard) throws Exception {
        stride=image.width;
        background=dominant(image,guard);
        contrast=new byte[image.width*image.height];
        int start=-1,last=-1,cores=0;
        for(int y=0,i=0;y<image.height;y++) {
            boolean ink=false;
            for(int x=0;x<stride;x++,i++){
                if((i&16383)==0)guard.check();
                int rgb=image.pixel(i);
                if((rgb>>>24)!=255)throw new IllegalArgumentException("轮廓匹配需要不透明的图片");
                int d=(Math.abs((rgb&255)-(background&255))+
                    2*Math.abs(((rgb>>>8)&255)-((background>>>8)&255))+
                    Math.abs(((rgb>>>16)&255)-((background>>>16)&255)))>>2;
                contrast[i]=(byte)d;
                if(d>=INK)ink=true;
                if(d>=CORE)cores++;
            }
            if(ink){
                if(start<0)start=y;
                last=y;
            }else if(start>=0 && y-last>=4){
                lines.add(new Line(start,last+1,guard));
                start=-1;
            }
        }
        if(start>=0)lines.add(new Line(start,last+1,guard));
        if(cores<4)lines.clear();
    }

    /** 在加权亮度空间内等距抽样，取最高频的颜色，忽略 JPEG 引起的小幅色漂。 */
    private static int dominant(PixelPattern image,PixelPattern.Guard guard) throws Exception {
        int[] counts=new int[256];
        int best=0,bg=0;
        for(int i=0;i<image.width*image.height;i+=7){
            if((i&4095)==0)guard.check();
            int c=image.pixel(i);
            int key=(((c>>>16)&255)+2*((c>>>8)&255)+(c&255))>>2;
            if(++counts[key]>best){best=counts[key];bg=c;}
        }
        return bg;
    }

    /** 行数、色调和相对位置须相容，任何一行笔画不相符即拒绝。 */
    boolean matches(PixelPattern image,PixelPattern.Guard guard) throws Exception {
        SimilarPattern other=new SimilarPattern(image,guard);
        if(lines.isEmpty()||lines.size()!=other.lines.size()||!PixelPattern.near(background,other.background,48))return false;
        for(int i=0;i<lines.size();i++){
            guard.check();
            Line a=lines.get(i),b=other.lines.get(i);
            if(!compatible(a.start-lines.get(0).start,b.start-other.lines.get(0).start)||
               !compatible(a.left-lines.get(0).left,b.left-other.lines.get(0).left)||
               !compatible(a.right-a.left,b.right-b.left)||!compatible(a.end-a.start,b.end-b.start))return false;
            if(!align(a,a.left,a.right,b,b.left,b.right,0,guard))return false;
        }
        return true;
    }

    /** 约两成以内的尺度偏差和最多两个像素的取整误差。 */
    private static boolean compatible(int a,int b){
        return Math.abs(a-b)<=2+Math.min(Math.abs(a),Math.abs(b))/5;
    }

    /** 一行的水平投影，记录每个有笔画的列的首末位置。区间左闭右开。 */
    private final class Line {
        final int start,end;
        final int[] top=new int[stride],bottom=new int[stride];
        int left=stride,right;
        /** 逐列建立索引供两图配对，空列的 bottom 为零。 */
        Line(int start,int end,PixelPattern.Guard guard) throws Exception {
            this.start=start;this.end=end;
            for(int y=start;y<end;y++){
                guard.check();
                for(int x=0;x<stride;x++){
                    if((x&16383)==16383)guard.check();
                    if((contrast[y*stride+x]&255)<INK)continue;
                    if(bottom[x]==0)top[x]=y;
                    bottom[x]=y+1;
                    if(x<left)left=x;
                    right=Math.max(right,x+1);
                }
            }
        }
        /** 取得局部字块，收紧纵向留白，以适应基线和字号的改变。 */
        Block block(int lo,int hi){return new Block(this,lo,hi);}
    }

    /** 在归一化位置附近配对空隙。只在两图都有空隙时分割，避免字体微调导致切错字。 */
    private static boolean align(Line a,int al,int ar,Line b,int bl,int br,int depth,PixelPattern.Guard guard) throws Exception {
        int aw=ar-al,bw=br-bl;
        if(!compatible(aw,bw))return false;
        if(depth<16 && aw>8 && bw>8){
            int cutA=0,endA=0,cutB=0,endB=0,best=0;
            for(int x=al+1;x<ar-1;x++){
                if((x&1023)==0)guard.check();
                if(a.bottom[x]!=0)continue;
                int first=x;
                while(a.bottom[x]==0)x++;
                int expected=bl+Math.round(((first-al)+(x-al))*.5f*bw/aw);
                int range=Math.min(16,2+aw/24);
                for(int j=Math.max(bl+1,expected-range);j<=Math.min(br-2,expected+range);j++){
                    if(b.bottom[j]!=0)continue;
                    int lo=j;
                    // 已超过可能配对的空隙长度时停下，避免在宽留白中反复向两侧扫描。
                    int maxGap=2*(x-first)+4;
                    while(b.bottom[lo-1]==0 && j-lo<=maxGap)lo--;
                    while(b.bottom[j]==0 && j-lo<=maxGap)j++;
                    if(j-lo>maxGap)continue;
                    int drift=Math.abs((lo+j)/2-expected);
                    if(drift>range || Math.abs(x-first-(j-lo))>3+Math.min(x-first,j-lo)/2)continue;
                    int gap=Math.min(x-first,j-lo);
                    int balance=Math.min(first-al,ar-x);
                    int score=4*gap+Math.min(12,balance/6)-drift;
                    if(score>best){
                        best=score;cutA=first;endA=x;cutB=lo;endB=j;
                    }
                }
            }
            if(best>0)return align(a,al,cutA,b,bl,cutB,depth+1,guard)&&
                align(a,endA,ar,b,endB,br,depth+1,guard);
        }
        Block p=a.block(al,ar),q=b.block(bl,br);
        // 独立拉伸会把窄字和宽字强行对齐。结合行宽和字高，检查横向笔画分布是否异常。
        double scale=(double)(b.right-b.left)/(a.right-a.left);
        double relativeHeight=(double)(b.end-b.start)/(a.end-a.start);
        if(Math.abs(p.height*scale-q.height)>2 && Math.abs(p.height*relativeHeight-q.height)>2)return false;
        if(aw==a.right-a.left)scale=(double)q.height/p.height;
        if(Math.min(aw,bw)>=14 && Math.min(p.height,q.height)>=16 &&
            Math.abs(aw*scale-bw)>1.35 && Math.abs((double)aw*q.height/p.height-bw)>1.1){
            double ratio=p.spreadX(guard)/q.spreadX(guard)*scale;
            if(ratio<.935 || ratio>1/.935)return false;
        }
        if(!compatible(p.height,q.height) || !compatible(p.top-a.start,q.top-b.start) ||
            !p.coveredBy(q,guard) || !q.coveredBy(p,guard))return false;
        // 更小的标点缺乏稳定的灰度分布，较大的字块已用双向覆盖和笔画宽度判别。
        int h=Math.min(p.height,q.height);
        boolean tiny=h>=9 && h<=15 && Math.min(aw,bw)>=5 && Math.max(aw,bw)<=24;
        if(!tiny)return true;
        // 等尺寸的小字保留原始分辨率，防止平滑把窄间隙中的两条横线合成一条。
        if(aw==bw && p.height==q.height && a.right-a.left==b.right-b.left && a.end-a.start==b.end-b.start)
            return p.directCorrelation(q);
        return p.correlates(q);
    }

    /** 仅保存边界，强度数据仍引用所在图像。 */
    private final class Block {
        final int left,top,width,height;
        /** 收紧左右边界已确定的字块。 */
        Block(Line line,int lo,int hi){
            int t=line.end,b=0;
            for(int x=lo;x<hi;x++)if(line.bottom[x]!=0){
                t=Math.min(t,line.top[x]);b=Math.max(b,line.bottom[x]);
            }
            left=lo;top=t;width=hi-lo;height=b-t;
        }

        /** 用笔画相对中心的横向二阶矩估计实际宽度，避免独立拉伸后把 0 和 O 视作相同。 */
        double spreadX(PixelPattern.Guard guard) throws Exception {
            double mass=0,sx=0,sxx=0;
            for(int y=0;y<height;y++){
                int base=(top+y)*stride+left;
                if((y&31)==0)guard.check();
                for(int x=0;x<width;x++){
                    if((x&16383)==16383)guard.check();
                    double m=Math.max(0,(contrast[base+x]&255)-32);
                    mass+=m;sx+=x*m;sxx+=m*x*x;
                }
            }
            return Math.sqrt(mass*sxx-sx*sx)/mass;
        }

        /** 已对齐的同尺寸小字逐像素检查灰度相关性，允许 JPEG 色差和轻微笔画粗细变化。 */
        boolean directCorrelation(Block other){
            double aa=0,bb=0,ab=0;
            for(int y=0;y<height;y++)for(int x=0;x<width;x++){
                int a=weight(x,y),b=other.weight(x,y);
                aa+=a*a;bb+=b*b;ab+=a*b;
            }
            return aa>0 && bb>0 && ab>=MIN_CORRELATION*Math.sqrt(aa*bb);
        }

        /** 量化误差较小的背景不参与小字的灰度权重。 */
        int weight(int x,int y){return Math.max(0,(contrast[(top+y)*stride+left+x]&255)-32);}

        /** 小字的笔画间隔可能只有一像素。按相同的字块坐标将灰度投影至网格，求归一化互相关。 */
        boolean correlates(Block other){
            int w=Math.max(width,other.width),h=Math.max(height,other.height);
            float[] a=grid(w,h),b=other.grid(w,h);
            double aa=0,bb=0,ab=0;
            for(int i=0;i<a.length;i++){
                aa+=a[i]*a[i];bb+=b[i]*b[i];ab+=a[i]*b[i];
            }
            return aa>0 && bb>0 && ab>=MIN_CORRELATION*Math.sqrt(aa*bb);
        }

        /** 以墨量重心对齐，将笔画权重分摊给相邻网格，减轻边缘落在不同像素中心时的量化误差。 */
        float[] grid(int w,int h){
            float mx=0,my=0,total=0;
            for(int y=0;y<height;y++)for(int x=0;x<width;x++){
                int m=weight(x,y);
                mx+=m*x;my+=m*y;total+=m;
            }
            float[] bins=new float[8*8];
            mx/=total;my/=total;
            for(int y=0;y<height;y++){
                float v=Math.max(0,Math.min(6.999f,3.5f+6*(y-my)/h));
                int row=(int)v*8,base=(top+y)*stride+left;
                v-=(int)v;
                for(int x=0;x<width;x++){
                    int mass=(contrast[base+x]&255)-32;
                    if(mass<=0)continue;
                    float u=Math.max(0,Math.min(6.999f,3.5f+6*(x-mx)/w));
                    int bin=row+(int)u;
                    u-=(int)u;
                    bins[bin]+=mass*(1-u)*(1-v);
                    bins[bin+1]+=mass*u*(1-v);
                    bins[bin+8]+=mass*(1-u)*v;
                    bins[bin+9]+=mass*u*v;
                }
            }
            return bins;
        }

        /** 检查归一化后目标位置的 3 × 3 邻域，不跨越本字块以免借用相邻字符的笔画。 */
        boolean supports(int x,int y){
            if((contrast[(top+y)*stride+left+x]&255)>=EDGE)return true;
            for(int v=Math.max(0,y-1);v<=Math.min(height-1,y+1);v++){
                for(int u=Math.max(0,x-1);u<=Math.min(width-1,x+1);u++)
                    if((contrast[(top+v)*stride+left+u]&255)>=EDGE)return true;
            }
            return false;
        }

        /** 窗口 Hausdorff 的单方向检查，将源像素中心投影至目标字块，边缘抖动由邻域吸收。 */
        boolean coveredBy(Block other,PixelPattern.Guard guard) throws Exception {
            for(int y=0;y<height;y++){
                int v=(int)((2L*y+1)*other.height/(2L*height));
                int base=(top+y)*stride+left;
                if((y&31)==0)guard.check();
                for(int x=0;x<width;x++){
                    if((x&16383)==16383)guard.check();
                    if((contrast[base+x]&255)<CORE)continue;
                    int u=(int)((2L*x+1)*other.width/(2L*width));
                    if(!other.supports(u,v))return false;
                }
            }
            return true;
        }
    }
}
