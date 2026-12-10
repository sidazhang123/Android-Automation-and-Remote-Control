package dev.lowlatency.remote;
import org.json.JSONObject;
import javax.net.ssl.HttpsURLConnection;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
final class Http {
    static final class Status extends IOException {
        final int code;
        Status(int code){super("服务器返回 HTTP "+code);this.code=code;}
    }
    static String origin(String value) throws Exception {
        URI u=new URI(value.trim());
        if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||u.getPort()==0||u.getPort()>65535||u.getUserInfo()!=null||u.getQuery()!=null||u.getFragment()!=null||(!u.getPath().isEmpty()&&!"/".equals(u.getPath()))) throw new IOException("请输入 HTTPS 服务根地址");
        return "https://"+u.getRawAuthority();
    }
    static JSONObject post(String origin,String path,String bearer,JSONObject data) throws Exception {
        HttpsURLConnection c=(HttpsURLConnection)new URL(origin+path).openConnection();
        c.setConnectTimeout(10000); c.setReadTimeout(10000); c.setInstanceFollowRedirects(false);
        try {
            c.setRequestMethod("POST");c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");
            if(bearer!=null)c.setRequestProperty("Authorization","Bearer "+bearer);
            try(OutputStream out=c.getOutputStream()){out.write(data.toString().getBytes(StandardCharsets.UTF_8));}
            int status=c.getResponseCode(); if(status<200||status>=300)throw new Status(status);
            try(InputStream in=c.getInputStream();ByteArrayOutputStream bytes=new ByteArrayOutputStream()){
                byte[] p=new byte[1024];int n;while((n=in.read(p))!=-1){if(bytes.size()+n>65536)throw new IOException("响应过大");bytes.write(p,0,n);}
                return bytes.size()==0?new JSONObject():new JSONObject(bytes.toString("UTF-8"));
            }
        } finally {c.disconnect();}
    }
    private Http(){}
}
