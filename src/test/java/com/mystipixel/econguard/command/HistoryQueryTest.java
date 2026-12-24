package com.mystipixel.econguard.command;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class HistoryQueryTest {

    private static HistoryQuery parse(String... filters) {
        return HistoryQuery.parse(filters, 0, 1_000_000);
    }

    @Test
    void filtersComeInAnyOrder() {
        HistoryQuery query = parse("since:2h", "page:3", "Source:bank", "min:1500.5", "with:Alex");
        assertEquals(new HistoryQuery(3, "bank", 992_800, 1500.5, "Alex",
                " since:2h Source:bank min:1500.5 with:Alex"), query);
        assertEquals(20, query.filter(null, 10).offset());
        assertEquals(new HistoryQuery(1, null, 0, 0, null, ""), parse());
    }

    @Test
    void whatMakesNoSenseIsRefused() {
        for (String bad : new String[]{"page:0", "page:x", "page:", ":5", "bank", "since:7", "since:d", "since:-1d",
                "since:9999999999d", "min:NaN", "min:abc", "color:red"}) {
            assertNull(parse(bad), bad);
        }
    }
}
