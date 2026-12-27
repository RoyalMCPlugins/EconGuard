package com.mystipixel.econguard.hooks;

import com.mystipixel.econguard.api.EconGuardAPI;
import com.mystipixel.econguard.api.MoneyEvent;
import net.ess3.api.IUser;
import net.essentialsx.api.v2.events.TransactionEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Reports EssentialsX {@code /pay} to the ledger: Essentials moves the money itself and tells nobody.
 * Only loaded when Essentials is installed.
 */
public final class EssentialsPayReporter implements Listener {

    private final EconGuardAPI ledger;
    private final BooleanSupplier enabled;
    private final Function<UUID, String> profile;

    public EssentialsPayReporter(EconGuardAPI ledger, BooleanSupplier enabled, Function<UUID, String> profile) {
        this.ledger = ledger;
        this.enabled = enabled;
        this.profile = profile;
    }

    // Essentials fires this once the money has moved, on whichever thread ran the payment.
    @EventHandler(priority = EventPriority.MONITOR)
    public void onTransaction(TransactionEvent event) {
        if (!enabled.getAsBoolean()) {
            return;
        }
        // a console or /eco payment has no paying account
        Player payer = event.getRequester() == null ? null : event.getRequester().getPlayer();
        IUser target = event.getTarget();
        BigDecimal amount = event.getAmount();
        if (payer == null || target == null || amount == null) {
            return;
        }
        for (MoneyEvent row : PayRows.transfer(payer.getUniqueId(), payer.getName(), target.getUUID(), target.getName(),
                amount.doubleValue(), profile)) {
            ledger.record(row);
        }
    }
}
