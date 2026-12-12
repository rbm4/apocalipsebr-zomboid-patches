# BeyondMastery dedicated-server experiment

BeyondMastery is enabled by default for testing on the original Project Zomboid **42.23.0-RC1** JAR. Use the matching modified BeyondTen B42 Lua on both the server and the clients, with the existing PostgreSQL entity integration on the server. Set `-Dapocbr.beyondMastery.enabled=false` to disable the module. Future BeyondMastery experiments should default to enabled during this testing phase and keep an explicit off switch. BeyondTen retains its Lua carry adapter when the Java bridge is absent and continues to use its Lua adapter in single-player.

## Live mastery state

BeyondTen hydrates its canonical mastery XP through the existing PostgreSQL service and replays changes queued during loading. Its full sync then calls `ApocBRReplaceMasteryRanks(player, ranksByPerkId)`. Mutations publish changed ranks through `ApocBRSetMasteryRank(player, perkId, rank)`. The clear path, native level events, periodic perk scan and world reset account for rank loss or reset. BeyondTen retains its existing `Sync` and `SyncPerk` XP payloads for the client UI.

The agent binds the methods into server Lua at the exit of `LuaManager.init()`. It verifies registered perk IDs, integer ranks from 0 to 10, the Lua owner thread, and that the player is still the active object for its online ID. BeyondTen Build 42 awards ten mastery ranks above native level 10, continuing the existing XP curve through level 20. A snapshot accepts up to 256 perk entries and validates the entire input before publishing it. Java keeps one private, transient field on `IsoPlayer` containing a detached map of positive ranks. Native modifiers use the Java lookup and server Lua can call `ApocBRGetMasteryRank(player, perkId)`. A perk below native level 10 reads as zero. The map clears through `IsoPlayer.OnDeath()` and `GameServer.disconnectPlayer(IsoPlayer, IConnection)`. There are no database schema or save format changes.

The server-side BeyondTen timed-action adapter uses this lookup for its selected perk. Crafting actions can select a perk from the recipe requirements or the recipe's XP awards. It multiplies positive action durations by `1 - 0.05 × rank` with a one-tick floor. At rank five, a matched 120-tick action takes 90 ticks. The client uses its existing mastery XP mirror for the corresponding local calculation.

## Encumbrance calculation and synchronization

1. Vanilla `BodyDamage.Update()` calls `UpdateStrength()`. That method computes carry capacity from the base, the native Strength multiplier, condition deductions, the zero floor, and the player's trait multiplier.
2. BeyondMastery applies **+1 final capacity per rank** at normal return from `UpdateStrength()`, gated on native Strength 10 or higher. Every recalculation starts with vanilla's baseline. A rank change triggers the same native calculation immediately. The matching BeyondTen Lua suppresses its server carry adjustment when the bridge is installed.
3. The agent sends the existing server-to-client `PlayerDamagePacket` to the owning connection when the final capacity changes for a player with mastery. Returning to zero sends the recalculated vanilla capacity. The full mastery sync can resend the current result for a player with mastery, even when capacity is unchanged.
4. Vanilla reads the packet's existing integer into the client player's `maxWeight`. Inventory capacity display, the Heavy Load moodle, and movement penalties use that result. Transfer admission still uses `ItemContainer.getEffectiveCapacity()`, a separate check. Other native damage sends use the same already-calculated `maxWeight`, and packets retain their existing layouts.

The calculation hook is the single place to apply the bonus. Packet serialization and client gameplay consumers use the final value. The calculation reads the cached player field with no Lua evaluation or database work. The native damage packet includes body state, so the experiment sends it on capacity changes and full mastery syncs for players with mastery. Keep packet volume and perceived encumbrance in the multiplayer acceptance check.

## Inventory transfer admission

The inventory header and Heavy Load use the character's `maxWeight`. The main inventory starts with a separate container capacity of **50** in `ItemContainer`. The server hook at the return of `getCapacity()` adds **+1 per Strength mastery rank** to the character's own main inventory, up to the existing native ceiling of 100. This bonus remains independent of hunger, injury and trait modifiers on `maxWeight`. A player at five mastery ranks can have an encumbrance threshold of 42 and a pickup limit of 55.

The hook computes the effective capacity from the vanilla result without changing the saved server container field. The server sends the absolute pickup limit in BeyondTen's `SyncCarryCapacity` command following a strength-rank change or a full mastery sync. The owning client's BeyondTen Lua applies that value to the local main inventory via `setCapacity()`. Native inventory drag and equipped bag checks then see the server's value. The same message restores the normal limit when rank returns to zero. The XP messages and the native damage and item-transaction packets retain their existing layouts.

| Entry point | Capacity decision |
| --- | --- |
| `ISInventoryPane.canPutIn` and `DraggedItems.update` | Call the item or accumulated-weight overload of `ItemContainer.hasRoomFor`. The item overload can also check the owner's main inventory when adding an external item to an equipped bag. |
| `ISInventoryTransferAction.isValid` and `ISGrabItemAction.isValid` | Multiplayer preflight calls Lua's `isItemTransactionConsistent`, which forwards to `TransactionManager.isConsistent`. Single-player uses `hasRoomFor`. The legacy `javaTransferItems` Lua helper also checks raw `getCapacity`. |
| `ItemTransactionPacket.processServer` | Validates requests through `TransactionManager.isConsistent`. Capacity checks differ for vehicle containers, ordinary containers, and direct transfers into a character container. Combining them into a generic cap change would change unrelated admission rules. |
| `TransactionManager.update` and `Transaction.update` | Execute accepted transactions after their duration. A future policy needs defined handling for batched items, existing reservations, and whether changes between acceptance and commit affect the move. |

