package dev.lowlatency.remote.device;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;

/**
 * 本机图检。单点坐标归一化，区域为当前截图上的像素矩形，右和下边界不包含，
 * null 表示整图。外部传入的位图始终归调用方，等待过程中产生的截图由检查器回收。
 */
public final class ImageInspector {
    private final ScreenController screen;
    /** 检查与手势使用同一控制器和取消条件。 */
    ImageInspector(ScreenController screen) { this.screen=screen; }

    /** 当前截图指定点的 ARGB 色值，0 和 1 映射到首尾像素。 */
    public int color(Bitmap image,double x,double y) throws InterruptedException {
        screen.check();
        return image.getPixel((int)Math.round(ScreenController.coordinate(x)*(image.getWidth()-1)),
            (int)Math.round(ScreenController.coordinate(y)*(image.getHeight()-1)));
    }

    /** 判断 RGB 各通道差值是否均不超过 tolerance，取值 0 至 255。 */
    public boolean matchesColor(Bitmap image,double x,double y,int rgb,int tolerance) throws InterruptedException {
        return PixelPattern.near(color(image,x,y),rgb,PixelPattern.tolerance(tolerance));
    }

    /** 在相同像素尺度下寻找第一个命中的模板区域，未命中返回 null，完全透明的模板无效。 */
    public Rect findTemplate(Bitmap image,Bitmap template,Rect region,int tolerance) throws Exception {
        Deadline guard=new Deadline(Long.MAX_VALUE);
        return find(image,read(template,null),region,tolerance,guard);
    }

    /** 按原始像素准备透明模板。完全透明的模板无效，返回后调用方可回收模板位图。 */
    public MaskedTemplate prepareMaskedTemplate(Bitmap template) throws InterruptedException {
        Rect area=area(template,null);
        MaskedTemplate pattern=MaskedTemplate.prepare(pixels(template,area),area.width(),area.height());
        screen.check();
        return pattern;
    }

    /** 在指定区域查找加权 RGB 均方根误差最小的目标。误差超过 maxError 时返回 null。 */
    public MaskedTemplate.Match findMaskedTemplate(Bitmap image,MaskedTemplate pattern,Rect region,
                                                    double maxError) throws Exception {
        List<MaskedTemplate.Match> matches=findAllMaskedTemplates(image,pattern,region,maxError,1);
        return matches.isEmpty()?null:matches.get(0);
    }

    /**
     * 返回整帧像素坐标。误差上限 0 至 255，按误差升序去重后最多取 limit 项。
     * region 为 null 时搜索全图，否则只复制区域内像素。未命中时返回空列表。
     */
    public List<MaskedTemplate.Match> findAllMaskedTemplates(Bitmap image,MaskedTemplate pattern,Rect region,
                                                               double maxError,int limit) throws Exception {
        Rect area=area(image,region);
        int w=area.width(),h=area.height();
        Deadline guard=new Deadline(Long.MAX_VALUE);
        List<MaskedTemplate.Match> local=pattern.findAll(pixels(image,area),w,h,0,0,w,h,maxError,limit,guard::check);
        screen.check();
        if(area.left==0 && area.top==0) return local;
        List<MaskedTemplate.Match> result=new ArrayList<>(local.size());
        for(MaskedTemplate.Match match:local) {
            result.add(new MaskedTemplate.Match(match.x+area.left,match.y+area.top,match.width,match.height,match.error));
        }
        return result;
    }

    /**
     * 比较完整的单个文字块或平底图标，容忍小幅缩放、字号和 JPEG 差异。
     * region 是目标块的范围（允许留白），null 比较整个输入。不会在多个候选中搜索。
     * 两图均需不透明，缺少清晰笔画时返回 false。颜色和细微差异请用 findTemplate。
     */
    public boolean matchesSimilar(Bitmap image,Bitmap template,Rect region) throws Exception {
        Deadline guard=new Deadline(Long.MAX_VALUE);
        SimilarPattern pattern=new SimilarPattern(read(template,null),guard);
        return pattern.matches(read(image,region),guard);
    }

    /** 截止前等到区域内的完整文字块或图标匹配。模板仅预处理一次，超时抛 TimeoutException。 */
    public void waitForSimilar(Bitmap template,Rect region,long timeoutMs) throws Exception {
        if(timeoutMs<=0)throw new IllegalArgumentException("等待超时须大于 0 毫秒");
        Deadline prepare=new Deadline(timeoutMs);
        SimilarPattern pattern=new SimilarPattern(read(template,null),prepare);
        await(prepare.remaining(),(image,guard)->pattern.matches(read(image,region),guard)?Boolean.TRUE:null);
    }

    /** 两张截图在区域内至少 fraction 比例的像素超出 RGB 容差时返回 true。 */
    public boolean changed(Bitmap previous,Bitmap image,Rect region,int tolerance,double fraction) throws Exception {
        return read(image,region).changed(read(previous,region),tolerance,fraction,new Deadline(Long.MAX_VALUE));
    }

