package com.stock.api.market;

import static com.stock.api.market.KisStockMaster.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.*;
import java.nio.charset.Charset;
import java.time.*;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class KisStockMasterTests {
    private static final LocalDate DATE = LocalDate.of(2026, 12, 26);

    private static byte[] row(Market market, String code, String name, String group, char preferred) {
        byte[] bytes = new byte[market == Market.KOSPI ? 288 : 282];
        Arrays.fill(bytes, (byte) ' ');
        byte[] head = ("%-9sKR7005931001%s".formatted(code, name)).getBytes(Charset.forName("MS949"));
        System.arraycopy(head, 0, bytes, 0, head.length);
        bytes[61] = (byte) group.charAt(0);
        bytes[62] = (byte) group.charAt(1);
        bytes[market == Market.KOSPI ? 219 : 214] = (byte) preferred;
        return bytes;
    }

    private static InputStream archive(String file, byte[]... rows) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(out)) {
            var entry = new ZipEntry(file);
            entry.setTimeLocal(DATE.atTime(6, 0));
            zip.putNextEntry(entry);
            for (byte[] row : rows) {
                zip.write(row);
                zip.write('\r');
                zip.write('\n');
            }
        }
        return new ByteArrayInputStream(out.toByteArray());
    }

    @Test void decodesCp949AndUsesOfficialFlagsInsteadOfNameSuffixes() throws Exception {
        var k = Market.KOSPI;
        var result = parse(k, archive("kospi_code.mst",
                row(k, "005935", "삼성전자우", "ST", '1'), row(k, "005387", "현대차2우B", "ST", '2'),
                row(k, "00781K", "코리아써키트2우B", "ST", '9'), row(k, "069500", "KODEX 200", "EF", '0'),
                row(k, "Q500067", "ETN", "EN", '0'), row(k, "458650", "성우", "ST", '0')));
        assertEquals(DATE, result.sourceDate());
        assertEquals("삼성전자우", result.listings().getFirst().name());
        assertEquals(List.of(StockType.PREFERRED, StockType.PREFERRED, StockType.PREFERRED, StockType.ETF, StockType.COMMON),
                result.listings().stream().map(Listing::type).toList());
        var q = parse(Market.KOSDAQ, archive("kosdaq_code.mst",
                row(Market.KOSDAQ, "03481K", "해성산업1우", "ST", '9')));
        assertEquals(StockType.PREFERRED, q.listings().getFirst().type());
        assertThrows(IOException.class, () -> validateSize(result));
        assertThrows(IOException.class, () -> validateSize(q));
    }

    @Test void rejectsBadArchiveWrongMarketMalformedRowsAndDuplicateSymbols() {
        var m = Market.KOSPI;
        var valid = row(m, "005930", "삼성전자", "ST", '0');
        assertThrows(IOException.class, () -> parse(m, new ByteArrayInputStream(new byte[3])));
        assertThrows(IOException.class, () -> parse(m, archive("kosdaq_code.mst", valid)));
        assertThrows(IOException.class, () -> parse(m, archive(m.file(), valid, valid)));
        assertThrows(IOException.class, () -> parse(m, archive(m.file(), valid, new byte[10])));
        assertThrows(IOException.class, () -> parse(m, archive(m.file(), row(m, "00593!", "오류", "ST", '0'))));
        assertThrows(IOException.class, () -> parse(m, archive(m.file(), row(m, "005930", "오류", "ST", '?'))));
    }

    @Test void kiwoomRequiresGroupNameAndCodeAndRejectsConflicts() throws Exception {
        var data = new Snapshot(Market.KOSPI,LocalDate.of(2024,1,2),List.of(
                new Listing("005930","KR7005930003","삼성전자",StockType.COMMON),
                new Listing("005935","KR7005931001","삼성전자우",StockType.PREFERRED),
                new Listing("069500","KR7069500007","KODEX 200",StockType.ETF)));
        var reference = new KiwoomReference(data);
        assertEquals("COMMON",reference.match("005930","KOSPI","삼성전자").orElseThrow().type());
        assertEquals("PREFERRED",reference.match("005935","KOSPI","삼성전자우").orElseThrow().type());
        assertEquals("ETF",reference.match("069500","ETF","KODEX200").orElseThrow().type());
        assertTrue(reference.match("069500","KOSPI","KODEX200").isEmpty());
        assertTrue(reference.match("005930","KOSDAQ","삼성전자").isEmpty());
        assertTrue(reference.match("005930","KOSPI","삼성전자우").isEmpty());
        assertTrue(reference.match("005930","ETN","삼성전자").isEmpty());
        assertThrows(IOException.class,()->new KiwoomReference(data,data));
    }

    @Test void missingOrUnrelatedIssuerCannotSupplySector() throws Exception {
        var mappings = new StockSectors();
        var preferred = new Listing("005935", "KR7005931001", "삼성전자우", StockType.PREFERRED);
        var other = new Listing("005930", "KR7005380001", "다른 발행사", StockType.COMMON);
        assertNull(mappings.lookup(preferred, Map.of()));
        assertNull(mappings.lookup(preferred, Map.of("005930", other)));
        assertNull(mappings.lookup(new Listing("005930", "KR7005930003", "ETF", StockType.ETF), Map.of()));
    }

    @Test void firstFailureRetriesBothMarketsThenSkipsCompletedCycle() throws Exception {
        var source = mock(KisStockMaster.class);
        var store = mock(StockMasterStore.class);
        var kospi = new Snapshot(Market.KOSPI, DATE, List.of());
        var kosdaq = new Snapshot(Market.KOSDAQ, DATE, List.of());
        when(store.currentSince(any())).thenReturn(false, false, true);
        when(source.download(Market.KOSPI)).thenReturn(kospi);
        when(source.download(Market.KOSDAQ)).thenThrow(new IOException("missing")).thenReturn(kosdaq);
        var job = new StockMasterJob(source, store);
        job.run(null);
        verify(store, never()).replace(any(), any());
        job.refresh();
        job.refresh();
        verify(store).replace(kospi, kosdaq);
        verify(source, times(2)).download(Market.KOSPI);
        verify(source, times(2)).download(Market.KOSDAQ);
        verify(store, never()).refreshEtfs();
        job.run(null);
        verify(store).refreshEtfs();
        verify(source, times(2)).download(Market.KOSPI);
    }
}