The change preserves vanilla transaction rules, including paths that did not compare against a personal inventory cap. It extends the capacity used by existing checks without changing the capacity of backpacks, vehicle seats and trunks, floor tiles or world containers. Test external pickup into the main inventory and equipped bags, multi-item pickup, and moves between bags already on the same player.

## Dedicated-server modifier coverage

The Java hooks use the cached player rank at the original outcome calculation. The dedicated Lua compiler hook applies version-specific edits to selected vanilla scripts in memory. Each script uses the original source if its expected anchors differ. Vanilla files stay on disk as installed. These additions use the existing feature switch and the original XP, perk and packet formats.

| Perks | Server outcome |
| --- | --- |
| Fitness | Walking, running, standing, seated, vehicle and sleeping endurance through `IsoPlayer`, plus endurance loss from exercise, server combat, and forcing doors or windows. Rank adds 2% recovery and reduces loss by 2% per rank, before the native stat clamp. BeyondTen suppresses its sampled Fitness adjustment while this engine path is active and retains the other movement contributions. |
| Sneak, Lightfoot, Nimble, Tracking | Native detection modifiers and animal detection, plus Tracking chance and search radius in the server's animal-track request. |
| Woodwork, MetalWelding, Maintenance | Barricade durability, Woodwork build health, repair chance and condition, and Maintenance effects on failed forced door opening and crafting tool wear. Moveable-object window break chance and material-specific scrap and repair rolls use the applicable perk. |
| Cooking, Carving, Flint Knapping, Tailoring | Fresh ingredient use and nutrition, recipe-specific item condition and knapping, and clothing patch quality and recovery. Spoiled ingredient recipes retain their vanilla Cooking branch. |
| Farming, Trapping, PlantScavenging | Harvest and treatment, placement skill stored on traps for later catch rolls, and the server forage focus chance. |
| Husbandry, Butchering | Animal acceptance, hand feeding, petting, and selected butchering yields and chance. Milk and wool stress already reach their native best result by level 10. |
| Electricity, Mechanics | Generator repair, engine restoration and reclaim. Standard vehicle part installation already reaches its native success ceiling when the requirements are met. |
| Doctor | Bandage life, splint and poultice effectiveness, stitch outcomes, and pain from burn treatment and removing glass or bullets. The Only Cure uses the rank for server-side surgical outcomes and earlier wound closure. Its client action Lua uses the mastery XP mirror for procedure time, pain and cleaning effectiveness. |
| Other recipe perks | Timed-action duration and kept-tool wear where a recipe declares a relevant requirement or XP award. Recipe unlocks, research, and work without a player rank retain their vanilla rules. |

The dedicated hooks leave client-owned combat, fishing, movement prediction, and preview values for a separate pass. Additional native calculations remain open, including radio crafting and salvage and installed vehicle part performance. Vanilla electrical salvage chance already reaches 100% at native level 10.

## Validation

### Original-JAR gameplay hooks

The focused Maven package run passed ten tests. The isolated original-JAR fixture exercised default, explicitly enabled, and disabled modes. In enabled mode it verified repair chance, barricade durability, seated Fitness recovery, stamina cost from swinging and forcing, and the Farming rank lookup through the transformed vanilla Lua compiler. The shaded JAR passed the enabled fixture with bytecode verification. All 20 edited vanilla scripts matched their anchors and compiled with the original Kahlua compiler. The local BeyondTen duration fixture verified the 120-to-90 tick change at rank five, including a recipe whose relevant perk appears only in its XP awards. Live dedicated-server gameplay and client parity remain to be verified.

### Encumbrance checks

On Windows with JDK 25, `mvn "-Dtest=BeyondMasteryHookTest,IntegrationInfrastructureTest" package` passed ten tests with the original game classes and production module registry. The enabled fixture calls the Lua bridge, round-trips the vanilla damage packet through its client parser, and verifies the Heavy Load threshold. It exercises native pickup admission below and above the mastered limit and after reset. Kahlua checks exercised the BeyondTen client handler's application of absolute capacity to the correct local player, rejection of invalid capacity, restoration on rank loss, and continued XP sync handling. The [perk modifier map](../reports/2026-12-03-beyondten-perk-modifier-map.md) identifies other native calculation sites.

Live acceptance requires the matching mod and agent on an isolated dedicated server with a real client. Check Strength 10, mastery ranks 1 and 5, hunger or injury changes, an ordinary damage update, rank loss, reconnect and death. Use a carried weight between native and mastered encumbrance thresholds to verify Heavy Load and movement. Test a pickup ending above the vanilla inventory limit and below the mastered limit, then a pickup above the mastered limit on the same drag path.

The level-20 Kahlua fixture exercised the existing XP curve, rank-ten delta and full synchronization, and the rank-five fallback for an older Strength-only bridge. The Only Cure fixture checked native and mastered procedure durations, cleaning strength and pain, and the surgical damage floor with a tourniquet. Live treatment replication still requires a dedicated-server check.
