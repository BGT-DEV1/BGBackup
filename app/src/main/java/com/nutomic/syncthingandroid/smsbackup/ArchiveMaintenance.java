package com.nutomic.syncthingandroid.smsbackup;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.util.*;
import java.util.zip.*;

final class ArchiveMaintenance {
    private static final long YEAR=365L*86400000L;
    private static final long LIMIT=2L*1024*1024*1024;
    private static final long RESERVE=5L*1024*1024*1024;
    private ArchiveMaintenance(){}
    static void run(Context context,File root) throws Exception {
        SharedPreferences p=context.getSharedPreferences("bg_archive_maintenance",Context.MODE_PRIVATE);
        long now=System.currentTimeMillis();
        boolean annual=now-p.getLong("annual",0)>=YEAR;
        String current=new java.text.SimpleDateFormat("yyyy-MM",Locale.US).format(new Date(now));
        File[] threads=root.listFiles(File::isDirectory);
        if(threads==null)throw new IOException("Cannot enumerate message archives");
        for(File thread:threads){
            File[] years=thread.listFiles(File::isDirectory); if(years==null)continue;
            for(File year:years){
                if(!year.getName().matches("[0-9]{4}"))continue;
                File[] months=year.listFiles(File::isDirectory); if(months==null)continue;
                List<File> yearly=new ArrayList<>();
                for(File month:months){
                    if(!month.getName().matches("[0-9]{4}-[0-9]{2}"))continue;
                    File[] files=month.listFiles((d,n)->n.startsWith("increment-")&&n.endsWith(".zip"));
                    if(files==null)throw new IOException("Cannot enumerate increments");
                    Arrays.sort(files);
                    for(File f:files){
                        SmsMmsBackupExporter.beat(); BackupHealth.checkResources(context);
                        if(annual)verifySource(f);
                    }
                    if(month.getName().compareTo(current)<0 && files.length>1)
                        bundle(context,month,Arrays.asList(files),"monthly");
                    if(year.getName().compareTo(current.substring(0,4))<0)yearly.addAll(Arrays.asList(files));
                }
                if(annual && yearly.size()>1)bundle(context,year,yearly,"annual");
            }
        }
        if(annual && !p.edit().putLong("annual",now).commit())throw new IOException("Cannot save annual audit checkpoint");
    }
    private static void verifySource(File f) throws Exception {
        File manifest=new File(f.getPath()+".sha256");
        if(!manifest.isFile())throw new IOException("Missing archive manifest: "+f.getName());
        String expected;
        try(InputStream in=new FileInputStream(manifest); ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);
            expected=out.toString("UTF-8");
        }
        if(!expected.equals(SmsMmsBackupExporter.verifyZip(f)))throw new IOException("Archive integrity failure: "+f.getName());
    }
    private static void bundle(Context c,File dir,List<File> sources,String kind) throws Exception {
        sources.sort(Comparator.comparing(File::getAbsolutePath));
        List<File> batch=new ArrayList<>();long size=0;
        for(File f:sources){
            if(f.length()>LIMIT)continue;
            if(!batch.isEmpty()&&size+f.length()>LIMIT){write(c,dir,batch,kind);batch.clear();size=0;}
            batch.add(f);size+=f.length();
        }
        if(!batch.isEmpty())write(c,dir,batch,kind);
    }
    private static void write(Context c,File dir,List<File> batch,String kind) throws Exception {
        if(batch.size()<2)return;
        java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");
        long size=0;
        for(File f:batch){digest.update((f.getAbsolutePath()+":"+f.length()+":"+f.lastModified()+"\n").getBytes("UTF-8"));size+=f.length();}
        StringBuilder key=new StringBuilder();for(byte b:digest.digest())key.append(String.format(Locale.US,"%02x",b&255));
        File target=new File(dir,kind+"-"+key+".zip");
        if(target.isFile()){verifyBundle(c,target,batch);return;}
        if(dir.getUsableSpace()-size<RESERVE)return;
        File stage=new File(dir,".syncthing."+key+".tmp");
        try{
            try(FileOutputStream raw=new FileOutputStream(stage);ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(raw))){
                zip.setLevel(Deflater.NO_COMPRESSION);
                byte[] buffer=new byte[65536];
                for(File f:batch){
                    verifySource(f);
                    zip.putNextEntry(new ZipEntry(f.getParentFile().getName()+"/"+f.getName()));
                    try(InputStream in=new FileInputStream(f)){int n;while((n=in.read(buffer))!=-1){SmsMmsBackupExporter.beat();BackupHealth.checkResources(c);if(dir.getUsableSpace()<RESERVE)throw new IOException("Storage reserve reached");zip.write(buffer,0,n);}}
                    zip.closeEntry();
                }
                zip.finish();zip.flush();raw.getFD().sync();
            }
            verifyBundle(c,stage,batch);
            android.system.Os.rename(stage.getPath(),target.getPath());
        }finally{stage.delete();}
    }
    private static void verifyBundle(Context c,File file,List<File> sources)throws Exception{
        byte[] a=new byte[65536],b=new byte[65536];
        try(ZipFile zip=new ZipFile(file)){
            if(zip.size()!=sources.size())throw new IOException("Consolidation count mismatch");
            for(File f:sources){
                ZipEntry entry=zip.getEntry(f.getParentFile().getName()+"/"+f.getName());
                if(entry==null||entry.getSize()!=f.length())throw new IOException("Consolidation entry missing");
                try(InputStream original=new BufferedInputStream(new FileInputStream(f));InputStream copy=new BufferedInputStream(zip.getInputStream(entry))){
                    int x;while((x=original.read(a))!=-1){SmsMmsBackupExporter.beat();BackupHealth.checkResources(c);int offset=0;while(offset<x){int n=copy.read(b,offset,x-offset);if(n<0)throw new IOException("Truncated consolidation");offset+=n;}for(int i=0;i<x;i++)if(a[i]!=b[i])throw new IOException("Consolidation mismatch");}
                    if(copy.read()!=-1)throw new IOException("Consolidation length mismatch");
                }
            }
        }
    }
}
