package com.nutomic.syncthingandroid.smsbackup;
import android.content.Context;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.util.List;
import java.util.Map;

final class BackupIndex extends SQLiteOpenHelper {
    BackupIndex(Context context) { super(context,"bgbackup-index.db",null,1); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE records (id TEXT PRIMARY KEY, signature TEXT NOT NULL, archive TEXT NOT NULL)");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion) { throw new IllegalStateException("Unsupported index migration"); }
    private final java.util.Map<String,String[]> records=new java.util.HashMap<>();
    private final java.util.Map<String,Boolean> exists=new java.util.HashMap<>();
    void load(){records.clear();exists.clear();try(Cursor c=getReadableDatabase().query("records",new String[]{"id","signature","archive"},null,null,null,null,null)){while(c.moveToNext())records.put(c.getString(0),new String[]{c.getString(1),c.getString(2)});}}
    boolean matches(String id,String signature) {
        String[] r=records.get(id);
        if(r==null||!signature.equals(r[0]))return false;
        Boolean present=exists.get(r[1]);
        if(present==null){present=new File(r[1]).isFile()&&new File(r[1]+".sha256").isFile();exists.put(r[1],present);}
        return present;
    }
    void remap(List<File> sources,File target){
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{for(File f:sources){ContentValues v=new ContentValues();v.put("archive",target.getAbsolutePath());db.update("records",v,"archive=?",new String[]{f.getAbsolutePath()});}db.setTransactionSuccessful();}
        finally{db.endTransaction();}
    }
    void checkpoint(List<String> ids,Map<String,String> signatures,File archive) {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            for(String id:ids) {
                ContentValues v=new ContentValues();
                v.put("id",id); v.put("signature",signatures.get(id)); v.put("archive",archive.getAbsolutePath());
                if(db.insertWithOnConflict("records",null,v,SQLiteDatabase.CONFLICT_REPLACE)<0)throw new IllegalStateException("Cannot checkpoint "+id);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
}
