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
    boolean matches(String id,String signature) {
        try(Cursor c=getReadableDatabase().query("records",new String[]{"signature","archive"},"id=?",new String[]{id},null,null,null)) {
            return c.moveToFirst() && signature.equals(c.getString(0)) && new File(c.getString(1)).isFile() && new File(c.getString(1)+".sha256").isFile();
        }
    }
    void checkpoint(List<String> ids,Map<String,String> signatures,File archive) {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            for(String id:ids) {
                ContentValues v=new ContentValues();
                v.put("id",id); v.put("signature",signatures.get(id)); v.put("archive",archive.getAbsolutePath());
                db.insertWithOnConflict("records",null,v,SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
}
