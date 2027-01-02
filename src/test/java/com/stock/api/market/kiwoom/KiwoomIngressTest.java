package com.stock.api.market.kiwoom;

import com.stock.api.kis.MockKisConfig;
import com.stock.api.market.StockCatalog;
import com.stock.api.market.KiwoomReference;
import com.stock.api.market.quote.QuoteController.Candle;
import static com.stock.api.market.quote.QuoteController.Basis.*;
import static com.stock.api.market.quote.QuoteController.Period.*;
import org.springframework.web.server.ResponseStatusException;
import com.stock.api.market.model.*;
import com.stock.api.market.stream.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static com.stock.api.market.model.MarketKey.Venue.KRX;
import static org.junit.jupiter.api.Assertions.*;

@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles({"prod","google"})
@Import(MockKisConfig.class)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={
        "server.address=127.0.0.1", "server.ssl.enabled=true", "server.ssl.key-store-type=PKCS12",
        "TERMS_VERSION=market-test-v1", "GOOGLE_CLIENT_ID=fixture", "GOOGLE_CLIENT_SECRET=fixture",
        "GOOGLE_REDIRECT_URI=https://example.test/login/oauth2/code/google",
        "MARKET_PROVIDER=kiwoom","MARKET_SERVER_SHARING_ENABLED=true","MARKET_COLLECTOR_ENABLED=true",
        "market.collector.id=fixture", "MARKET_EXECUTIONS_ENABLED=false"})
class KiwoomIngressTest {
    private static final String TOKEN = UUID.randomUUID()+"-"+UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-12-30T01:00:03Z");
    private static final long SESSION = NOW.minusSeconds(4000).toEpochMilli()*1000;
    private static final MarketKey KEY = new MarketKey("010140",KRX,LocalDate.of(2026,12,30));
    private static final Clock CLOCK = Clock.fixed(NOW,ZoneOffset.UTC);
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static Path cert;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;
    @Autowired KiwoomBridge wired;
    @Autowired MockKisConfig.Stub kis;
    @LocalServerPort int port;
    private final List<Object> events = new ArrayList<>();
    private final String id = UUID.randomUUID().toString();

