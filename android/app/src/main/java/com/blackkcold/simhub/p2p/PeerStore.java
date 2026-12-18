package com.blackkcold.simhub.p2p;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import android.security.keystore.*;
import com.blackkcold.simhub.OperationContract;
import com.blackkcold.simhub.PeerInboxCache;
import com.blackkcold.simhub.SecretStore;
import org.json.*;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Entirely separate from AgentConfig, ControllerProfiles, enrollment and Global Vault. */
public final class PeerStore extends SQLiteOpenHelper {
    private static PeerStore INSTANCE;
    private final Context context;
    private static final String IDENTITY="simhub-p2p-identity-v1";
    private static final int DB_VERSION=4;
    private static final int MAX_RECEIPTS_PER_PEER=4096;
    private static final int MAX_RECEIPTS_TOTAL=8192;
    private static final long RECEIPT_RETENTION_SECONDS=30L*86400L;
    // Only active publications have entries. This is per-peer coordination;
    // network I/O never holds the global store monitor.
    private final java.util.Map<String,Integer> publications=new java.util.HashMap<>();
    public static synchronized PeerStore get(Context c){
        if(INSTANCE==null){
            INSTANCE=new PeerStore(c.getApplicationContext());
            INSTANCE.runStartupMaintenance();
        }
        return INSTANCE;
    }
    private PeerStore(Context c){super(c,"simhub-peers-v1.db",null,DB_VERSION);context=c;setWriteAheadLoggingEnabled(true);}
    public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE peers(id TEXT PRIMARY KEY,profile TEXT NOT NULL)");
        db.execSQL("CREATE TABLE receipts(peer TEXT NOT NULL,id TEXT NOT NULL,digest TEXT NOT NULL,result TEXT,state TEXT NOT NULL,created INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(peer,id))");
        createEvents(db);
        createLiteOutbox(db);
        createCommandMap(db);
        createMaintenance(db);
        db.execSQL("CREATE TABLE outbox(peer TEXT NOT NULL,id TEXT NOT NULL,cipher TEXT NOT NULL,expires INTEGER NOT NULL,PRIMARY KEY(peer,id))");
    }
    public void onUpgrade(SQLiteDatabase db,int a,int b){
        if(a<2)createEvents(db);
        if(a<3)createLiteOutbox(db);
        if(a<4){
            createCommandMap(db);
            createMaintenance(db);
            try{
                db.execSQL("ALTER TABLE receipts ADD COLUMN created INTEGER NOT NULL DEFAULT 0");
            }catch(SQLiteException already){/* idempotent upgrade if column already exists */}
            // Backfill even when a prior interrupted upgrade already added the
            // column but left legacy rows at zero.
            try{
                long now=System.currentTimeMillis()/1000;
                db.execSQL("UPDATE receipts SET created=? WHERE created=0",new Object[]{now});
            }catch(SQLiteException ignored){/* best effort on a partially migrated table */}
        }
    }
    private static void createLiteOutbox(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS lite_outbox(peer TEXT NOT NULL,id TEXT NOT NULL,digest TEXT NOT NULL,expires INTEGER NOT NULL,frame TEXT NOT NULL,PRIMARY KEY(peer,id))");
        db.execSQL("CREATE INDEX IF NOT EXISTS lite_outbox_expiry ON lite_outbox(expires)");
    }
    private static void createEvents(SQLiteDatabase db){db.execSQL("CREATE TABLE IF NOT EXISTS peer_events(seq INTEGER PRIMARY KEY AUTOINCREMENT,peer TEXT NOT NULL,event TEXT NOT NULL,kind TEXT NOT NULL,cipher TEXT NOT NULL,occurred INTEGER NOT NULL,UNIQUE(peer,event))");}
    private static void createCommandMap(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS peer_command_map(peer TEXT NOT NULL,request_id TEXT NOT NULL,local_id TEXT NOT NULL,created INTEGER NOT NULL,updated INTEGER NOT NULL,PRIMARY KEY(peer,request_id))");
        db.execSQL("CREATE INDEX IF NOT EXISTS peer_command_map_local ON peer_command_map(local_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS peer_command_map_updated ON peer_command_map(updated)");
    }
    private static void createMaintenance(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS pending_ids(peer TEXT NOT NULL,name TEXT NOT NULL,value TEXT NOT NULL,created INTEGER NOT NULL,PRIMARY KEY(peer,name))");
        db.execSQL("CREATE TABLE IF NOT EXISTS publication_drains(peer TEXT PRIMARY KEY,reason TEXT NOT NULL,requested_at INTEGER NOT NULL)");
    }

    public synchronized KeyPair identity()throws Exception{
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        if(!ks.containsAlias(IDENTITY)){
            KeyPairGenerator g=KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC,"AndroidKeyStore");
            g.initialize(new KeyGenParameterSpec.Builder(IDENTITY,KeyProperties.PURPOSE_SIGN|KeyProperties.PURPOSE_VERIFY).setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256).build());g.generateKeyPair();
        }
        return new KeyPair(ks.getCertificate(IDENTITY).getPublicKey(),(PrivateKey)ks.getKey(IDENTITY,null));
    }
    public String publicKey()throws Exception{return PeerCrypto.b64(identity().getPublic().getEncoded());}
    public String myId()throws Exception{return PeerCrypto.digest(identity().getPublic().getEncoded());}
    public synchronized void save(JSONObject p,byte[] key)throws Exception{
        String id=p.getString("id");if(!id.equals(PeerCrypto.digest(PeerCrypto.publicKey(p.getString("publicKey")).getEncoded())))throw new SecurityException("peer_id_mismatch");
        if(publications.getOrDefault(id,0)>0)recordDrain(id,"re-pair");
        try{awaitPublications(id);}finally{if(publications.getOrDefault(id,0)<=0)clearDrain(id);}
        try(Cursor existing=getReadableDatabase().rawQuery("SELECT profile FROM peers WHERE id=?",new String[]{id})){if(existing.moveToFirst()&&!"REVOKED".equals(new JSONObject(existing.getString(0)).optString("pairState")))throw new SecurityException("peer_already_known");}
        // A re-pair must not be able to restore an old inbox/cache/receipt snapshot.
        sweepPeerLocalState(id,"re-pair");
        new SecretStore(context).putBytes("p2p.content."+id,key);
        ContentValues v=new ContentValues();v.put("id",id);v.put("profile",p.toString());if(getWritableDatabase().insertWithOnConflict("peers",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1)throw new IllegalStateException("peer_profile_not_durable");
        clearDrain(id);
    }
    public synchronized JSONObject peer(String id)throws Exception{try(Cursor c=getReadableDatabase().rawQuery("SELECT profile FROM peers WHERE id=?",new String[]{id})){if(!c.moveToFirst())throw new SecurityException("peer_not_authorized");return new JSONObject(c.getString(0));}}
    public synchronized JSONArray list(){JSONArray a=new JSONArray();try(Cursor c=getReadableDatabase().rawQuery("SELECT profile FROM peers ORDER BY id",null)){while(c.moveToNext())try{a.put(new JSONObject(c.getString(0)));}catch(Exception e){throw new IllegalStateException(e);}}return a;}
    public synchronized void update(JSONObject p)throws Exception{JSONObject previous=peer(p.getString("id"));if("REVOKED".equals(previous.optString("pairState"))&&!"REVOKED".equals(p.optString("pairState")))throw new SecurityException("peer_revoked");for(String field:List.of("publicKey","localRole","permissions","protocolVersion","grantsToRemote","grantsFromRemote"))if(!previous.optString(field).equals(p.optString(field)))throw new SecurityException("immutable_peer_grant");ContentValues v=new ContentValues();v.put("profile",p.toString());if(getWritableDatabase().update("peers",v,"id=?",new String[]{p.getString("id")})!=1)throw new SecurityException("peer_not_authorized");}
    public byte[] key(String id)throws Exception{JSONObject p=peer(id);if("REVOKED".equals(p.optString("pairState")))throw new SecurityException("peer_revoked");byte[] key=new SecretStore(context).getBytes("p2p.content."+id);if(key==null||key.length!=32)throw new SecurityException("peer_key_unavailable");return key;}
    public synchronized void revoke(String id)throws Exception{
        JSONObject p=peer(id);p.put("pairState","REVOKED").put("activeTransport","OFFLINE");update(p);
        // Mark the durable drain before clearing/waiting so a process death or
        // timeout after 45s leaves recoverable state for startup maintenance.
        if(publications.getOrDefault(id,0)>0)recordDrain(id,"revoke");
        sweepPeerLocalState(id,"revoke");
        try{awaitPublications(id);}finally{if(publications.getOrDefault(id,0)<=0)clearDrain(id);}
    }
    /**
     * One centralized sweep used by local revoke, remote peer.revoke, startup
     * recovery and re-pair. It never touches the peer profile row itself.
     */
    private void sweepPeerLocalState(String id,String reason){
        SecretStore secrets=new SecretStore(context);
        safeRemove(secrets,"p2p.content."+id);
        safeRemove(secrets,"p2p.lastCommand."+id);
        sweepPendingIds(id);
        try{PeerInboxCache.INSTANCE.clear(context,id);}catch(Exception ignored){}
        try{RelayLiteMailbox.get(context).revokePeer(id);}catch(Exception ignored){}
        try{RelayLiteCache.get(context).revokePeer(id);}catch(Exception ignored){}
        SQLiteDatabase db=getWritableDatabase();
        db.delete("outbox","peer=?",new String[]{id});
        db.delete("peer_events","peer=?",new String[]{id});
        db.delete("lite_outbox","peer=?",new String[]{id});
        db.delete("receipts","peer=?",new String[]{id});
        db.delete("peer_command_map","peer=?",new String[]{id});
        db.delete("pending_ids","peer=?",new String[]{id});
        // Any legacy RelayLite preference names are also swept by cache.revokePeer;
        // keep this explicit in case a partially initialized cache throws.
        SharedPreferences prefs=context.getSharedPreferences("simhub_secret_store",Context.MODE_PRIVATE);
        SharedPreferences.Editor edit=prefs.edit();boolean changed=false;
        for(String name:new ArrayList<>(prefs.getAll().keySet())){
            if(name.startsWith("p2p.relayLite.sent."+id+".")||name.startsWith("p2p.relayLite.response."+id+".")||
                name.equals("p2p.inbox."+id)||name.equals("p2p.lastCommand."+id)||
                name.startsWith("p2p.pending."+id+".")){
                edit.remove(name);changed=true;
            }
        }
        if(changed&&!edit.commit())throw new IllegalStateException("peer_secret_sweep_failed");
    }
    private void safeRemove(SecretStore secrets,String name){
        try{secrets.remove(name);}catch(Exception ignored){/* already absent or keystore temporarily unavailable */}
    }
    /** Centralized startup sweep for revoked profiles and interrupted publication drains. */
    public synchronized int sweepRevokedPeers(){
        int swept=0;
        try(Cursor c=getReadableDatabase().rawQuery("SELECT id,profile FROM peers",null)){
            while(c.moveToNext()){
                try{
                    JSONObject profile=new JSONObject(c.getString(1));
                    if("REVOKED".equals(profile.optString("pairState"))){
                        sweepPeerLocalState(c.getString(0),"startup-revoke");swept++;
                    }
                }catch(Exception ignored){}
            }
        }catch(Exception ignored){}
        try(Cursor c=getReadableDatabase().rawQuery("SELECT peer,reason FROM publication_drains",null)){
            List<String[]> rows=new ArrayList<>();
            while(c.moveToNext())rows.add(new String[]{c.getString(0),c.getString(1)});
            c.close();
            for(String[] row:rows){
                try{
                    JSONObject profile=peer(row[0]);
                    if("REVOKED".equals(profile.optString("pairState")))sweepPeerLocalState(row[0],"startup-drain");
                }catch(SecurityException missing){sweepPeerLocalState(row[0],"startup-drain");}
                clearDrain(row[0]);
            }
        }catch(Exception ignored){}
        return swept;
    }
    private void runStartupMaintenance(){
        try{sweepRevokedPeers();}catch(Exception ignored){/* peer store remains usable; next revoke retries */}
    }
    private void recordDrain(String id,String reason){
        ContentValues v=new ContentValues();v.put("peer",id);v.put("reason",reason);v.put("requested_at",System.currentTimeMillis()/1000);
        try{getWritableDatabase().insertWithOnConflict("publication_drains",null,v,SQLiteDatabase.CONFLICT_REPLACE);}catch(Exception ignored){}
    }
    private void clearDrain(String id){
        try{getWritableDatabase().delete("publication_drains","peer=?",new String[]{id});}catch(Exception ignored){}
    }
    /** Read-only projection used by UI/tests; row is cleared once all publications close. */
    public synchronized JSONObject publicationDrain(String id){
        try(Cursor c=getReadableDatabase().rawQuery("SELECT reason,requested_at FROM publication_drains WHERE peer=?",new String[]{id})){
            if(!c.moveToFirst())return new JSONObject().put("pending",false);
            return new JSONObject().put("pending",true).put("peer",id)
                .put("reason",c.getString(0)).put("requestedAt",c.getLong(1));
        }catch(Exception error){
            try{return new JSONObject().put("pending",false);}catch(Exception impossible){return new JSONObject();}
        }
    }
    private void awaitPublications(String id)throws Exception{
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
        while(publications.getOrDefault(id,0)>0){
            long left=deadline-System.nanoTime();
            if(left<=0)throw new IllegalStateException("peer_publication_drain_pending");
            java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this,left);
        }
    }
    public final class Publication implements AutoCloseable {
        private final String peer;private boolean closed;
        private Publication(String peer){this.peer=peer;}
        @Override public void close(){
            synchronized(PeerStore.this){
                if(closed)return;closed=true;
                int remaining=publications.getOrDefault(peer,0)-1;
                if(remaining<=0){
                    publications.remove(peer);
                    // A durable drain marker may have been left by a timed-out
                    // revoke; the final publication closing completes it.
                    try{
                        JSONObject profile=peer(peer);
                        if("REVOKED".equals(profile.optString("pairState")))sweepPeerLocalState(peer,"drain-complete");
                    }catch(Exception ignored){}
                    clearDrain(peer);
                }else publications.put(peer,remaining);
                PeerStore.this.notifyAll();
            }
        }
    }
    public synchronized Publication beginPublication(String id,String generation)throws Exception{
        byte[] root=key(id);
        try{if(!PeerCrypto.digest(root).equals(generation))throw new SecurityException("peer_publication_generation_changed");}
        finally{java.util.Arrays.fill(root,(byte)0);}
        return beginPublication(id);
    }
    /** For a new request, acquire before preparing its frame and keep through publication. */
    public synchronized Publication beginPublication(String id)throws Exception{
        JSONObject profile=peer(id);
        if(!"ACTIVE".equals(profile.optString("pairState"))
            &&!(profile.optInt("protocolVersion",1)>=2&&"PENDING".equals(profile.optString("pairState"))))
            throw new SecurityException("peer_publication_revoked");
        publications.put(id,publications.getOrDefault(id,0)+1);
        return new Publication(id);
    }

    // ---- Peer request <-> local command mapping and receipt reconciliation ----
    public static String derivedLocalCommandId(String peer,String requestId)throws Exception{
        return "p2p-"+PeerCrypto.digest(PeerCrypto.utf8(peer+"|"+requestId));
    }
    public synchronized void linkLocalCommand(String peer,String requestId,String localId){
        long now=System.currentTimeMillis()/1000;
        ContentValues v=new ContentValues();v.put("peer",peer);v.put("request_id",requestId);v.put("local_id",localId);
        v.put("created",now);v.put("updated",now);
        try{getWritableDatabase().insertWithOnConflict("peer_command_map",null,v,SQLiteDatabase.CONFLICT_REPLACE);}catch(Exception ignored){}
    }
    private String mappedLocalId(String peer,String requestId){
        try(Cursor c=getReadableDatabase().rawQuery("SELECT local_id FROM peer_command_map WHERE peer=? AND request_id=?",new String[]{peer,requestId})){
            if(c.moveToFirst())return c.getString(0);
        }catch(Exception ignored){}
        try{
            String derived=derivedLocalCommandId(peer,requestId);
            // Only persist the deterministic mapping when the local command exists.
            String state=LocalStoreBridge.state(context,derived);
            if(state!=null){linkLocalCommand(peer,requestId,derived);return derived;}
        }catch(Exception ignored){}
        return null;
    }
    /**
     * Merge LocalStore evidence from SMS status callbacks into the peer receipt.
     * Returns the updated result, or null when no receipt exists. A local-only
     * "claimed" state is never promoted to a canonical server state.
     */
    public synchronized JSONObject reconcileLocalCommand(String peer,String requestId){
        try{
            String localId=mappedLocalId(peer,requestId);
            if(localId==null)return null;
            String localState=LocalStoreBridge.state(context,localId);
            if(localState==null)return null;
            try(Cursor c=getReadableDatabase().rawQuery("SELECT digest,result FROM receipts WHERE peer=? AND id=?",new String[]{peer,requestId})){
                if(!c.moveToFirst())return null;
                String raw=c.isNull(1)?null:c.getString(1);
                JSONObject result=raw==null?new JSONObject().put("state","indeterminate"):new JSONObject(raw);
                String current=result.optString("state","");
                boolean advance=false;
                if(!OperationContract.isCanonical(localState)){
                    // "claimed" and other local-only states remain local evidence.
                    return result;
                }
                if(!OperationContract.isCanonical(current)){
                    advance=true;
                }else{
                    String disposition=OperationContract.transitionDisposition(current,localState);
                    advance="accepted".equals(disposition);
                }
                if(advance){
                    result.put("state",localState).put("receiptState",localState).put("commandId",requestId);
                    if("failed".equals(localState)&&result.optString("reason").isBlank())
                        result.put("reason","receipt_failed");
                    ContentValues v=new ContentValues();v.put("result",result.toString());v.put("state",localState);
                    getWritableDatabase().update("receipts",v,"peer=? AND id=?",new String[]{peer,requestId});
                    ContentValues touch=new ContentValues();touch.put("updated",System.currentTimeMillis()/1000);
                    getWritableDatabase().update("peer_command_map",touch,"peer=? AND request_id=?",new String[]{peer,requestId});
                }
                return result;
            }
        }catch(Exception ignored){return null;}
    }
    public synchronized JSONObject reconcileReceipt(String peer,String requestId){
        JSONObject updated=reconcileLocalCommand(peer,requestId);
        if(updated!=null)return updated;
        try{return receipt(peer,requestId,null);}catch(Exception ignored){return null;}
    }
    private void pruneReceipts(SQLiteDatabase db,String peer,long now){
        long cutoff=now-RECEIPT_RETENTION_SECONDS;
        try{
            db.delete("receipts","peer=? AND created>0 AND created<? AND state NOT IN ('claimed','queued','dispatched')",
                new String[]{peer,String.valueOf(cutoff)});
            db.delete("receipts","created>0 AND created<? AND state NOT IN ('claimed','queued','dispatched')",
                new String[]{String.valueOf(cutoff)});
            db.delete("peer_command_map","updated<?",new String[]{String.valueOf(cutoff)});
        }catch(Exception ignored){}
        while(true){
            long count=0;
            try(Cursor c=db.rawQuery("SELECT count(*) FROM receipts WHERE peer=?",new String[]{peer})){
                if(c.moveToFirst())count=c.getLong(0);
            }
            if(count<MAX_RECEIPTS_PER_PEER)break;
            int removed=db.delete("receipts","rowid IN (SELECT rowid FROM receipts WHERE peer=? AND state NOT IN ('claimed','queued','dispatched') ORDER BY created ASC LIMIT 1)",new String[]{peer});
            if(removed<=0)break;
        }
        while(true){
            long total=0;
            try(Cursor c=db.rawQuery("SELECT count(*) FROM receipts",null)){
                if(c.moveToFirst())total=c.getLong(0);
            }
            if(total<MAX_RECEIPTS_TOTAL)break;
            int removed=db.delete("receipts","rowid IN (SELECT rowid FROM receipts WHERE state NOT IN ('claimed','queued','dispatched') ORDER BY created ASC LIMIT 1)",null);
            if(removed<=0)break;
        }
    }
    /** Atomic durable claim. A crash after dispatch remains 'indeterminate', never blindly resends. */
    public synchronized JSONObject receipt(String peer,String id,String digest)throws Exception{
        reconcileLocalCommand(peer,id);
        try{pruneReceipts(getWritableDatabase(),peer,System.currentTimeMillis()/1000);}catch(Exception ignored){}
        try(Cursor c=getReadableDatabase().rawQuery("SELECT digest,result FROM receipts WHERE peer=? AND id=?",new String[]{peer,id})){
            if(!c.moveToFirst())return null;
            if(digest!=null&&!digest.equals(c.getString(0)))throw new SecurityException("peer_request_id_reused");
            return c.isNull(1)?new JSONObject().put("state","indeterminate").put("reason","previous_dispatch_unconfirmed"):new JSONObject(c.getString(1));
        }
    }
    public synchronized JSONObject claim(String peer,String id,String digest)throws Exception{
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            JSONObject previous=receipt(peer,id,digest);if(previous!=null){db.setTransactionSuccessful();return previous;}
            long now=System.currentTimeMillis()/1000;
            pruneReceipts(db,peer,now);
            try(Cursor total=db.rawQuery("SELECT count(*) FROM receipts WHERE peer=?",new String[]{peer})){
                total.moveToFirst();if(total.getInt(0)>=MAX_RECEIPTS_PER_PEER)throw new SecurityException("peer_command_capacity");
            }
            ContentValues v=new ContentValues();v.put("peer",peer);v.put("id",id);v.put("digest",digest);v.put("state","claimed");v.put("created",now);
            if(db.insertWithOnConflict("receipts",null,v,SQLiteDatabase.CONFLICT_IGNORE)!=-1){db.setTransactionSuccessful();return null;}
            try(Cursor c=db.rawQuery("SELECT digest,result FROM receipts WHERE peer=? AND id=?",new String[]{peer,id})){
                if(!c.moveToFirst()||!digest.equals(c.getString(0)))throw new SecurityException("peer_request_id_reused");
                db.setTransactionSuccessful();
                return c.isNull(1)?new JSONObject().put("state","indeterminate").put("reason","previous_dispatch_unconfirmed"):new JSONObject(c.getString(1));
            }
        }finally{db.endTransaction();}
    }
    public synchronized void finish(String peer,String id,JSONObject result)throws Exception{ContentValues v=new ContentValues();v.put("result",result.toString());v.put("state",result.optString("state","succeeded"));if(getWritableDatabase().update("receipts",v,"peer=? AND id=?",new String[]{peer,id})!=1)throw new IllegalStateException("peer_receipt_missing");}
    public synchronized boolean event(String peer,String id,String kind,long occurred,JSONObject payload)throws Exception{
        try(Cursor check=getReadableDatabase().rawQuery("SELECT seq FROM peer_events WHERE peer=? AND event=?",new String[]{peer,id})){if(check.moveToFirst())return true;}
        try(Cursor count=getReadableDatabase().rawQuery("SELECT count(*) FROM peer_events WHERE peer=?",new String[]{peer})){count.moveToFirst();if(count.getInt(0)>=10000)return false;}
        byte[] key=key(peer),nonce=PeerCrypto.random(12);
        try{
            JSONObject cipher=new JSONObject().put("iv",PeerCrypto.b64(nonce)).put("ct",PeerCrypto.b64(PeerCrypto.crypt(true,key,nonce,"event|"+peer+"|"+id+"|"+kind,PeerCrypto.utf8(payload.toString()))));
            ContentValues values=new ContentValues();values.put("peer",peer);values.put("event",id);values.put("kind",kind);values.put("cipher",cipher.toString());values.put("occurred",occurred);getWritableDatabase().insertOrThrow("peer_events",null,values);return true;
        }finally{java.util.Arrays.fill(key,(byte)0);}
    }
    public synchronized JSONObject events(String peer,long after)throws Exception{
        return events(peer,after,100,300000);
    }
    public synchronized JSONObject events(String peer,long after,int requestedLimit,int requestedBytes)throws Exception{
        int limit=Math.max(1,Math.min(100,requestedLimit));
        int maxBytes=Math.max(16000,Math.min(300000,requestedBytes));
        JSONArray rows=new JSONArray();int bytes=0;byte[] key=key(peer);
        try(Cursor c=getReadableDatabase().rawQuery("SELECT seq,event,kind,cipher,occurred FROM peer_events WHERE peer=? AND seq>? ORDER BY seq LIMIT ?",new String[]{peer,String.valueOf(Math.max(0,after)),String.valueOf(limit)})){
            while(c.moveToNext()){
                JSONObject cipher=new JSONObject(c.getString(3));JSONObject payload=new JSONObject(new String(PeerCrypto.crypt(false,key,PeerCrypto.unb64(cipher.getString("iv")),"event|"+peer+"|"+c.getString(1)+"|"+c.getString(2),PeerCrypto.unb64(cipher.getString("ct"))),java.nio.charset.StandardCharsets.UTF_8));
                JSONObject row=new JSONObject().put("seq",c.getLong(0)).put("id",c.getString(1)).put("kind",c.getString(2)).put("occurred",c.getLong(4)).put("payload",payload);
                int size=PeerCrypto.utf8(row.toString()).length;if(bytes+size>maxBytes)break;bytes+=size;rows.put(row);
            }
        }finally{java.util.Arrays.fill(key,(byte)0);}
        return new JSONObject().put("state","succeeded").put("events",rows);
    }
    public synchronized void ackEvents(String peer,JSONArray sequences)throws Exception{
        if(sequences.length()>100)throw new SecurityException("too_many_event_acks");SQLiteDatabase db=getWritableDatabase();db.beginTransaction();try{for(int i=0;i<sequences.length();i++)db.delete("peer_events","peer=? AND seq=?",new String[]{peer,String.valueOf(sequences.getLong(i))});db.setTransactionSuccessful();}finally{db.endTransaction();}
    }
    /**
     * Retries MUST reuse the exact authenticated ciphertext and IV. Regenerating
     * an AEAD frame for the same logical id is not a valid idempotent retry.
     */
    public synchronized JSONObject liteOutbound(String peer,String id,JSONObject request,long expiry)throws Exception{
        long now=System.currentTimeMillis()/1000;
        if(expiry<=now||expiry>now+PeerOfflineProtocol.MAX_TTL_SECONDS)
            throw new SecurityException("relay_lite_expiry_invalid");
        String digest=PeerCrypto.digest(PeerCrypto.utf8(request.toString()));
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{
            db.delete("lite_outbox","expires<=?",new String[]{String.valueOf(now)});
            try(Cursor c=db.rawQuery("SELECT digest,expires,frame FROM lite_outbox WHERE peer=? AND id=?",
                new String[]{peer,id})){
                if(c.moveToFirst()){
                    if(!digest.equals(c.getString(0)))throw new SecurityException("relay_lite_request_id_reused");
                    if(c.getLong(1)<=now)throw new SecurityException("relay_lite_request_expired");
                    JSONObject saved=new JSONObject(c.getString(2));
                    db.setTransactionSuccessful();
                    return saved;
                }
            }
            try(Cursor count=db.rawQuery("SELECT COUNT(*) FROM lite_outbox WHERE peer=?",new String[]{peer})){
                if(count.moveToFirst()&&count.getLong(0)>=256)
                    throw new IllegalStateException("relay_lite_outbound_full");
            }
            byte[] root=key(peer);
            JSONObject sealed;
            try{sealed=PeerOfflineProtocol.seal(root,myId(),peer,id,now,expiry,request);}
            finally{java.util.Arrays.fill(root,(byte)0);}
            ContentValues row=new ContentValues();
            row.put("peer",peer);row.put("id",id);row.put("digest",digest);
            row.put("expires",expiry);row.put("frame",sealed.toString());
            db.insertOrThrow("lite_outbox",null,row);
            db.setTransactionSuccessful();
            return sealed;
        }finally{db.endTransaction();}
    }
    public synchronized void clearLiteOutbound(String peer,String id){
        getWritableDatabase().delete("lite_outbox","peer=? AND id=?",new String[]{peer,id});
    }
    public synchronized void queueOutbound(String peer,String id,JSONObject request)throws Exception{
        byte[] key=key(peer);long expires=request.getLong("commandExpires");try{
            JSONObject frame=PeerProtocol.seal(key,myId(),peer,id,expires,request);ContentValues values=new ContentValues();values.put("peer",peer);values.put("id",id);values.put("cipher",frame.toString());values.put("expires",expires);
            getWritableDatabase().insertWithOnConflict("outbox",null,values,SQLiteDatabase.CONFLICT_IGNORE);
        }finally{java.util.Arrays.fill(key,(byte)0);}
    }
    public synchronized JSONArray outbound(String peer)throws Exception{
        JSONArray rows=new JSONArray();try(Cursor c=getReadableDatabase().rawQuery("SELECT id,cipher,expires FROM outbox WHERE peer=? ORDER BY expires LIMIT 16",new String[]{peer})){
            while(c.moveToNext()){
                String id=c.getString(0);
                JSONObject row=new JSONObject().put("id",id).put("operationId",id).put("expires",c.getLong(2));
                if(c.getLong(2)<System.currentTimeMillis()/1000)row.put("state","expired");
                else{byte[] key=key(peer);try{row.put("request",PeerProtocol.open(key,myId(),peer,new JSONObject(c.getString(1)),System.currentTimeMillis()/1000));}finally{java.util.Arrays.fill(key,(byte)0);}}
                JSONObject reconciled=reconcileLocalCommand(peer,id);
                if(reconciled!=null)row.put("receiptState",reconciled.optString("state","indeterminate"));
                rows.put(row);
            }
        }return rows;
    }
    public synchronized JSONObject outbound(String peer,String id)throws Exception{
        try(Cursor c=getReadableDatabase().rawQuery("SELECT cipher,expires FROM outbox WHERE peer=? AND id=?",new String[]{peer,id})){
            if(!c.moveToFirst())return null;
            if(c.getLong(1)<System.currentTimeMillis()/1000)return new JSONObject().put("state","expired");
            byte[] key=key(peer);try{return new JSONObject().put("request",PeerProtocol.open(key,myId(),peer,new JSONObject(c.getString(0)),System.currentTimeMillis()/1000));}finally{java.util.Arrays.fill(key,(byte)0);}
        }
    }
    public synchronized void clearOutbound(String peer,String id){getWritableDatabase().delete("outbox","peer=? AND id=?",new String[]{peer,id});}
    public synchronized void markTransport(String id,String route)throws Exception{JSONObject p=peer(id);if(!"ACTIVE".equals(p.optString("pairState")))return;p.put("activeTransport",route).put("lastSyncAt",System.currentTimeMillis()/1000);update(p);}
    /**
     * Center-assisted signaling state for one pair. Authorization is explicit and
     * never inferred from the retired public-discovery flag.
     */
    public synchronized JSONObject signaling(String id)throws Exception{
        JSONObject p=peer(id);
        return new JSONObject().put("mode",PeerSignalingProtocol.MODE)
            .put("consent",p.optBoolean("signalingConsent",false))
            .put("bindingId",p.optString("signalingCenterBinding",""))
            .put("revision",p.optInt("signalingConsentRevision",0));
    }
    /** Consent is a distinct authorization; a change invalidates pending sessions. */
    public synchronized void setSignaling(String id,boolean consent,String bindingId,int revision)throws Exception{
        if(consent&&(revision<1||revision>2147483647))throw new SecurityException("signaling_revision_invalid");
        JSONObject p=peer(id);
        int previous=p.optInt("signalingConsentRevision",0);
        if(p.has("signalingConsentRevision")&&revision<=previous)throw new SecurityException("signaling_revision_stale");
        p.put("signalingConsent",consent).put("signalingConsentRevision",revision).put("signalingCenterBinding",bindingId==null?"":bindingId);
        update(p);
    }
    /**
     * Idempotent upgrade of pre-signaling profiles. The retired public-discovery flag
     * is kept for audit but never enables the new path: signaling consent starts false.
     */
    public synchronized int migrateSignalingConsent()throws Exception{
        int changed=0;JSONArray peers=list();
        for(int i=0;i<peers.length();i++){
            JSONObject p=peers.getJSONObject(i);
            if(p.has("signalingConsent"))continue;
            p.put("signalingConsent",false).put("signalingConsentRevision",0).put("signalingCenterBinding","");
            if(p.has("publicDiscoveryEnabled"))p.put("publicDiscoveryRetired",p.optBoolean("publicDiscoveryEnabled"));
            update(p);changed++;
        }
        return changed;
    }
    public Context context(){return context;}

    // ---- Bounded pending-id registry used by PeerActivity read/status requests ----
    public static String pendingKey(String peerId,String action,String tail)throws Exception{
        return "p2p.pending."+peerId+"."+PeerCrypto.digest(PeerCrypto.utf8(peerId+"|"+action+"|"+tail));
    }
    public static String lastCommandKey(String peerId){return "p2p.lastCommand."+peerId;}
    public synchronized String pendingIdValue(String peerId,String name)throws Exception{
        String value=new SecretStore(context).getString(name);
        if(value==null){getWritableDatabase().delete("pending_ids","peer=? AND name=?",new String[]{peerId,name});return null;}
        return value;
    }
    public synchronized void rememberPendingId(String peerId,String name,String value)throws Exception{
        if(!name.startsWith("p2p.pending."+peerId+"."))throw new SecurityException("pending_id_scope_mismatch");
        long now=System.currentTimeMillis()/1000;
        ContentValues v=new ContentValues();v.put("peer",peerId);v.put("name",name);v.put("value",value);v.put("created",now);
        getWritableDatabase().insertWithOnConflict("pending_ids",null,v,SQLiteDatabase.CONFLICT_REPLACE);
        new SecretStore(context).putString(name,value);
    }
    public synchronized void clearPendingId(String peerId,String name)throws Exception{
        getWritableDatabase().delete("pending_ids","peer=? AND name=?",new String[]{peerId,name});
        safeRemove(new SecretStore(context),name);
    }
    private void sweepPendingIds(String peerId){
        SecretStore secrets=new SecretStore(context);
        try(Cursor c=getReadableDatabase().rawQuery("SELECT name FROM pending_ids WHERE peer=?",new String[]{peerId})){
            List<String> names=new ArrayList<>();
            while(c.moveToNext())names.add(c.getString(0));
            for(String name:names)safeRemove(secrets,name);
        }catch(Exception ignored){}
        try{getWritableDatabase().delete("pending_ids","peer=?",new String[]{peerId});}catch(Exception ignored){}
        SharedPreferences prefs=context.getSharedPreferences("simhub_secret_store",Context.MODE_PRIVATE);
        SharedPreferences.Editor edit=prefs.edit();boolean changed=false;
        for(String name:new ArrayList<>(prefs.getAll().keySet())){
            if(name.startsWith("p2p.pending."+peerId+".")){edit.remove(name);changed=true;}
        }
        try{
            for(String action:new String[]{"sms.page","device.state"})
                for(String tail:new String[]{"latest","older"}){
                    String legacy="p2p.pending."+PeerCrypto.digest(PeerCrypto.utf8(peerId+"|"+action+"|"+tail));
                    if(prefs.getAll().containsKey(legacy)){edit.remove(legacy);changed=true;}
                }
        }catch(Exception ignored){}
        if(changed&&!edit.commit())throw new IllegalStateException("pending_id_sweep_failed");
    }

    /** Small bridge so receipt reconciliation can merge node-local SMS status evidence. */
    private static final class LocalStoreBridge {
        static String state(Context context,String localId){
            try{return com.blackkcold.simhub.LocalStore.get(context).commandState(localId);}
            catch(Exception ignored){return null;}
        }
    }
}
