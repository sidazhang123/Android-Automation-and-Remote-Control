package dev.lowlatency.remote.device;

/** 原始 ARGB 像素上的图像检查。模板与目标使用相同像素尺度，透明模板像素是通配符。 */
public final class PixelPattern {
    /** 长循环复核取消及超时的入口，不依赖 Android。 */
    interface Guard { void check() throws Exception; }

    final int width,height;
    private final int[] pixels;

    /** 使用已有像素数组，不再复制整幅图片。 */
    PixelPattern(int[] pixels,int width,int height) {
        if (width<1 || height<1 || (long)width*height!=pixels.length) throw new IllegalArgumentException("图像尺寸错误");
        this.width=width;this.height=height;this.pixels=pixels;
    }

    /** 仅供内部构建只读的笔画特征，避免重新向 Bitmap 索取像素。 */
    int pixel(int index) { return pixels[index]; }

    /** 容差对红、绿、蓝各通道独立生效。 */
    static int tolerance(int value) {
        if (value<0 || value>255) throw new IllegalArgumentException("颜色容差必须在 0 至 255 之间");
        return value;
    }

    /** 忽略 alpha，避免位图解码时的透明度元数据影响屏幕 RGB 判断。 */
    public static boolean near(int a,int b,int tolerance) {
        return Math.abs((a&255)-(b&255))<=tolerance &&
            Math.abs(((a>>>8)&255)-((b>>>8)&255))<=tolerance &&
            Math.abs(((a>>>16)&255)-((b>>>16)&255))<=tolerance;
    }

    /** 同尺寸下至少指定比例的像素超出容差才算变化；尺寸不同直接视为变化。 */
    boolean changed(PixelPattern previous,int tolerance,double fraction,Guard guard) throws Exception {
        tolerance(tolerance);
        if (!(fraction>0 && fraction<=1)) throw new IllegalArgumentException("变化比例须大于 0 且不超过 1");
        if (width!=previous.width || height!=previous.height) return true;
        int remaining=(int)Math.ceil(fraction*pixels.length);
        for (int i=0;i<pixels.length;i++) {
            if ((i&16383)==0) guard.check();
            if (!near(pixels[i],previous.pixels[i],tolerance) && --remaining<=0) return true;
        }
        return false;
    }

    /** 按行优先查找首个匹配位置。先比较首尾与色差最大的有效像素，再逐点验证。 */
    int find(PixelPattern template,int tolerance,Guard guard) throws Exception {
        tolerance(tolerance);
        if (width<template.width || height<template.height) return -1;
        int[] pattern=template.pixels;
        int first=-1,last=-1,contrast=-1,best=-1;
        for (int i=0;i<pattern.length;i++) {
            if ((i&16383)==0) guard.check();
            int color=pattern[i];
            if ((color>>>24)==0) continue;
            if (first<0) first=i;
            last=i;
            int reference=pattern[first];
            int score=Math.abs((color&255)-(reference&255))+
                Math.abs(((color>>>8)&255)-((reference>>>8)&255))+
                Math.abs(((color>>>16)&255)-((reference>>>16)&255));
            if (score>best) { best=score;contrast=i; }
        }
        if (first<0) throw new IllegalArgumentException("模板不能完全透明");
        int tw=template.width;
        int a=first/tw*width+first%tw,b=contrast/tw*width+contrast%tw,c=last/tw*width+last%tw;
        int budget=0;
        for (int y=0;y<=height-template.height;y++) {
            guard.check();
            candidate: for (int x=0;x<=width-tw;x++) {
                int base=y*width+x;
                if (!near(pixels[base+a],pattern[first],tolerance) ||
                    !near(pixels[base+b],pattern[contrast],tolerance) ||
                    !near(pixels[base+c],pattern[last],tolerance)) continue;
                for (int row=0;row<template.height;row++) {
                    int image=base+row*width;
                    for (int col=0;col<tw;col++) {
                        if ((++budget&16383)==0) guard.check();
                        int target=pattern[row*tw+col];
                        if ((target>>>24)!=0 && !near(pixels[image+col],target,tolerance)) continue candidate;
                    }
                }
                return base;
            }
        }
        return -1;
    }
}