    @DynamicPropertySource static void tls(DynamicPropertyRegistry props) throws Exception {
        var folder = Files.createTempDirectory("collector-test-");
        folder.toFile().deleteOnExit();
        cert=folder.resolve("test.p12");
        cert.toFile().deleteOnExit();
        var keytool=Path.of(System.getProperty("java.home"),"bin","keytool");
        var process=new ProcessBuilder(keytool.toString(),"-genkeypair","-alias","test","-keyalg","EC",
                "-storetype","PKCS12","-keystore",cert.toString(),"-storepass",PASSWORD,
                "-dname","CN=localhost","-ext","SAN=ip:127.0.0.1","-validity","1").start();
        assertTrue(process.waitFor(15,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue());
        props.add("server.ssl.key-store",()->cert.toUri().toString());
        props.add("server.ssl.key-store-password",()->PASSWORD);
        props.add("market.collector.token",()->TOKEN);
    }

    @AfterEach void clear() {
        for (var table:List.of("kiwoom_cursor","kiwoom_minutes","kiwoom_trading_days"))
            db.update("DELETE FROM "+table+" WHERE collector IN (?, 'fixture') OR collector LIKE ?", id, "compare:"+id+":%");
        assertTrue(kis.requests.isEmpty());
    }

    private KiwoomStore store() { return new KiwoomStore(id,db,tx,json); }
    private KiwoomBridge bridge() { return new KiwoomBridge(store(),CLOCK,10_000,events::add); }

    static List<String> trade(long n, String time, int price) {
        return List.of("T",""+n,Long.toString(NOW.minusSeconds(1).toEpochMilli()*1000L),"20261230","010140",time,
                ""+price,"-2",""+(2*n),"","","","","","","","");
    }

    @Test void changeRequiresConsistentSignedDeltaAndReference() {
        var row = new ArrayList<>(trade(1,"100001",10200));
        for (var pair : List.of(List.of("200","2","2.00"), List.of("0","3","0.00"),
                List.of("-200","2",""), List.of("10200","1",""), List.of("bad","4",""), List.of("","",""))) {
            row.set(12,pair.get(0));
            row.set(16,pair.get(1));
            var parsed = KiwoomRow.parse(row,KEY.tradingDay(),NOW,MarketPhase.REGULAR,"3");
            assertEquals(10200, parsed.trade().price());
            assertEquals(pair.get(2), java.util.Objects.toString(parsed.trade().changePercent(),""));
        }
    }

    static List<String> book(long n) {
        var b=new ArrayList<>(Collections.nCopies(70,"0"));
        b.subList(0,6).clear();
        b.addAll(0,List.of("B",""+n,Long.toString(NOW.minusSeconds(1).toEpochMilli()*1000),
                "20261230","010140","100001"));
        b.set(6,"-15900"); b.set(7,"4"); b.set(8,"15890"); b.set(9,"1");
        b.set(66,"4"); b.set(68,"1");
        return b;
    }

    @Test void backfillKeepsExchangeOrderAndReplaysOptionalArchive() throws Exception {
        var b=bridge();
        var cursor=b.connect(SESSION);
        assertEquals(3,b.accept(cursor.feed(),false,List.of(trade(1,"090055",15000),
                trade(2,"090003",14800),trade(3,"090055",15200)),null));
        var minute=store().before(KEY,Optional.empty(),1).getFirst();
        assertEquals(14800,minute.open());
        assertEquals(15200,minute.close());
        assertEquals(6,minute.volume());
        assertTrue(events.isEmpty());

        var archive=Path.of("build/kiwoom-replay.zip");
        if (Files.isRegularFile(archive)) {
            clear();
            var end = Clock.fixed(Instant.parse("2026-12-30T07:00:00Z"), ZoneOffset.UTC);
            KiwoomArchive.verify(archive,db,id,new KiwoomBridge(store(),end,10_000,events::add));
            assertTrue(events.isEmpty());
        }
    }

    @Test void screeningUsesOneAcceptedPrintAndExactDatedShares(@TempDir Path daily) throws Exception {
        var dir = Files.createDirectories(daily.resolve("listed-shares"));
        var file = dir.resolve("2026-12-30.csv");
        String header = "tradingDay,symbol,listedShares\n";
        var b = new KiwoomBridge(new KiwoomStore(id,db,tx,json,daily),CLOCK,10000,events::add);
        var market = new KiwoomMarket(Optional.of(b),true,CLOCK,10000);
        var feed = b.connect(SESSION).feed();
        List<String> print = new ArrayList<>(trade(1,"100002",-19180));
        print.set(9,"12673");
        print.set(12,"-110");
        print.set(16,"5");
        b.accept(feed,true,List.of(print,book(2)),new KiwoomBridge.Operation("3",NOW.toEpochMilli()*1000));
        var client = market.bind("010140",KRX,CLOCK);
        assertNull(market.bind("005930",KRX,CLOCK).screeningQuote());
        assertNull(client.screeningQuote().price().marketCapKrw());
        for (String invalid : List.of("2026-12-29,010140,1000", "2026-12-30,010140,0",
                "2026-12-30,010140,10\n2026-12-30,010140,20")) {
            Files.writeString(file,header+invalid);
            assertNull(client.screeningQuote().price().marketCapKrw());
        }
        Files.writeString(file,header+"2026-12-30,010140,1000001\n");
        var q = client.screeningQuote();
        assertEquals(19_180_019_180L,q.price().marketCapKrw());
        assertEquals(12_673_000_000L,q.tradingValueKrw());
        assertEquals(new java.math.BigDecimal("-0.57"),q.price().changePercent());
        assertEquals(NOW.minusSeconds(1),q.asOf());
        assertEquals(NOW,q.price().fetchedAt().toInstant());
        b.accept(feed,true,List.of(trade(3,"100001",11000)),null);
        assertEquals(q,client.screeningQuote());
        int seq = 4;
        for (String value : List.of("", "bad", "-1", "9223372036854775807", "0")) {
            var next = new ArrayList<>(trade(seq++,"100002",19000));
            next.set(9,value);
            b.accept(feed,true,List.of(next),null);
            assertEquals(value.equals("0") ? Long.valueOf(0) : null,client.screeningQuote().tradingValueKrw());
        }
        b.disconnect(feed);
        assertThrows(ResponseStatusException.class, client::screeningQuote);
    }

    @Test void restartResumesOnlyContiguousSuffixAndHistoryCannotReplaceLive() {
        var a=bridge();
        var first=a.connect(SESSION);
        var t=trade(1,"100001",-15880);
        assertEquals(1,a.accept(first.feed(),false,List.of(t),null));
        var b=bridge();
        var resume=b.connect(SESSION);
        assertEquals(1,resume.ack());
        assertNotEquals(first.feed(),resume.feed());
        assertThrows(RuntimeException.class,()->a.accept(first.feed(),true,List.of(book(2)),null));
        var gap=assertThrows(KiwoomStore.Gap.class,()->b.accept(resume.feed(),false,List.of(book(3)),null));
        assertEquals(1,gap.ack);
        assertEquals(2,b.accept(resume.feed(),false,List.of(t,trade(2,"100001",-15880)),null));
        assertTrue(events.isEmpty());
        assertEquals(KiwoomCollector.Phase.RECOVERING,b.status().phase());
        var op=new KiwoomBridge.Operation("3",NOW.toEpochMilli()*1000);
        List<String> print = new ArrayList<>(trade(3,"100002",15890));
        print.set(12,"-110");
        print.set(16,"5");
        var rows=List.of(print,book(4));
        assertEquals(4,b.accept(resume.feed(),true,rows,op));
        var view=b.openChart(resume.feed(),KEY);
        assertEquals(15900,view.view().book().orElseThrow().book().asks().getFirst().price());
        assertEquals(15890,view.latestTick(KEY).orElseThrow().tick().price());
        assertFalse(view.latestTick(KEY).orElseThrow().status().canEvaluate());
        var client=b.krx(resume.feed(),"010140",CLOCK);
        assertEquals(MarketPhase.REGULAR,client.session().phase());
        assertEquals(15890,client.price().price());
        assertEquals(new java.math.BigDecimal("-0.69"),client.price().changePercent());
        assertEquals(6L,client.price().volume());
        int count=events.size();
        assertEquals(4,b.accept(resume.feed(),true,rows,op));
        b.accept(resume.feed(),true,List.of(trade(5,"100000",15800),trade(6,"093000",14000)),null);
        assertEquals(count,events.size());
        assertEquals(15890,client.price().price());
        var bars=b.minutes(resume.feed()).before(KEY,Optional.empty(),10);
        assertEquals(2,bars.size());
        assertEquals(15800,bars.getLast().open());
        assertEquals(15890,bars.getLast().close());
        assertEquals(8,bars.getLast().volume());
        assertThrows(IllegalStateException.class,()->b.accept(resume.feed(),false,List.of(t),null));
        b.disconnect(resume.feed());
        assertTrue(view.latestTick(KEY).isEmpty());
        assertThrows(RuntimeException.class,client::price);
        assertEquals(6,bridge().connect(SESSION).ack());
    }

    @Test void rollbackAndOldSessionCannotDisplaceNewerOne() {
        var b=bridge();
        long feed=b.connect(SESSION).feed();
        var bad=book(2);
        bad.set(4,"010140_NX");
        assertThrows(IllegalArgumentException.class,()->b.accept(feed,true,List.of(trade(1,"100001",100),bad),null));
        assertEquals(0,b.connect(SESSION).ack());
        var newer=b.connect(SESSION+1);
        assertThrows(IllegalStateException.class,()->b.connect(SESSION));
        assertEquals(1,b.accept(newer.feed(),true,List.of(trade(1,"093000",100)),null));
        assertNull(b.status().lastTradeAt());
        assertTrue(events.isEmpty());
        assertThrows(RuntimeException.class,()->b.krx(newer.feed(),"010140",CLOCK).price());
    }

    @Test void seedOnlyInsertsUnknownTypesAndNeverOverwritesVerifiedRows(@TempDir Path temp,
            @Autowired StockCatalog catalog) throws Exception {
        Path file=temp.resolve("symbols.txt");
        Files.writeString(file,"# AUTO_KRX\nTE01A0 # KOSPI 테스트중공업\nTE02A0 # KOSDAQ 변경금지\n");
        db.update("INSERT INTO stocks(market,symbol,isin,name,stock_type) VALUES ('KOSDAQ','TE02A0','KR0000000000','기존','COMMON')");
        try {
            KiwoomMaster.seed(file,db,tx);
            KiwoomMaster.seed(file,db,tx);
            assertEquals("OTHER",catalog.search("테스트중공업",1).getFirst().stockType());
            assertEquals("기존",catalog.search("TE02A0",1).getFirst().name());
            Files.writeString(file,"TE03A0 # KOSDAQ 신규\nTE03A0 # KOSPI 중복\n");
            assertThrows(IllegalArgumentException.class,()->KiwoomMaster.seed(file,db,tx));
            assertTrue(catalog.search("TE03A0",1).isEmpty());
        } finally {
            db.update("DELETE FROM stocks WHERE symbol IN ('TE01A0','TE02A0','TE03A0')");
        }
    }

    @Test @org.springframework.transaction.annotation.Transactional
    void enrichOnlyVerifiedSeedRows(@TempDir Path temp) throws Exception {
        var file = temp.resolve("symbols.txt");
        Files.writeString(file,"TS01A0 # KOSPI 보통주\nTS02A0 # ETF 테스트ETF\nTS03A0 # KOSDAQ 미확인\n");
        KiwoomMaster.seed(file,db,tx);
        var ref = org.mockito.Mockito.mock(KiwoomReference.class);
        org.mockito.Mockito.when(ref.match("TS01A0","KOSPI","보통주")).thenReturn(Optional.of(
                new KiwoomReference.Entry("KR0000000001","COMMON",LocalDate.of(2026,12,30))));
        org.mockito.Mockito.when(ref.match("TS02A0","ETF","테스트ETF")).thenReturn(Optional.of(
                new KiwoomReference.Entry("KR0000000002","ETF",LocalDate.of(2026,12,30))));
        KiwoomMaster.seed(file,ref,db,tx);
        KiwoomMaster.seed(file,ref,db,tx);
        assertEquals(List.of("COMMON","ETF","OTHER"),db.queryForList(
                "SELECT stock_type FROM stocks WHERE symbol IN ('TS01A0','TS02A0','TS03A0') ORDER BY symbol",String.class));
        assertEquals("KR0000000001",db.queryForObject("SELECT isin FROM stocks WHERE symbol='TS01A0'",String.class));
        db.update("UPDATE stocks SET stock_type='PREFERRED' WHERE symbol='TS01A0'");
        KiwoomMaster.seed(file,ref,db,tx);
        assertEquals("PREFERRED",db.queryForObject("SELECT stock_type FROM stocks WHERE symbol='TS01A0'",String.class));
    }

    @Test @org.springframework.transaction.annotation.Transactional
    void rejectBrokenReferenceAndCheckOptionalUniverse(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("kospi_code.mst.zip"),"broken");
        assertThrows(java.io.IOException.class,()->KiwoomReference.load(temp.toString()));
        var directory=Path.of("build/reference");
        var actual=directory.resolve("symbols.txt");
        if (Files.isRegularFile(actual)) {
            KiwoomMaster.seed(actual,KiwoomReference.load(directory.toString()),db,tx);
            var counts=db.queryForList("""
                    SELECT stock_type,count(*) FROM stocks WHERE kiwoom_group IS NOT NULL
                    GROUP BY stock_type ORDER BY stock_type
                    """);
            System.out.println("Reference coverage "+counts);
            assertEquals("COMMON",db.queryForObject("SELECT stock_type FROM stocks WHERE symbol='010140'",String.class));
            assertEquals("PREFERRED",db.queryForObject("SELECT stock_type FROM stocks WHERE symbol='005935'",String.class));
        }
    }

