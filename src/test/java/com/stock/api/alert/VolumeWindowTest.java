package com.stock.api.alert;

import java.time.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static com.stock.api.alert.VolumeWindow.*;
import static org.junit.jupiter.api.Assertions.*;

class VolumeWindowTest {
    static final Instant START = Instant.parse("2026-12-30T00:46:00Z");
    static final long[] VOLUMES = {10194,11526,15605,12061,20349,43944,40412};
    private Tick t(int minute,long volume,long cumulative) {
        Instant at=START.plusSeconds(minute*60L);
        return new Tick("005930",at,at,176500,volume,cumulative);
    }

    @Test void sixCompletedMinutesOnlyAndNoLookAhead() {
        var w=new VolumeWindow();
        long sum=0;
        for (int i=0;i<6;i++) assertNull(w.accept(t(i,VOLUMES[i],sum+=VOLUMES[i])));
        var bar=w.accept(t(6,1,sum+1));
        assertEquals(69735,bar.previousFive());
        assertEquals(43944,bar.volume());
        assertEquals(new BigDecimal("3.1508"),bar.ratio());
        assertTrue(bar.matches(BigDecimal.valueOf(3),bar.amount()));
        assertFalse(bar.matches(BigDecimal.valueOf(3),bar.amount()+1));
        assertFalse(bar.matches(new BigDecimal("3.1509"),0));
        assertNull(w.accept(t(6,1,sum+1)));
    }

    @Test void gapAndMissingMinuteInvalidateTheBaseline() {
        for (int gap : new int[]{0,1}) {
            var w=new VolumeWindow();
            for (int i=0;i<6;i++) w.accept(t(i,10,(i+1)*10));
            assertNull(w.accept(t(6+gap,1,62-gap)));
        }
    }

    @ParameterizedTest @ValueSource(ints={1,10})
    void samsungDecember30(int speed) throws Exception {
        var window=new VolumeWindow();
        List<Bar> hits=new ArrayList<>();
        long[] offset={0};
        Path zip=Path.of("build/kiwoom-1230.zip");
        if (Files.exists(zip)) {
            try(var z=new ZipFile(zip.toFile())) {
                long count=VolumeReplay.play(z.getInputStream(z.getEntry(VolumeReplay.ENTRY)),speed,
                        "005930",94600,95201,n->offset[0]=n,tick->{
                            var bar=window.accept(tick);
                            if (bar!=null && bar.matches(BigDecimal.valueOf(3),100000000)) hits.add(bar);
                        });
                assertEquals(2409,count);
                assertEquals(360,offset[0]*speed/1000000000);
                assertEquals(7754935950L,hits.getFirst().amount());
            }
        } else {
            // CI without the private tape uses the recorded minute totals.
            long sum=0;
            for (int i=0;i<7;i++) {
                var bar=window.accept(t(i,VOLUMES[i],sum+=VOLUMES[i]));
                if (bar!=null && bar.matches(BigDecimal.valueOf(3),100000000)) hits.add(bar);
            }
        }
        assertEquals(1,hits.size());
        assertEquals(START.plusSeconds(300),hits.getFirst().minute());
        assertEquals(new BigDecimal("3.1508"),hits.getFirst().ratio());
    }
}
