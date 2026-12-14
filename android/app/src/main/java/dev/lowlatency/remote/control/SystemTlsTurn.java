package dev.lowlatency.remote.control;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Use the Android system trust store for a TLS relay on the paired service's host. */
final class SystemTlsTurn implements Closeable {
    private final String host;
    private final int port;
    private final ServerSocket listener = new ServerSocket();
    private final Set<Socket> sockets = new HashSet<>();
    private final ExecutorService io = Executors.newCachedThreadPool();
    private boolean closed;
    private int clients;

    SystemTlsTurn(String host, int port) throws IOException {
        this.host = host;
        this.port = port;
        listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
        io.execute(this::accept);
    }
    static int relayPort(URI origin, String url) {
        if (!"https".equalsIgnoreCase(origin.getScheme()) || !url.startsWith("turns:")) return -1;
        URI endpoint;
        try {
            endpoint = URI.create("tls://" + url.substring(6));
        } catch (IllegalArgumentException malformed) {
            return -1;
        }
        if (endpoint.getHost() == null || !endpoint.getHost().equalsIgnoreCase(origin.getHost())
                || endpoint.getUserInfo() != null || endpoint.getRawAuthority().endsWith(":")
                || endpoint.getFragment() != null || !endpoint.getRawPath().isEmpty()
                || (endpoint.getRawQuery() != null && !"transport=tcp".equals(endpoint.getRawQuery()))) {
            return -1;
        }
        int port = endpoint.getPort();
        if (port < 0) return 5349;
        return port > 0 && port <= 65535 ? port : -1;
    }
    String localUrl() { return "turn:127.0.0.1:" + listener.getLocalPort() + "?transport=tcp"; }
    private void accept() {
        try {
            while (true) {
                Socket local = listener.accept();
                synchronized (this) {
                    if (closed || clients >= 8) { local.close(); continue; }
                    clients++;
                    sockets.add(local);
                    io.execute(() -> forward(local));
                }
            }
        } catch (IOException stopped) { close(); }
    }
    private void forward(Socket local) {
        Socket upstream = new Socket();
        try {
            synchronized (this) { if (closed) return; sockets.add(upstream); }
            local.setSoTimeout(8000);
            DataInputStream input = new DataInputStream(local.getInputStream());
            byte[] header = new byte[20];
            input.readFully(header);
            if ((header[0] & 0xC0) != 0 || header[4]!=0x21 || header[5]!=0x12
                    || header[6]!=(byte)0xA4 || header[7]!=0x42) return;
            upstream.connect(new InetSocketAddress(host, port), 6000);
            upstream.setTcpNoDelay(true);
            SSLSocketFactory factory = (SSLSocketFactory)SSLSocketFactory.getDefault();
            try (SSLSocket tls = (SSLSocket)factory.createSocket(upstream, host, port, true)) {
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.setSoTimeout(8000);
                tls.startHandshake();
                tls.setSoTimeout(0);
                local.setSoTimeout(0);
                local.setTcpNoDelay(true);
                tls.getOutputStream().write(header);
                synchronized (this) {
                    if (closed) return;
                    io.execute(() -> { try { copy(tls.getInputStream(),local.getOutputStream()); }
                        catch (IOException ended) { } finally { quiet(local); } });
                }
                copy(input,tls.getOutputStream());
            }
        } catch (IOException ended) { /* ICE reports an unsuccessful allocation. */ }
        finally {
            quiet(local); quiet(upstream);
            synchronized (this) { sockets.remove(local); sockets.remove(upstream); clients--; }
        }
    }
    private static void copy(InputStream from, OutputStream to) throws IOException {
        byte[] buf=new byte[8192]; int n;
        while ((n=from.read(buf))!=-1) to.write(buf,0,n);
    }
    private static void quiet(Closeable socket) { try { socket.close(); } catch (IOException ignored) { } }
    @Override public synchronized void close() {
        if (closed) return;
        closed=true;quiet(listener);
        for (Socket s:sockets) quiet(s);
        io.shutdown();
    }
}
