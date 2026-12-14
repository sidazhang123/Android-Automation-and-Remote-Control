package dev.lowlatency.remote.common;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import java.net.URI;
import java.security.SecureRandom;
import org.json.JSONObject;

/** Credentials and retry keys are always bound to the HTTPS origin for which they were issued. */
public final class Enrollment {
    private static Bundle metadata(Context context) throws PackageManager.NameNotFoundException {
        return context.getPackageManager().getApplicationInfo(context.getPackageName(),PackageManager.GET_META_DATA).metaData;
    }
    public static String preset(Context context) throws Exception {
        String origin=metadata(context).getString("dev.lowlatency.remote.SIGNAL_ORIGIN","self-hosted");
        return origin.equals("self-hosted")?"":validate(context,origin);
    }
    private static String validate(Context context,String value) throws Exception {
        String origin=Http.origin(value);
        String host=new URI(origin).getHost();
        if(metadata(context).getBoolean("dev.lowlatency.remote.LOCAL_ONLY")&&
                !("localhost".equalsIgnoreCase(host)||"127.0.0.1".equals(host)))
            throw new IllegalArgumentException("此联测包仅允许本机 HTTPS 地址");
        return origin;
    }
    public static String origin(Context c) throws Exception {
        String saved=Store.prefs(c).getString("origin","");
        if(!saved.isEmpty())return validate(c,saved);   // upgrades keep their authorized server
        String preset=preset(c);
        if(preset.isEmpty())throw new IllegalStateException("请先设置 HTTPS 服务地址");
        return preset;
    }
    public static synchronized void setOrigin(Context c,String value) throws Exception {
        String candidate=validate(c,value);
        SharedPreferences prefs=Store.prefs(c);
        String previous=prefs.getString("origin","");
        if(candidate.equals(previous))return;
        if(prefs.contains("sealed"))throw new IllegalStateException("当前设备身份已绑定原服务，请勿更改地址");
        String preset=preset(c);
        if(!preset.isEmpty()&&!candidate.equals(preset))throw new IllegalStateException("此安装包已配置服务地址");
        if(!prefs.edit().putString("origin",candidate).remove("installEnc").commit())throw new IllegalStateException("无法保存服务地址");
    }
    public static synchronized void ensure(Context c) throws Exception {
        ensure(c,false);
    }
    /** 普通建连和深待机共用设备身份；待机检查采用短超时且及时关闭 HTTPS。 */
    private static synchronized void ensure(Context c,boolean standby) throws Exception {
        SharedPreferences prefs=Store.prefs(c);
        String origin=origin(c);
        if(prefs.contains("sealed")&&!prefs.getString("id","").isEmpty())return;
        if(!prefs.getBoolean("enabled",false))throw new IllegalStateException("服务已停止");
        String saved=prefs.getString("installEnc",""), installationKey;
        if(saved.isEmpty()){
            byte[] random=new byte[32];
            new SecureRandom().nextBytes(random);
            installationKey=Base64.encodeToString(random,Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);
            // Commit before network I/O so an interrupted first response retries the same identity.
            if(!prefs.edit().putString("origin",origin).putString("installEnc",DeviceKey.seal(installationKey)).commit())
                throw new IllegalStateException("无法保存设备身份");
        }else installationKey=DeviceKey.unseal(saved);
        saveIdentity(c,origin,installationKey,standby);
    }
    private static void saveIdentity(Context c,String origin,String installationKey,boolean standby) throws Exception {
        SharedPreferences prefs=Store.prefs(c);
        JSONObject reply=Http.post(origin,"/api/device/enroll",null,Json.of("name",Build.MODEL,"installationKey",installationKey),
            standby?3500:10000,standby);
        String id=reply.getString("deviceId"),token=reply.getString("deviceToken");
        if(id.isEmpty()||token.isEmpty())throw new IllegalStateException("协调服务返回了无效设备身份");
        String existing=prefs.getString("id","");
        if(!existing.isEmpty()&&!existing.equals(id))throw new IllegalStateException("服务端身份已变，请在本机重新配对");
        if(!prefs.edit().putString("origin",origin).putString("id",id).putString("sealed",DeviceKey.seal(token)).commit())
            throw new IllegalStateException("无法保存设备凭据");
    }
    public static synchronized boolean recover(Context c,String rejected) throws Exception {
        return recover(c,rejected,false);
    }
    /** 用既有安装标识修复服务器签发的凭据，待机轮次最多执行一次 HTTPS。 */
    private static synchronized boolean recover(Context c,String rejected,boolean standby) throws Exception {
        SharedPreferences prefs=Store.prefs(c);
        if(!rejected.equals(DeviceKey.token(c)))return true;
        String saved=prefs.getString("installEnc","");
        if(saved.isEmpty())return false;  // legacy credentials had no installation key
        saveIdentity(c,origin(c),DeviceKey.unseal(saved),standby);
        return true;
    }
    public static JSONObject devicePost(Context c,String path)throws Exception{
        String token=DeviceKey.token(c);
        try{return Http.post(origin(c),path,token,new JSONObject());}
        catch(Http.Status status){
            if(status.code!=401||!recover(c,token))throw status;
            return Http.post(origin(c),path,DeviceKey.token(c),new JSONObject());
        }
    }
    /** 每轮最多一次短 HTTPS：身份不完整或失效时先修复，正常时只读取待机请求。 */
    public static int standbyEvent(Context context,String event,long revision) throws Exception {
        SharedPreferences preferences=Store.prefs(context);
        boolean check=event.equals("check");
        if(!preferences.contains("sealed")||preferences.getString("id","").isEmpty()){
            if(check)ensure(context,true);
            return 0;
        }
        String token=DeviceKey.token(context);
        if(check&&preferences.getBoolean("standbyRepairIdentity",false)){
            recover(context,token,true);
            preferences.edit().remove("standbyRepairIdentity").apply();
            return 0;
        }
        try {
            // Historical coordinators accept {} and ignore the query. They reject enter/stop
            // as unknown fields, so a stop can never consume a wake request on those versions.
            String path="/api/device/wake-check";
            JSONObject body=new JSONObject();
            if(check)path+="?standby=check&revision="+revision;
            else body=Json.of("standby",event,"revision",revision);
            JSONObject response=Http.post(origin(context),path,token,body,3500,true);
            // 两个请求可以同时存在，单独的自动化命令不延长快速重连窗口。
            return (response.getBoolean("pending")?1:0)|(response.optBoolean("automationPending")?2:0);
        } catch(Http.Status response) {
            if(response.code!=401)throw response;
            if(!event.equals("stop"))preferences.edit().putBoolean("standbyRepairIdentity",true).apply();
            return 0;
        }
    }
    private Enrollment(){}
}
