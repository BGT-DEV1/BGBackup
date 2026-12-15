package com.nutomic.syncthingandroid.smsbackup;
import android.content.Context;
import java.io.*;
import java.security.MessageDigest;

final class AttachmentStore {
    private static final long RESERVE=5L*1024*1024*1024;
    static String store(Context c,InputStream in)throws IOException{
        File root=new File(SmsMmsBackupExporter.getBackupFolder(),"Attachments");
        if(!root.isDirectory()&&!root.mkdirs())throw new IOException("Cannot create attachment store");
        File stage=new File(root,".syncthing."+java.util.UUID.randomUUID()+".tmp");
        try{
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[65536];
            try(FileOutputStream out=new FileOutputStream(stage)){
                int n;while((n=in.read(buffer))!=-1){
                    SmsMmsBackupExporter.beat();BackupHealth.checkResources(c);
                    if(root.getUsableSpace()-n<RESERVE)throw new IOException("Storage reserve reached");
                    digest.update(buffer,0,n);out.write(buffer,0,n);
                }
                out.getFD().sync();
            }
            StringBuilder key=new StringBuilder();for(byte b:digest.digest())key.append(String.format(java.util.Locale.US,"%02x",b&255));
            String hash=key.toString();
            File dir=new File(root,hash.substring(0,2));
            if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Cannot create hash directory");
            File target=new File(dir,hash);
            if(target.isFile()){
                digest.reset();
                try(InputStream existing=new FileInputStream(target)){int n;while((n=existing.read(buffer))!=-1){SmsMmsBackupExporter.beat();digest.update(buffer,0,n);}}
                StringBuilder actual=new StringBuilder();for(byte b:digest.digest())actual.append(String.format(java.util.Locale.US,"%02x",b&255));
                if(hash.equals(actual.toString()))return hash;
            }
            android.system.Os.rename(stage.getPath(),target.getPath());
            return hash;
        }catch(java.security.NoSuchAlgorithmException e){throw new IOException(e);}
        finally{stage.delete();}
    }
}
