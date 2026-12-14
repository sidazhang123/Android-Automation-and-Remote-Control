package dev.lowlatency.remote.automation;

import dev.lowlatency.remote.common.Json;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;

/** 设备私有待发箱。只保存模块主动公开的内容，确认后删除，补报时使用原始序号。 */
final class AutomationOutbox extends SQLiteOpenHelper {
    private static final long TTL = 72L*60*60*1000;
    private static AutomationOutbox instance;

    /** 创建可在首次解锁之前访问的独立数据库。 */
    private AutomationOutbox(Context app) {
        super(app.createDeviceProtectedStorageContext(),"automation-queue.db",null,1);
    }
    /** 仅在需要图文同步时打开文件。 */
    static synchronized AutomationOutbox get(Context c) {
        if(instance==null) instance=new AutomationOutbox(c.getApplicationContext());
        return instance;
    }
    /** 初始化单调事件序号及命令回执。 */
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE events(seq INTEGER PRIMARY KEY AUTOINCREMENT,at INTEGER NOT NULL,meta TEXT NOT NULL,image BLOB)");
        db.execSQL("CREATE TABLE receipts(id TEXT PRIMARY KEY)");
    }
    /** 首版没有迁移，禁止清空未上传事件。 */
    @Override public void onUpgrade(SQLiteDatabase db,int from,int to) { throw new IllegalStateException("不支持的报告版本"); }

    /** 保存一条事件和可选图片；最多保留 1000 条、48 张压缩图片。 */
    synchronized void put(JSONObject event,byte[] image) {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues values=new ContentValues();
            values.put("at",event.optLong("at"));
            values.put("meta",event.toString());
            values.put("image",image);
            db.insertOrThrow("events",null,values);
            db.execSQL("DELETE FROM events WHERE seq <= (SELECT seq FROM events ORDER BY seq DESC LIMIT 1 OFFSET 1000)");
            if(image!=null) db.execSQL("UPDATE events SET image=NULL WHERE image IS NOT NULL AND seq <= (SELECT seq FROM events WHERE image IS NOT NULL ORDER BY seq DESC LIMIT 1 OFFSET 48)");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    /** 先持久化领取结果，再送回确认；重复领取不会产生重复回执。 */
    synchronized void receipt(String id) {
        getWritableDatabase().execSQL("INSERT OR IGNORE INTO receipts VALUES(?)",new Object[]{id});
    }
    /** 每批最多一张图，紧急指令通道不携带图片和普通报告。 */
    synchronized JSONObject batch(boolean urgent) throws Exception {
        SQLiteDatabase db=getWritableDatabase();
        long now=System.currentTimeMillis();
        db.delete("events","at<=? OR at>?",new String[]{Long.toString(now-TTL),Long.toString(now+15*60_000L)});
        JSONArray events=new JSONArray(),acks=new JSONArray();
        boolean hasImage=false;
        if(!urgent)try(Cursor c=db.rawQuery("SELECT seq,meta,image FROM events ORDER BY seq LIMIT 16",null)) {
            while(c.moveToNext()) {
                JSONObject e=new JSONObject(c.getString(1)).put("seq",c.getLong(0));
                if(!c.isNull(2)){
                    if(hasImage)break;
                    e.put("image",Base64.encodeToString(c.getBlob(2),Base64.NO_WRAP));
                    hasImage=true;
                }
                // 最后一张图片后的终态可以同批确认，避免仅为一条结束消息再等一轮待机检查。
                events.put(e);
            }
        }
        try(Cursor c=db.rawQuery("SELECT id FROM receipts LIMIT 32",null)) {
            while(c.moveToNext())acks.put(c.getString(0));
        }
        return Json.of("events",events,"acks",acks);
    }
    /** 仅删除成功提交的完整批次，失败保持原样供后续重试。 */
    synchronized void acknowledge(JSONObject sent) throws Exception {
        SQLiteDatabase db=getWritableDatabase();
        JSONArray events=sent.getJSONArray("events"),acks=sent.getJSONArray("acks");
        if(events.length()>0)db.delete("events","seq<=?",new String[]{Long.toString(events.getJSONObject(events.length()-1).getLong("seq"))});
        for(int i=0;i<acks.length();i++)db.delete("receipts","id=?",new String[]{acks.getString(i)});
    }
    /** 检查是否仍有积压，供普通待机检查选择是否补发。 */
    synchronized boolean pending() {
        try(Cursor c=getReadableDatabase().rawQuery("SELECT 1 FROM events UNION ALL SELECT 1 FROM receipts LIMIT 1",null)) {
            return c.moveToFirst();
        }
    }
}
