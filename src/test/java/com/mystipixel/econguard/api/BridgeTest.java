package com.mystipixel.econguard.api;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The static methods other plugins look up by name and parameters: none may ever change or go. */
class BridgeTest {

    @Test
    void everyReporterExistsWithAndWithoutProfiles() throws Exception {
        Class<?> id = UUID.class;
        Class<?> text = String.class;
        Class<?> money = double.class;
        Class<?> items = List.class;
        reporter("record", id, text, text, text, money, boolean.class, money, id, text, text, text);
        reporter("recordItems", id, text, id, text, text, items, text, text);
        reporter("recordTrade", id, text, id, text, text, money, money, items, text, items, text, text);
        reporter("recordPurchase", id, text, id, text, text, money, items, text);
        reporter("recordSaleIncome", id, text, text, text, money, id, text, text, items);
    }

    private static void reporter(String name, Class<?>... parameters) throws Exception {
        Class<?>[] longer = Arrays.copyOf(parameters, parameters.length + 2);
        longer[parameters.length] = String.class;
        longer[parameters.length + 1] = String.class;
        for (Class<?>[] signature : List.of(parameters, longer)) {
            Method method = EconGuard.class.getMethod(name, signature);
            assertTrue(Modifier.isStatic(method.getModifiers()));
            assertEquals(void.class, method.getReturnType());
        }
    }

    // plugins compiled against an older EconGuard may call these
    @Test
    void theConstructorsFromBeforeProfilesAreStillThere() throws Exception {
        MoneyEvent.class.getConstructor(UUID.class, String.class, String.class, String.class, double.class,
                boolean.class, UUID.class, String.class, String.class, double.class, String.class);
        ItemTransfer.class.getConstructor(UUID.class, String.class, UUID.class, String.class, String.class, List.class,
                String.class, String.class);
        Trade.class.getConstructor(UUID.class, String.class, UUID.class, String.class, String.class, double.class,
                double.class, List.class, String.class, List.class, String.class, String.class);
    }
}
