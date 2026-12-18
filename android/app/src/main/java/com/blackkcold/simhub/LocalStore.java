package com.blackkcold.simhub;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONObject;
import org.json.JSONArray;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class LocalStore extends SQLiteOpenHelper {
    private static final Map<String,LocalStore> INSTANCES=new ConcurrentHashMap<>();
    private static long lastReceiptPruneAt=0L;
    private final Context context;
    public static LocalStore get(Context c){
        Context app=c.getApplicationContext();
        String path=app.getDatabasePath("simhub-agent.db").getAbsolutePath();
        LocalStore existing=INSTANCES.get(path);
        if(existing!=null)return existing;
        synchronized(INSTANCES){
            existing=INSTANCES.get(path);
            if(existing==null){existing=new LocalStore(app);INSTANCES.put(path,existing);}
            return existing;
        }
    }
    LocalStore(Context c){super(c,"simhub-agent.db",null,7);context=c.getApplicationContext();}

    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE events(id TEXT PRIMARY KEY,kind TEXT NOT NULL,occurred_at INTEGER NOT NULL,subscription_id TEXT NOT NULL,has_otp INTEGER NOT NULL,metadata_json TEXT NOT NULL,ciphertext_json TEXT NOT NULL,created_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE processed_commands(id TEXT PRIMARY KEY,state TEXT NOT NULL DEFAULT 'succeeded',command_type TEXT NOT NULL DEFAULT '',processed_at INTEGER NOT NULL,ack_confirmed INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE command_acks(command_id TEXT PRIMARY KEY,state TEXT NOT NULL,result_json TEXT NOT NULL DEFAULT '{}',updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE pending_sms(command_id TEXT PRIMARY KEY,provider_uri TEXT NOT NULL,total_parts INTEGER NOT NULL,sent_parts INTEGER NOT NULL DEFAULT 0,delivered_parts INTEGER NOT NULL DEFAULT 0,failed INTEGER NOT NULL DEFAULT 0,event_cipher_json TEXT NOT NULL,sub_id INTEGER NOT NULL,created_at INTEGER NOT NULL,stage TEXT NOT NULL DEFAULT 'dispatched',provider_inserted_at INTEGER NOT NULL DEFAULT 0,dispatch_started_at INTEGER NOT NULL DEFAULT 0)");
        createPartTable(db);
        createUploadIndex(db);
        createRecoveryTables(db);
    }

    private static void createUploadIndex(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS uploaded_event_ids(id TEXT PRIMARY KEY,uploaded_at INTEGER NOT NULL,disposition TEXT NOT NULL DEFAULT 'stored')");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_uploaded_event_age ON uploaded_event_ids(uploaded_at)");
    }

    private static void createPartTable(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS sms_part_status(command_id TEXT NOT NULL,part_index INTEGER NOT NULL,sent_state INTEGER NOT NULL DEFAULT 0,delivery_state INTEGER NOT NULL DEFAULT 0,sent_result_code INTEGER,delivery_result_code INTEGER,updated_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(command_id,part_index))");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_part_command ON sms_part_status(command_id,part_index)");
    }

    private static void createRecoveryTables(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS node_key_rotations(command_id TEXT PRIMARY KEY,target_key_id TEXT NOT NULL,previous_key_id TEXT NOT NULL DEFAULT '',stage TEXT NOT NULL,result TEXT NOT NULL DEFAULT '',error TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS outcome_tombstones(id TEXT PRIMARY KEY,kind TEXT NOT NULL,outcome TEXT NOT NULL,metadata_json TEXT NOT NULL,created_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_outcome_tombstone_age ON outcome_tombstones(created_at)");
    }

    @Override public void onUpgrade(SQLiteDatabase db,int oldV,int newV){
        if(oldV<2){
            try{db.execSQL("ALTER TABLE processed_commands ADD COLUMN state TEXT NOT NULL DEFAULT 'succeeded'");}catch(Exception ignored){}
            db.execSQL("CREATE TABLE IF NOT EXISTS command_acks(command_id TEXT PRIMARY KEY,state TEXT NOT NULL,result_json TEXT NOT NULL DEFAULT '{}',updated_at INTEGER NOT NULL)");
        }
        if(oldV<3)createPartTable(db);
        if(oldV<4)try{db.execSQL("ALTER TABLE processed_commands ADD COLUMN command_type TEXT NOT NULL DEFAULT ''");}catch(Exception ignored){}
        if(oldV<5)createUploadIndex(db);
        if(oldV<6)try{db.execSQL("ALTER TABLE uploaded_event_ids ADD COLUMN disposition TEXT NOT NULL DEFAULT 'stored'");}catch(Exception ignored){}
        if(oldV<7){
            try{db.execSQL("ALTER TABLE processed_commands ADD COLUMN ack_confirmed INTEGER NOT NULL DEFAULT 0");}catch(Exception ignored){}
            try{db.execSQL("ALTER TABLE pending_sms ADD COLUMN stage TEXT NOT NULL DEFAULT 'dispatched'");}catch(Exception ignored){}
            try{db.execSQL("ALTER TABLE pending_sms ADD COLUMN provider_inserted_at INTEGER NOT NULL DEFAULT 0");}catch(Exception ignored){}
            try{db.execSQL("ALTER TABLE pending_sms ADD COLUMN dispatch_started_at INTEGER NOT NULL DEFAULT 0");}catch(Exception ignored){}
            // Legacy v6 pending rows were written after Provider insertion and
            // before radio dispatch. Backfill their durable markers from created_at
            // so an interrupted old send stays outcome_unknown, not "not dispatched".
            try{db.execSQL("UPDATE pending_sms SET dispatch_started_at=created_at WHERE dispatch_started_at=0");}catch(Exception ignored){}
            try{db.execSQL("UPDATE pending_sms SET provider_inserted_at=created_at WHERE provider_inserted_at=0 AND provider_uri LIKE 'content://%'");}catch(Exception ignored){}
            createRecoveryTables(db);
        }
    }

    /** Fast path for repeated window rescans; avoids redundant encryption and staging. */
    public synchronized boolean hasSeenEvent(String id){
        try(Cursor c=getReadableDatabase().query("uploaded_event_ids",new String[]{"id"},"id=?",new String[]{id},null,null,null)){
            if(c.moveToFirst())return true;
        }
        try(Cursor c=getReadableDatabase().query("events",new String[]{"id"},"id=?",new String[]{id},null,null,null)){
            return c.moveToFirst();
        }
    }

    public synchronized boolean queueEvent(String id,String kind,long occurredAt,String subId,boolean hasOtp,JSONObject metadata,JSONObject cipher){
        // Retain durable upload receipts so explicit rescans do not reupload
        // already-delivered provider SMS; unsent events remain separately queued.
        try(Cursor seen=getReadableDatabase().query("uploaded_event_ids",new String[]{"id"},"id=?",new String[]{id},null,null,null)){
            if(seen.moveToFirst())return true;
        }
        ContentValues v=new ContentValues();v.put("id",id);v.put("kind",kind);v.put("occurred_at",occurredAt);v.put("subscription_id",subId==null?"":subId);v.put("has_otp",hasOtp?1:0);v.put("metadata_json",metadata==null?"{}":metadata.toString());v.put("ciphertext_json",cipher.toString());v.put("created_at",System.currentTimeMillis()/1000);
        long x=getWritableDatabase().insertWithOnConflict("events",null,v,SQLiteDatabase.CONFLICT_IGNORE);
        if(x!=-1)return true;
        try(Cursor c=getReadableDatabase().query("events",new String[]{"id"},"id=?",new String[]{id},null,null,null)){return c.moveToFirst();}
    }

    /** Withdrawing optional location consent must discard unsent local ciphertext too. */
    public synchronized boolean isEventPending(String id){
        try(Cursor row=getReadableDatabase().query("events",new String[]{"id"},"id=?",
                new String[]{id},null,null,null)) {return row.moveToFirst();}
    }
    public synchronized boolean hasUploadedReceipt(String id){
        return EventUploadReceipt.published(eventReceiptDisposition(id));
    }
    public synchronized String eventReceiptDisposition(String id){
        try(Cursor row=getReadableDatabase().query("uploaded_event_ids",new String[]{"disposition"},"id=?",
                new String[]{id},null,null,null)) {return row.moveToFirst()?row.getString(0):"";}
    }
    public synchronized void clearPendingLocation(){
        getWritableDatabase().delete("events","kind=?",new String[]{"device.location"});
    }

    public synchronized List<JSONObject> pendingEvents(int limit)throws Exception{
        List<JSONObject> out=new ArrayList<>();
        try(Cursor c=getReadableDatabase().query("events",null,null,null,null,null,"CASE WHEN kind='sms.received' THEN 0 WHEN kind='sms.history' THEN 2 ELSE 1 END ASC, created_at ASC",String.valueOf(limit))){
            while(c.moveToNext())out.add(new JSONObject().put("eventId",c.getString(c.getColumnIndexOrThrow("id"))).put("kind",c.getString(c.getColumnIndexOrThrow("kind"))).put("occurredAt",c.getLong(c.getColumnIndexOrThrow("occurred_at"))).put("subscriptionId",c.getString(c.getColumnIndexOrThrow("subscription_id"))).put("hasOtp",c.getInt(c.getColumnIndexOrThrow("has_otp"))==1).put("metadata",new JSONObject(c.getString(c.getColumnIndexOrThrow("metadata_json")))).put("ciphertext",new JSONObject(c.getString(c.getColumnIndexOrThrow("ciphertext_json")))));
        }
        return out;
    }

    public synchronized void markEventSent(String id){
        markEventAccepted(id,"stored");
    }
    public synchronized void markEventAccepted(String id,String disposition){
        if(!EventUploadReceipt.published(disposition)&&!"suppressed".equals(disposition))
            throw new IllegalArgumentException("Unknown upload disposition");
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            ContentValues v=new ContentValues();v.put("id",id);v.put("uploaded_at",System.currentTimeMillis()/1000);
            v.put("disposition",disposition);
            db.insertWithOnConflict("uploaded_event_ids",null,v,SQLiteDatabase.CONFLICT_IGNORE);
            // Provider receipts are useful for months, not indefinitely. The
            // indexed prune bounds offline journal growth on long-running nodes.
            long cutoff=System.currentTimeMillis()/1000-365L*86400;
            if(System.currentTimeMillis()-lastReceiptPruneAt>=24L*3600*1000){
                db.delete("uploaded_event_ids","uploaded_at<?",new String[]{Long.toString(cutoff)});
                lastReceiptPruneAt=System.currentTimeMillis();
            }
            db.delete("events","id=?",new String[]{id});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    /**
     * Explicitly requested disaster-recovery import only. Normal scans must
     * preserve receipts to remain idempotent across process and Relay retries.
     * Server-side purge tombstones still suppress intentionally erased SMS.
     */
    public synchronized int resetProviderUploadReceiptsForRestore(int maxPendingEvents){
        if(maxPendingEvents<0)throw new IllegalArgumentException("Negative pending-event limit");
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            // Admission and receipt deletion share the same database transaction
            // and store monitor, so queue writers cannot invalidate the limit.
            try(Cursor count=db.rawQuery("SELECT COUNT(*) FROM events",null)){
                if(count.moveToFirst()&&count.getInt(0)>maxPendingEvents)return -1;
            }
            int deleted=db.delete("uploaded_event_ids","id LIKE ?",
                new String[]{"sms-provider-%"});
            db.setTransactionSuccessful();
            return deleted;
        }finally{db.endTransaction();}
    }

    public synchronized int uploadedEventCount(){try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM uploaded_event_ids",null)){return c.moveToFirst()?c.getInt(0):0;}}
    public synchronized int pendingEventCount(){try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM events",null)){return c.moveToFirst()?c.getInt(0):0;}}
    public synchronized int pendingCommandAckCount(){try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM command_acks",null)){return c.moveToFirst()?c.getInt(0):0;}}
    public synchronized long oldestPendingEventAt(){try(Cursor c=getReadableDatabase().rawQuery("SELECT MIN(created_at) FROM events",null)){return c.moveToFirst()&&!c.isNull(0)?c.getLong(0):0;}}
    public synchronized long oldestPendingAckAt(){try(Cursor c=getReadableDatabase().rawQuery("SELECT MIN(updated_at) FROM command_acks",null)){return c.moveToFirst()&&!c.isNull(0)?c.getLong(0):0;}}
    /** Metadata-only task preview: do not export event IDs, ciphertext, SMS body or addresses. */
    public synchronized JSONArray pendingEventTaskPreview(int max){
        JSONArray items=new JSONArray();
        try(Cursor cur=getReadableDatabase().query("events",new String[]{"kind","created_at"},
                null,null,null,null,"created_at ASC",String.valueOf(Math.max(1,Math.min(10,max))))){
            while(cur.moveToNext())items.put(new JSONObject().put("kind",cur.getString(0))
                    .put("queuedAt",cur.getLong(1)));
        }catch(Exception error){AppLogger.e(null,"LocalStore","Queue preview failed",error);}
        return items;
    }


    public boolean claimCommand(String id,String commandType){
        // All command claims share the side-effect lock before the store monitor
        // so a Node Key rotation cannot interleave with a claimed SMS dispatch.
        synchronized(NodeSideEffectLock.LOCK){
            synchronized(this){
                ContentValues v=new ContentValues();v.put("id",id);v.put("state","claimed");v.put("command_type",commandType);v.put("processed_at",System.currentTimeMillis()/1000);v.put("ack_confirmed",0);
                return getWritableDatabase().insertWithOnConflict("processed_commands",null,v,SQLiteDatabase.CONFLICT_IGNORE)!=-1;
            }
        }
    }
    public synchronized String commandState(String id){
        try(Cursor c=getReadableDatabase().query("processed_commands",new String[]{"state"},"id=?",new String[]{id},null,null,null)){return c.moveToFirst()?c.getString(0):null;}
    }
    public synchronized boolean isCommandAckConfirmed(String id,String state){
        if(id==null||state==null)return false;
        try(Cursor c=getReadableDatabase().query("processed_commands",new String[]{"state","ack_confirmed"},"id=?",new String[]{id},null,null,null)){
            return c.moveToFirst()&&c.getInt(1)==1&&state.equals(c.getString(0));
        }
    }
    public synchronized boolean commandAckConfirmed(String id,String state){return isCommandAckConfirmed(id,state);}
    public synchronized boolean hasPendingCommandAck(String id,String state){
        try(Cursor c=getReadableDatabase().query("command_acks",new String[]{"state"},"command_id=? AND state=?",new String[]{id,state},null,null,null)){
            return c.moveToFirst();
        }
    }
    public synchronized void finishCommand(String id,String state){
        String current=commandState(id);
        if(!CommandStatePolicy.accepts(current,state))return;
        ContentValues v=new ContentValues();v.put("state",state);v.put("processed_at",System.currentTimeMillis()/1000);
        if(current==null||!current.equals(state))v.put("ack_confirmed",0);
        getWritableDatabase().update("processed_commands",v,"id=?",new String[]{id});
        // Keep stale claimed rows for recoverStaleClaims(); they carry an unresolved
        // side effect that must become outcome_unknown instead of disappearing.
        getWritableDatabase().execSQL("DELETE FROM processed_commands WHERE processed_at < ? AND state <> 'claimed'",new Object[]{System.currentTimeMillis()/1000-30L*86400});
    }
    public synchronized void queueCommandAck(String id,String state,JSONObject result){
        if(!NodeCommandIdPolicy.mayQueueRelayAck(id))return; // P2P/local app sends have no Relay command row.
        if(!state.equals(commandState(id)))return;
        if(isCommandAckConfirmed(id,state))return;
        try(Cursor c=getReadableDatabase().query("command_acks",new String[]{"state"},"command_id=?",new String[]{id},null,null,null)){
            if(c.moveToFirst()){
                String pending=c.getString(0);
                // Keep existing details for duplicate ACKs; never replace a later result.
                if(pending.equals(state)||!CommandStatePolicy.accepts(pending,state))return;
            }
        }
        ContentValues v=new ContentValues();v.put("command_id",id);v.put("state",state);v.put("result_json",result==null?"{}":result.toString());v.put("updated_at",System.currentTimeMillis()/1000);
        getWritableDatabase().insertWithOnConflict("command_acks",null,v,SQLiteDatabase.CONFLICT_REPLACE);
    }
    /** State and durable ACK advance together, even when callbacks race or the process dies. */
    public synchronized void finishCommandAndQueueAck(String id,String state,JSONObject result){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            if(CommandStatePolicy.accepts(commandState(id),state)){
                finishCommand(id,state);
                if(!isCommandAckConfirmed(id,state))queueCommandAck(id,state,result);
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    public synchronized List<JSONObject> pendingCommandAcks(int limit)throws Exception{
        List<JSONObject> out=new ArrayList<>();
        try(Cursor c=getReadableDatabase().query("command_acks",null,null,null,null,null,"updated_at ASC",String.valueOf(limit))){
            while(c.moveToNext())out.add(new JSONObject().put("commandId",c.getString(c.getColumnIndexOrThrow("command_id"))).put("state",c.getString(c.getColumnIndexOrThrow("state"))).put("result",new JSONObject(c.getString(c.getColumnIndexOrThrow("result_json")))));
        }
        return out;
    }
    /** Durably confirms upload and removes the pending ACK in one transaction. */
    public synchronized void markCommandAckSent(String id,String state){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            db.delete("command_acks","command_id=? AND state=?",new String[]{id,state});
            ContentValues v=new ContentValues();v.put("ack_confirmed",1);
            db.update("processed_commands",v,"id=? AND state=?",new String[]{id,state});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }

    // -- pending SMS staging and reconciliation ---------------------------------
    private void insertPendingSms(String commandId,String providerUri,int totalParts,JSONObject eventCipher,int subId,String stage,long providerInsertedAt,long dispatchStartedAt){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            long now=System.currentTimeMillis()/1000;
            ContentValues v=new ContentValues();v.put("command_id",commandId);v.put("provider_uri",providerUri);
            v.put("total_parts",Math.max(1,totalParts));v.put("event_cipher_json",eventCipher.toString());
            v.put("sub_id",subId);v.put("created_at",now);v.put("stage",stage);
            v.put("provider_inserted_at",providerInsertedAt);v.put("dispatch_started_at",dispatchStartedAt);
            if(db.insertWithOnConflict("pending_sms",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1)
                throw new IllegalStateException("Pending SMS could not be durably stored");
            db.delete("sms_part_status","command_id=?",new String[]{commandId});
            for(int i=0;i<Math.max(1,totalParts);i++){
                ContentValues p=new ContentValues();p.put("command_id",commandId);p.put("part_index",i);p.put("updated_at",now);
                db.insertOrThrow("sms_part_status",null,p);
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }

    /** Durable pre-dispatch record written before any SMS Provider OUTBOX insertion. */
    public synchronized void beginPendingSms(String commandId,String provisionalProviderUri,int totalParts,JSONObject eventCipher,int subId){
        String uri=provisionalProviderUri==null||provisionalProviderUri.isBlank()
            ?"pending://"+commandId:provisionalProviderUri;
        insertPendingSms(commandId,uri,totalParts,eventCipher,subId,"pre_dispatch",0,0);
    }

    public synchronized void createPendingSms(String commandId,String providerUri,int totalParts,JSONObject eventCipher,int subId){
        long now=System.currentTimeMillis()/1000;
        insertPendingSms(commandId,providerUri==null?"":providerUri,totalParts,eventCipher,subId,"dispatched",
            providerUri!=null&&!providerUri.isBlank()?now:0,now);
    }

    public synchronized void markPendingProviderInserted(String commandId,String providerUri,JSONObject updatedEventCipher){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            ContentValues v=new ContentValues();v.put("provider_uri",providerUri);
            v.put("provider_inserted_at",System.currentTimeMillis()/1000);v.put("stage","provider_inserted");
            if(updatedEventCipher!=null)v.put("event_cipher_json",updatedEventCipher.toString());
            int rows=db.update("pending_sms",v,"command_id=?",new String[]{commandId});
            if(rows!=1)throw new IllegalStateException("Pending SMS staging record missing");
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }

    public synchronized void markPendingDispatchStarted(String commandId){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            ContentValues v=new ContentValues();v.put("dispatch_started_at",System.currentTimeMillis()/1000);v.put("stage","dispatched");
            int rows=db.update("pending_sms",v,"command_id=? AND dispatch_started_at=0",new String[]{commandId});
            if(rows==0){
                try(Cursor c=db.query("pending_sms",new String[]{"command_id"},"command_id=?",new String[]{commandId},null,null,null)){
                    if(!c.moveToFirst())throw new IllegalStateException("Pending SMS staging record missing");
                }
            }
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }

    public static final class PendingStatus {
        public final boolean exists,complete,sentComplete,failed,delivered,deliveryFailed;
        public final String providerUri,stage;
        public final JSONObject eventCipher;
        public final int subId,totalParts,sentOk,sentFail,deliveryOk,deliveryFail;
        public final long createdAt,providerInsertedAt,dispatchStartedAt;
        public final Integer sentResultCode,deliveryResultCode;
        PendingStatus(boolean e,boolean c,boolean sc,boolean f,boolean d,boolean df,String u,String st,JSONObject x,
                      int s,int t,int so,int sf,int dok,int dfail,long created,long pi,long ds,Integer src,Integer drc){
            exists=e;complete=c;sentComplete=sc;failed=f;delivered=d;deliveryFailed=df;providerUri=u;stage=st;eventCipher=x;
            subId=s;totalParts=t;sentOk=so;sentFail=sf;deliveryOk=dok;deliveryFail=dfail;
            createdAt=created;providerInsertedAt=pi;dispatchStartedAt=ds;sentResultCode=src;deliveryResultCode=drc;
        }
    }

    private void ensurePartRows(SQLiteDatabase db,String id,int total){
        for(int i=0;i<Math.max(1,total);i++){
            ContentValues p=new ContentValues();p.put("command_id",id);p.put("part_index",i);p.put("updated_at",System.currentTimeMillis()/1000);
            db.insertWithOnConflict("sms_part_status",null,p,SQLiteDatabase.CONFLICT_IGNORE);
        }
    }

    private PendingStatus status(String id)throws Exception{
        SQLiteDatabase db=getReadableDatabase();
        String providerUri,stage;JSONObject eventCipher;int subId,total;long created,providerInsertedAt,dispatchStartedAt;
        try(Cursor c=db.query("pending_sms",null,"command_id=?",new String[]{id},null,null,null)){
            if(!c.moveToFirst())return new PendingStatus(false,false,false,false,false,false,"","",null,-1,0,0,0,0,0,0,0,0,null,null);
            providerUri=c.getString(c.getColumnIndexOrThrow("provider_uri"));
            eventCipher=new JSONObject(c.getString(c.getColumnIndexOrThrow("event_cipher_json")));
            subId=c.getInt(c.getColumnIndexOrThrow("sub_id"));
            total=Math.max(1,c.getInt(c.getColumnIndexOrThrow("total_parts")));
            created=c.getLong(c.getColumnIndexOrThrow("created_at"));
            stage=c.getString(c.getColumnIndexOrThrow("stage"));
            providerInsertedAt=c.getLong(c.getColumnIndexOrThrow("provider_inserted_at"));
            dispatchStartedAt=c.getLong(c.getColumnIndexOrThrow("dispatch_started_at"));
        }
        ensurePartRows(getWritableDatabase(),id,total);
        int sentOk=0,sentFail=0,deliveryOk=0,deliveryFail=0;
        Integer sentResultCode=null,deliveryResultCode=null;
        try(Cursor c=db.rawQuery("SELECT COALESCE(SUM(CASE WHEN sent_state=1 THEN 1 ELSE 0 END),0),COALESCE(SUM(CASE WHEN sent_state=2 THEN 1 ELSE 0 END),0),COALESCE(SUM(CASE WHEN delivery_state=1 THEN 1 ELSE 0 END),0),COALESCE(SUM(CASE WHEN delivery_state=2 THEN 1 ELSE 0 END),0),MAX(sent_result_code),MAX(delivery_result_code) FROM sms_part_status WHERE command_id=?",new String[]{id})){
            if(c.moveToFirst()){
                sentOk=c.getInt(0);sentFail=c.getInt(1);deliveryOk=c.getInt(2);deliveryFail=c.getInt(3);
                if(!c.isNull(4))sentResultCode=c.getInt(4);
                if(!c.isNull(5))deliveryResultCode=c.getInt(5);
            }
        }
        if(sentFail>0){
            try(Cursor c=db.rawQuery("SELECT sent_result_code FROM sms_part_status WHERE command_id=? AND sent_state=2 AND sent_result_code IS NOT NULL LIMIT 1",new String[]{id})){
                if(c.moveToFirst())sentResultCode=c.getInt(0);
            }
        }
        if(deliveryFail>0){
            try(Cursor c=db.rawQuery("SELECT delivery_result_code FROM sms_part_status WHERE command_id=? AND delivery_state=2 AND delivery_result_code IS NOT NULL LIMIT 1",new String[]{id})){
                if(c.moveToFirst())deliveryResultCode=c.getInt(0);
            }
        }
        boolean sendFailed=sentFail>0;
        boolean deliveryFailed=deliveryFail>0;
        boolean sentComplete=(sentOk+sentFail)>=total;
        boolean delivered=deliveryOk>=total&&!sendFailed&&!deliveryFailed;
        return new PendingStatus(true,sentComplete||sendFailed,sentComplete,sendFailed||deliveryFailed,delivered,deliveryFailed,
            providerUri,stage,eventCipher,subId,total,sentOk,sentFail,deliveryOk,deliveryFail,
            created,providerInsertedAt,dispatchStartedAt,sentResultCode,deliveryResultCode);
    }

    public synchronized PendingStatus pendingStatus(String id)throws Exception{return status(id);}

    public synchronized PendingStatus recordSentPart(String id,int partIndex,boolean ok,int resultCode)throws Exception{
        PendingStatus current=status(id);if(!current.exists)return current;
        if(partIndex<0||partIndex>=current.totalParts)return current;
        ContentValues v=new ContentValues();v.put("sent_state",ok?1:2);v.put("sent_result_code",resultCode);v.put("updated_at",System.currentTimeMillis()/1000);
        // Only an undecided part can accept its first SENT result. Duplicate or
        // late broadcasts must never overwrite an earlier failure/success.
        getWritableDatabase().update("sms_part_status",v,"command_id=? AND part_index=? AND sent_state=0",new String[]{id,String.valueOf(partIndex)});
        return status(id);
    }

    public synchronized PendingStatus recordDeliveredPart(String id,int partIndex,boolean ok,int resultCode)throws Exception{
        PendingStatus current=status(id);if(!current.exists)return current;
        if(partIndex<0||partIndex>=current.totalParts)return current;
        ContentValues v=new ContentValues();v.put("delivery_state",ok?1:2);v.put("delivery_result_code",resultCode);v.put("updated_at",System.currentTimeMillis()/1000);
        // Only an undecided part can accept its final delivery result.
        // Duplicate/late broadcasts cannot overwrite a confirmed part.
        getWritableDatabase().update("sms_part_status",v,"command_id=? AND part_index=? AND delivery_state=0",new String[]{id,String.valueOf(partIndex)});
        return status(id);
    }

    public synchronized void removePendingSms(String id){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{db.delete("sms_part_status","command_id=?",new String[]{id});db.delete("pending_sms","command_id=?",new String[]{id});db.setTransactionSuccessful();}finally{db.endTransaction();}
    }

    public synchronized List<String> pendingSmsIds(){
        List<String> ids=new ArrayList<>();
        try(Cursor c=getReadableDatabase().query("pending_sms",new String[]{"command_id"},null,null,null,null,"created_at ASC")){
            while(c.moveToNext())ids.add(c.getString(0));
        }
        return ids;
    }

    /**
     * Non-destructive compatibility helper. PendingSmsReconciler must advance
     * complete rows to sent/delivered/failed/outcome_unknown before removal.
     */
    public synchronized List<String> expireStalePendingSms(long ageSeconds){
        long cutoff=System.currentTimeMillis()/1000-Math.max(3600,ageSeconds);List<String> stale=new ArrayList<>();
        try(Cursor c=getReadableDatabase().query("pending_sms",new String[]{"command_id"},"created_at<?",new String[]{String.valueOf(cutoff)},null,null,null)){while(c.moveToNext())stale.add(c.getString(0));}
        return stale;
    }

    public synchronized int pendingSmsCount(){try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM pending_sms",null)){return c.moveToFirst()?c.getInt(0):0;}}
    public synchronized boolean hasPendingSms(String id){
        try(Cursor c=getReadableDatabase().query("pending_sms",new String[]{"command_id"},"command_id=?",new String[]{id},null,null,null)){return c.moveToFirst();}
    }
    public synchronized boolean hasInFlightSmsSend(){
        try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM processed_commands WHERE state='claimed' AND command_type='sms.send'",null)){
            return c.moveToFirst()&&c.getInt(0)>0;
        }
    }
    public synchronized boolean hasStaleClaims(long ageSeconds){
        long cutoff=System.currentTimeMillis()/1000-Math.max(1,ageSeconds);
        try(Cursor c=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM processed_commands WHERE state='claimed' AND processed_at<?",new String[]{String.valueOf(cutoff)})){
            return c.moveToFirst()&&c.getInt(0)>0;
        }
    }

    public void recoverStaleClaims(){recoverStaleClaims(context);}
    public void recoverStaleClaims(Context c){
        synchronized(NodeSideEffectLock.LOCK){
            synchronized(this){
                long cutoff=System.currentTimeMillis()/1000-120;
                SQLiteDatabase db=getWritableDatabase();
                List<String[]> rows=new ArrayList<>();
                try(Cursor cur=db.query("processed_commands",new String[]{"id","command_type"},"state='claimed' AND processed_at<?",new String[]{String.valueOf(cutoff)},null,null,null)){
                    while(cur.moveToNext())rows.add(new String[]{cur.getString(0),cur.getString(1)});
                }
                for(String[] row:rows){
                    String id=row[0],type=row[1]==null?"":row[1];
                    if("sms.send".equals(type)){
                        if(hasPendingSms(id))continue; // PendingSmsReconciler owns this row.
                        if(NodeCommandIdPolicy.isP2p(id)||NodeCommandIdPolicy.isLocalApp(id)){
                            // p2p-/local-/respond- never become Relay "submitted".
                            finishCommand(id,"outcome_unknown");
                        }else{
                            JSONObject reason=new JSONObject();
                            try{reason.put("reason","interrupted_send_unknown").put("state","outcome_unknown");}catch(Exception ignored){}
                            finishCommandAndQueueAck(id,"outcome_unknown",reason);
                        }
                    }else if("node.rotate_key".equals(type)){
                        recoverStaleKeyRotation(c,id);
                    }else if(NodeCommandIdPolicy.isLocalOnly(id)){
                        finishCommand(id,"outcome_unknown");
                    }else if("ota.install".equals(type)||"ota.cancel".equals(type)){
                        JSONObject reason=new JSONObject();
                        try{reason.put("reason","operation_interrupted");}catch(Exception ignored){}
                        finishCommandAndQueueAck(id,"failed",reason);
                    }else{
                        // Legacy idempotent Relay commands may be redelivered by the server.
                        db.delete("processed_commands","id=? AND state='claimed'",new String[]{id});
                    }
                }
            }
        }
    }

    private void recoverStaleKeyRotation(Context c,String id){
        JSONObject evidence=nodeKeyRotationEvidence(id);
        JSONObject result=new JSONObject();
        try{
            if(evidence==null){
                result.put("reason","key_rotation_not_prepared");
                finishCommandAndQueueAck(id,"failed",result);
                return;
            }
            String target=evidence.optString("targetKeyId","");
            String previous=evidence.optString("previousKeyId","");
            result.put("keyId",target).put("recovered",true);
            if(c!=null){
                String current=new AgentConfig(c).nodeKeyId();
                if(!target.isBlank()&&target.equals(current)){
                    recordNodeKeyRotationResult(id,"recovered","succeeded","recovered_after_restart");
                    result.put("rotated",true);
                    finishCommandAndQueueAck(id,"succeeded",result);
                }else if(previous.isBlank()||previous.equals(current)){
                    recordNodeKeyRotationResult(id,"failed","failed","interrupted_before_apply");
                    result.put("reason","key_rotation_interrupted");
                    finishCommandAndQueueAck(id,"failed",result);
                }else{
                    recordNodeKeyRotationResult(id,"unknown","outcome_unknown","key_state_ambiguous");
                    result.put("reason","key_rotation_outcome_unknown");
                    finishCommandAndQueueAck(id,"outcome_unknown",result);
                }
            }else{
                recordNodeKeyRotationResult(id,"unknown","outcome_unknown","key_state_requires_context");
                result.put("reason","key_rotation_outcome_unknown");
                finishCommandAndQueueAck(id,"outcome_unknown",result);
            }
        }catch(Exception error){AppLogger.e(c,"LocalStore","Stale key rotation recovery failed",error);}
    }

    // -- durable Node Key rotation evidence (metadata only) ---------------------
    public synchronized void recordNodeKeyRotationPrepared(String commandId,String targetKeyId,String previousKeyId){
        long now=System.currentTimeMillis()/1000;
        ContentValues v=new ContentValues();v.put("command_id",commandId);v.put("target_key_id",targetKeyId==null?"":targetKeyId);
        v.put("previous_key_id",previousKeyId==null?"":previousKeyId);v.put("stage","prepared");v.put("result","");
        v.put("error","");v.put("created_at",now);v.put("updated_at",now);
        if(getWritableDatabase().insertWithOnConflict("node_key_rotations",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1)
            throw new IllegalStateException("Unable to persist node key rotation evidence");
        pruneKeyRotations();
    }

    public synchronized void recordNodeKeyRotationResult(String commandId,String stage,String result,String error){
        ContentValues v=new ContentValues();v.put("stage",stage==null?"":stage);v.put("result",result==null?"":result);
        v.put("error",error==null?"":error);v.put("updated_at",System.currentTimeMillis()/1000);
        getWritableDatabase().update("node_key_rotations",v,"command_id=?",new String[]{commandId});
        pruneKeyRotations();
    }

    private void pruneKeyRotations(){
        try{
            getWritableDatabase().execSQL("DELETE FROM node_key_rotations WHERE command_id NOT IN (SELECT command_id FROM node_key_rotations ORDER BY updated_at DESC LIMIT 500)");
        }catch(Exception ignored){}
    }

    public synchronized JSONObject nodeKeyRotationEvidence(String commandId){
        try(Cursor c=getReadableDatabase().query("node_key_rotations",null,"command_id=?",new String[]{commandId},null,null,null)){
            if(c.moveToFirst()){
                return new JSONObject()
                    .put("commandId",c.getString(c.getColumnIndexOrThrow("command_id")))
                    .put("targetKeyId",c.getString(c.getColumnIndexOrThrow("target_key_id")))
                    .put("previousKeyId",c.getString(c.getColumnIndexOrThrow("previous_key_id")))
                    .put("stage",c.getString(c.getColumnIndexOrThrow("stage")))
                    .put("result",c.getString(c.getColumnIndexOrThrow("result")))
                    .put("error",c.getString(c.getColumnIndexOrThrow("error")))
                    .put("createdAt",c.getLong(c.getColumnIndexOrThrow("created_at")))
                    .put("updatedAt",c.getLong(c.getColumnIndexOrThrow("updated_at")));
            }
        }catch(Exception ignored){}
        return null;
    }

    // -- reset tombstones (metadata only) --------------------------------------
    public synchronized JSONObject recordResetTombstones(String resetId,int max)throws Exception{
        int limit=Math.max(1,Math.min(500,max));
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            long now=System.currentTimeMillis()/1000;
            int pendingSms=0,commands=0,acks=0,recorded=0;
            try(Cursor cur=db.query("pending_sms",new String[]{"command_id","provider_uri","total_parts","stage","created_at"},null,null,null,null,null)){
                while(cur.moveToNext()){
                    String id=cur.getString(0);
                    if(!NodeCommandIdPolicy.isRelay(id))continue;
                    pendingSms++;
                    JSONObject meta=new JSONObject();
                    meta.put("reason","enrollment_reset").put("state","outcome_unknown").put("commandType","sms.send")
                        .put("resetId",resetId).put("totalParts",cur.getInt(2)).put("stage",cur.getString(3))
                        .put("originalCreatedAt",cur.getLong(4));
                    int so=0,sf=0,dok=0,dfail=0;
                    try(Cursor parts=db.rawQuery("SELECT COALESCE(SUM(CASE WHEN sent_state=1 THEN 1 ELSE 0 END),0),COALESCE(SUM(CASE WHEN sent_state=2 THEN 1 ELSE 0 END),0),COALESCE(SUM(CASE WHEN delivery_state=1 THEN 1 ELSE 0 END),0),COALESCE(SUM(CASE WHEN delivery_state=2 THEN 1 ELSE 0 END),0) FROM sms_part_status WHERE command_id=?",new String[]{id})){
                        if(parts.moveToFirst()){so=parts.getInt(0);sf=parts.getInt(1);dok=parts.getInt(2);dfail=parts.getInt(3);}
                    }
                    meta.put("sentOk",so).put("sentFail",sf).put("deliveryOk",dok).put("deliveryFail",dfail);
                    ContentValues v=new ContentValues();v.put("id","sms:"+resetId+":"+id);v.put("kind","sms.send");
                    v.put("outcome","outcome_unknown");v.put("metadata_json",meta.toString());v.put("created_at",now);
                    db.insertWithOnConflict("outcome_tombstones",null,v,SQLiteDatabase.CONFLICT_REPLACE);recorded++;
                }
            }
            try(Cursor cur=db.query("processed_commands",new String[]{"id","command_type","state"},null,null,null,null,null)){
                while(cur.moveToNext()){
                    String id=cur.getString(0);
                    if(!NodeCommandIdPolicy.isRelay(id))continue;
                    commands++;
                    String type=cur.getString(1),state=cur.getString(2);
                    JSONObject meta=new JSONObject().put("reason","enrollment_reset").put("state","outcome_unknown")
                        .put("priorState",state==null?"":state).put("commandType",type==null?"":type).put("resetId",resetId);
                    ContentValues v=new ContentValues();v.put("id","cmd:"+resetId+":"+id);v.put("kind",type==null?"":type);
                    v.put("outcome","outcome_unknown");v.put("metadata_json",meta.toString());v.put("created_at",now);
                    db.insertWithOnConflict("outcome_tombstones",null,v,SQLiteDatabase.CONFLICT_REPLACE);recorded++;
                }
            }
            try(Cursor cur=db.query("command_acks",new String[]{"command_id","state"},null,null,null,null,null)){
                while(cur.moveToNext()){
                    String id=cur.getString(0);
                    if(!NodeCommandIdPolicy.isRelay(id))continue;
                    acks++;
                    JSONObject meta=new JSONObject().put("reason","enrollment_reset").put("state","outcome_unknown")
                        .put("priorState",cur.getString(1)==null?"":cur.getString(1)).put("resetId",resetId);
                    ContentValues v=new ContentValues();v.put("id","ack:"+resetId+":"+id);v.put("kind","command_ack");
                    v.put("outcome","outcome_unknown");v.put("metadata_json",meta.toString());v.put("created_at",now);
                    db.insertWithOnConflict("outcome_tombstones",null,v,SQLiteDatabase.CONFLICT_REPLACE);recorded++;
                }
            }
            db.execSQL("DELETE FROM outcome_tombstones WHERE id NOT IN (SELECT id FROM outcome_tombstones ORDER BY created_at DESC, id DESC LIMIT "+limit+")");
            int total=0;
            try(Cursor count=db.rawQuery("SELECT COUNT(*) FROM outcome_tombstones",null)){if(count.moveToFirst())total=count.getInt(0);}
            JSONObject out=new JSONObject().put("resetId",resetId).put("pendingSms",pendingSms)
                .put("relayCommands",commands).put("pendingAcks",acks).put("recorded",recorded)
                .put("bounded",limit).put("total",total).put("state","outcome_unknown");
            db.setTransactionSuccessful();
            return out;
        }finally{db.endTransaction();}
    }

    public synchronized List<JSONObject> outcomeTombstones(int limit)throws Exception{
        List<JSONObject> out=new ArrayList<>();
        try(Cursor c=getReadableDatabase().query("outcome_tombstones",null,null,null,null,null,"created_at DESC, id DESC",String.valueOf(Math.max(1,limit)))){
            while(c.moveToNext()){
                out.add(new JSONObject()
                    .put("id",c.getString(c.getColumnIndexOrThrow("id")))
                    .put("kind",c.getString(c.getColumnIndexOrThrow("kind")))
                    .put("outcome",c.getString(c.getColumnIndexOrThrow("outcome")))
                    .put("metadata",new JSONObject(c.getString(c.getColumnIndexOrThrow("metadata_json"))))
                    .put("createdAt",c.getLong(c.getColumnIndexOrThrow("created_at"))));
            }
        }
        return out;
    }

    public synchronized void resetForReenrollment(){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            db.delete("events",null,null);db.delete("uploaded_event_ids",null,null);db.delete("processed_commands","id NOT LIKE ?",new String[]{"p2p-%"});db.delete("command_acks",null,null);
            // Local Android sends outlive a Relay reset. Keep their radio callbacks
            // and independent local envelope; remove only the old Relay's sends.
            db.delete("pending_sms","command_id NOT LIKE 'local-%' AND command_id NOT LIKE 'respond-%' AND command_id NOT LIKE 'p2p-%'",null);
            db.delete("sms_part_status","command_id NOT IN (SELECT command_id FROM pending_sms)",null);
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
}
