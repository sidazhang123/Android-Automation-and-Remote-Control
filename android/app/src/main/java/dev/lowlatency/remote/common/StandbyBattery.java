package dev.lowlatency.remote.common;

import android.content.Context;
import android.os.BatteryManager;

/** 只在现有待机报告中顺带读取电量，不注册监听、增加唤醒或发送独立请求。 */
final class StandbyBattery {
    private StandbyBattery(){}

    /** 构造待机接口路径。保留旧版检查序号和请求体，停止或无法读取时省略电量。 */
    static String path(Context context,String event,long revision){
        String path="/api/device/wake-check";
        boolean check="check".equals(event);
        if(check)path+="?standby=check&revision="+revision;
        else if(!"enter".equals(event))return path;
        try{
            BatteryManager manager=context.getSystemService(BatteryManager.class);
            if(manager!=null){
                int percent=manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if(percent>=0 && percent<=100)return path+(check?"&":"?")+"batteryPercent="+percent;
            }
        }catch(RuntimeException unavailable){
            // 某些设备首次解锁前读不到系统电量，仍按原协议领取唤醒请求。
        }
        return path;
    }
}
