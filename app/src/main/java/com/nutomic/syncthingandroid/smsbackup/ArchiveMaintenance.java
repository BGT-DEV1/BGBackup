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
                        catalog(context,month,Arrays.asList(files),"monthly");
                    if(year.getName().compareTo(current.substring(0,4))<0)yearly.addAll(Arrays.asList(files));
                }
                if(yearly.size()>1)catalog(context,year,yearly,"annual");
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
