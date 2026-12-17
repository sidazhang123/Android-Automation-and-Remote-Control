package dev.lowlatency.remote.control;

import dev.lowlatency.remote.common.Json;
import dev.lowlatency.remote.common.Store;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.DataChannel;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

final class FileTransfer implements AutoCloseable {
    static final int UNLIMITED = Integer.MAX_VALUE;
    private static final int CHUNK = 16 * 1024;
    private final Context context;
    private final DataChannel channel;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicLong pending = new AtomicLong();
    private final Object nativeAccess = new Object();
    private volatile int maxBps = UNLIMITED;
    private volatile long inputUntilNanos;
    private long nextChunkNanos;
    private volatile boolean closed, cancelled;
    private String name;
    private Uri temporary;
    private long expected, written;
    private OutputStream out;
    private MessageDigest hash;

    FileTransfer(Context context, DataChannel channel) { this.context=context; this.channel=channel; }
    void limit(int bitsPerSecond) { maxBps=Math.max(0,bitsPerSecond); }
    // 只暂停后续文件块，连续触控延长让行时间，控制通道不等待文件线程。
    void onInput() { inputUntilNanos=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(200); }
    private long buffered() {
        synchronized(nativeAccess) { return closed?0:channel.bufferedAmount(); }
    }
    private boolean write(DataChannel.Buffer b) {
        synchronized(nativeAccess) { return !closed&&channel.send(b); }
    }
    private void pace(int bytes) throws Exception {
        while(!closed&&!cancelled){
            long now=System.nanoTime();
            long until=inputUntilNanos;
            if(until!=0 && until-now>0){
                Thread.sleep(15);
                continue;
            }
            int rate=maxBps;
            // 未指定速率时仅依赖通道背压，不按包等待计时器或沿用旧的限速期限。
            if(rate==UNLIMITED){
                nextChunkNanos=0;
                return;
            }
            if(rate>0&&now>=nextChunkNanos){
                nextChunkNanos=now+(long)bytes*8L*1000000000L/rate;
                return;
            }
            Thread.sleep(15);
        }
        throw new IOException("传输已取消");
    }
    private Uri tree() throws IOException {
        String value=Store.prefs(context).getString("tree", "");
        if(value.isEmpty()) throw new IOException("手机端尚未选择共享目录");
        return Uri.parse(value);
    }
    private JSONArray entries(Map<String,Uri> files) throws Exception {
        Uri t=tree();
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(t,DocumentsContract.getTreeDocumentId(t));
        String[] fields={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_SIZE,Document.COLUMN_MIME_TYPE};
        JSONArray list=new JSONArray();
        try(Cursor rows=context.getContentResolver().query(children,fields,null,null,null)) {
            if(rows==null) throw new IOException("无法读取目录");
            while(rows.moveToNext()) {
                String filename=rows.getString(1);
                if(filename==null || filename.startsWith(".remote-part-")) continue;
                files.put(filename,DocumentsContract.buildDocumentUriUsingTree(t,rows.getString(0)));
                if(!Document.MIME_TYPE_DIR.equals(rows.getString(3))) list.put(Json.of("name",filename,"size",rows.isNull(2)?-1:rows.getLong(2)));
                if(files.size()>5000) throw new IOException("目录过大，请选择较小的共享目录");
            }
        }
        return list;
    }
    private String filename(JSONObject message) throws IOException {
        String s=message.optString("name");
        if(s.isEmpty()||s.length()>220||s.equals(".")||s.equals("..")||s.startsWith(".remote-part-")||s.contains("/")||s.contains("\\")||s.chars().anyMatch(ch->ch<32)) throw new IOException("无效文件名");
        return s;
    }
    private void send(JSONObject msg) throws IOException {
        if(!write(new DataChannel.Buffer(ByteBuffer.wrap(msg.toString().getBytes(StandardCharsets.UTF_8)),false))) throw new IOException("文件通道已关闭");
    }
    private static String digest(MessageDigest hash) {
        StringBuilder s=new StringBuilder();
        for(byte b:hash.digest()) s.append(String.format(Locale.ROOT,"%02x",b));
        return s.toString();
    }
    void receive(DataChannel.Buffer b) {
        if(closed) return;
        int n=b.data.remaining();
        if(n>(b.binary?CHUNK:64*1024) || pending.addAndGet(n)>2*1024*1024) { close(); return; }
        byte[] bytes=new byte[n]; b.data.get(bytes);
        if(!b.binary) {
            try { if("cancel".equals(new JSONObject(new String(bytes,StandardCharsets.UTF_8)).optString("type"))) cancelled=true; } catch(Exception ignored) {}
        }
        try { io.execute(()->{
            try {
                if(closed) return;
                if(b.binary) {
                    if(out==null || written+bytes.length>expected) throw new IOException("分块超出声明长度");
                    out.write(bytes); hash.update(bytes); written+=bytes.length;
                } else process(new JSONObject(new String(bytes,StandardCharsets.UTF_8)));
            } catch(Exception e) {
                cleanup();
                try {send(Json.of("type","error","message",e instanceof IOException?String.valueOf(e.getMessage()):"文件操作失败"));} catch(Exception ignored) {}
            } finally {pending.addAndGet(-n);}
        }); } catch(RejectedExecutionException ignored) {pending.addAndGet(-n);}
    }
    private void process(JSONObject msg) throws Exception {
        String type=msg.getString("type");
        if(type.equals("cancel")) { cleanup(); return; }
        if(type.equals("done")) return;
        if(type.equals("finish")) {
            if(out==null || written!=expected) throw new IOException("文件长度不匹配");
            out.close();out=null;
            String actual=digest(hash);
            if(!actual.equalsIgnoreCase(msg.getString("sha256"))) throw new IOException("文件校验失败");
            Map<String,Uri> used=new HashMap<>(); entries(used);
            if(used.containsKey(name)) throw new IOException("同名文件已存在");
            Uri committed=DocumentsContract.renameDocument(context.getContentResolver(),temporary,name);
            if(committed==null) throw new IOException("目录不支持完成临时文件");
            temporary=null; send(Json.of("type","done","sha256",actual)); return;
        }
        Map<String,Uri> files=new HashMap<>(); JSONArray list=entries(files);
        if(type.equals("list")) { send(Json.of("type","listing","items",list)); return; }
        if(temporary!=null) throw new IOException("已有上传");
        String target=filename(msg); Uri t=tree();
        cancelled=false;
        if(type.equals("put")) {
            if(files.containsKey(target)) throw new IOException("同名文件已存在");
            expected=msg.getLong("size"); if(expected<0) throw new IOException("长度无效");
            name=target; written=0; hash=MessageDigest.getInstance("SHA-256");
            temporary=DocumentsContract.createDocument(context.getContentResolver(),DocumentsContract.buildDocumentUriUsingTree(t,DocumentsContract.getTreeDocumentId(t)),"application/octet-stream",".remote-part-"+UUID.randomUUID());
            if(temporary==null) throw new IOException("无法创建临时文件");
            out=context.getContentResolver().openOutputStream(temporary,"w");
            if(out==null) throw new IOException("目录不可写");
            send(Json.of("type","ready")); return;
        }
        if(!type.equals("get")||!files.containsKey(target)) throw new IOException("文件不存在");
        long size=-1;
        for(int i=0;i<list.length();i++) if(target.equals(list.getJSONObject(i).getString("name"))) size=list.getJSONObject(i).getLong("size");
        if(size<0) throw new IOException("无法获得文件长度");
        MessageDigest sum=MessageDigest.getInstance("SHA-256");
        send(Json.of("type","begin","name",target,"size",size));
        try(InputStream in=context.getContentResolver().openInputStream(files.get(target))) {
            if(in==null) throw new IOException("文件不可读");
            byte[] part=new byte[CHUNK]; int count;
            while((count=in.read(part))!=-1) {
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
                while(!closed&&!cancelled&&buffered()>64*1024) {
                    if(System.nanoTime()>until) throw new IOException("文件通道拥塞");
                    Thread.sleep(15);
                }
                if(closed||cancelled) throw new IOException("传输已取消");
                pace(count);
                sum.update(part,0,count);
                if(!write(new DataChannel.Buffer(ByteBuffer.wrap(part,0,count),true))) throw new IOException("文件通道已关闭");
            }
        }
        send(Json.of("type","finish","sha256",digest(sum)));
    }
    private void cleanup() {
        try {if(out!=null) out.close();} catch(Exception ignored) {} out=null;
        try {if(temporary!=null) DocumentsContract.deleteDocument(context.getContentResolver(),temporary);} catch(Exception ignored) {} temporary=null;
    }
    public void close() {
        synchronized(nativeAccess){if(closed) return; closed=true;}
        try {io.execute(this::cleanup);} catch(RejectedExecutionException ignored) {}
        io.shutdown();
    }
}
