package dev.lowlatency.remote.device;

import java.util.ArrayList;
import java.util.List;

/** 将各会话的逻辑手指合并为 Android 的一串多点事件。所有方法由 Root 助手串行调用。 */
final class ContactSet {
    enum Action { DOWN, MOVE, UP, CANCEL }

    /** 接收事件和瞬时手指列表，返回后列表会继续变化。 */
    interface Sink {
        void send(Action action, List<Finger> fingers, int index, boolean cancelled) throws Exception;
    }

    /** slot 在当前物理手势中唯一，owner 和 token 共同标识调用方的逻辑手指。 */
    static final class Finger {
        final int owner, token, generation, slot;
        float x,y;
        long seq;

        /** 新手指获得空闲物理编号，坐标稍后写入。 */
        Finger(int owner, int token, int generation, int slot) {
            this.owner=owner; this.token=token; this.generation=generation; this.slot=slot;
        }
    }

    private final List<Finger> fingers = new ArrayList<>(10);
    private final Sink sink;

    /** 绑定同步注入方法，不保留历史输入。 */
    ContactSet(Sink sink) { this.sink = sink; }

    /** 供重建镜像前检查是否有手指按下。 */
    boolean active() { return !fingers.isEmpty(); }

    /** 新代次只淘汰同一使用者的旧触点，乱序移动与释放直接忽略。 */
    void update(int owner, int token, int generation, long seq, Action action, float x, float y) throws Exception {
        if (action == Action.CANCEL) { cancel(owner); return; }
        for (Finger f : fingers) {
            if (f.owner == owner && f.generation != generation) {
                cancel(owner);
                break;
            }
        }
        int index = -1, used = 0;
        for (int i=0; i<fingers.size(); i++) {
            Finger f=fingers.get(i);
            if (f.owner == owner && f.token == token) index=i;
            used |= 1 << f.slot;
        }
        if (action == Action.DOWN) {
            if (index>=0 || fingers.size()>=10) throw new IllegalArgumentException("无可用触点或触点已按下");
            index=fingers.size();
            fingers.add(new Finger(owner, token, generation, Integer.numberOfTrailingZeros(~used)));
        } else if (index<0 || seq<=fingers.get(index).seq) return;
        Finger f=fingers.get(index);
        f.x=x; f.y=y; f.seq=seq;
        try { sink.send(action, fingers, index, false); }
        catch (Exception failure) { cancel(owner); throw failure; }
        if (action==Action.UP) fingers.remove(index);
    }

    /** 只有独占时才发送整段 CANCEL，否则逐指取消，保留其他会话的按下状态与编号。 */
    void cancel(int owner) {
        if (fingers.isEmpty()) return;
        int count=0;
        for (Finger f : fingers) if (f.owner == owner) count++;
        if (count==fingers.size()) { reset(); return; }
        for (int i=fingers.size()-1; i>=0 && count>0; i--) {
            if (fingers.get(i).owner!=owner) continue;
            try { sink.send(Action.UP,fingers,i,true); } catch (Exception ignored) {}
            fingers.remove(i);
            count--;
        }
    }

    /** 仅在物理几何失效、整个助手退出或只剩已取消用户时清空全部手指。 */
    void reset() {
        if (!fingers.isEmpty()) try { sink.send(Action.CANCEL,fingers,0,true); } catch (Exception ignored) {}
        fingers.clear();
    }
}
