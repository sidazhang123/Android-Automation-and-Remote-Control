package dev.lowlatency.remote.device;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.view.Display;

/** 同一时刻的默认显示几何。触点和截图都按此方向解释，画质调整只改变输出尺寸。 */
public final class RootDisplay {
    public final int width,height,rotation;

    /** 保留物理尺寸和旋转，拒绝不可用显示。 */
    RootDisplay(int width,int height,int rotation) {
        if (width<2 || height<2) throw new IllegalStateException("屏幕尺寸不可用");
        this.width=width;
        this.height=height;
        this.rotation=rotation;
    }

    /** 读取包含系统栏的完整屏幕，不使用应用窗口大小。 */
    @SuppressWarnings("deprecation")
    public static RootDisplay read(Context context) {
        Display display=context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (display==null) throw new IllegalStateException("主屏幕不可用");
        Point size=new Point();
        display.getRealSize(size);
        return new RootDisplay(size.x,size.y,display.getRotation());
    }

    /** 180 度旋转也使旧画面上的坐标失效。 */
    public boolean same(RootDisplay other) {
        return other!=null && width==other.width && height==other.height && rotation==other.rotation;
    }

    /** 镜像以 4096 为长边上限，编码端额外要求偶数宽高；原生取色不裁去奇数边缘。 */
    public int[] bounds(int edge, boolean encoding) {
        double factor=Math.min(1.0,(double)Math.min(4096,edge)/Math.max(width,height));
        int step=encoding?2:1;
        return new int[]{Math.max(2,(int)(width*factor)/step*step),Math.max(2,(int)(height*factor)/step*step)};
    }

    /** 无 RTC 对象的异常退出也要尊重其他使用者，镜像由最后一个订阅者回收。 */
    public static void stop(boolean keepBinding) {
        if (!keepBinding) RootBridge.close();
    }
}
