## 2026.52.3 - 2026-12-27

### Before you update
- **If you use RoyalItems, update it to 2026.52.4 at the same time.** An older one that writes its name and lore on items makes them count as unpriced. No settings or database tables change.

### Changes
- A material price in `item-values` counts for the plain vanilla item only. RoyalItems 2026.52.4 only shows its lines and doesn't write on items any more, so its items count as plain.
- Items that an older RoyalItems wrote on count as unpriced. The [RoyalItems upgrade notes](https://github.com/RoyalMCPlugins/RoyalItems/blob/main/UPGRADING.md) say how to clean them before you update.

## 2026.52.2 - 2026-12-26

### Before you update
- **Back up first.** Copy `plugins/EconGuard/` and your database. The first start upgrades the database (version 8 to 9). EconGuard 2026.52.1 and older refuse to open it afterwards, so to go back you need the backup.
- Servers that share one database have to be stopped and updated together.
- On MySQL, the database user needs the right `ALTER`.
- All payments, trades, flags and notes are kept. Rows from before the update show no profile.
- Without RoyalSkyblock you will notice no difference, and there is nothing to set up.
- **One new check is on by default, also on existing servers:** `detection.ironman-gains`. It only does something with RoyalSkyblock, and it only alerts staff. The setting is added to your `config.yml` with its comments, after a backup.
- To see profiles, you need RoyalSkyblock 2026.52.2 or newer. EconGuard names the profile itself for `/pay` of EssentialsX and EcoBits. For everything else the other plugin has to send it: RoyalSkyblock 2026.52.4, RoyalTrade 2026.52.2, RoyalAuctions 2026.52.3, RoyalBazaar 2026.52.4, RoyalContests 2026.52.2, RoyalSacks 2026.52.3 and RoyalVotes 2026.52.2 do. Older versions keep working with EconGuard, but without the profile.

### Features
With RoyalSkyblock:

- `/eg history <player>` shows which profile the money or items were on, for both players.
- The new filter `profile:<name>` shows one profile only. Type a space in the name as `_`. `profile:unknown` finds rows without a profile.
- **Ironman alert:** staff get a message when an Ironman profile receives money or items from another player, or from another profile of the same player. Nobody is flagged for it. `detection.ironman-gains.repeat-minutes` (60) limits how often the same alert comes back. Set `enabled: false` to turn it off.
- Flags, trade blocks and account age still count for the player, on all their profiles.
- For developers: `profiles(...)` on `MoneyEvent`, `ItemTransfer` and `Trade`, and two more arguments on the static report methods. The old methods still work.

### Fixes
- With RoyalSkyblock, coop members who take money out of their shared bank are no longer flagged for it. Staff get an alert for large amounts instead. It uses your existing limits `detection.counterparty.threshold` and, for new accounts, `detection.young-incoming-transfer`.
- Money that a player moves between their own profiles stays in the history, but no longer counts toward a flag.

## 2026.52.1 - 2026-12-25

### Before you update
- **Back up first.** Copy `plugins/EconGuard/` and your database. The database is upgraded at the first start, and older versions refuse to open it afterwards.
- Servers that share one database have to be stopped and updated together.
- The tables are now called `econguard_ledger`, `econguard_flags` and `econguard_flag_history`. All data is kept. If you have your own scripts that read the old tables, change the names there.
- On MySQL, the database user needs the rights `ALTER`, `DROP`, `CREATE` and `INSERT`.
- New settings are added to your `config.yml` with their comments, after a backup.
- **Three new checks are on by default**, also on existing servers: `detection.many-payers`, `detection.returned-items` and `detection.item-transfers.bazaar-price-swing`. They only alert staff and never flag a player.
- Payments, trades and auctions now each keep their own rows, up to `max-rows-per-player` (`database.separate-sources`). The database can get bigger because of this.
- `messages.yml` is not changed, so the `/eg` help in the game does not list the new commands on existing servers.

### Features
- Flags have a state. Use `/eg flags mark <player> <reviewing|legit|abuse|open> [note]`. The state `legit` clears the flag.
- `/eg flags [open|reviewing|abuse]` shows only flags with that state. `/eg flags cleared` and `/eg stats` show how flags ended.
- Staff are no longer reminded on join about flags that are already confirmed.
- Flags can go to their own Discord channel (`discord-flag-webhook`). If it is empty, they go to `discord-webhook` as before.
- **Linked accounts:** `/eg alts <player>` shows accounts that joined from the same address. Off by default (`linked-accounts.enabled`). It needs `econguard.alts` and `econguard.admin`.
- It stores the account, the time and a protected code of the address, not the address itself. Records are deleted after 30 days (`linked-accounts.days`). Family members look the same as one player here, so it never flags anyone.
- Linked accounts need the real player address, so turn on address forwarding behind a proxy. Servers that share one database need the same `address-key.txt`.
- RoyalMayors 2026.52.1 can use linked accounts to limit the votes per person (`eligibility.econguard.ballots-per-person` in RoyalMayors). Off by default.
- Messages support hex colours, written as `&#RRGGBB`.
- For developers: `linkedAccounts` in the API.

### Fixes
- A table of another plugin with the same name is left alone.
- The console warns when two running servers use the same server id.

## 2026.52.0 - 2026-12-24

### Before you update
- **Back up first.** Copy `plugins/EconGuard/` and your database. The database is upgraded at the first start and older versions refuse to open it afterwards.
- Servers that share one MySQL database have to be stopped and updated together.
- `/eg flags clear` on its own no longer clears everyone. Use `/eg flags clear --all`.
- **If `storage.type` says MARIADB, read this.** The previous version treated that as SQLite. This version really connects to your MariaDB server. Set it to SQLITE to keep your current flags and history. Any other unknown type now stops the plugin with an error.
- A `config.yml` with a YAML error now stops the plugin at startup. The console names the line.

### Features
- Notes on flags, and a history of who cleared which flag, when and why.
- `/eg economy` shows what the server paid out and took out per day, with an optional daily digest to Discord.
- `/eg who-paid` lists who paid a player.
- Filters for `/eg history`, such as `source:bank since:7d min:1000 with:Player`.
- Large transaction limits per source, a cooldown between alerts, and `retention-days`.
- New settings are added to your `config.yml` with their comments, after a backup.
- An async API and an event when a flag is raised or cleared.

### Fixes
- No ledger rows are lost while the database is down. They wait and are written once it answers.
- Detection covers more cases, and refunds of a player's own money no longer count against them.
- Clearing a flag starts its detection over, also with several servers.
- `/eg reload` with a YAML error keeps the values from before and names the line.

## 2026.50.5 - 2026-12-11

### Features
- expose young-account and flag status in the API (`4f1d0bc`)

## 2026.50.4 - 2026-12-10

### Features
- weigh a sale's price against the worth of the item sold (`6d287c9`)

### Fixes
- the young-sale alert names the item's own worth (`f395744`)
- count a sale only when price and worth are far apart (`70251a1`)

## 2026.50.3 - 2026-12-10

### Features
- alert staff when a new account is paid a large sum for priced items (`d9a2633`)

### Fixes
- check the coins of a trade less the worth of the items sold for them (`af00568`)

## 2026.50.2 - 2026-12-10

### Features
- value traded items and check the side that came out ahead (`d57982d`)

### Fixes
- price only the plain item by material, alert on unpriced items with what was paid (`c801928`)

## 2026.50.1 - 2026-12-10

### Features
- record item transfers in the ledger and show them in history and pair (`151d51d`)

### Fixes
- pair history filters money rows in SQL; note the shared ledger upgrade rule (`ab416cf`)

## 2026.50.0 - 2026-12-10

### Features
- report EcoBits pay transfers to the ledger (`a15a626`)
- report EssentialsX /pay transfers to the ledger (`f3658a8`)
- let several servers share one MySQL ledger and flag list (`5df353d`)

### Fixes
- look up a namespaced pay command under its own plugin (`813f8e1`)
- warn instead of registering the /pay reporter on an EssentialsX without the transaction event (`b765379`)
- keep ledger rows a bad row used to drop, and stop flagging offline veterans as young (#17) (`0fff063`)
- prune the ledger per player and once a day instead of with a whole-table window at startup (`049987c`)
- skip a ledger flush while the previous one is still running (`c3a5586`)
- bound cross-server checks, prune in batches and retry failed flushes (`6fe909c`)

### Documentation
- say each server needs its own database for now (`837d641`)

## 2026.41.0 - 2026-10-10

### Fixes
- check playtime for offline recipients (`a06118d`)
- keep velocity windows across a relog (`9750a00`)
- re-arm flag detection after a flag is cleared (`cbbc0a7`)

### Refactors
- read all player-facing text from config (`b3bb450`)

### Documentation
- add AGENTS.md with the suite's development standards (`a9ad220`)

## 2026.40.0 — 2026-10-03

### 🐛 Fixes
- apply every SQLite pragma, not just the first (`8efcb17`)

## 2026.39.1 — 2026-09-24

### 🐛 Fixes
- store the ledger as utf8mb4 so emoji item names save (`44dc8f5`)
- use the ISO week-year for release versions (`b887f39`)

### 📝 Documentation
- list RoyalTrade among plugins that honour the trade veto (`f48e800`)
- add MIT license (`9d157f5`)

## 2026.39.0 — 2026-09-23

### 🔧 Other
- paper-api 26.2.build.121-stable -> 26.2.build.123-stable (`c80f0a7`)

## 2026.37.0 — 2026-09-13

### 🐛 Fixes
- release at 10:00 Central or later, not exactly 10:00 (`f9176f8`)

## 2026.36.0 — 2026-09-06

### ✨ Features
- enforcement, pair inspection, and a staff join notice (`bbbdc3e`)

### ⚡ Performance
- run the query subcommands off the main thread (`a6e7325`)

### 📝 Documentation
- state the Paper 26.2-or-newer requirement (`676b0a7`)

## 2026.32.0 — 2026-08-07

### ✨ Features
- report anonymous usage stats via bStats (`9352065`)

### ⚡ Performance
- stop blocking the money-event handler on flag lookups (`9e95ac6`)

## 2026.29.1 — 2026-07-17

### 🐛 Fixes
- pass the Modrinth payload as a file, not inline (`27b57f5`)

## 2026.29.0 — 2026-07-17

### ✨ Features
- add flat reflection bridge for consumer plugins (`7503736`)

### ♻️ Refactors
- unify storage on HikariCP with SQLite default + MySQL option (`e924d0e`)
- rename core package to service for suite consistency (`141228b`)

### 📝 Documentation
- add full admin and developer README (`eceb6f3`)

