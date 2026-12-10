package dev.lowlatency.remote;

import android.content.Context;
import android.net.*;
import android.util.Log;
import org.webrtc.IceCandidate;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

final class IceDiagnostics {
    private final boolean enabled;
    private final AtomicInteger local=new AtomicInteger(),remote=new AtomicInteger();
    IceDiagnostics(Context c){enabled=Store.prefs(c).getBoolean("iceDiagnostics",localTest(c));}
    static boolean localTest(Context c) {
        String host=android.net.Uri.parse(Store.prefs(c).getString("origin","")).getHost();
        return "localhost".equalsIgnoreCase(host)||"127.0.0.1".equals(host);
    }
    static boolean hotspotOnly(Context context) {
        ConnectivityManager manager=context.getSystemService(ConnectivityManager.class);
        try {
            for(Network n : manager.getAllNetworks()){
                NetworkCapabilities nc=manager.getNetworkCapabilities(n);
                if(nc!=null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))return false;
            }
            Enumeration<NetworkInterface> interfaces=NetworkInterface.getNetworkInterfaces();
            if(interfaces==null)return false;
            while(interfaces.hasMoreElements()){
                NetworkInterface nic=interfaces.nextElement();
                String name=nic.getName().toLowerCase(Locale.ROOT);
                if(!name.matches("(ap|softap|swlan)[0-9]*")||!nic.isUp()||nic.isLoopback())continue;
                Enumeration<InetAddress> addresses=nic.getInetAddresses();
                while(addresses.hasMoreElements()){
                    InetAddress addr=addresses.nextElement();
                    if(!addr.isLoopbackAddress()&&!addr.isLinkLocalAddress()&&!addr.isAnyLocalAddress())return true;
                }
            }
        }catch(Exception ignored){}
        return false;
    }
    void policy(boolean ap){note("interfaces="+(ap?"hotspot-native":"android-monitor"));}
    private String descriptor(IceCandidate c){
        if(c==null)return "unknown";
        String[] words=c.sdp.split(" ");String protocol="other",type="other";
        if(words.length>2){String v=words[2].toLowerCase(Locale.ROOT);if(v.equals("udp")||v.equals("tcp"))protocol=v;}
        for(int i=0;i+1<words.length;i++)if("typ".equals(words[i])&&Arrays.asList("host","srflx","prflx","relay").contains(words[i+1])){type=words[i+1];break;}
        return protocol+"/"+type+"/"+(c.adapterType==null?"unknown":c.adapterType.name());
    }
    void candidate(boolean outgoing,IceCandidate c){if(enabled)note((outgoing?"local#"+local.incrementAndGet():"remote#"+remote.incrementAndGet())+"="+descriptor(c));}
    void pair(IceCandidate a,IceCandidate b){if(enabled)note("selected="+descriptor(a)+"->"+descriptor(b));}
    void note(String msg){if(enabled)Log.i("RemoteIce",msg);}
}