    /** 截止前等到指定颜色出现，超时抛出 TimeoutException。 */
    public void waitForColor(double x,double y,int rgb,int tolerance,long timeoutMs) throws Exception {
        await(timeoutMs,(image,guard)->matchesColor(image,x,y,rgb,tolerance)?Boolean.TRUE:null);
    }

    /** 等待模板出现，返回命中的像素区域。未命中时可取消，超时抛出 TimeoutException。 */
    public Rect waitForTemplate(Bitmap template,Rect region,int tolerance,long timeoutMs) throws Exception {
        PixelPattern pattern=read(template,null);
        return await(timeoutMs,(image,guard)->find(image,pattern,region,tolerance,guard));
    }

    /** 等待模板消失，包括首次取图时已不存在的情况。 */
    public void waitUntilGone(Bitmap template,Rect region,int tolerance,long timeoutMs) throws Exception {
        PixelPattern pattern=read(template,null);
        await(timeoutMs,(image,guard)->find(image,pattern,region,tolerance,guard)==null?Boolean.TRUE:null);
    }

    /** 等待区域内有指定比例的像素超出容差，取值大于 0 且不超过 1。 */
    public void waitForChange(Bitmap before,Rect region,int tolerance,double fraction,long timeoutMs) throws Exception {
        PixelPattern baseline=read(before,region);
        await(timeoutMs,(image,guard)->read(image,region).changed(baseline,tolerance,fraction,guard)?Boolean.TRUE:null);
    }

    /** 检查调用权限与区域边界。固定当前矩形，避免后续读取受外部修改影响。 */
    private Rect area(Bitmap image,Rect region) throws InterruptedException {
        screen.check();
        Rect bounds=new Rect(0,0,image.getWidth(),image.getHeight());
        if(region==null) return bounds;
        Rect area=new Rect(region);
        if (area.isEmpty() || !bounds.contains(area))
            throw new IllegalArgumentException("检查区域超出截图");
        return area;
    }

    /** 只提取已经检查过的矩形，输出行跨度为区域宽度。 */
    private static int[] pixels(Bitmap image,Rect area) {
        int w=area.width(),h=area.height();
        int[] pixels=new int[Math.multiplyExact(w,h)];
        image.getPixels(pixels,0,w,area.left,area.top,w,h);
        return pixels;
    }

    /** 只提取指定区域，两次读取间复用同一个模板或基准像素数组。 */
    private PixelPattern read(Bitmap image,Rect region) throws InterruptedException {
        Rect area=area(image,region);
        return new PixelPattern(pixels(image,area),area.width(),area.height());
    }

    /** 将匹配位置还原至整幅截图的坐标，避免裁剪后误点。 */
    private Rect find(Bitmap image,PixelPattern pattern,Rect region,int tolerance,Deadline guard) throws Exception {
        PixelPattern target=read(image,region);
        int index=target.find(pattern,tolerance,guard);
        if (index<0) return null;
        int x=index%target.width+(region==null?0:region.left);
        int y=index/target.width+(region==null?0:region.top);
        return new Rect(x,y,x+pattern.width,y+pattern.height);
    }

    /** 轮询条件只返回位置或布尔值，不保留已回收的截图。 */
    private interface Probe<T> { T inspect(Bitmap image,Deadline guard) throws Exception; }

    /** 限制取图频率，计算时间计入总时限，等待中允许随时中断。 */
    private <T> T await(long timeoutMs,Probe<T> probe) throws Exception {
        if (timeoutMs<=0) throw new IllegalArgumentException("等待超时须大于 0 毫秒");
        Deadline guard=new Deadline(timeoutMs);
        while (true) {
            Bitmap image=screen.capture(Math.min(3000,guard.remaining()));
            try {
                T result=probe.inspect(image,guard);
                guard.remaining();
                if (result!=null) return result;
            } finally { image.recycle(); }
            Thread.sleep(Math.min(150,guard.remaining()));
        }
    }

    /** 检查超时并限制跨进程授权查询频率，避免逐像素重复调用系统服务。 */
    private final class Deadline implements PixelPattern.Guard {
        private final long started=SystemClock.elapsedRealtime(), timeout;
        private long lastCheck;
        /** 单调毫秒时限，不因用户调整系统时间而改变。 */
        Deadline(long timeout) { this.timeout=timeout; }
        /** 获取剩余等待时间；取消和超时都立即终止当前检查。 */
        long remaining() throws Exception {
            screen.check();
            long left=timeout-(SystemClock.elapsedRealtime()-started);
            if (left<=0) throw new TimeoutException("图像检查超时");
            return left;
        }
        /** 在像素扫描的多个检查点之间节流授权查询。 */
        @Override public void check() throws Exception {
            long now=SystemClock.elapsedRealtime();
            if (Thread.currentThread().isInterrupted() || now-lastCheck>=40 || now-started>=timeout) {
                remaining(); lastCheck=now;
            }
        }
    }
}
