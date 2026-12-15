package com.nutomic.syncthingandroid.smsbackup;
import android.content.Context;
import android.content.ContentResolver;
import android.net.Uri;
import java.io.*;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;

final class AttachmentStore {
    private static final long RESERVE=5L*1024*1024*1024;
    private static final Set<String> verified=new HashSet<>();
    static void beginRun(){verified.clear();}
    static File file(String hash){return new File(new File(new File(SmsMmsBackupExporter.getBackupFolder(),"Attachments"),hash.substring(0,2)),hash);}
    private static String digest(Context c,InputStream in,OutputStream out,File dir)throws IOException{
        try{
            MessageDigest d=MessageDigest.getInstance("SHA-256");byte[] buf=new byte[65536];int n;long total=0;
            while((n=in.read(buf))!=-1){
                SmsMmsBackupExporter.beat();
                if((total&((1<<20)-1))<n){BackupHealth.checkResources(c);if(out!=null&&dir.getUsableSpace()<RESERVE+(1<<20))throw new IOException("Storage reserve reached");}
                d.update(buf,0,n);if(out!=null)out.write(buf,0,n);total+=n;
            }
            return SmsMmsBackupExporter.hex(d.digest());
        }catch(java.security.NoSuchAlgorithmException e){throw new IOException(e);}
    }
    static void verify(Context c,String hash)throws IOException{
        if(!hash.matches("[0-9a-f]{64}"))throw new IOException("Invalid attachment reference");
        File f=file(hash);
        if(verified.contains(hash)&&f.isFile())return;
        try(InputStream in=new FileInputStream(f)){if(!hash.equals(digest(c,in,null,null)))throw new IOException("Attachment integrity failure: "+hash);}
        verified.add(hash);
    }
    static String store(Context c,ContentResolver resolver,Uri uri)throws IOException{
        String hash;
        try(InputStream in=resolver.openInputStream(uri)){if(in==null)throw new IOException("MMS attachment unavailable");hash=digest(c,in,null,null);}
        File target=file(hash);
        if(target.isFile()){try{verify(c,hash);return hash;}catch(IOException corrupt){verified.remove(hash);}}
        File dir=target.getParentFile();
        if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Cannot create attachment folder");
        File stage=new File(dir,".syncthing."+java.util.UUID.randomUUID()+".tmp");
        try{
            try(InputStream in=resolver.openInputStream(uri);FileOutputStream out=new FileOutputStream(stage)){
                if(in==null||!hash.equals(digest(c,in,out,dir)))throw new IOException("Attachment changed during export");
                out.getFD().sync();
            }
            try{android.system.Os.rename(stage.getPath(),target.getPath());}catch(android.system.ErrnoException e){throw new IOException(e);}
            verified.add(hash);return hash;
        }finally{stage.delete();}
    }
}
