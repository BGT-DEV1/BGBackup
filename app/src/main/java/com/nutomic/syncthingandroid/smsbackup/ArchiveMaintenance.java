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
    static void run(Context context,File root,BackupIndex index) throws Exception {
        SharedPreferences p=context.getSharedPreferences("bg_archive_maintenance",Context.MODE_PRIVATE);
        long now=System.currentTimeMillis();
        boolean annual=now-p.getLong("annual",0)>=YEAR;
        java.text.SimpleDateFormat fmt=new java.text.SimpleDateFormat("yyyy-MM",Locale.US);fmt.setTimeZone(TimeZone.getTimeZone("UTC"));String current=fmt.format(new Date(now));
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
                        if(annual){verifySource(f);verifyReferences(context,f);}
                    }
                    if(files.length>=16 || (month.getName().compareTo(current)<0 && files.length>1))compact(context,index,month,files);
                    File[] active=month.listFiles((d,n)->(n.startsWith("increment-")||n.startsWith("pack-"))&&n.endsWith(".zip"));
                    if(active==null)throw new IOException("Cannot list archives");
                    if(annual)for(File f:active)if(f.getName().startsWith("pack-")){verifySource(f);verifyReferences(context,f);}
                    if(active.length>0)catalog(context,month,Arrays.asList(active),"monthly");
                    yearly.addAll(Arrays.asList(active));
                }
                if(!yearly.isEmpty())catalog(context,year,yearly,"annual");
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
    private static void verifyReferences(Context c,File f)throws Exception{
        try(ZipFile zip=new ZipFile(f)){
            Enumeration<? extends ZipEntry> entries=zip.entries();
            while(entries.hasMoreElements()){
                ZipEntry entry=entries.nextElement();
                if(!entry.getName().endsWith(".ref"))continue;
                if(entry.getSize()>80)throw new IOException("Invalid reference");
                byte[] bytes=new byte[(int)entry.getSize()];
                try(DataInputStream in=new DataInputStream(zip.getInputStream(entry))){in.readFully(bytes);}
                String ref=new String(bytes,"UTF-8").trim();
                if(!ref.startsWith("sha256:"))throw new IOException("Invalid reference");
                AttachmentStore.verify(c,ref.substring(7));
            }
        }
    }
    // Compact small reference-only increments; legacy embedded-media ZIPs stay untouched.
    private static boolean eligible(File f)throws IOException{
        if(f.length()>16L*1024*1024)return false;
        try(ZipFile z=new ZipFile(f)){
            Enumeration<? extends ZipEntry> es=z.entries();
            while(es.hasMoreElements()){String n=es.nextElement().getName();if(!n.equals("messages.xml")&&!n.endsWith(".ref"))return false;}
            return true;
        }
    }
    private static void compact(Context c,BackupIndex index,File dir,File[] sources)throws Exception{
        List<File> batch=new ArrayList<>();long bytes=0;
        for(File f:sources){
            if(!eligible(f)||!new File(f.getPath()+".sha256").isFile())continue;
            if(!batch.isEmpty()&&(bytes+f.length()>32L*1024*1024||batch.size()>=128)){pack(c,index,dir,batch);batch.clear();bytes=0;}
            batch.add(f);bytes+=f.length();
        }
        pack(c,index,dir,batch);
    }
    private static void pack(Context c,BackupIndex index,File dir,List<File> files)throws Exception{
        if(files.size()<2||dir.getUsableSpace()<RESERVE+64L*1024*1024)return;
        java.security.MessageDigest key=java.security.MessageDigest.getInstance("SHA-256");
        for(File f:files){verifySource(f);key.update(f.getName().getBytes("UTF-8"));}
        String hash=SmsMmsBackupExporter.hex(key.digest());
        File target=new File(dir,"pack-"+hash+".zip"),manifest=new File(target.getPath()+".sha256");
        File stage=new File(dir,".syncthing."+hash+".tmp"),side=new File(dir,".syncthing."+hash+".manifest.tmp");
        try{
            if(!target.isFile()||!manifest.isFile()){
                try(FileOutputStream raw=new FileOutputStream(stage);ZipOutputStream out=new ZipOutputStream(new BufferedOutputStream(raw,65536))){
                    out.setLevel(Deflater.BEST_SPEED);out.putNextEntry(new ZipEntry("messages.xml"));out.write("<archive schema=\"2\" layout=\"segments\"/>".getBytes("UTF-8"));out.closeEntry();
                    byte[] buffer=new byte[65536];
                    for(File f:files){
                        try(ZipFile z=new ZipFile(f)){
                            Enumeration<? extends ZipEntry> es=z.entries();
                            while(es.hasMoreElements()){
                                ZipEntry e=es.nextElement();
                                out.putNextEntry(new ZipEntry("segments/"+f.getName()+"/"+e.getName()));
                                try(InputStream in=z.getInputStream(e)){int n;while((n=in.read(buffer))!=-1){SmsMmsBackupExporter.beat();BackupHealth.checkResources(c);out.write(buffer,0,n);}}
                                out.closeEntry();
                            }
                        }
                    }
                    out.finish();out.flush();raw.getFD().sync();
                }
                String sums=SmsMmsBackupExporter.verifyZip(stage);
                verifyContents(stage,files);
                try(FileOutputStream out=new FileOutputStream(side)){out.write(sums.getBytes("UTF-8"));out.getFD().sync();}
                android.system.Os.rename(stage.getPath(),target.getPath());
                android.system.Os.rename(side.getPath(),manifest.getPath());
            }
            verifySource(target);verifyContents(target,files);verifyReferences(c,target);
            index.remap(files,target);
            // Local replacement is fully verified and indexed before retiring originals.
            for(File f:files){if(f.delete())new File(f.getPath()+".sha256").delete();}
        }finally{stage.delete();side.delete();}
    }
    private static void verifyContents(File packed,List<File> sources)throws Exception{
        byte[] a=new byte[65536],b=new byte[65536];
        try(ZipFile target=new ZipFile(packed)){
            for(File f:sources)try(ZipFile source=new ZipFile(f)){
                Enumeration<? extends ZipEntry> es=source.entries();
                while(es.hasMoreElements()){
                    ZipEntry e=es.nextElement(),copy=target.getEntry("segments/"+f.getName()+"/"+e.getName());
                    if(copy==null||copy.getSize()!=e.getSize())throw new IOException("Missing packed entry");
                    try(DataInputStream x=new DataInputStream(source.getInputStream(e));DataInputStream y=new DataInputStream(target.getInputStream(copy))){
                        int n;while((n=x.read(a))!=-1){SmsMmsBackupExporter.beat();y.readFully(b,0,n);for(int k=0;k<n;k++)if(a[k]!=b[k])throw new IOException("Packed entry differs");}if(y.read()!=-1)throw new IOException("Packed entry too long");
                    }
                }
            }
        }
    }
    // Logical consolidation: one small catalog per period, no duplicate payloads.
    private static void catalog(Context c,File dir,List<File> sources,String kind)throws Exception{
        sources.sort(Comparator.comparing(File::getAbsolutePath));
        org.json.JSONArray entries=new org.json.JSONArray();
        for(File f:sources){
            SmsMmsBackupExporter.beat();
            org.json.JSONObject item=new org.json.JSONObject();
            item.put("path",dir.toURI().relativize(f.toURI()).getPath());
            item.put("bytes",f.length());
            entries.put(item);
        }
        org.json.JSONObject doc=new org.json.JSONObject();
        doc.put("schema",1);doc.put("archives",entries);
        byte[] data=doc.toString().getBytes("UTF-8");
        File target=new File(dir,kind+".json");
        if(target.isFile()&&target.length()==data.length){
            try(InputStream in=new FileInputStream(target)){
                boolean same=true;for(byte value:data){if(in.read()!=(value&255)){same=false;break;}}
                if(same&&in.read()==-1)return;
            }
        }
        File stage=new File(dir,".syncthing."+kind+".tmp");
        try{
            try(FileOutputStream out=new FileOutputStream(stage)){out.write(data);out.getFD().sync();}
            android.system.Os.rename(stage.getPath(),target.getPath());
        }finally{stage.delete();}
    }
}
