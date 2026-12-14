package dev.lowlatency.remote.common;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import java.security.MessageDigest;
import java.util.Locale;

public final class Store {
    public static SharedPreferences prefs(Context c) {
        return c.createDeviceProtectedStorageContext().getSharedPreferences("device", Context.MODE_PRIVATE);
    }
    /** 唤醒与连接共用同一开关，默认只在回环测试中记录诊断。 */
    public static boolean diagnosticsEnabled(Context context) {
        SharedPreferences settings = prefs(context);
        String host = android.net.Uri.parse(settings.getString("origin", "")).getHost();
        boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
        return settings.getBoolean("iceDiagnostics", local);
    }
    public static String fingerprint(Context c, String pkg) throws Exception {
        PackageInfo info = c.getPackageManager().getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
        if (info.signingInfo == null || info.signingInfo.getApkContentsSigners().length != 1) throw new SecurityException("要求单个当前签名证书");
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(info.signingInfo.getApkContentsSigners()[0].toByteArray());
        StringBuilder result = new StringBuilder();
        for (byte b : hash) result.append(String.format(Locale.ROOT, "%02x", b));
        return result.toString();
    }
    private Store() {}
}
