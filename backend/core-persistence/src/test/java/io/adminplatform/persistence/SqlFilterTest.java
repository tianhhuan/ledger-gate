package io.adminplatform.persistence;

import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import static org.junit.jupiter.api.Assertions.*;

final class SqlFilterTest {
    @Test void containsEscapesLikeMetacharactersAndNormalizesCase() {
        var filter = new Sql.Filter().contains("action", "Cre%ate_User!");
        assertEquals(" WHERE (LOWER(action) COLLATE utf8mb4_0900_as_cs LIKE ? COLLATE utf8mb4_0900_as_cs ESCAPE '!')", filter.where());
        assertArrayEquals(new Object[]{"%cre!%ate!_user!!%"}, filter.args());
    }

    @Test void containsSkipsEmptyCondition() {
        var filter = new Sql.Filter().eq("module", "users").contains("action", null);
        assertEquals(" WHERE (module=?)", filter.where());
        assertArrayEquals(new Object[]{"users"}, filter.args());
    }

    @Test void utcKeepsMillisecondPrecisionAndIgnoresLocalZone() {
        assertEquals(LocalDateTime.of(2026, 1, 1, 12, 0, 0, 123_000_000), Sql.utc("2026-01-01T12:00:00.123Z"));
    }

    @Test void dateBoundsUseInclusiveFromAndExclusiveTo() {
        var filter = new Sql.Filter().add("created_at>=?", Sql.utc("2026-01-01T00:00:00.000Z"))
                .add("created_at<?", Sql.utc("2026-02-01T00:00:00.000Z"));
        assertEquals(" WHERE (created_at>=?) AND (created_at<?)", filter.where());
        assertArrayEquals(new Object[]{
                LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2026, 2, 1, 0, 0),
        }, filter.args());
    }
}
