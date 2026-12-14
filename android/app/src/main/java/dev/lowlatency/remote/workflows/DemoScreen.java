package dev.lowlatency.remote.workflows;

import dev.lowlatency.remote.R;
import dev.lowlatency.remote.common.ConsoleUi;
import dev.lowlatency.remote.engine.AutomationContext;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import android.widget.*;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** 交互测试专用的非敏感画面，提供可核对的真实输入回显和图像标志。 */
public class DemoScreen extends Activity {
    static final int OK_COLOR=0xff078360;
    static final String COMPLETE="三项交互测试通过";
    static final int WAIT_COLOR=0xff425568;
    static final int TAP=0,SLIDER=1,EDITOR=2,RESULT=3;
    static final String SAMPLE="自动化测试";
    private static DemoScreen current;
    private final View[] targets=new View[4];
    private boolean success;
    private int taps;
    private final Object identity=new Object();
    private FrameMarker marker;
    private TextView counter;

    /** 缓存测试控件的可见区域，坐标相对整块屏幕。 */
    static final class Target {
        final double x,y,left,right,top,bottom;
        final Object pageId;
        final android.graphics.Rect bounds;
        final Paint label;
        final boolean ready,complete;
        /** 只拷贝展示参数，不把活动或 View 交给后台。坐标矩形供原尺寸截图裁剪。 */
        Target(android.graphics.Rect r,android.graphics.Point p,DemoScreen page,View view) {
            bounds=new android.graphics.Rect(r);
            pageId=page.identity;
            complete=page.success;
            label=view==page.targets[RESULT]?new Paint(((TextView)view).getPaint()):null;
            if(view==page.targets[TAP])ready=page.taps>0;
            else if(view==page.targets[SLIDER])ready=((SeekBar)view).getProgress()>=75;
            else if(view==page.targets[EDITOR])ready=view.hasFocus();
            else ready=page.success;
            x=(double)r.centerX()/p.x;y=(double)r.centerY()/p.y;
            left=(r.left+r.width()*0.08)/p.x;right=(r.right-r.width()*0.08)/p.x;
            top=(double)r.top/p.y;bottom=(double)r.bottom/p.y;
        }
    }
    /** 仅允许在测试画面有焦点时读取目标几何位置，源码不保存其他应用的信息。 */
    @SuppressWarnings("deprecation")
    static Target target(int index)throws Exception {
        FutureTask<Target> query=new FutureTask<>(()->{
            DemoScreen page=current;
            if(page==null||!page.hasWindowFocus()||index==4&&!page.success)return null;
            View view=page.targets[index==4?3:index];
            android.graphics.Rect r=new android.graphics.Rect();
            if(!view.getGlobalVisibleRect(r)||r.isEmpty())return null;
            int[] position=new int[2];
            view.getLocationOnScreen(position);
            r.offsetTo(position[0],position[1]);
            android.graphics.Point p=new android.graphics.Point();
            page.getWindowManager().getDefaultDisplay().getRealSize(p);
            return new Target(r,p,page,view);
        });
        new Handler(Looper.getMainLooper()).post(query);
        return query.get(2,TimeUnit.SECONDS);
    }
    /** 查询三项操作是否都已在有焦点的测试页得到回显。 */
    static boolean passed()throws Exception {return target(4)!=null;}
    /** 示例重复启动时复位测试页自己的控件，丢弃已离开页面或已取消的请求。 */
    static void resetDemo(AutomationContext ctx,Object pageId)throws Exception{
        FutureTask<Boolean> reset=new FutureTask<>(()->{
            DemoScreen page=current;
            if(page==null||page.identity!=pageId||!page.hasWindowFocus())return false;
            ctx.check();
            page.taps=0;
            page.counter.setText("0");
            page.marker.setFrameId(0);
            ((SeekBar)page.targets[SLIDER]).setProgress(0);
            ((EditText)page.targets[EDITOR]).setText("");
            page.targets[EDITOR].clearFocus();
            return true;
        });
        new Handler(Looper.getMainLooper()).post(reset);
        try{
            if(!reset.get(2,TimeUnit.SECONDS))throw new InterruptedException("测试页面已切换");
        }finally{reset.cancel(false);}
    }

