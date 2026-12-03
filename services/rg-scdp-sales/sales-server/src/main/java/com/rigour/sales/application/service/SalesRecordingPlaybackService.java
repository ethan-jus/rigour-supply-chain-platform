package com.rigour.sales.application.service;

import com.rigour.sales.api.v1.model.VisitRecordingPlayback;
import com.rigour.sales.application.port.out.*;
import com.rigour.shared.core.api.ErrorCode;
import com.rigour.shared.core.exception.BusinessException;
import com.rigour.shared.file.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Immutable playback versions use the original bytes and recording order; late uploads create a new version. */
@Service
public class SalesRecordingPlaybackService {
    private final SalesWorkRecordingRepository recordings;
    private final FileStorage storage;
    private final RecordingAssembler assembler;
    private final ObjectMapper json;
    private final Clock clock;
    private final Semaphore building=new Semaphore(1);
    public SalesRecordingPlaybackService(SalesWorkRecordingRepository recordings,FileStorage storage,
            RecordingAssembler assembler,ObjectMapper json,Clock clock) {
        this.recordings=recordings;this.storage=storage;this.assembler=assembler;this.json=json;this.clock=clock;
    }
    public VisitRecordingPlayback prepare(UUID tenant,UUID visit) {
        var session=recordings.findSession(tenant,visit).orElseThrow(()->unavailable("暂无已同步录音"));
        var clips=recordings.findClips(tenant,session.id()).stream().filter(c->"RECEIVED".equals(c.uploadStatus()))
                .sorted(Comparator.comparing(SalesWorkRecordingRepository.RecordingClipRow::recordedFrom,
                        Comparator.nullsLast(Comparator.naturalOrder())).thenComparingInt(SalesWorkRecordingRepository.RecordingClipRow::clipIndex)).toList();
        if(clips.isEmpty()) throw unavailable("暂无已同步录音");
        String version=hash(clips.stream().map(c->c.id()+":"+c.sha256()).reduce("playback-v1",(a,b)->a+"|"+b).getBytes(StandardCharsets.UTF_8));
        String key=key(tenant,visit,version);
        var ready=read(tenant,key);
        if(ready!=null) return ready;
        if(!building.tryAcquire()) throw unavailable("完整录音正在整理，请稍后重试");
        try {
            ready=read(tenant,key);if(ready!=null)return ready;
            var sources=new ArrayList<RecordingAssembler.Source>();long size=0;
            for(var clip:clips) {
                size+=clip.objectSizeBytes();
                if(size>256L*1024*1024 || clip.objectSizeBytes()<=0)throw unavailable("录音超过处理范围，原件已保留");
                try(var input=storage.open(tenant.toString(),clip.objectKey())) {
                    byte[] bytes=input.readNBytes(Math.toIntExact(clip.objectSizeBytes()+1));
                    if(bytes.length!=clip.objectSizeBytes() || !hash(bytes).equals(clip.sha256())) throw unavailable("录音内容校验失败，原件已保留");
                    sources.add(new RecordingAssembler.Source(clip.id(),bytes));
                }
            }
            var result=assembler.assemble(sources);
            var metadata=new VisitRecordingPlayback(version,result.durationMs(),result.parts());
            put(tenant,key+".m4a","audio/mp4",result.bytes());
            for(var part:result.parts())recordings.recordMediaDuration(tenant,part.clipId(),part.durationMs());
            put(tenant,key+".json","application/json",json.writeValueAsBytes(metadata));
            return metadata;
        } catch(IOException|IllegalStateException failure) { throw unavailable("完整录音暂未生成，原件已保留，请重试"); }
        finally { building.release(); }
    }
    public byte[] content(UUID tenant,UUID visit,String version) {
        if(version==null || !version.matches("[a-f0-9]{64}"))throw unavailable("录音版本无效，请刷新");
        String key=key(tenant,visit,version);
        if(read(tenant,key)==null)throw unavailable("录音尚未准备好，请刷新");
        try(var input=storage.open(tenant.toString(),key+".m4a")) {
            byte[] bytes=input.readNBytes(192*1024*1024+1);
            if(bytes.length==0 || bytes.length>192*1024*1024) throw unavailable("录音文件不完整，请重试");
            return bytes;
        }
        catch(IOException failure) { throw unavailable("录音读取失败，请重试"); }
    }
    private VisitRecordingPlayback read(UUID tenant,String key) {
        try(var input=storage.open(tenant.toString(),key+".json")) { return json.readValue(input,VisitRecordingPlayback.class); }
        catch(IOException|RuntimeException missing) { return null; }
    }
    private void put(UUID tenant,String key,String type,byte[] bytes) {
        storage.put(new FileMetadata(tenant.toString(),key,"recording",type,bytes.length,hash(bytes),
                OffsetDateTime.ofInstant(clock.instant(),ZoneOffset.UTC)),new ByteArrayInputStream(bytes));
    }
    private static String key(UUID tenant,UUID visit,String version) { return tenant+"/sales-recording/"+visit+"/playback/"+version; }
    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static BusinessException unavailable(String message) { return new BusinessException(ErrorCode.SALES_RECORDING_STORAGE_FAILED,message,List.of()); }
}
