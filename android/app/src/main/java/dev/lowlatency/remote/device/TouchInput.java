package dev.lowlatency.remote.device;

import android.graphics.Point;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import org.json.JSONObject;
import java.lang.reflect.Method;
import java.util.List;

/** 把本机多会话的触点映射为一条 Android 输入流，在物理旋转前后拒绝过期坐标。 */
final class TouchInput {
    private Object input;
    private Method inject;
    private long downTime;
    private final ContactSet contacts = new ContactSet(this::motion);
    private int width, height, rotation;

    /** 有任一来源按下时不进行无关的镜像重建。 */
    boolean hasActiveContacts() { return contacts.active(); }

    /** 缓存系统输入接口，系统拒绝时向调用者报告。 */
    private synchronized void send(InputEvent event) throws Exception {
        if (inject == null) {
            Class<?> api;
            try { api = Class.forName("android.hardware.input.InputManagerGlobal"); }
            catch (ClassNotFoundException ex) { api = Class.forName("android.hardware.input.InputManager"); }
            input = api.getMethod("getInstance").invoke(null);
            inject = api.getMethod("injectInputEvent",InputEvent.class,int.class);
        }
        if (!(boolean)inject.invoke(input,event,0)) throw new IllegalStateException("Input was declined by Android");
    }
    /** 仅接受已声明的按键，成对发送按下和释放。 */
    synchronized void key(String key) throws Exception {
        int code;
        switch (key) {
            case "BACK": code=KeyEvent.KEYCODE_BACK; break;
            case "HOME": code=KeyEvent.KEYCODE_HOME; break;
            case "RECENTS": code=KeyEvent.KEYCODE_APP_SWITCH; break;
            case "ENTER": code=KeyEvent.KEYCODE_ENTER; break;
            case "BACKSPACE": code=KeyEvent.KEYCODE_DEL; break;
            default: throw new IllegalArgumentException("Unsupported system key");
        }
        long now = SystemClock.uptimeMillis();
        send(new KeyEvent(now,now,KeyEvent.ACTION_DOWN,code,0,0,KeyCharacterMap.VIRTUAL_KEYBOARD,0,0,InputDevice.SOURCE_KEYBOARD));
        send(new KeyEvent(now,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,code,0,0,KeyCharacterMap.VIRTUAL_KEYBOARD,0,0,InputDevice.SOURCE_KEYBOARD));
    }
    /** 对键盘无法表示的字符返回 false，由上层提示配置文字输入。 */
    synchronized boolean text(String value) throws Exception {
        if (value.length() > 4096) throw new IllegalArgumentException("Text too long");
        KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(value.toCharArray());
        if (events == null) return false;
        for (KeyEvent event : events) send(event);
        return true;
    }
    /** 助手退出时取消所有触摸。 */
    void reset() { contacts.reset(); }

    /** 只清理目标会话。 */
    void cancel(int owner) { contacts.cancel(owner); }

    /** 实际旋转使各方坐标失效，同等尺寸下的画质调整不影响触点。 */
    void geometry(Point size, int angle) {
        if (width==size.x && height==size.y && rotation==angle) return;
        reset();
        width=size.x; height=size.y; rotation=angle;
    }

    /** 验证归一化坐标、显示尺寸与旋转，再交由共用触点表分配物理槽。 */
    void update(int owner, JSONObject m, Point size, int angle) throws Exception {
        String action = m.getString("action");
        if ("cancel".equals(action)) { cancel(owner); return; }
        geometry(size,angle);
        if (width!=m.getInt("screenWidth") || height!=m.getInt("screenHeight") || rotation!=m.getInt("screenRotation"))
            throw new IllegalArgumentException("屏幕已旋转，请重新操作");
        double x=m.getDouble("x"), y=m.getDouble("y");
        if (!Double.isFinite(x) || !Double.isFinite(y) || x<0 || x>1 || y<0 || y>1)
            throw new IllegalArgumentException("触点超出屏幕");
        ContactSet.Action kind;
        switch (action) {
            case "down": kind=ContactSet.Action.DOWN; break;
            case "move": kind=ContactSet.Action.MOVE; break;
            case "up": kind=ContactSet.Action.UP; break;
            default: throw new IllegalArgumentException("未知触点事件");
        }
        contacts.update(owner,m.getInt("pointerId"),m.getInt("generation"),m.getLong("seq"),kind,
            (float)x*Math.max(0,width-1),(float)y*Math.max(0,height-1));
    }

    /** 首指、次指和取消沿用同一按下时钟。单指取消时使用 Android 的取消标志。 */
    private void motion(ContactSet.Action kind, List<ContactSet.Finger> fingers, int changed, boolean cancelled) throws Exception {
        int count=fingers.size(), index=0;
        int action;
        switch (kind) {
            case DOWN:
                if (count==1) downTime=SystemClock.uptimeMillis();
                action=count==1 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_POINTER_DOWN | changed << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
                break;
            case UP:
                action=count==1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_POINTER_UP | changed << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
                break;
            case MOVE: action=MotionEvent.ACTION_MOVE; break;
            default: action=MotionEvent.ACTION_CANCEL;
        }
        MotionEvent.PointerProperties[] prop=new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coord=new MotionEvent.PointerCoords[count];
        for (ContactSet.Finger f : fingers) {
            MotionEvent.PointerProperties p=new MotionEvent.PointerProperties();
            p.id=f.slot; p.toolType=MotionEvent.TOOL_TYPE_FINGER; prop[index]=p;
            MotionEvent.PointerCoords c=new MotionEvent.PointerCoords();
            c.x=f.x; c.y=f.y; c.pressure=1; c.size=1; coord[index]=c; index++;
        }
        MotionEvent event=MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,count,prop,coord,0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,cancelled?MotionEvent.FLAG_CANCELED:0);
        try { send(event); } finally { event.recycle(); }
    }
}
