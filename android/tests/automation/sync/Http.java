package dev.lowlatency.remote.common;

import org.json.JSONArray;
import org.json.JSONObject;

/** 同步测试替身。 */
public final class Http {
    public static int calls,timeout;
    public static boolean fail;
    public static JSONObject last;
    public static JSONArray orders=new JSONArray();
    public static JSONObject post(String origin,String path,String token,JSONObject body,int ms,boolean close)throws Exception {
        if(!close||!"/api/device/automation/sync".equals(path))throw new AssertionError("请求路径或复用策略不符");
        calls++;last=body;timeout=ms;
        if(fail)throw new java.io.IOException();
        return Json.of("commands",orders);
    }
}
