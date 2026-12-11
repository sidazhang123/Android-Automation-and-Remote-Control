package dev.lowlatency.remote;

import android.graphics.Point;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import org.json.JSONObject;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

/** Tracks all active contacts on the physical display. Owned by the local root Binder. */
final class TouchInput {
    private Object input;
    private Method inject;
    private long downTime;
    private int lastGeneration = -1;
    private static final class Finger {
        final int slot;
        float x,y;
        long seq;
        Finger(int slot) { this.slot = slot; }
    }
    private final LinkedHashMap<Integer,Finger> fingers = new LinkedHashMap<>();
    boolean hasActiveContacts() { return !fingers.isEmpty(); }

    private void send(InputEvent event) throws Exception {
        if (inject == null) {
            Class<?> api;
            try { api = Class.forName("android.hardware.input.InputManagerGlobal"); }
            catch (ClassNotFoundException ex) { api = Class.forName("android.hardware.input.InputManager"); }
            input = api.getMethod("getInstance").invoke(null);
            inject = api.getMethod("injectInputEvent",InputEvent.class,int.class);
        }
        if (!(boolean)inject.invoke(input,event,0)) throw new IllegalStateException("Input was declined by Android");
    }
    void key(String key) throws Exception {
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
    boolean text(String value) throws Exception {
        if (value.length() > 4096) throw new IllegalArgumentException("Text too long");
        KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(value.toCharArray());
        if (events == null) return false;
        for (KeyEvent event : events) send(event);
        return true;
    }
    void reset() {
        if (!fingers.isEmpty()) try { motion(MotionEvent.ACTION_CANCEL); } catch (Exception ignored) {}
        fingers.clear();
        lastGeneration = -1;
    }
    void update(JSONObject m, Point size) throws Exception {
        String action = m.getString("action");
        if ("cancel".equals(action)) { reset(); return; }
        int gen = m.getInt("generation");
        if (gen != lastGeneration) { reset(); lastGeneration = gen; }
        int token = m.getInt("pointerId");
        double x=m.getDouble("x"), y=m.getDouble("y");
        if (!Double.isFinite(x) || !Double.isFinite(y) || x<0 || x>1 || y<0 || y>1)
            throw new IllegalArgumentException("Pointer outside display");
        long seq=m.getLong("seq");
        Finger finger = fingers.get(token);
        if ("down".equals(action)) {
            if (finger != null || fingers.size() >= 10) throw new IllegalArgumentException("Invalid contact");
            int used = 0;
            for (Finger f : fingers.values()) used |= 1 << f.slot;
            finger = new Finger(Integer.numberOfTrailingZeros(~used));
            if (fingers.isEmpty()) downTime=SystemClock.uptimeMillis();
            fingers.put(token,finger);
        } else if (finger == null || seq <= finger.seq) return;
        finger.x=(float)x*Math.max(0,size.x-1); finger.y=(float)y*Math.max(0,size.y-1); finger.seq=seq;
        int index=0;
        for (int id : fingers.keySet()) { if (id==token) break; index++; }
        int encoded;
        switch(action) {
            case "down": encoded=fingers.size()==1 ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_POINTER_DOWN | index << MotionEvent.ACTION_POINTER_INDEX_SHIFT; break;
            case "move": encoded=MotionEvent.ACTION_MOVE; break;
            case "up": encoded=fingers.size()==1 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_POINTER_UP | index << MotionEvent.ACTION_POINTER_INDEX_SHIFT; break;
            default: throw new IllegalArgumentException("Unknown pointer action");
        }
        try { motion(encoded); }
        catch (Exception ex) { reset(); throw ex; }
        if ("up".equals(action)) fingers.remove(token);
    }
    private void motion(int action) throws Exception {
        int count=fingers.size(), index=0;
        MotionEvent.PointerProperties[] prop=new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coord=new MotionEvent.PointerCoords[count];
        for (Finger f : fingers.values()) {
            MotionEvent.PointerProperties p=new MotionEvent.PointerProperties();
            p.id=f.slot; p.toolType=MotionEvent.TOOL_TYPE_FINGER; prop[index]=p;
            MotionEvent.PointerCoords c=new MotionEvent.PointerCoords();
            c.x=f.x; c.y=f.y; c.pressure=1; c.size=1; coord[index]=c; index++;
        }
        MotionEvent event=MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,count,prop,coord,0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,0);
        try { send(event); } finally { event.recycle(); }
    }
}