    @Test void candlesSurviveDisconnectWithoutAuthorizingQuotesOrMixingCollectors(@TempDir Path daily) throws Exception {
        var b=new KiwoomBridge(new KiwoomStore(id,db,tx,json,daily),CLOCK,10000,events::add);
        var feed=b.connect(SESSION).feed();
        b.accept(feed,false,List.of(trade(1,"090100",16000),trade(2,"090000",15000)),null);
        b.disconnect(feed);
        var market=new KiwoomMarket(Optional.of(b),true,CLOCK,10000);
        var client=market.bind(KEY.symbol(),KRX,CLOCK);
        var day=KEY.tradingDay();
        var from=day.minusDays(35);
        assertThrows(ResponseStatusException.class,client::price);
        assertThrows(ResponseStatusException.class,()->client.history(DAILY,ADJUSTED,from,day));
        assertThrows(ResponseStatusException.class,()->market.bind(KEY.symbol(),MarketKey.Venue.NXT,CLOCK));
        var original=client.history(DAILY,ORIGINAL,from,day);
        assertEquals(List.of(day),original.provisionalDays());
        assertEquals(List.of(new Candle(day,15000,16000,15000,16000,4)),original.candles());
        assertTrue(new KiwoomHistory(db,"live:"+id,null)
                .read(KEY.symbol(),DAILY,ORIGINAL,from,day,CLOCK).candles().isEmpty());
        String header="symbol,basis,tradingDay,open,high,low,close,volume\n";
        String first="010140,ORIGINAL,2026-11-30,9,10,7,10,2\n";
        String middle="010140,ORIGINAL,2026-12-28,11,15,10,12,3\n";
        var file=daily.resolve("010140.ORIGINAL.csv");
        Files.writeString(file,header+first+middle);
        var weekly=client.history(WEEKLY,ORIGINAL,from,day);
        assertEquals(2,weekly.candles().size());
        assertEquals(new Candle(day,11,16000,10,16000,7),weekly.candles().getLast());
        var last="010140,ORIGINAL,2026-12-30,12,16,12,14,8\n";
        Files.writeString(file,header+last+middle+first);
        var monthly=client.history(MONTHLY,ORIGINAL,from,day);
        assertEquals(2,monthly.candles().size());
        assertTrue(monthly.provisionalDays().isEmpty());
        assertEquals(new Candle(day,11,16,10,14,11),monthly.candles().getLast());
        assertEquals(8,client.history(MONTHLY,ORIGINAL,day,day).candles().getFirst().volume());
        var adjusted=daily.resolve("010140.ADJUSTED.csv");
        Files.writeString(adjusted,header+first.replace("ORIGINAL","ADJUSTED"));
        assertEquals(1,client.history(DAILY,ADJUSTED,from,day).candles().size());
        for (var invalid:List.of(first+first,first.replace("ORIGINAL","ADJUSTED"),
                first.replace("010140","005930"),first.replace(",7,",",17,"))) {
            Files.writeString(file,header+invalid);
            assertEquals(502,assertThrows(ResponseStatusException.class,
                    ()->client.history(DAILY,ORIGINAL,from,day)).getStatusCode().value());
        }
    }

