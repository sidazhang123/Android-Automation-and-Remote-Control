package dev.lowlatency.remote;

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
final class Enrollment {
    private static Bundle metadata(Context context) throws PackageManager.NameNotFoundException {
        return context.getPackageManager().getApplicationInfo(context.getPackageName(),PackageManager.GET_META_DATA).metaData;
    }
    static String preset(Context context) throws Exception {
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
    static String origin(Context c) throws Exception {
        String saved=Store.prefs(c).getString("origin","");
        if(!saved.isEmpty())return validate(c,saved);   // upgrades keep their authorized server
        String preset=preset(c);
        if(preset.isEmpty())throw new IllegalStateException("请先设置 HTTPS 服务地址");
        return preset;
    }
    static synchronized void setOrigin(Context c,String value) throws Exception {
        String candidate=validate(c,value);
        SharedPreferences prefs=Store.prefs(c);
        String previous=prefs.getString("origin","");
        if(candidate.equals(previous))return;
        if(prefs.contains("sealed"))throw new IllegalStateException("当前设备身份已绑定原服务，请勿更改地址");
        String preset=preset(c);
        if(!preset.isEmpty()&&!candidate.equals(preset))throw new IllegalStateException("此安装包已配置服务地址");
        if(!prefs.edit().putString("origin",candidate).remove("installEnc").commit())throw new IllegalStateException("无法保存服务地址");
    }
    static synchronized void ensure(Context c) throws Exception {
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
        saveIdentity(c,origin,installationKey);
    }
    private static void saveIdentity(Context c,String origin,String installationKey) throws Exception {
        SharedPreferences prefs=Store.prefs(c);
        JSONObject reply=Http.post(origin,"/api/device/enroll",null,Json.of("name",Build.MODEL,"installationKey",installationKey));
        String id=reply.getString("deviceId"),token=reply.getString("deviceToken");
        if(id.isEmpty()||token.isEmpty())throw new IllegalStateException("协调服务返回了无效设备身份");
        String existing=prefs.getString("id","");
        if(!existing.isEmpty()&&!existing.equals(id))throw new IllegalStateException("服务端身份已变，请在本机重新配对");
        if(!prefs.edit().putString("origin",origin).putString("id",id).putString("sealed",DeviceKey.seal(token)).commit())
            throw new IllegalStateException("无法保存设备凭据");
    }
    static synchronized boolean recover(Context c,String rejected) throws Exception {
        SharedPreferences prefs=Store.prefs(c);
        if(!rejected.equals(DeviceKey.token(c)))return true;
        String saved=prefs.getString("installEnc","");
        if(saved.isEmpty())return false;  // legacy credentials had no installation key
        saveIdentity(c,origin(c),DeviceKey.unseal(saved));
        return true;
    }
    static JSONObject devicePost(Context c,String path)throws Exception{
        String token=DeviceKey.token(c);
        try{return Http.post(origin(c),path,token,new JSONObject());}
        catch(Http.Status status){
            if(status.code!=401||!recover(c,token))throw status;
            return Http.post(origin(c),path,DeviceKey.token(c),new JSONObject());
        }
    }
    private Enrollment(){}
}