    /** 只隐藏本测试实例的软键盘，防止异步回调落在后来的测试页中。 */
    static void hideKeyboard(Object pageId) {
        new Handler(Looper.getMainLooper()).post(()->{
            if(current!=null&&current.identity==pageId&&current.hasWindowFocus())
                current.getSystemService(android.view.inputmethod.InputMethodManager.class)
                    .hideSoftInputFromWindow(current.targets[EDITOR].getWindowToken(),0);
        });
    }
    /** 记录当前可见的测试实例。 */
    @Override protected void onResume(){super.onResume();current=this;}
    /** 退到后台后立即禁止继续使用旧目标。 */
    @Override protected void onPause(){if(current==this)current=null;super.onPause();}

    /** 浏览器延迟测试用的二进制帧号，最低位在左侧。 */
    private static final class FrameMarker extends View {
        private static final int BITS=12;
        private final Paint black=new Paint();
        private int frameId;

        FrameMarker(Context context){
            super(context);
            setContentDescription("rc-test-marker");
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            setBackgroundColor(Color.WHITE);
            black.setColor(Color.BLACK);
            black.setAntiAlias(false);
        }
        void setFrameId(int id){frameId=id;invalidate();}
        @Override protected void onDraw(Canvas canvas){
            super.onDraw(canvas);
            int width=getWidth();
            for(int bit=0;bit<BITS;bit++){
                if((frameId&(1<<bit))!=0)
                    canvas.drawRect(bit*width/BITS,0,(bit+1)*width/BITS,getHeight(),black);
            }
        }
    }
    @Override protected void onCreate(Bundle state){
        setTheme(R.style.RemoteConsole);super.onCreate(state);setTitle("交互测试");
        ConsoleUi ui=new ConsoleUi(this);
        LinearLayout view=ui.column();ui.pad(view,16,16);setContentView(view);
        ui.heading(view,"本机测试画面",0);
        counter=ui.text(view,"0",44,ConsoleUi.TEAL,true,2);
        Button tap=new Button(this);tap.setText("点击计数");ui.button(tap,ConsoleUi.Action.PRIMARY);
        view.addView(tap,ui.row(7));
        marker=new FrameMarker(this);
        int markerHeight=Math.round(48*getResources().getDisplayMetrics().density);
        view.addView(marker,new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,markerHeight));
        SeekBar drag=new SeekBar(this);
        drag.setContentDescription("测试拖动至右端");
        view.addView(drag,ui.row(12));
        EditText input=new EditText(this);input.setHint("中文输入测试");ui.editor(input);view.addView(input,ui.row(14));
        TextView result=ui.text(view,"等待点击、拖动和中文输入",15,Color.WHITE,true,10);
        result.setGravity(android.view.Gravity.CENTER);ui.pad(result,10,14);
        targets[0]=tap;targets[1]=drag;targets[2]=input;targets[3]=result;
        Runnable update=()->{
            success=taps>0&&drag.getProgress()>=75&&input.getText().toString().equals(SAMPLE);
            result.setBackgroundColor(success?OK_COLOR:WAIT_COLOR);
            result.setText(success?COMPLETE:"等待点击、拖动和中文输入");
        };
        drag.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar bar){}
            public void onStopTrackingTouch(SeekBar bar){update.run();}
            public void onProgressChanged(SeekBar bar,int value,boolean user){update.run();}
        });
        input.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable s){update.run();}
        });
        update.run();
        tap.setOnClickListener(v->{
            int value=++taps;
            counter.setText(Integer.toString(value));
            marker.setFrameId(value);
            update.run();
        });
    }
}
