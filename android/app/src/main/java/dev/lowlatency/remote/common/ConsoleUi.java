package dev.lowlatency.remote.common;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Presentation shared by the native control console and its test editor. */
public final class ConsoleUi {
    public static final int INK=0xff182f2d, MUTED=0xff52675f, TEAL=0xff155c52, DARK_TEAL=0xff104b49,
        PAPER=0xfff4f7f5, SURFACE=0xffffffff, OUTLINE=0xff899f96, EDGE=0xffd0dbd6,
        TINT=0xffe3f0e9, ON_DARK=0xffd4e9e1, RED=0xff913a2f, RED_EDGE=0xffb47569;
    public enum Action { NORMAL, PRIMARY, DANGER, ON_DARK }

    private final Context context;
    public ConsoleUi(Context context) { this.context=context; }
    public int dp(int value) { return Math.round(value*context.getResources().getDisplayMetrics().density); }
    public void pad(android.view.View view,int x,int y) { view.setPadding(dp(x),dp(y),dp(x),dp(y)); }
    public LinearLayout.LayoutParams row(int top) {
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);
        p.topMargin=dp(top); return p;
    }
    public GradientDrawable surface(int fill,int stroke,int radius) {
        GradientDrawable shape=new GradientDrawable();shape.setColor(fill);shape.setCornerRadius(dp(radius));
        if(stroke!=0)shape.setStroke(dp(1),stroke);
        return shape;
    }
    public LinearLayout column() {
        LinearLayout box=new LinearLayout(context);box.setOrientation(LinearLayout.VERTICAL);return box;
    }
    public TextView text(LinearLayout parent,String text,int sp,int color,boolean bold,int top) {
        TextView v=new TextView(context);v.setText(text);v.setTextSize(sp);v.setTextColor(color);
        v.setLineSpacing(dp(2),1);if(bold)v.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        parent.addView(v,row(top));return v;
    }
    public TextView heading(LinearLayout parent,String text,int top) {
        TextView t=text(parent,text,19,TEAL,true,top);t.setAccessibilityHeading(true);return t;
    }
    public void button(Button b,Action action) {
        int fill=SURFACE,stroke=OUTLINE,ink=TEAL;
        switch(action) {
            case PRIMARY: fill=TEAL;stroke=TEAL;ink=SURFACE;break;
            case DANGER: stroke=RED_EDGE;ink=RED;break;
            case ON_DARK: fill=DARK_TEAL;stroke=0xff9bbfb3;ink=SURFACE;break;
            default: break;
        }
        StateListDrawable states=new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled},surface(0xffe9eeeb,EDGE,8));
        states.addState(new int[]{android.R.attr.state_focused},surface(fill,action==Action.ON_DARK?SURFACE:TEAL,8));
        states.addState(new int[0],surface(fill,stroke,8));
        b.setBackgroundTintList(null);b.setStateListAnimator(null);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(action==Action.PRIMARY||action==Action.ON_DARK?0x38ffffff:0x2b176357),states,null));
        b.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled},{}},new int[]{MUTED,ink}));
        b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));b.setAllCaps(false);b.setTextSize(15);
        b.setGravity(Gravity.CENTER);b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);pad(b,14,7);
    }
    public void editor(EditText e) {
        e.setTextColor(INK);e.setHintTextColor(MUTED);e.setTextSize(16);e.setMinHeight(dp(48));
        StateListDrawable field=new StateListDrawable();
        field.addState(new int[]{android.R.attr.state_focused},surface(SURFACE,TEAL,6));
        field.addState(new int[0],surface(SURFACE,OUTLINE,6));
        e.setBackgroundTintList(null);e.setBackground(field);pad(e,12,9);
    }
}
