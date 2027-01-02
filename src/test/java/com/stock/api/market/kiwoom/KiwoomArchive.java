package com.stock.api.market.kiwoom;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** Replays the recorder's unquoted numeric columns in sequence order. Index raw text stays local. */
final class KiwoomArchive {
    private static final String ROOT = "data/20261230/mock_1798588305782199/";
    private static final long SESSION = 1798588305782199L;

    private static BufferedReader read(ZipFile zip, String name) throws IOException {
        var stream = zip.getInputStream(zip.getEntry(ROOT + name + ".csv"));
        var reader = new BufferedReader(new InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8));
        reader.readLine();
        return reader;
    }

    private static final class Channel {
        final BufferedReader source;
        final String kind;
        String line;
        long seq, count;
        Channel(BufferedReader source, String kind) throws IOException {
            this.source = source;
            this.kind = kind;
            next();
        }
        void next() throws IOException {
            line = source.readLine();
            seq = line == null ? Long.MAX_VALUE : Long.parseLong(line, 0, line.indexOf(','), 10);
        }
        List<String> pop() throws IOException {
            var cols = (kind + "," + line).split(",", kind.equals("I") ? 7 : -1);
            count++;
            next();
            return kind.equals("I") ? Arrays.asList(cols).subList(0, 6) : Arrays.asList(cols);
        }
    }

    static void verify(Path archive, JdbcTemplate db, String id, KiwoomBridge receiver) throws Exception {
        try (var zip = new ZipFile(archive.toFile());
             var ticks = read(zip,"ticks"); var books = read(zip,"orderbook");
             var indices = read(zip,"indices"); var minutes = read(zip,"minutes")) {
            var trade = new Channel(ticks,"T");
            var book = new Channel(books,"B");
            var index = new Channel(indices,"I");
            var latest = new HashMap<String,String>();
            var batch = new ArrayList<List<String>>(512);
            long started = System.nanoTime(), seq = 0, reversed = 0;
            long feed = receiver.connect(SESSION).feed();
            while (true) {
                var channel = trade.seq < book.seq ? trade : book;
                if (index.seq < channel.seq) channel = index;
                if (channel.line == null) break;
                assertEquals(++seq, channel.seq);
                var row = channel.pop();
                if (channel == trade) {
                    var prev = latest.get(row.get(4));
                    if (prev != null && row.get(5).compareTo(prev) < 0) reversed++;
                    else latest.put(row.get(4), row.get(5));
                }
                batch.add(row);
                if (batch.size() == 512) {
                    assertEquals(seq, receiver.accept(feed,false,batch,null));
                    if (seq == 512L * 12_000) {
                        receiver.disconnect(feed);
                        var resumed = receiver.connect(SESSION);
                        feed = resumed.feed();
                        assertEquals(seq, resumed.ack());
                        assertEquals(seq, receiver.accept(feed,false,batch,null));
                    }
                    batch.clear();
                    if (seq % (512 * 1000) == 0) System.out.println("Kiwoom ACK " + seq);
                }
            }
            assertEquals(seq, receiver.accept(feed,false,batch,null));
            double seconds = (System.nanoTime() - started) / 1e9;
            assertEquals(4_468_709,trade.count);
            assertEquals(7_714_997,book.count);
            assertEquals(28_084,index.count);
            assertEquals(12_211_790,seq);
            assertEquals(seq,db.queryForObject("SELECT ack FROM kiwoom_cursor WHERE collector=?",Long.class,id));
            assertEquals(0,db.queryForObject("SELECT count(*) FROM kiwoom_batches WHERE collector=?",Integer.class,id));
            // Compare by key, not by the recorder's output order.
            var expected = new HashMap<String,String>();
            for (String s; (s = minutes.readLine()) != null;) {
                assertTrue(s.startsWith("20261230,"));
                assertNull(expected.put(s.substring(9,20), s.substring(21)));
            }
            assertEquals(186_612, expected.size());
            db.query("""
                    SELECT symbol||','||to_char(minute,'HH24MI'),
                           concat_ws(',',open,high,low,close,volume,trades)
                    FROM kiwoom_minutes WHERE collector=? AND trading_day='2026-12-30'
                    """, (org.springframework.jdbc.core.RowCallbackHandler) r -> {
                var key = r.getString(1);
                assertEquals(expected.remove(key),r.getString(2),key);
            },id);
            assertTrue(expected.isEmpty());
            var result = "events="+seq+" reversedTrades="+reversed+" seconds="+seconds
                    +" eventsPerSecond="+Math.round(seq/seconds)+" matchedMinutes=186612";
            System.out.println(result);
            Files.writeString(Path.of("build/kiwoom-replay-result.txt"),result+"\n");
        }
    }
}
