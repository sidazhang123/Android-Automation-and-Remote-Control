package dev.lowlatency.remote;
import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;
import android.widget.*;
/** An intentionally non-private activity with no owner configuration or credentials. */
public class TestActivity extends Activity {
    /** Binary frame ID for browser-side latency measurements, bit zero at the left edge. */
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
        super.onCreate(state);setTitle("交互测试");
        LinearLayout view=new LinearLayout(this);view.setOrientation(1);setContentView(view);
        TextView counter=new TextView(this);counter.setTextSize(44);counter.setText("0");view.addView(counter);
        Button tap=new Button(this);tap.setText("点击计数");view.addView(tap);int[] n={0};
        FrameMarker marker=new FrameMarker(this);
        int markerHeight=Math.round(48*getResources().getDisplayMetrics().density);
        view.addView(marker,new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,markerHeight));
        tap.setOnClickListener(v->{
            int value=++n[0];
            counter.setText(Integer.toString(value));
            marker.setFrameId(value);
        });
        EditText input=new EditText(this);input.setHint("中文输入测试");view.addView(input);
    }
}
