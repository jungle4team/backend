package com.stock.api.alert;

import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import static com.stock.api.alert.VolumeWindow.*;

/** Offline only. No Spring context, broker, DB, secret or wall-clock replacement in production. */
public final class VolumeReplay {
    private static final LocalDate DAY = LocalDate.of(2026,12,30);
    static final String ENTRY = "data/20261230/mock_1798588305782199/ticks.csv";
    private static final Instant MIDNIGHT = DAY.atStartOfDay(SEOUL).toInstant();
    @FunctionalInterface interface Wait { void until(long offsetNanos) throws InterruptedException; }

    static long play(InputStream input, int speed, String symbol, int start, int end,
                     Wait wait, Consumer<Tick> listener) throws Exception {
        if ((speed != 1 && speed != 10) || start >= end) throw new IllegalArgumentException();
        try (var rows = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8), 131072)) {
            if (!rows.readLine().startsWith("seq,recv_us_utc,date_kst,symbol,exchange_hhmmss,price_signed,qty_signed,cum_volume,"))
                throw new IOException("Unexpected ticks.csv");
            long count = 0, first = -1, previous = 0;
            String line;
            while ((line=rows.readLine()) != null) {
                String[] f=line.split(",",9);
                if (!f[2].equals("20261230")) throw new IOException("Wrong day");
                long us = Long.parseLong(f[1]);
                int hhmmss = Integer.parseInt(f[4]);
                if (hhmmss < start || hhmmss >= end || !(symbol.equals("*") || symbol.equals(f[3]))) continue;
                long seq = Long.parseLong(f[0]);
                if (seq <= previous) throw new IOException("Out-of-order recording");
                previous = seq;
                if (first < 0) first = us;
                var time = LocalTime.of(hhmmss/10000, hhmmss/100%100, hhmmss%100);
                var tick = new Tick(f[3], MIDNIGHT.plusSeconds(time.toSecondOfDay()),
                        Instant.ofEpochSecond(us/1000000, us%1000000*1000),
                        Math.absExact(Long.parseLong(f[5])), Math.absExact(Long.parseLong(f[6])), Long.parseLong(f[7]));
                wait.until(Math.max(0, us-first)*1000/speed);
                listener.accept(tick);
                count++;
            }
            if (count == 0) throw new IOException("No trades for selection");
            return count;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("archive.zip 1|10 [symbol|*] [startHHmmss] [endExclusiveHHmmss] [multiple] [minKRW]");
        int speed = Integer.parseInt(args[1]);
        String symbol = args.length>2 ? args[2] : "*";
        int from = args.length>3 ? Integer.parseInt(args[3]) : 90000;
        int to = args.length>4 ? Integer.parseInt(args[4]) : 153100;
        var multiple = new BigDecimal(args.length>5 ? args[5] : "3");
        long minimum = args.length>6 ? Long.parseLong(args[6]) : 0;
        if (multiple.signum()<=0 || minimum<0) throw new IllegalArgumentException();
        var windows = new HashMap<String,VolumeWindow>();
        var next = new HashMap<String,Instant>();
        int[] alerts = {0};
        try (var zip = new ZipFile(Path.of(args[0]).toFile())) {
            long[] origin = {0};
            long count = play(zip.getInputStream(zip.getEntry(ENTRY)),speed,symbol,from,to,offset -> {
                if (origin[0]==0) origin[0]=System.nanoTime();
                long nanos=origin[0]+offset-System.nanoTime();
                if (nanos>0) TimeUnit.NANOSECONDS.sleep(nanos);
            }, tick -> {
                var bar = windows.computeIfAbsent(tick.symbol(), k -> new VolumeWindow()).accept(tick);
                if (bar!=null && bar.matches(multiple,minimum)
                        && !bar.minute().isBefore(next.getOrDefault(tick.symbol(),Instant.MIN))) {
                    next.put(tick.symbol(),bar.minute().plusSeconds(300));
                    alerts[0]++;
                    System.out.printf("%s %s volume=%d ratio=%s amount=%d%n",tick.symbol(),
                            bar.minute().atZone(SEOUL).toLocalTime(),bar.volume(),bar.ratio(),bar.amount());
                }
            });
            System.out.printf("speed=%dx ticks=%d alerts=%d elapsed=%.3fs%n",speed,count,alerts[0],(System.nanoTime()-origin[0])/1e9);
        }
    }
}
