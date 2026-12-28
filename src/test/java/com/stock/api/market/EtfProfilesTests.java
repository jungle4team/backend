package com.stock.api.market;

import static org.junit.jupiter.api.Assertions.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class EtfProfilesTests {
    @Test void rejectsInvalidRowsBeforeAnyDatabaseWrite() throws Exception {
        String header;
        try (var input = new ClassPathResource("etf-sectors.tsv").getInputStream()) {
            header = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).readLine() + "\n";
        }
        String row = "091160\tKR7091160002\tKODEX 반도체\tKRX 반도체\t1.00\tEQUITY\tKR\tSTANDARD"
                + "\tSEMICONDUCTOR\tKIS_INDEX_NAME\tN\t2026-12-27\n";
        var codes = Set.of("SEMICONDUCTOR");
        assertEquals(1, EtfProfiles.read(new BufferedReader(new StringReader(header + row)), codes).size());
        for (String bad : List.of("", row + row, row + row.replace("091160\tKR", "091161\tKR"),
                row.replace("SEMICONDUCTOR", "BAD_CODE"), row.replace("EQUITY", "MIXED"),
                row.replace("\tN\t", "\tY\t"), row.replace("1.00", "NaN"),
                row.replace("\tKR\t", "\tUNKNOWN\t"))) {
            assertThrows(IOException.class,
                    () -> EtfProfiles.read(new BufferedReader(new StringReader(header + bad)), codes));
        }
    }
}
