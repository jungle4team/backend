package com.stock.api.market.quote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/** Seoul dates only. A timetable never substitutes for live evidence of an open exchange. */
@ConfigurationProperties("market.krx")
public record KrxSessions(Map<LocalDate, Hours> sessions, String calendarFile, Set<LocalDate> closedDates) {
    public KrxSessions(Map<LocalDate, Hours> sessions) { this(sessions, "", Set.of()); }

    @ConstructorBinding
    public KrxSessions {
        var merged = new TreeMap<LocalDate, Hours>();
        if (sessions != null) merged.putAll(sessions);
        var closed = new HashSet<LocalDate>();
        if (closedDates != null) closed.addAll(closedDates);
        if (calendarFile != null && !calendarFile.isBlank()) overlay(merged, closed, Path.of(calendarFile));
        closedDates = Set.copyOf(closed);
        merged.keySet().removeAll(closed);
        sessions = Collections.unmodifiableNavigableMap(merged);
    }

    public String describe(LocalDate day) {
        Hours hours = sessions.get(day);
        if (hours != null) return hours.open()+"-"+hours.close();
        return closedDates.contains(day) || day.getDayOfWeek()==DayOfWeek.SATURDAY
                || day.getDayOfWeek()==DayOfWeek.SUNDAY ? "CLOSED" : "UNCONFIGURED";
    }

    private static void overlay(Map<LocalDate, Hours> schedule, Set<LocalDate> closed, Path file) {
        var seen = new HashSet<LocalDate>();
        try (var reader = Files.newBufferedReader(file)) {
            if (!"date,open,close".equals(reader.readLine())) throw new IllegalArgumentException("Invalid KRX header");
            for (String line; (line = reader.readLine()) != null;) {
                String[] row = line.split(",", -1);
                LocalDate day = LocalDate.parse(row[0]);
                if (row.length != 3 || !seen.add(day) || seen.size() > 3660)
                    throw new IllegalArgumentException("Invalid or duplicate KRX session " + day);
                if ("CLOSED".equals(row[1]) && row[2].isEmpty()) {
                    closed.add(day);
                } else {
                    if (day.getDayOfWeek().getValue() > 5 || !row[1].matches("[0-9]{2}:[0-9]{2}")
                            || !row[2].matches("[0-9]{2}:[0-9]{2}"))
                        throw new IllegalArgumentException("Invalid KRX hours " + day);
                    schedule.put(day, new Hours(LocalTime.parse(row[1]), LocalTime.parse(row[2])));
                }
            }
            if (seen.isEmpty()) throw new IllegalArgumentException("Empty KRX calendar");
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot load KRX calendar", e);
        }
    }

    public record Hours(LocalTime open, LocalTime close) {
        public Hours {
            if (open == null || close == null || !open.isBefore(close))
                throw new IllegalArgumentException("Invalid regular trading window");
        }
    }
}
