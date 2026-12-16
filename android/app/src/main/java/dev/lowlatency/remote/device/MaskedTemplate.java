package dev.lowlatency.remote.device;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 按模板透明度计算 RGB 均方根误差。在原始像素坐标中定位同尺度目标。
 * 模板只保存有效像素，可以跨帧、跨线程复用。搜索期间调用方不得修改截图数组。
 */
public final class MaskedTemplate {
    public final int width,height;
    private final int[] positions,colors;
    private final long totalWeight;

    /** 命中区域含模板的透明边距，左上角为整幅截图的像素坐标，误差越小越好。 */
    public static final class Match {
        public final int x,y,width,height;
        public final double error;

        /** 记录已经过阈值检查的结果，不保留对截图或模板的引用。 */
        Match(int x,int y,int width,int height,double error) {
            this.x=x;
            this.y=y;
            this.width=width;
            this.height=height;
            this.error=error;
        }
    }

    /** 纯数组入口检查线程中断，屏幕入口另行检查运行权限。 */
    interface Guard<E extends Exception> { void check() throws E; }

    /** 从未预乘的 ARGB 像素准备模板。尺寸须与数组一致，至少一个像素不能完全透明。 */
    public static MaskedTemplate prepare(int[] argb,int width,int height) {
        validate(argb,width,height);
        return new MaskedTemplate(argb,width,height);
    }

    /** 保存非透明点，先分散抽取最多 64 个点。所有点只计算一次，采样不改变误差。 */
    private MaskedTemplate(int[] argb,int width,int height) {
        this.width=width;
        this.height=height;
        int count=0;
        long sum=0;
        for(int pixel:argb) {
            int alpha=pixel>>>24;
            if(alpha!=0) { count++; sum+=alpha; }
        }
        if(count==0) throw new IllegalArgumentException("模板不能完全透明");
        totalWeight=3L*sum;
        positions=new int[count];
        colors=new int[count];
        for(int i=0,n=0;i<argb.length;i++) if((argb[i]>>>24)!=0) positions[n++]=i;
        int samples=Math.min(count,64);
        for(int i=0;i<samples;i++) {
            int j=(int)((long)i*count/samples);
            int swap=positions[j];
            positions[j]=positions[i];
            positions[i]=swap;
        }
        for(int i=0;i<count;i++) colors[i]=argb[positions[i]];
    }

    /** 先用长整数验证乘积，拒绝空数组、尺寸溢出和多余尾部像素。 */
    private static void validate(int[] pixels,int width,int height) {
        if(pixels==null || width<1 || height<1 || (long)width*height!=pixels.length)
            throw new IllegalArgumentException("图像尺寸错误");
    }

    /**
     * 查找完全落入 [left,right) × [top,bottom) 的模板，返回误差不超过 maxError 的前 limit 项。
     * 阈值范围 0 至 255，limit 为正整数。按误差、纵坐标、横坐标升序去重，未命中返回空列表。
     */
    public List<Match> findAll(int[] image,int width,int height,int left,int top,int right,int bottom,
                               double maxError,int limit) throws InterruptedException {
        return findAll(image,width,height,left,top,right,bottom,maxError,limit,MaskedTemplate::checkInterrupted);
    }

    /** 保留线程中断状态，避免调用方继续执行已取消的流程。 */
    private static void checkInterrupted() throws InterruptedException {
        if(Thread.currentThread().isInterrupted()) throw new InterruptedException("模板搜索已取消");
    }