    @Test void actualTlsSocketRejectsWrongKeyAndReturnsCommittedAckAndGap() throws Exception {
        var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init(KeyStore.getInstance(cert.toFile(),PASSWORD.toCharArray()));
        var tls=SSLContext.getInstance("TLS");
        tls.init(null,tm.getTrustManagers(),null);
        var uri=URI.create("wss://127.0.0.1:"+port+CollectorSocket.PATH);
        var messages=new LinkedBlockingQueue<String>();
        var listener=new WebSocket.Listener() {
            @Override public CompletionStage<?> onText(WebSocket ws,CharSequence text,boolean last) {
                messages.add(text.toString()); ws.request(1); return null;
            }
        };
        try (var client=HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(5)).build()) {
            var failed=assertThrows(CompletionException.class,()->client.newWebSocketBuilder()
                    .header("X-Collector-Id","fixture").header("Authorization","Bearer wrong")
                    .buildAsync(uri,listener).join());
            assertEquals(403,((WebSocketHandshakeException)failed.getCause()).getResponse().statusCode());
            var socket=client.newWebSocketBuilder().header("X-Collector-Id","fixture")
                    .header("Authorization","Bearer "+TOKEN).buildAsync(uri,listener).join();
            try {
                long historical = Instant.parse("2020-12-30T01:00:02Z").toEpochMilli()*1000;
                var print = new ArrayList<>(trade(1,"100000",15880));
                var depth = book(2);
                var skipped = book(4);
                for (var row : List.of(print,depth,skipped)) {
                    row.set(2,Long.toString(historical));
                    row.set(3,"20201230");
                }
                socket.sendText(json.writeValueAsString(Map.of("v",1,"type","HELLO","source","KIWOOM_MOCK_KRX",
                        "sessionUs",historical-10000000)),true).join();
                assertEquals(0,json.readTree(messages.poll(5,TimeUnit.SECONDS)).path("ack").asLong());
                for (int i=0;i<2;i++) {
                    socket.sendText(json.writeValueAsString(Map.of("v",1,"type","BACKFILL","rows",
                            List.of(print,depth))),true).join();
                    assertEquals(2,json.readTree(messages.poll(5,TimeUnit.SECONDS)).path("ack").asLong());
                }
                socket.sendText(json.writeValueAsString(Map.of("v",1,"type","BACKFILL","rows",List.of(skipped))),true).join();
                var gap=json.readTree(messages.poll(5,TimeUnit.SECONDS));
                assertEquals("GAP",gap.path("type").asString());
                assertEquals(2,gap.path("ack").asLong());
                assertEquals(2L,db.queryForObject("SELECT ack FROM kiwoom_cursor WHERE collector='fixture'",Long.class));
            } finally { socket.abort(); }
        }
    }

    @Test void liveResumeAfterLostAckDoesNotPromoteReplayedPrices() {
        var storage = store();
        var days = new KiwoomTradingDay(LiveFeedFixture.HOURS, storage);
        var first = new KiwoomBridge(storage, CLOCK, 10000, events::add, days);
        var connection = first.connect(SESSION);
        var op = new KiwoomBridge.Operation("3", NOW.minusSeconds(3).toEpochMilli() * 1000);
        var checks = new KiwoomLiveChecks(NOW, Map.of(KEY.symbol(),
                new KiwoomLiveChecks.Instrument(NOW, 12000, 19000, false, false)));
        var rows = List.of(trade(1, "100001", 15880), book(2));
        assertEquals(2, first.accept(connection.feed(), true, rows, op, checks));
        assertNotNull(first.status().lastTradeAt());
        assertNotNull(first.status().lastBookAt());
        var frames = new ArrayList<com.stock.api.alert.MarketAlertEngine.Frame>();
        var next = new KiwoomBridge(storage, CLOCK, 10000, events::add, days, frames::add);
        var resumed = next.connect(SESSION);
        assertEquals(2, resumed.ack());
        int before = events.size();
        assertEquals(2, next.accept(resumed.feed(), true, rows, op, checks));
        assertEquals(before, events.size());
        assertTrue(frames.stream().allMatch(f -> f.prints().isEmpty()));
        assertNull(next.status().lastTradeAt());
        assertNull(next.status().lastBookAt());
        assertEquals(4, next.accept(resumed.feed(), true, List.of(trade(3, "100002", 15890), book(4)), op, checks));
        assertEquals(1, frames.getLast().prints().size());
        assertNotNull(next.status().lastTradeAt());
        assertNotNull(next.status().lastBookAt());
        assertEquals(4L, db.queryForObject("SELECT sum(volume) FROM kiwoom_minutes WHERE collector=?", Long.class, id));
    }

    private final List<String> ten = List.of("010140","005930","000660","068270","035420","035720",
            "005380","000270","105560","012450");

    private class Comparison {
        final VenueComparisonSocket route = new VenueComparisonSocket(id,db,tx,json,CLOCK);
        final org.springframework.web.socket.WebSocketSession peer = org.mockito.Mockito.mock(
                org.springframework.web.socket.WebSocketSession.class);
        final List<tools.jackson.databind.JsonNode> replies = new ArrayList<>();

        Comparison(List<String> symbols) throws Exception {
            org.mockito.Mockito.when(peer.getAttributes()).thenReturn(new HashMap<>());
            org.mockito.Mockito.doAnswer(call -> {
                replies.add(json.readTree(((org.springframework.web.socket.TextMessage)call.getArgument(0)).getPayload()));
                return null;
            }).when(peer).sendMessage(org.mockito.Mockito.any());
            send(Map.of("v",1,"type","HELLO","sessionUs",SESSION,"symbols",symbols));
        }
        void send(Object msg) throws Exception {
            route.handleMessage(peer, new org.springframework.web.socket.TextMessage(json.writeValueAsString(msg)));
        }
        void batch(String venue, List<List<String>> rows) throws Exception {
            send(Map.of("v",1,"type","BATCH","venue",venue,"sessionUs",SESSION,"rows",rows));
        }
    }

    private static List<String> wire(List<String> row, String suffix, String fid) {
        var copy = new ArrayList<>(row);
        copy.add(copy.get(4)+suffix);
        copy.add(fid);
        return copy;
    }

    @Test void comparisonTenSymbolsIndependentReplayAndLateNxtDoNotPublishOrAuthorise() throws Exception {
        var first = new Comparison(ten);
        for (var venue : MarketKey.Venue.values()) {
            String suffix = switch (venue) { case KRX -> ""; case NXT -> "_NX"; case INTEGRATED -> "_AL"; };
            List<List<String>> rows = new ArrayList<>();
            for (var symbol:ten) {
                var print = wire(trade(rows.size()+1, "100001",15880),suffix,venue==KRX?"KRX":"NXT");
                var depth = wire(book(rows.size()+2),suffix,"");
                for (var row:List.of(print,depth)) {
                    row.set(4,symbol);
                    row.set(row.size()-2,symbol+suffix);
                    rows.add(row);
                }
            }
            first.batch(venue.name(),rows);
            first.batch(venue.name(),rows);
            assertEquals(20, first.replies.getLast().path("ack").asLong());
        }
        var resume = new Comparison(ten);
        assertEquals(20, resume.replies.getFirst().at("/ack/NXT").asLong());
        var early = wire(trade(21,"081000",15870),"_NX","NXT");
        resume.batch("NXT", List.of(early));
        resume.send(Map.of("v",1,"type","SUMMARY","sessionUs",SESSION));
        var result=resume.replies.getLast().path("totals");
        assertEquals(21, result.at("/NXT/rows").asLong());
        assertEquals(20, result.at("/KRX/rows").asLong());
        assertEquals(20, result.at("/INTEGRATED/rows").asLong());
        assertEquals(10, result.at("/NXT/bars").size());
        assertEquals(31, db.queryForObject("SELECT count(*) FROM kiwoom_minutes WHERE collector LIKE ?",
                Integer.class, "compare:"+id+":%"));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM kiwoom_trading_days WHERE collector LIKE ?",
                Integer.class, "compare:"+id+":%"));
        first.batch("NXT",List.of(early));
        org.mockito.Mockito.verify(first.peer).close(org.springframework.web.socket.CloseStatus.SERVER_ERROR);
        assertTrue(events.isEmpty());
        assertEquals(KiwoomCollector.Phase.DISCONNECTED, wired.status().phase());
    }

    @Test void comparisonRefusesDispatchExecutionsOrAnExistingCollector() {
        for (int i=0; i<4; i++) {
            int flag=i;
            assertThrows(IllegalStateException.class, () -> VenueComparisonConfig.comparisonTls(
                    "127.0.0.1",0,cert.toString(),PASSWORD,"kiwoom",flag!=0,flag==1,flag==2,flag==3));
        }
    }

    @Test void comparisonRejectsUnknownKeysGapsAndMixedBatchesAtomically() throws Exception {
        var invalid = new Comparison(Collections.nCopies(10,"010140"));
        org.mockito.Mockito.verify(invalid.peer).close(org.springframework.web.socket.CloseStatus.BAD_DATA);
        var good = wire(trade(1,"100000",15880),"_NX","NXT");
        for (var bad : List.of(wire(book(2),"",""),wire(book(2),"_AL",""),wire(book(3),"_NX",""),
                wire(trade(2,"100000",15880),"_NX","bad code"),wire(trade(2,"070000",15880),"_NX","NXT"))) {
            var session = new Comparison(ten);
            session.batch("NXT",List.of(good,bad));
            org.mockito.Mockito.verify(session.peer).close(org.springframework.web.socket.CloseStatus.BAD_DATA);
            assertEquals(0, db.queryForObject("SELECT count(*) FROM kiwoom_cursor WHERE ack > 0 AND collector LIKE ?",
                    Integer.class, "compare:"+id+":%"));
        }
        assertThrows(IllegalArgumentException.class, () -> KiwoomRow.parse(trade(1,"081000",15880),
                KEY.tradingDay(),NOW,MarketPhase.REGULAR,"3"));
    }

    @Test void realIngressRequiresSeparateCredentialAndRejectsMockIdentity() throws Exception {
        var storage=store();
        var real=new KiwoomBridge(storage,CLOCK,10000,events::add,
                new KiwoomTradingDay(LiveFeedFixture.HOURS,storage));
        var secret="y".repeat(47);
        assertThrows(IllegalArgumentException.class,()->new CollectorSocket("fixture",TOKEN,real,TOKEN));
        var route=new CollectorSocket("fixture",TOKEN,real,secret);
        var req=new org.springframework.mock.web.MockHttpServletRequest("GET",CollectorSocket.PATH);
        req.setSecure(true);
        req.addHeader("Authorization","Bearer "+TOKEN);
        req.addHeader("X-Collector-Id","fixture");
        var out=new org.springframework.http.server.ServletServerHttpResponse(
                new org.springframework.mock.web.MockHttpServletResponse());
        assertFalse(route.beforeHandshake(new org.springframework.http.server.ServletServerHttpRequest(req),
                out,route,new HashMap<>()));
        req.addHeader("X-Live-Feed-Token",secret);
        assertFalse(route.beforeHandshake(new org.springframework.http.server.ServletServerHttpRequest(req),
                out,route,new HashMap<>()));
        req.setAttribute("jakarta.servlet.request.cipher_suite","TLS_AES_128_GCM_SHA256");
        assertTrue(route.beforeHandshake(new org.springframework.http.server.ServletServerHttpRequest(req),
                out,route,new HashMap<>()));
        var socket=org.mockito.Mockito.mock(org.springframework.web.socket.WebSocketSession.class);
        org.mockito.Mockito.when(socket.getAttributes()).thenReturn(new HashMap<>());
        route.handleMessage(socket,new org.springframework.web.socket.TextMessage(json.writeValueAsString(
                Map.of("v",1,"type","HELLO","source","KIWOOM_MOCK_KRX","sessionUs",SESSION))));
        org.mockito.Mockito.verify(socket).close(org.springframework.web.socket.CloseStatus.BAD_DATA);
        assertEquals(KiwoomCollector.Phase.DISCONNECTED,real.status().phase());
    }

    @Test void holidayAndMockPrintsNeverEstablishTradingDay() {
        var storage=store();
        var day=new KiwoomTradingDay(new com.stock.api.market.quote.KrxSessions(Map.of()),storage);
        var real=new KiwoomBridge(storage,CLOCK,10000,events::add,day);
        var op=new KiwoomBridge.Operation("3",NOW.minusSeconds(3).toEpochMilli()*1000);
        var rows=List.of(trade(1,"100002",15880),book(2));
        real.accept(real.connect(SESSION).feed(),true,rows,op,new KiwoomLiveChecks(NOW,Map.of()));
        assertNull(day.calendar(CLOCK).openDay());
        var mock=bridge();
        mock.accept(mock.connect(SESSION+1).feed(),true,rows,op);
        assertNull(storage.observedOpen(KEY.tradingDay()));
        assertThrows(IllegalArgumentException.class,()->mock.accept(mock.status().feedId(),true,rows,op,
                new KiwoomLiveChecks(NOW,Map.of())));
    }

    @Test void recoveryMonitorOnlyReturnsAggregateColumns() throws Exception {
        var rows=db.queryForList(Files.readString(Path.of("scripts/recovery-status.sql")));
        assertFalse(rows.isEmpty());
        assertEquals(Set.of("active","expired","latest_scan_start","latest_audit_start",
                "kind","state","items","manual_review","oldest_day","oldest_created_at"),rows.getFirst().keySet());
    }
}
