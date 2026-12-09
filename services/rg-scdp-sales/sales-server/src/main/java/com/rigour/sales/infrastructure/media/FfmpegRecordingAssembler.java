package com.rigour.sales.infrastructure.media;

import com.rigour.sales.application.port.out.RecordingAssembler;
import com.rigour.sales.api.v1.model.VisitRecordingPlayback.Part;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Decode each original in isolation, then encode one timeline. No wall-clock gaps or silent padding. */
@Component
public class FfmpegRecordingAssembler implements RecordingAssembler {
    private final String ffmpeg;
    private final String ffprobe;
    public FfmpegRecordingAssembler(@Value("${sales.recording.ffmpeg:ffmpeg}") String ffmpeg,
            @Value("${sales.recording.ffprobe:ffprobe}") String ffprobe) {
        this.ffmpeg=ffmpeg; this.ffprobe=ffprobe;
    }
    @Override public Result assemble(List<Source> sources) {
        Path directory=null;
        try {
            directory=Files.createTempDirectory("sales-recording-");
            Path combined=directory.resolve("whole.pcm");
            var parts=new ArrayList<Part>();
            long totalBytes=0;
            try(var output=Files.newOutputStream(combined)) {
                for(var source:sources) {
                    Path input=directory.resolve("input.bin"), pcm=directory.resolve("part.pcm");
                    Files.write(input,source.bytes());
                    run(List.of(ffmpeg,"-nostdin","-v","error","-protocol_whitelist","file,pipe","-threads","1",
                            "-i",input.toString(),"-map","0:a:0","-vn","-ac","1","-ar","16000",
                            "-f","s16le","-fs","19232002","-y",pcm.toString()),directory.resolve("log"),30);
                    long bytes=Files.size(pcm);
                    if(bytes<2 || bytes>601L*32000 || bytes%2!=0) throw new IllegalStateException("Invalid decoded audio");
                    long offset=Math.round(totalBytes/32.0);
                    totalBytes+=bytes;
                    if(totalBytes>28800L*32000) throw new IllegalStateException("Recording exceeds eight hours");
                    parts.add(new Part(source.clipId(),offset,Math.round(totalBytes/32.0)-offset));
                    Files.copy(pcm,output);
                }
            }
            Path audio=directory.resolve("recording.m4a"),probe=directory.resolve("duration");
            run(List.of(ffmpeg,"-nostdin","-v","error","-f","s16le","-ar","16000","-ac","1","-i",combined.toString(),
                    "-codec:a","aac","-b:a","48k","-threads","1","-movflags","+faststart","-y",audio.toString()),directory.resolve("log"),120);
            run(List.of(ffprobe,"-v","error","-show_entries","format=duration","-of","default=noprint_wrappers=1:nokey=1",audio.toString()),probe,15);
            long duration=Math.round(Double.parseDouble(Files.readString(probe).trim())*1000);
            if(Math.abs(duration-Math.round(totalBytes/32.0))>2) throw new IllegalStateException("Recording duration mismatch");
            return new Result(Files.readAllBytes(audio),duration,List.copyOf(parts));
        } catch(Exception failure) {
            if(failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("完整录音暂未生成，原始录音已保留，请重试",failure);
        } finally {
            if(directory!=null) try(var paths=Files.walk(directory)) {
                paths.sorted(Comparator.reverseOrder()).forEach(path->{try{Files.deleteIfExists(path);}catch(java.io.IOException ignored){}});
            } catch(java.io.IOException ignored) {}
        }
    }
    private static void run(List<String> command,Path output,int seconds) throws Exception {
        var process=new ProcessBuilder(command).redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if(!process.waitFor(seconds,TimeUnit.SECONDS) || process.exitValue()!=0) throw new IllegalStateException("Audio decoding unavailable");
        } finally { if(process.isAlive()) { process.destroyForcibly(); process.waitFor(5,TimeUnit.SECONDS); } }
    }
}
