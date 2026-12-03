package com.rigour.sales.infrastructure.media;

import com.rigour.sales.application.port.out.RecordingAssembler.Source;
import com.rigour.sales.testing.RecordingMediaSamples;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class FfmpegRecordingAssemblerTest {
    @TempDir Path directory;
    private final FfmpegRecordingAssembler assembler=new FfmpegRecordingAssembler("ffmpeg","ffprobe");

    @Test void onePlayableFileHasTheExactContinuousTimelineAcrossTenMinutes() throws Exception {
        UUID first=UUID.randomUUID(),second=UUID.randomUUID(),last=UUID.randomUUID();
        var result=assembler.assemble(List.of(new Source(first,wave(299_500)),new Source(second,wave(299_500)),new Source(last,wave(1_500))));
        assertThat(result.durationMs()).isEqualTo(600_500);
        assertThat(result.parts()).extracting(p->p.offsetMs()).containsExactly(0L,299_500L,599_000L);
        assertThat(result.parts()).extracting(p->p.durationMs()).containsExactly(299_500L,299_500L,1_500L);
        Path file=directory.resolve("complete.m4a");Files.write(file,result.bytes());
        var process=new ProcessBuilder("ffprobe","-v","error","-show_entries","format=duration","-of","default=nw=1:nk=1",file.toString()).start();
        String duration=new String(process.getInputStream().readAllBytes()).trim();
        assertThat(process.waitFor()).isZero();
        assertThat(Math.round(Double.parseDouble(duration)*1000)).isEqualTo(result.durationMs());
    }
    @Test void aacAndM4aOriginalsAreDecodedIntoOneFileWithoutLosingOrder() {
        UUID a=UUID.randomUUID(),b=UUID.randomUUID();
        var result=assembler.assemble(List.of(new Source(a,RecordingMediaSamples.adts()),new Source(b,RecordingMediaSamples.alternateM4a())));
        assertThat(result.parts()).extracting(p->p.clipId()).containsExactly(a,b);
        assertThat(result.parts().get(1).offsetMs()).isEqualTo(result.parts().getFirst().durationMs());
        assertThat(result.durationMs()).isBetween(100L,300L);
        assertThat(result.bytes().length).isGreaterThan(500);
    }
    @Test void damagedInputFailsInsteadOfReturningTruncatedAudio() {
        assertThatThrownBy(()->assembler.assemble(List.of(new Source(UUID.randomUUID(),new byte[]{1,2,3}))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("原始录音已保留");
    }
    private static byte[] wave(int milliseconds) {
        int samples=milliseconds*16;
        var b=ByteBuffer.allocate(44+samples*2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36+samples*2).put("WAVEfmt ".getBytes()).putInt(16).putShort((short)1)
                .putShort((short)1).putInt(16000).putInt(32000).putShort((short)2).putShort((short)16)
                .put("data".getBytes()).putInt(samples*2);
        for(int i=0;i<samples;i++)b.putShort((short)(Math.sin(i*2*Math.PI*440/16000)*3000));
        return b.array();
    }
}
