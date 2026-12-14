package dev.lowlatency.remote.control;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

final class SystemTlsTurnTest {
    static void port(String origin, String url, int expected) {
        if (SystemTlsTurn.relayPort(URI.create(origin), url) != expected) throw new AssertionError(url);
    }
    static void exchange(String store, String host, boolean expected) throws Exception {
        char[] password = "testpass".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(Paths.get(store))) {
            keys.load(in, password);
        }
        KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(keys, password);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(km.getKeyManagers(), null, null);
        byte[] stun = new byte[20];
        stun[4]=0x21; stun[5]=0x12; stun[6]=(byte)0xa4; stun[7]=0x42;
        try (SSLServerSocket remote = (SSLServerSocket)ssl.getServerSocketFactory()
                .createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            remote.setSoTimeout(10000);
            CompletableFuture<Boolean> delivered = CompletableFuture.supplyAsync(() -> {
                try (Socket s = remote.accept()) {
                    s.setSoTimeout(10000);
                    byte[] received = new byte[stun.length];
                    new DataInputStream(s.getInputStream()).readFully(received);
                    s.getOutputStream().write(42);
                    return Arrays.equals(stun, received);
                } catch (IOException rejected) { return false; }
            });
            URI paired = URI.create("https://"+host);
            int targetPort = SystemTlsTurn.relayPort(paired, "turns:"+host+":"+remote.getLocalPort()+"?transport=tcp");
            try (SystemTlsTurn bridge = new SystemTlsTurn(paired.getHost(), targetPort);
                 Socket client = new Socket("127.0.0.1", URI.create("tcp://"+bridge.localUrl().substring(5)).getPort())) {
                client.setSoTimeout(10000);
                client.getOutputStream().write(stun);
                boolean ok = client.getInputStream().read() == 42;
                if (ok != expected || delivered.get(12, TimeUnit.SECONDS) != expected) throw new AssertionError(host);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        String origin = "https://service.example";
        port(origin, "turns:service.example:443?transport=tcp", 443);
        port(origin, "turns:service.example:3389?transport=tcp", 3389);
        port(origin, "turns:service.example", 5349);
        port("https://[2001:db8::1]", "turns:[2001:db8::1]:3389", 3389);
        for (String u : new String[]{"turn:service.example:3389", "turns:another.example:3389",
                "turns:user@service.example:3389", "turns:service.example:0", "turns:service.example:65536",
                "turns:service.example:", "turns:service.example:3389/path", "turns:service.example:3389?transport=udp",
                "turns:service.example:3389#fragment", "turns:["}) port(origin, u, -1);
        exchange(args[0], "localhost", true);
        exchange(args[0], "127.0.0.1", false); // Trusted certificate, wrong SAN.
        exchange(args[1], "localhost", false); // Correct SAN, untrusted issuer.
        System.out.println("Advertised TURN port and TLS identity checks passed");
    }
}