    /** 将模板下标换算为本帧行跨度，搜索和去重均服从调用方的取消条件。 */
    <E extends Exception> List<Match> findAll(int[] image,int stride,int rows,int left,int top,
                                             int right,int bottom,double maxError,int limit,Guard<E> guard) throws E {
        guard.check();
        validate(image,stride,rows);
        if(left<0 || top<0 || right>stride || bottom>rows || left>=right || top>=bottom)
            throw new IllegalArgumentException("检查区域超出截图");
        if(!(maxError>=0 && maxError<=255) || limit<1)
            throw new IllegalArgumentException("模板误差应在 0 到 255 之间，结果数量上限须为正数");
        int columns=right-left-width+1,lines=bottom-top-height+1;
        if(columns<=0 || lines<=0) return Collections.emptyList();
        int[] offsets=new int[positions.length];
        for(int i=0;i<positions.length;i++) {
            if((i&16383)==0) guard.check();
            offsets[i]=(positions[i]/width)*stride+positions[i]%width;
        }
        // 每项非负。累计平方差一旦超过总预算，后续像素再相似也无法达标。
        long ceiling=(long)Math.ceil(maxError*maxError*totalWeight);
        Candidates found=new Candidates(columns,lines,limit);
        int budget=0;
        for(int y=0;y<lines;y++) {
            guard.check();
            int start=(y+top)*stride+left;
            candidate: for(int x=0;x<columns;x++) {
                long cost=0;
                for(int i=0;i<colors.length;i++) {
                    if((++budget&16383)==0) guard.check();
                    int a=colors[i],b=image[start+x+offsets[i]];
                    int dr=((a>>>16)&255)-((b>>>16)&255);
                    int dg=((a>>>8)&255)-((b>>>8)&255);
                    int db=(a&255)-(b&255);
                    cost+=(dr*dr+dg*dg+db*db)*(a>>>24);
                    if(cost>ceiling) continue candidate;
                }
                if(error(cost)>maxError) continue;
                found.add(x,y,cost);
                // 单目标同分保留最先遇到的位置。零误差没有更优解。
                if(limit==1) {
                    if(cost==0) return Collections.singletonList(new Match(left+x,top+y,width,height,0));
                    ceiling=cost-1;
                }
            }
        }
        return found.select(left,top,limit,guard);
    }

    /** 把加权平方差换回单个颜色通道的像素误差，分母始终为正。 */
    private double error(long cost) { return Math.sqrt((double)cost/totalWeight); }

    /** 每行缓存最小误差。多目标仅给有命中的行分配分数数组，密集候选也不逐点构造对象。 */
    private final class Candidates {
        final int columns;
        final long[][] costs;
        final long[] minima;
        final int[] indices;

        /** 单目标无须保留行内的其他候选。 */
        Candidates(int columns,int lines,int limit) {
            this.columns=columns;
            costs=limit==1?null:new long[lines][];
            minima=new long[lines];
            Arrays.fill(minima,Long.MAX_VALUE);
            indices=new int[lines];
        }

        /** 仅记录阈值内候选，误差相同时保持从左到右的顺序。 */
        void add(int x,int y,long cost) {
            if(cost<minima[y]) { minima[y]=cost; indices[y]=x; }
            if(costs!=null) {
                if(costs[y]==null) {
                    costs[y]=new long[columns];
                    Arrays.fill(costs[y],Long.MAX_VALUE);
                }
                costs[y][x]=cost;
            }
        }

        /** 依次取全局最优位置。横纵距离均不超过模板半宽、半高的候选视为同一目标。 */
        <E extends Exception> List<Match> select(int left,int top,int limit,Guard<E> guard) throws E {
            List<Match> result=new ArrayList<>();
            while(result.size()<limit) {
                guard.check();
                int y=0;
                for(int row=1;row<minima.length;row++) if(minima[row]<minima[y]) y=row;
                if(minima[y]==Long.MAX_VALUE) break;
                int x=indices[y];
                result.add(new Match(left+x,top+y,width,height,error(minima[y])));
                if(result.size()==limit) break;
                int first=Math.max(0,x-width/2),end=Math.min(columns,x+width/2+1);
                for(int row=Math.max(0,y-height/2);row<=Math.min(minima.length-1,y+height/2);row++) {
                    if(minima[row]==Long.MAX_VALUE) continue;
                    guard.check();
                    suppress(row,first,end);
                }
            }
            return result;
        }

        /** 删除行内指定区间的重复位置。只有原最优点被删时才重新查找行最小值。 */
        private void suppress(int row,int first,int end) {
            long[] line=costs[row];
            Arrays.fill(line,first,end,Long.MAX_VALUE);
            if(indices[row]<first || indices[row]>=end) return;
            minima[row]=Long.MAX_VALUE;
            for(int x=0;x<columns;x++) if(line[x]<minima[row]) {
                minima[row]=line[x];
                indices[row]=x;
            }
        }
    }
}
