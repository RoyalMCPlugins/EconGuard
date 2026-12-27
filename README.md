# EconGuard

**Economy audit ledger shared by a server's plugins, and anti-abuse / RMT-detection core** for Paper. Requires Paper 26.2 or newer.

EconGuard doesn't move money and has no player-facing features. It's the piece the *other* economy
plugins report to: one ledger, one place to look, one audit trail for a ban or rollback.

Part of a suite with [RoyalBank](https://github.com/RoyalMCPlugins/RoyalBank),
[RoyalAuctions](https://github.com/RoyalMCPlugins/RoyalAuctions) and
[RoyalBazaar](https://github.com/RoyalMCPlugins/RoyalBazaar) — but the API is public and generic, so any
plugin can feed it.

---

## Contents

- [Why a separate plugin](#why-a-separate-plugin)
- [What it can and cannot do](#what-it-can-and-cannot-do)
- [Install](#install)
- [Commands & permissions](#commands--permissions)
- [Configuration](#configuration)
- [The detection signals](#the-detection-signals)
- [Linked accounts](#linked-accounts)
- [Tuning](#tuning)
- [Developer API](#developer-api)
- [Storage](#storage)
- [Building](#building)

---

## Why a separate plugin

Every economy plugin ends up growing its own half-blind anti-abuse layer. The bank sees deposits, the
auction house sees sales, the shop sees purchases — and **none of them see each other**, so the one
pattern that actually matters is invisible to all of them:

> a three-day-old account receives 500M through an auction "sale" of a dirt block, immediately banks
> it, and withdraws it over the next week.

The bank sees a big deposit. The auction house sees a weird sale. Neither sees *RMT*. EconGuard sees
the whole chain because everything reports into one ledger, and correlation runs **across** sources.

That's also why it's a standalone plugin rather than a library: with a library each plugin gets its
own copy of the state and they still can't see each other.

## What it can and cannot do

**Can:** surface suspicious patterns, keep a unified per-player money history, correlate counterparties
across bank/auction/shop/pay, and give you an evidence trail for enforcement.

**Cannot:** prevent real-money trading. RMT is an out-of-game agreement; the in-game half looks exactly
like a legitimate gift. Nothing running on your server can distinguish them with certainty — which is
why EconGuard **flags for staff review** and never auto-punishes. A false ban costs you far more than
a missed flag.

To actually *cap* the damage, pair it with friction in the economy itself: a maximum currency cap, and
limits/cooldowns/tax on player-to-player transfers.

---

## Install

1. Drop `EconGuard.jar` into `plugins/`.
2. Start the server.
3. Any suite plugin present will start reporting automatically — no wiring needed.

EconGuard has no hard dependencies. If it isn't installed, the reporting plugins simply skip the call.

With **EssentialsX** installed, EconGuard also records every player-to-player `/pay` itself (source `pay`,
one row for each side), since EssentialsX reports to nobody. Turn it off with
`integrations.essentials-pay: false`. Console and `/eco` payments are not recorded.

With **EcoBits** installed, EconGuard records its pay commands the same way (`/ecobits pay`,
`/<currency> pay`, `/pay`) for the currency EcoBits gives to Vault; other EcoBits currencies are not
money to EconGuard. Turn it off with `integrations.ecobits-pay: false`.

## Commands & permissions

Base command `/econguard`, aliases **`/eg`**, `/econ`.

| Command | |
|---|---|
| `/eg flags [open\|reviewing\|abuse]` | List flagged accounts, with who is looking at each |
| `/eg flags mark <player> <state> [note]` | `reviewing`: you are on it. `abuse`: confirmed, the flag stays until it is cleared. `legit`: a false alarm, which clears the flag. `open`: back to the start |
| `/eg flags note <player> <text>` | Leave a note on an open flag for the other staff |
| `/eg flags clear <player> [note]` | Clear a player's flags; who did it, when and the note are kept |
| `/eg flags clear --all [note]` | Clear everyone's flags |
| `/eg flags cleared [player] [limit]` | The flags that were cleared, by whom and why |
| `/eg history <player> [limit] [filters]` | That player's unified money history across every source, with the items they traded. Filters in any order: `page:2 source:bank since:7d min:1000 with:Player`. With RoyalSkyblock also the profile, and `profile:Name` |
| `/eg pair <player> <player> [limit]` | What two players sent each other: money totals, then recent payments and item trades |
| `/eg who-paid <player> [days]` | Who paid that player, largest total first (7 days unless you say) |
| `/eg alts <player>` | Accounts that share a connection with that player (needs `linked-accounts`) |
| `/eg economy [days]` | What the server paid out and took out, and the net change (7 days unless you say) |
| `/eg stats` | Ledger size, flag count, detection status |
| `/eg reload` | Reload `config.yml` and `messages.yml` (changes to `storage` need a restart) |

| Node | Default | |
|---|---|---|
| `econguard.admin` | `op` | The commands above |
| `econguard.alts` | `op` | `/eg alts`, together with `econguard.admin` |
| `econguard.alerts` | `op` | Receive alerts and flag notices in chat |

---

## Configuration

```yaml
currency-symbol: "$"        # formatting for alerts only
notify-staff: true          # ping online econguard.alerts holders
discord-webhook: ""         # optional; blank = off
discord-flag-webhook: ""    # flags in a channel of their own; blank uses discord-webhook

storage:
  type: SQLITE              # or MYSQL / MARIADB (fill in the mysql block in config.yml)
  sqlite-file: "econguard.db"
  refresh-seconds: 5        # MySQL: how often flags from other servers are picked up
  server-id: ""             # MySQL: this server's name; empty generates one

database:
  max-rows-per-player: 500  # pruned on startup and daily. 0 = unlimited
  separate-sources: [pay, trade, auction]  # these keep that many rows each, next to the rest
  retention-days: 0         # also remove rows older than this; 0 = no age limit

economy:
  daily-digest: false       # yesterday's economy report to Discord, shortly after midnight
  digest-webhook: ""        # blank uses discord-webhook

# "Young account" definition — see below. Either condition qualifies.
young-account:
  max-age-days: 3
  max-playtime-hours: 10

detection:
  large-transaction: 100000000.0
  large-transaction-sources: {}            # e.g. bazaar: 500000000.0; 0 = no alert for that source
  large-transaction-cooldown-seconds: 0    # seconds between two of these alerts about one player
  young-incoming-transfer: 50000000.0
  velocity:
    enabled: true
    window-minutes: 30
    threshold: 250000000.0
  counterparty:
    enabled: true
    window-minutes: 60
    threshold: 500000000.0
  many-payers:              # alert only
    enabled: true
    window-hours: 24
    payers: 4
    threshold: 50000000.0
  returned-items:           # alert only
    enabled: true
    window-hours: 48
    threshold: 50000000.0
```

All chat text (command output, staff alerts and the flag reasons shown in alerts) is in `messages.yml`. A key missing from your copy uses the plugin's built-in default.

After an update, settings your `config.yml` lacks are added to it with their comments; your own lines are not
changed, and the file from before is kept as `config.yml.bak-<date>`. A `config.yml` that isn't valid YAML
stops the plugin at startup with the line to fix, and on `/eg reload` the values from before stay in use.

## The detection signals

**The `young-account` gate is the core idea.** Several of the signals only fire on *young* accounts,
and that's deliberate: a veteran who legitimately sells a lucky drop for 200M is not suspicious, and
flagging them is how an anti-abuse system trains staff to ignore it. What *is* suspicious is **wealth
arriving with no time invested** — that's the actual RMT fingerprint, and the one thing a buyer can't
fake without playing the game.

An account is "young" if it joined within `max-age-days` **or** has under `max-playtime-hours`
playtime. Either qualifies — an alt farmed to 4 days old but with 20 minutes played is still young.
Servers sharing a MySQL ledger judge the account together: the earliest first join on any of them, and the
time played on all of them, so a long-time player's first visit to a second server doesn't make them "new".

| Signal | Fires when | Gate |
|---|---|---|
| **Large transaction** | any single movement ≥ `large-transaction` | all accounts (informational) |
| **Young incoming transfer** | a young account *receives* ≥ `young-incoming-transfer` in one go | young only |
| **Velocity** | a young account gains ≥ `threshold` incoming within `window-minutes` | young only |
| **Counterparty correlation** | the same payer funds the same receiver ≥ `threshold` within `window-minutes` — **both** are flagged | **all ages** |
| **Many payers** | one player receives ≥ `threshold` from at least `payers` young accounts together within `window-hours` | young payers; alert only |
| **Ironman gains** | with RoyalSkyblock: an Ironman profile receives money or items from another player, or from the player's own other profile | Ironman profiles; alert only |
| **Returned items** | the same kind of item goes both ways between two players within `window-hours` while one gains ≥ `threshold` in money | all ages; alert only |

Counterparty correlation deliberately ignores account age: it catches the *ring*, and the seller in an
RMT ring is usually an established account. That's what a per-plugin anti-abuse layer structurally
cannot see, because the transfers are spread across the bank, the auction house and `/pay`.

A large payment between two players is reported from both sides but announced once. A refund (an action
ending in `refund` with no counterparty, such as an outbid auction) is the player's own money and counts
toward neither velocity nor the young-account checks.

**With RoyalSkyblock** each row also keeps the profile the money or items were on, when the reporting plugin says it
(EconGuard fills it in itself for `/pay`). Everything else stays per person: flags, trade blocks, limits and account age
are about whoever is behind the account, on all their profiles. Two kinds of rows stay in the history but count
toward no flag: money moved between two profiles of one player, and money a coop member takes out of the coop bank that
another member had put in. When the latter reaches the counterparty `threshold` within its window, or
`young-incoming-transfer` within the velocity window for a young account, staff get an alert (each is off when that setting is). Rows from before this, and those whose profile nobody reported, show no profile; `profile:unknown` finds them.
Without RoyalSkyblock none of this applies and there is nothing to set up.

Alerts go to the console, to online `econguard.alerts` holders, and to the Discord webhook (flags to `discord-flag-webhook` when that is set; alerts in quick succession share one message). Staff with
the permission are told when they join how many players wait for review; those confirmed as abuse are not counted.
How cleared flags ended is kept: `/eg flags cleared` shows it for each, and `/eg stats` counts real abuse against
false alarms.

## Linked accounts

`linked-accounts.enabled` (off by default) remembers which accounts join from the same connection. `/eg alts <player>`
shows them, and other plugins can ask, such as RoyalMayors to count one ballot per person.

- **What is stored:** for each account and connection, the account's id and name, the time it was last there, and a
  keyed hash of the address (HMAC-SHA-256, with the key in `plugins/EconGuard/address-key.txt`). The address itself is
  never stored. IPv6 counts by its /64.
- **How long:** a record is deleted `days` (30) after the account was last on that connection, also after you turn the
  option off.
- **What it cannot tell:** brothers, sisters and flatmates share a connection and look the same as one person with two
  accounts. Somebody who always joins from different addresses is not linked at all. So it raises no flags by itself.
- A connection with more than `max-accounts-per-address` accounts (a school, a shared network) links nobody, and
  neither do local addresses, which every player has behind a proxy that does not forward them.
- Servers sharing one database need the same `address-key.txt`: copy it from the first server. A server with another
  one stores nothing and says so in the console.

## The economy report

`/eg economy [days]` adds up every money movement that was reported, by day:

- **Paid out by the server** (faucets): money players received from no other player, such as bazaar sales, bank
  interest and job pay.
- **Taken out by the server** (sinks): money players paid to no other player, such as bazaar purchases and
  bank upgrades.
- **Net change:** the first less the second. Steadily and strongly positive means prices or rewards are inflating
  the economy.
- **Paid between players**, and what is **still on its way**: open bids and sales the seller has not collected
  yet. A tax the selling plugin does not report ends up there too. Neither is part of the net change.

It covers what plugins report to EconGuard, not every coin on the server. Moving your own money into and out of
the bank is neither; `economy.own-money` lists those actions. The totals are kept apart from the ledger for 400
days, so pruning does not touch them, and start with the update that added them. With `economy.daily-digest`
on, yesterday's report goes to Discord once a day, from one server when several share a database.

## Tuning

The defaults are deliberately **high** — they're set for a server with a large currency supply, and on
a small economy they will simply never fire.

Calibrate against your own numbers, not the defaults: look at what an established player's balance
actually is, and set `large-transaction` somewhere around what an unusual-but-legitimate single trade
looks like. Then run for a week and read `/eg flags`. A system that flags twenty accounts a day gets
ignored within a week, and an ignored flag is worth exactly as much as no flag.

---

## Developer API

Feed EconGuard from any plugin. Nothing here compiles against a Royal* plugin — the API is generic.

**Reporting an event:**

```java
import com.mystipixel.econguard.api.*;

EconGuard.get().ifPresent(api -> api.record(
    MoneyEvent.builder(player.getUniqueId(), player.getName())
              .source(Sources.BANK)      // bank pay auction shop admin interest other
              .action("deposit")         // free-form; shown in /eg history
              .amount(amount)
              .incoming(false)           // is the player RECEIVING money?
              .counterparty(otherUuid)   // optional — required for correlation detection
              .item("ecoitems:brazen_sword")   // optional
              .balanceAfter(newBalance)  // optional
              .note("via /ah buy")       // optional
              .profiles(profileId, otherProfileId)   // optional: RoyalSkyblock profiles, null when unknown
              .build()));
```

`EconGuard.get()` returns `Optional.empty()` when the plugin isn't installed, so the `ifPresent` call
above is the whole guard — **no soft-depend check, no `isPluginEnabled`, no reflection.** Your plugin
works with or without it, and the integration is one statement.

**Reporting items that changed hands** (a trade, a gift), one call per direction:

```java
EconGuard.get().ifPresent(api -> api.record(
    ItemTransfer.of(giver.getUniqueId(), giver.getName(), taker.getUniqueId(), taker.getName(),
                    Sources.TRADE, stacks)
                .description("1x NETHERITE_SWORD \"Doombringer\"")));  // optional; named by type without it
```

**Reporting a whole trade** is better when you know both sides, because then the items can be weighed
against what came back:

```java
EconGuard.get().ifPresent(api -> api.record(
    Trade.between(a.getUniqueId(), a.getName(), b.getUniqueId(), b.getName(), Sources.TRADE)
         .coins(aPaid, bPaid)          // what each player handed over
         .items(aGave, bGave)));
```

EconGuard writes the net coins as money rows and each side's items as item rows, puts a value on the
items, and checks the player who came out ahead as if they had been paid the difference. By reflection:
`EconGuard.recordTrade(...)`.

**What an item is worth** comes from the `item-values` table in `config.yml` first, then from
RoyalBazaar's current price when the bazaar lists that exact item. When a large deal only looks fair because that
price is far from the item's base price (`bazaar-price-swing`), staff get an alert. Anything else is *unpriced*:
enchanted, renamed or damaged gear, filled shulkers and custom items nobody listed are never guessed at. An unpriced item
adds nothing to the value, a player who paid with unpriced items is not counted as ahead, and a young
account that is handed several unpriced stacks without giving items back raises an alert for staff
(with what it paid) rather than a flag. When a player who gave unpriced items still came out ahead by
`large-transaction` (or `young-incoming-transfer` for a young account), staff get an alert too, so one
worthless item handed back can't hide a large transfer.
Coins are weighed the same way: a player who sells a 1M item for 1M
gained nothing, while one who sells a 1 coin item for a billion is checked for nearly the whole
billion. A new account that is paid at least `young-incoming-transfer` in a sale that looks fair still
raises a staff alert, because the items may have been the buyer's to begin with. The value used is saved
with the row, so later price changes don't rewrite history. Switches are under
`detection.item-transfers`.

**Sales** (auctions, player shops) are weighed the same way when the reporter passes the item along:
`recordPurchase(...)` when the buyer gets the item, and `recordSaleIncome(...)` for the seller's payout
in place of a plain money event. A buyer who paid far below the item's worth is checked for the
difference, which catches an item handed over through a token-price listing, and a seller paid far
above it is checked for the excess instead of the whole price. RoyalAuctions does this.
Only a wide gap counts: by default the price must be under half the worth, or the worth under half the
price (`detection.item-transfers.sale-gap`), so a good deal or a bazaar price that moved is not a flag.
Two limits to know: an item with no price cannot be judged on the buyer's side, so list valuable gear
in `item-values`; and only sales paid in the server's money are weighed, not other currencies.
On a shared database the part of a sale that counts is kept with its row, so every server totals the same.

Item transfers sit in the ledger beside the money rows and show in `/eg history` and `/eg pair`. They
are not money: they stay out of the money totals and out of `getHistory`. A single `ItemTransfer` is
one direction only, so it is shown with its value but not checked; a `Trade` is. A plugin
that reports by reflection can call `EconGuard.recordItems(...)` instead. `ItemTransfer` needs
EconGuard 2026.50.1 or newer; a plugin that must also run beside an older EconGuard should look the
bridge method up by reflection and skip the report when it is missing. `Trade` needs 2026.50.2.

**Profiles.** On a server with RoyalSkyblock, say which profile each side was on: `profiles(...)` on `MoneyEvent`,
`ItemTransfer` and `Trade`, two more arguments on `recordPurchase`, or by reflection the same static methods with two
more strings at the end (own profile, the other side's). Pass the id from `RoyalSkyblockApi.activeProfileId`, or the one
you stored with a listing, and null for a side you don't know. Never guess: a sale can be paid out while the
seller plays another profile. These need an EconGuard newer than 2026.52.1; an older one lacks the methods.

**The interface:**

```java
public interface EconGuardAPI {
    void record(MoneyEvent event);
    void record(ItemTransfer transfer);
    void record(Trade trade);
    List<Flag> getFlags();                       // these four read the database: call them off the main thread,
    boolean clearFlag(UUID player);              // or use getFlagsAsync, getHistoryAsync and clearFlagAsync
    boolean clearFlag(UUID player, String clearedBy, String note);
    void clearFlags();
    List<MoneyEvent> getHistory(UUID player, int limit);
    CompletableFuture<Set<UUID>> linkedAccounts(UUID player);  // empty unless linked-accounts is on
}

public record Flag(UUID player, String playerName, String type, String reason, long timestamp) {}
```

`EconGuardFlagEvent` is fired on the main thread when a flag is raised or cleared, with the flag and, for a
clear, the staff member and note. Servers sharing a database each fire it for their own changes only.

**Three things to get right:**

- **`incoming` is from the reporting player's perspective.** A bank *deposit* is money leaving their
  purse → `incoming(false)`. An auction *sale* pays the seller → `incoming(true)` on the seller's
  event. Get this backwards and velocity detection points at the wrong side of every trade.
- **Set `counterparty` whenever there is one.** Correlation detection is the signal that catches RMT
  rings, and it's the one that goes quietly dead if the field is left null. A shop purchase has no
  counterparty (the server is); a `/pay` or an auction sale absolutely does.

- **Name the action for what happened.** It is the line staff read in the economy report. When a player only
  gets their own money back, use the first action's name with `-refund` behind it and no counterparty
  (`buy` and `buy-refund`). Report a fee or tax as its own outgoing event with no counterparty.

Add it as a `provided` dependency and `softdepend: [EconGuard]` in your `plugin.yml`.

## Storage

SQLite (`econguard.db`). The main tables are the money ledger, the flag list and the history of cleared
flags (who cleared which flag, and when), with the economy totals per day beside them. Writes are async; the ledger
is pruned to `max-rows-per-player`, counted apart for each of the `separate-sources` (and to `retention-days`, when set) on startup and once a day so it can't grow unbounded on a long-lived server.

Every table starts with `econguard_`, so EconGuard can share a database with other plugins. Before schema 6 the
ledger, the flags and their history were called `ledger`, `flags` and `flag_history`; the first start of a newer
version renames them, with everything in them. On MySQL the database user needs the `ALTER`, `DROP`, `CREATE` and
`INSERT` rights for that. Change any script of your own that reads those tables.

MySQL and MariaDB are supported too (`storage.type: MYSQL` or `MARIADB`), for one server or for several. Any other
type stops the plugin with an error; older versions silently used SQLite for it.

If the database stops answering (a MySQL restart, a network drop, a long lock), no row is lost: rows wait
in memory, up to 100,000, and past that in `pending-ledger.jsonl` in the plugin folder, and are written
once the database answers again. Rows still waiting at shutdown go to that file too and are written on
the next start. Only a row the database itself refuses (a value it will not store) is dropped, after three
tries, with a warning naming it.

### Several servers, one ledger

Point every server at the same MySQL/MariaDB database and they share one ledger and one set of flags:
`/econguard history` shows a player's payments from every server.

- **Upgrade every server together when the ledger format changes.** The version that added item
  transfers moved the ledger to schema 2, the flag history moved it to schema 3, and the shared account ages moved it to schema 4, flag notes and
  the economy totals moved it to schema 5, schema 6 gave every table a name of its own, flag states moved it to schema 7, linked accounts moved it to schema 8, and profiles moved it to schema 9. Once one server
  has started on a new schema, a server still on an older EconGuard refuses to start its storage against that database until it is updated too.
- **Flags reach every server.** Each server re-reads the flags every `refresh-seconds`, so a player
  flagged on one server is refused on the others (with `block-flagged-trades`) within that time, and
  clearing a flag clears it everywhere. Clearing also starts that player's velocity and collusion
  totals over on every server, so the money staff already looked at does not raise the flag again.
  A server still on an older EconGuard keeps no record of its clears, so clear flags on an updated one.
- **A flag is announced once**, in chat and on Discord, by the server that raised it first. Staff on
  the other servers see it in `/econguard flags` and in the count shown when they join.
- **Detection counts payments from every server.** The velocity and collusion totals read the shared
  ledger, so money split across servers adds up. Each server writes its payments to the database
  about once a second, so two payments on two servers within a second of each other are counted
  together at the next payment, not at once.
- **Account age is shared from the first join after the update.** Playing time from before then counts
  from whichever server knows the most of it; new playing time adds up across servers.
- **Servers that start together take turns migrating the schema** (`econguard_schema_version`), and
  the ledger is pruned once a day by one of them (`econguard_lease`), in small batches so
  other servers' writes don't wait on it.
- **Upgrade one server first** when an old MySQL ledger is still latin1: its one-time conversion to
  utf8mb4 copies the table, and other servers give up waiting for it after two minutes.
- **Give each server its own `server-id`**, or leave it empty and each server keeps a generated one in
  `server-id.txt`. Copying that file to another server makes them look like one server; two running servers
  with the same id are reported in the log.
- **Keep the servers' clocks in sync** (NTP). Ledger times come from the server that recorded them.

## Building

```bash
mvn -DskipTests package     # -> target/EconGuard.jar
```

Maven and JDK 25 (paper-api needs it to compile). Versioning is `year.week.revision` (e.g. `2026.28.0`), matching the eco suite.
