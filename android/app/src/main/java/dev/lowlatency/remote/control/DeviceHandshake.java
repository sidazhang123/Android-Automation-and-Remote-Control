package dev.lowlatency.remote.control;

import org.java_websocket.drafts.Draft;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.exceptions.InvalidHandshakeException;
import org.java_websocket.handshake.Handshakedata;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/** The library rejects non-101 responses before exposing a ServerHandshake. Preserve only the HTTP 401 bit. */
final class DeviceHandshake extends Draft_6455 {
    private final AtomicBoolean unauthorized;
    DeviceHandshake(AtomicBoolean unauthorized){this.unauthorized=unauthorized;}
    @Override public Draft copyInstance(){return new DeviceHandshake(unauthorized);}
    @Override public Handshakedata translateHandshake(ByteBuffer data)throws InvalidHandshakeException{
        ByteBuffer first=data.asReadOnlyBuffer();
        if(first.remaining()>=13){
            byte[] prefix=new byte[13];first.get(prefix);
            String status=new String(prefix,StandardCharsets.US_ASCII);
            if(status.equals("HTTP/1.1 401 ")||status.equals("HTTP/1.0 401 "))unauthorized.set(true);
        }
        return super.translateHandshake(data);
    }
}
