package com.southgrid.demx.common;

import com.southgrid.demx.config.DemxProperties;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.springframework.stereotype.Component;

/** 统一时间口径：库内存本地时间（平台时区），对外 ISO-8601 带偏移。 */
@Component
public class TimeService {
    private final ZoneId zone;

    public TimeService(DemxProperties properties) {
        this.zone = ZoneId.of(properties.getTimezone());
    }

    public ZoneId zone() {
        return zone;
    }

    public LocalDateTime now() {
        return LocalDateTime.now(zone);
    }

    public String iso(LocalDateTime value) {
        if (value == null) {
            return null;
        }
        return value.atZone(zone).toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    public String isoNow() {
        return iso(now());
    }

    public OffsetDateTime parseOffset(String text) {
        return OffsetDateTime.parse(text);
    }

    public LocalDateTime toLocal(OffsetDateTime value) {
        return value.atZoneSameInstant(zone).toLocalDateTime();
    }

    public long millisBetween(LocalDateTime from, LocalDateTime to) {
        return Duration.between(from, to).toMillis();
    }
}
