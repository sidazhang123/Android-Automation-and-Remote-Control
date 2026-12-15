package dev.lowlatency.remote.common;

import android.content.Context;
import android.os.BatteryManager;

/** 只用系统服务替身验证请求路径，不接触手机、真实电池或网络。 */
public final class StandbyBatteryTest {
    /** 比对完整路径，保证原有唤醒检查参数保留且电量只出现一次。 */
    private static void verify(Context context,String event,String suffix){
        String actual=StandbyBattery.path(context,event,12345678901L);
        if(!actual.equals("/api/device/wake-check"+suffix))throw new AssertionError(actual);
    }

    /** 覆盖两种报告、零电量、满电、缺失、越界、系统异常和停止事件。 */
    public static void main(String[] args){
        Context context=new Context();
        String check="?standby=check&revision=12345678901";
        for(int value:new int[]{0,73,100}){
            BatteryManager.value=value;
            verify(context,"enter","?batteryPercent="+value);
            verify(context,"check",check+"&batteryPercent="+value);
        }
        for(int value:new int[]{-1,Integer.MIN_VALUE,101}){
            BatteryManager.value=value;
            verify(context,"check",check);
            verify(context,"enter","");
        }
        verify(new Context(){
            @Override public <T> T getSystemService(Class<T> kind){throw new SecurityException();}
        },"check",check);
        verify(new Context(){
            @Override public <T> T getSystemService(Class<T> kind){return null;}
        },"enter","");
        BatteryManager.value=75;
        int before=BatteryManager.reads;
        verify(context,"stop","");
        if(BatteryManager.reads!=before)throw new AssertionError("停止时不应读取电量");
        System.out.println("PASS: standby battery reports, compatibility and missing readings");
    }
}
