package com.mystipixel.econguard.command;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class HistoryQueryTest {

    private static HistoryQuery parse(String... filters) {
        return HistoryQuery.parse(filters, 0, 1_000_000);
    }

    @Test
    void filtersComeInAnyOrder() {
        HistoryQuery query = parse("since:2h", "page:3", "Source:bank", "min:1500.5", "with:Alex",
                "profile:Green_Apple");
        assertEquals(new HistoryQuery(3, "bank", 992_800, 1500.5, "Alex", "Green_Apple",
                " since:2h Source:bank min:1500.5 with:Alex profile:Green_Apple"), query);
        assertEquals(20, query.filter(null, null, 10).offset());
        assertEquals(new HistoryQuery(1, null, 0, 0, null, null, ""), parse());
    }

    @Test
    void aProfileIsNamedOrGivenByTheStartOfItsId() {
        Map<String, String> names = Map.of("1234abcd-1", "Green Apple", "5678abcd-1", "Peach");
        assertEquals(List.of("1234abcd-1"), HistoryQuery.profiles("green_apple", names));
        assertEquals(List.of("99990000-a"), HistoryQuery.profiles("99990000-A", names), "a profile that is gone");
        assertEquals(List.of(), HistoryQuery.profiles("unknown", names));
        assertNull(HistoryQuery.profiles("Melon", names));
        assertNull(HistoryQuery.profiles("%", names));
        assertNull(HistoryQuery.profiles("1234", names), "too short to mean one profile");
    }

    @Test
    void whatMakesNoSenseIsRefused() {
        for (String bad : new String[]{"page:0", "page:x", "page:", ":5", "bank", "since:7", "since:d", "since:-1d",
                "since:9999999999d", "min:NaN", "min:abc", "color:red"}) {
            assertNull(parse(bad), bad);
        }
    }
}
