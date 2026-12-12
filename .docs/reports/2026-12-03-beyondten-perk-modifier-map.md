# Build 42 perk modifier map for BeyondTen

The server can apply mastery to selected gameplay calculations while BeyondTen continues to send mastery XP through its existing `Sync` and `SyncPerk` commands. Keep the native perk range at 0–10 for XP, character data, and packet compatibility. Apply mastery inside individual modifiers, where the operation can define a useful curve, bound probabilities and durations, and preserve behavior at zero mastery.

Target is the original **42.23.0-RC1** JAR, SHA-256 `08bcbefe2c0e1b6ef7993571593d8a8c389a0f9db0765f9d1e3a61df9bf49ee9`. The inventory covers the Maven decompilation and the vanilla `media/lua` tree from the installation beside that JAR. The BeyondTen integration notes refer to the local ApocBR Workshop copy under `Contents/mods/BeyondTen/42`.

## Gameplay modifier map

“Client and server” identifies a boundary that needs separate treatment when both sides calculate, preview, or validate an outcome. A Lua file's directory alone does not establish multiplayer authority. Confirm each selected action's invocation and packet handling before hooking it.

| Area | Vanilla entry points and outputs | Multiplayer boundary |
| --- | --- | --- |
| Strength and encumbrance | `BodyDamage.UpdateStrength` calls `IsoGameCharacter.getWeightMod` and applies condition deductions and the player's weight multiplier. `Moodle.update` computes Heavy Load from the resulting `maxWeight`. `IsoPlayer` uses it for movement penalties. `ItemContainer.hasRoomFor` uses effective container capacity separately. | Compute final capacity on the server and synchronize it to the owner on initial state and changes. The client needs that value for its gameplay calculations as well as display. Preserve the native container checks. |
| Strength, Fitness and Nimble movement | `IsoGameCharacter.calculateWalkSpeed`, `calculateCombatSpeed`, `getClimbRopeSpeed`, `getClimbingFailChanceFloat`, `handleLandingImpact`, `attackFromWindowsLunge`, and `ai/states/Climb*` handle movement speed, strain, falls and animation outcomes. `PathFindRequest` and `ClimbDownState` consume climbing capability indirectly. | Native movement and animation need compatible client behavior. Trace movement validation and each climb state before changing a chance or speed. |
| Fitness and endurance | `IsoPlayer.updateEndurance*` consumes `getPacingMod`, `getFatigueMod`, and `getRecoveryMod`. `CombatManager.applyMeleeEnduranceLoss` and `processWeaponEndurance`, `Fitness.exerciseRepeat` and `TimedActionScript.applyMuscleStrain` cover exertion and strain. `Nutrition.canAddFitnessXp` is an XP eligibility check. | Keep the existing server stats sync. Audit local stamina and exertion prediction for changed effects. Avoid applying both the Lua endurance adapter and an equivalent Java bonus. |
| Sneak, Lightfoot, Nimble, Sprinting and Tracking | `IsoGameCharacter.DoFootstepSound` and `getLightfootMod` affect noise, `IsoZombie.spottedNew/spottedOld` consume `getSneakSpotMod`, `BaseAnimalBehavior.spotted` uses four perks for animal detection, and `AnimalTracks` uses Tracking for chance and range. `IsoGameCharacter.calculateWalkSpeed` uses Sprinting and Nimble. | Treat authoritative detection separately from local footstep and movement behavior. Preserve the native remote-player Sneak payload. |
| Melee damage, shove and weapon skills | `CombatManager.getDamage` uses `HandWeapon.getDamageMod` and `IsoGameCharacter.getHittingMod`. `getShovingMod` feeds hit processing and weapon knockback. Weapon-skill reads also feed `HandWeapon` range, to-hit, speed and fatigue, `calculateCritChance`, `calculateCombatSpeed`, and `IsoTree` hits. | The owner client rolls zombie hits. Trace each `PlayerHitPacket` target path and apply a bonus once in the path that owns that outcome. Server-only changes to stat getters do not update the client's roll. |
| Aiming and Reloading | `CombatManager.calculateHitChanceData/getMovePenalty/getWeatherPenalty/isCriticalHit`, `IsoGameCharacter.updateAimingDelay/updateRecoilVar`, `IsoPlayer.getAiming*Mod`, and `HandWeapon.checkJam/checkUnJam/getRecoilDelay/get*Range` control aim, recoil, range and reliability. Lua `ISReloadWeaponAction.setReloadSpeed` and magazine, rack and chamber actions control reload animation and steps. | Cover the client and server combat paths separately. Reload animations need a matching local calculation if speed changes. Review jam and XP branches separately from the speed formula. |
| Maintenance and item condition | `CombatManager` consumes `IsoGameCharacter.getMaintenanceMod` for condition loss. `InventoryItem.getMaintenanceMod` combines Maintenance and weapon skill for item calculations. `CraftRecipeData` uses relevant skill plus Maintenance on tools. `FixingManager.getChanceOfFail/getCondRepaired` and `RecipeCodeOnCreate` cover repairs and generated condition. | Start at the committed condition mutation. Verify preview parity and disable BeyondTen's equivalent protection for each migrated path. |
| Crafting, construction and moveables | `CraftRecipe` derives relevant skill for time and related calculations. `CraftRecipeData` uses it for tool wear. `BuildAction.getDuration`, `IsoBarricade`, `ISBuildUtil.getWoodHealth` and `ISMoveableSpriteProps` cover time, health, break chance and repair or scrap outcomes. `CraftRecipeManager.validateHasRequiredSkill`, `CraftRecipe.validateHasAutoLearn*Skill`, and build-menu tests are eligibility or unlock paths. | Apply bonuses to duration, output, or condition where each is decided. Audit actions initiated by clients through to server completion. Keep recipe and research eligibility on native skill unless explicitly expanded. |
| Strength interactions | `IsoGameCharacter.getBaseForceOpenChance` and `OpenWindowState.onAttemptFinished` cover windows. `ISForceOpen.attempt` and `IForceableDoor` cover portal actions. `IsoDoor.WeaponHit`, `IsoPlayer` shove checks, `IsoMovingObject.separate`, and `IsoAnimal.canBePicked` cover damage, defense, collision and pickup thresholds. | Validate owner-side animation and object-state commit independently. Some formulas fall through above 10, while others extrapolate linearly. |
| Cooking, Tailoring and medical | `EvolvedRecipe.addItem/getItemsCanBeUse`, `RecipeManager` and `IsoGameCharacter.isKnownPoison` affect food and eligibility. `Clothing.addPatch/canFullyRestore/get*DefenseFromItem` and `ISRemovePatch` affect clothing. Doctor actions use constructors and action completion for timing or treatment. | Trace the produced food, garment and treatment mutations separately from client tooltips, selection, and timing. Mark poison recognition and full-restoration checks as eligibility decisions. |
| Animals, farming, and trapping | `IsoAnimal.tryLure/feedFromHand/petAnimal/milkAnimal/shearAnimal`, `ButcheringUtil` and animal timed actions cover acceptance, stress, yield and time. `SFarmingSystem.harvest` and `IS*PlantAction.complete` cover crop work. `TrapSystem.initObjectModData` captures Trapping for later evaluation. | Apply output and chance on the authority that commits them. For trapping, verify the stored skill consumer and behavior across reloads. Owner UI and timings need their own checks. |
| Fishing and foraging | `Fish.new` and `FishingRod.new` read Fishing, with Strength also in the rod. `ISSearchManager.updateModifiers`, `ISForageIcon`, `forageSystem` and `forageServer.applyFocus` use skill for discovery, focus and items. Client zone displays and fish UI also read skill. | Trace discovery or catch decisions separately from the progress bars and tooltips. Treat forage focus validation and item generation as distinct paths. |
| Mechanics, Electrical, and recipe-specific effects | `VehicleUtils.calculateInstallationSuccess/InstallPart/UninstallPart`, `ISRepairEngine.complete`, `ISTakeEngineParts.complete`, `ISHotwireVehicle`, and `ISFixGenerator` cover success, condition, output and time. `RecipeCodeOnCreate` includes Electricity salvage, Tailoring salvage, Carving condition, Flint Knapping, Cooking, Small Blade and Maintenance effects. | Prioritize server-committed part, item, and world mutations. Keep unlock checks, vehicle UI and XP awards distinct from the mastery modifier. |

### Reads that should keep native semantics

- `IsoGameCharacter.XP`, `LevelPerk`, `LoseLevel`, traits, book eligibility, XP multipliers, and perk serialization. BeyondTen's reservoir and cap detection rely on this behavior.
- `SyncPerks`, join payloads, and native remote-player fields. `GameClient.receiveSyncPerks` writes remote fields and does not update the owner's skill state. `PlayerDamagePacket` is server-to-client in this build and sets the client's current `maxWeight`. Its normal send sites are not a mastery update signal.
- Recipe requirement, research and autolearn checks unless a feature specifically introduces mastery requirements. Some helpers serve both a modifier and an eligibility check, so hook the consumer when those uses should differ.
- Vanilla/admin displays and debug APIs. The extended skill display can continue to use BeyondTen's existing client-side mastery XP mirror.

For example, `CraftRecipe.getTime(IsoGameCharacter)` subtracts a time increment for each relevant skill level above the recipe requirement. Reusing that formula for an arbitrary mastery cap can reach zero or less. A duration bonus needs its own floor. The same class clamps research skill to 0–10 in `normalizeSkillLevel`, so a duration change does not require a research change.

## Server mastery handoff

The current [`ApocBRModEntities` bridge](../features/lua-mod-entities.md) already backs the Lua entity repository. BeyondTen's `ServerMasteryService` loads or seeds `mod_data.beyondten_mastery` by persistent character UUID and applies results on the game thread. PostgreSQL supplies the initial state and committed durability. The live state is the server Lua `canonicalXP` table, which can be ahead of the five-second database flush. Publish a bounded rank projection to Java from that same load and mutation path. Modifier hooks can then use the latest rank directly from memory.

| Boundary in the local mod | Java behavior to add |
| --- | --- |
| `ServerMasteryService.Initialize` and the `loaded` callback in `Server.lua` | Publish one full rank snapshot after hydration and deferred replay. Publish zero bonuses while loading. Reject updates for a stale character session. |
| `writeCanonicalXP` and `addStoredXPFast` | After updating canonical XP and invalidating the rank cache, publish a delta for the changed perk when its effective rank changes. Recovered XP and deferred XP must use the same publication rule. |
| `clearCanonicalXP`, native level changes, and death | Clear or invalidate the projection when XP is cleared or a native perk falls below 10. Restore eligibility when the native level reaches 10 again. Remove the snapshot on death, logout, world reset and shutdown. |
| `sendFullSync` and `sendPerkSync` | Preserve their XP payload and role. Where the client consumes a server-computed result such as carry capacity, also deliver that result at login and on effective changes through a compatible field or a dedicated mod command. Route to the owning local player, including split screen. |

The Java lookup should read detached ranks attached to the live, session-bound player on the game thread. Use a zero-rank fallback when mastery is disabled, unavailable, or stale. A gameplay hook should perform no SQL, Lua calls, or per-tick table construction. The Lua XP curve remains the single source of rank thresholds unless progression itself moves into Java. For each migrated result, suppress the equivalent Lua gameplay adapter only while the Java path is active. This matters immediately for carry, combat damage, maintenance, endurance, reload speed, and timed-action speed.

## First implementation and validation

Start with Strength carry capacity as one end-to-end feature. Add mastery after the vanilla capacity calculation and keep the existing BeyondTen rule of +1 final capacity per rank. Hand the result to the multiplayer owner. Check native Strength 9 and 10, zero mastery, mastery 11 and 15, condition penalties, rank loss and reconnect. For encumbrance, choose a carried weight between the vanilla and mastered thresholds and verify both the Heavy Load moodle and the movement penalty on an actual client. Separately verify inventory transfer at the native container limit. Exercise a damage sync after mastery updates, plus restarts, death, stale sessions and duplicate updates. Keep both Lua gameplay application and native Java gameplay application from firing for the same player and calculation.

The [BeyondMastery experiment guide](../features/beyond-mastery.md) records the installed Strength, Fitness and profession hooks and their validation. The notes below preserve the source audit that informed the gameplay hooks.

## Fitness and profession follow-up

### Fitness endurance

The local B42 `BeyondTen/Bonuses.lua` samples server endurance and adjusts the observed difference. Each Fitness rank currently reduces the net loss by 2% and increases the net recovery by 2%. The same loop applies separate movement-specific contributions from Sprinting, Nimble, Sneak and Lightfooted.

`IsoPlayer.updateEndurance()` runs its walking, running and standing calculations outside the multiplayer client. `updateEnduranceWhileSitting()` and `updateEnduranceWhileInVehicle()` calculate recovery for their own modes. `NetworkPlayerManager` periodically publishes `PlayerStatsPacket` to the owner through `NetworkPlayerAI.syncStats()`. This makes on-foot endurance and rest a candidate for an agent-side modifier using existing stat synchronization. Apply the bonus once to vanilla's actual loss or recovery calculation. The on-foot path delegates to sitting, so count that recovery once. Sleeping, exercise, melee exertion and movement speed are distinct paths. The Lua sample has no source information for its endurance delta. A cutover must disable the sampled Fitness contribution when the engine takes over, preserve the other perk contributions, and explicitly account for the Fitness effects outside the migrated scope.

### Profession actions and results

The local duration adapter wraps `ISBaseTimedAction.adjustMaxTime` and cuts positive durations by **5% per rank** for registered actions and matching recipes. `NetTimedAction.getDuration()` calls the reconstructed action's Lua `getDuration` and invokes `adjustMaxTime` on the server. A migrated duration must be applied once on each side that computes it, preserving the action's instant and indefinite sentinels and the client's progress display.

| Candidate | First integration boundary | Scope decision |
| --- | --- | --- |
| Electrical generator repair | `ISFixGenerator.getDuration` and `complete` | A narrow first action. Vanilla computes duration from Electrical and repairs condition after consuming one scrap. Preserve scrap use and XP. Add a bounded gain to condition and keep the existing duration reduction unless its adapter is replaced. |
| Tailoring patch removal | `ISRemovePatch.getDuration`, `chanceToGetPatchBack` and `complete` | A compact chance experiment. Vanilla chance is 60% at Tailoring 10. Apply mastery before the single server roll and synchronize recovered fabric through the existing path. |
| Farming harvest | `SFarmingSystem.harvest` and `getVegetablesNumber` | A server-owned yield experiment. The existing skill chance already saturates at Farming 10. Add a bounded crop bonus after vanilla computes the yield and decide explicitly how it affects seed counts and secondary produce, which share that total. |
| Handcrafting | `ISHandcraftAction.getDuration` calls `CraftRecipe.getTime(character)` | This Java overload also serves client recipe previews. Keep timing aligned with the client, choose the relevant recipe perk, and prevent the existing 5% Lua adapter from applying twice. Keep research and recipe eligibility on native levels. |
| Mechanics installation and Butchering | `VehicleUtils.calculateInstallationSuccess` and `ButcheringUtil` | The installation helper already returns 100% when requirements are met. Look to repair condition, parts recovered or other outcomes for mastery gains. Butchering uses several separate formulas, including `22 - 2 * skill` as a random upper bound for blood, so raw level extrapolation is unsuitable. |

The [BeyondMastery rank bridge](../features/beyond-mastery.md#live-mastery-state) now accepts full snapshots and individual deltas for registered perks through ten ranks. BeyondTen currently awards the first five ranks. The server timed-action adapter consumes the Java lookup. Fitness endurance and new profession result modifiers remain follow-up work.

## Source index

The direct inventory includes source lines matching `getPerkLevel`, `getPerkInfo`, `getPerkList`, `getSkillLevel`, and the remote Sneak, Strength and Fitness mirrors. The helper inventory follows selected modifier calls that hide a skill read. Rows use the nearest named declaration and list exact matched line numbers. Nested callbacks, multiline expressions, script references and function aliases need their surrounding context before patching. The identifier column shows literal `Perks` references on matched lines. A blank can mean a dynamic perk, an alias or a downstream consumer.

Java locations are relative to the snapshot's `zombie/` directory. Lua locations are relative to the vanilla install's `media/lua/` directory. The index covers these source trees and patterns, with runtime-selected and third-party mod behavior outside its scope.

### Direct Java skill reads

268 matching lines in 42 files.

| Source file | Functions, source lines, and literal perks |
| --- | --- |
| `ai/states/AttackState.java` | `animEvent` 167 (SmallBlade) |
| `ai/states/ClimbOverFenceState.java` | `shouldFallAfterVaultOver` 551 (Fitness) |
| `ai/states/ClimbOverWallState.java` | `execute` 96 (Nimble, Strength) / `setParams` 327 (Strength) |
| `ai/states/ClimbState.java` | `debug` 353, 355, 357, 359, 361, 363 (Fitness, Nimble, Strength) |
| `ai/states/ClimbSystem.java` | `getClimbingMuscleStrain` 59, 60, 61 (Fitness, Nimble, Strength) |
| `ai/states/ClimbThroughWindowState.java` | `checkForFallingBack` 235 (Fitness) |
| `ai/states/CloseWindowState.java` | `exert` 157 (Fitness) |
| `ai/states/GrappledThrownOutWindowState.java` | `checkForFallingBack` 202 (Fitness) |
| `characters/animals/AnimalTracks.java` | `canFindTrack` 92, 94 (Tracking) / `getAndFindNearestTracks` 143 (Tracking) |
| `characters/animals/behavior/BaseAnimalBehavior.java` | `spotted` 1583, 1584, 1585, 1586 (Lightfoot, Nimble, Sneak, Tracking) |
| `characters/animals/IsoAnimal.java` | `addAcceptance` 2435 (Husbandry) / `canBePicked` 3135 (Strength) / `feedFromHand` 2451 (Husbandry) / `hitConsequences` 1114 (Aiming) / `milkAnimal` 1837, 1839 (Husbandry) / `petAnimal` 2461, 2463 (Husbandry) / `shearAnimal` 1791, 1793 (Husbandry) / `tryLure` 2535 (Husbandry) |
| `characters/BodyDamage/Fitness.java` | `exerciseRepeat` 137, 138 (Fitness, Strength) |
| `characters/BodyDamage/Nutrition.java` | `canAddFitnessXp` 251, 254 (Fitness) |
| `characters/ILuaGameCharacter.java` | `(file scope or initializer)` 142, 144 |
| `characters/IsoGameCharacter.java` | `addCombatMuscleStrain` 16416, 16421, 16434, 16475, 16490 (Strength) / `AddXP` 17753, 17755, 17759, 17767, 17772, 17774, 17777, 17783 (Fitness, Strength) / `applyTraits` 11615 / `attackFromWindowsLunge` 14094, 14095 (Fitness, Nimble) / `calculateCombatSpeed` 9817 (Fitness) / `calculateWalkSpeed` 9980, 10010 (Nimble, Sprinting) / `debugAim` 8040 (Aiming) / `DoFootstepSound` 5707 (Lightfoot) / `exertForForcing` 17153 (Fitness) / `fallenOnKnees` 13857 (Nimble) / `getBarricadeStrengthMod` 4424 (Woodwork) / `getBarricadeTimeMod` 4355 (Woodwork) / `getBaseForceOpenChance` 17143 (Strength) / `getClimbingFailChanceFloat` 16562, 16563, 16564 (Fitness, Nimble, Strength) / `getClimbRopeSpeed` 16652 (Fitness, Strength) / `getFatigueMod` 4519 (Fitness) / `getHammerSoundMod` 4328 (Woodwork) / `getHitChancesMod` 4758 (Aiming) / `getHittingMod` 4603 (Strength) / `getLightfootMod` 4544 (Lightfoot) / `getMaintenanceMod` 11360 (Maintenance) / `getMetalBarricadeStrengthMod` 4380, 4400 (MetalWelding, Woodwork) / `getNimbleMod` 4493 (Nimble) / `getPacingMod` 4569 (Fitness) / `getPerkInfo` 10548 / `getPerkLevel` 4808, 4809 / `getPerkList` 2742 / `getPerkToUnit` 15091 / `getRecoveryMod` 4653 (Fitness) / `getShovingMod` 4628 (Strength) / `getSneakSpotMod` 4447 (Sneak) / `getSprintMod` 4783 (Sprinting) / `getWeaponLevel` 11327, 11331, 11335, 11339, 11343, 11347 (Axe, Blunt, LongBlade, SmallBlade, SmallBlunt, Spear) / `getWeightMod` 4733 (Strength) / `getWeldingSoundMod` 4342 (MetalWelding) / `handleLandingImpact` 2473, 2487, 2497, 2498, 2547, 2548, 2551 (Fitness, Nimble) / `isKnownPoison` 11975, 11994 (Cooking) / `level0` 4894 / `LevelPerk` 4855 / `LoseLevel` 4832 / `setPerkLevelDebug` 4815 / `testDefense` 13552, 13553 (Fitness, Strength) / `updateAimingDelay` 11251, 11259 (Aiming) / `updateFitness` 10303 (Fitness) / `updateRecoilVar` 1295 (Aiming) |
| `characters/IsoPlayer.java` | `(file scope or initializer)` 306, 307, 308 / `calculateCritChance` 3824, 3836, 3847, 3872, 3874, 3878, 3882, 3886, 3890, 3895 (Aiming, Axe, Blunt, LongBlade, SmallBlade, SmallBlunt, Spear, Strength) / `checkCanSeeClient` 5979 / `getAimingMod` 1798 (Aiming) / `getAimingRangeMod` 1828 (Aiming) / `getInvAimingMod` 1773 (Aiming) / `getInvAimingRangeMod` 1869 (Aiming) / `getReloadingMod` 1823 (Reloading) / `setFitnessSpeed` 8318 (Fitness) |
| `characters/NetworkPlayerAI.java` | `set` 229 (Husbandry) |
| `CombatManager.java` | `applyKnifeDeathEffect` 4122 (SmallBlade) / `calculateHitChanceData` 2648 (Aiming) / `getHitDamage` 888 (Strength) / `getMovePenalty` 2531 (Aiming, Nimble) / `getWeatherPenalty` 2586 (Aiming) / `isCriticalHit` 3254 (Aiming) |
| `commands/serverCommands/AddXPCommand.java` | `Command` 71 (Fitness) |
| `core/BuildAction.java` | `getDuration` 85 (Woodwork) |
| `debug/debugWindows/AimPlotter.java` | `doRangePlot` 205, 206 (Aiming) / `update` 71 (Aiming, Nimble) |
| `entity/components/crafting/recipe/CraftRecipeManager.java` | `hasPlayerRequiredSkill` 384 / `validateHasRequiredSkill` 364 |
| `inventory/FixingManager.java` | `getChanceOfFail` 175, 177, 178, 183, 184 (FromString) / `getCondRepaired` 212, 213, 214, 216 (FromString) |
| `inventory/InventoryItem.java` | `getMaintenanceMod` 4744 (Maintenance) / `getWeaponLevel` 4760, 4764, 4768, 4772, 4776, 4780 (Axe, Blunt, LongBlade, SmallBlade, SmallBlunt, Spear) |
| `inventory/RecipeManager.java` | `getEvolvedRecipe` 497 (Cooking) / `isAllItemsUsableRotten` 591 (Cooking) / `validateHasRequiredSkill` 349 |
| `inventory/types/AnimalInventoryItem.java` | `DoTooltip` 64, 72 (Husbandry) |
| `inventory/types/Clothing.java` | `addPatch` 1091 (Tailoring) / `canFullyRestore` 1037 (Tailoring) / `getBiteDefenseFromItem` 983 (Tailoring) / `getScratchDefenseFromItem` 989 (Tailoring) |
| `inventory/types/Food.java` | `DoTooltip` 1546 (Cooking) |
| `inventory/types/HandWeapon.java` | `checkJam` 2158, 2159 (Aiming, Strength) / `checkUnJam` 2177 (Aiming) / `getDamageMod` 474, 485, 496 (Axe, Blunt, Spear) / `getFatigueMod` 526, 530, 534 (Axe, Blunt, Spear) / `getKnockbackMod` 541 (Axe) / `getMaxRange` 901 (Aiming) / `getMaxSightRange` 1623 (Aiming) / `getMinSightRange` 1608 (Aiming) / `getRangeMod` 511, 515, 519 (Axe, Blunt, Spear) / `getRecoilDelay` 1297, 1298 (Aiming, Strength) / `getSpeedMod` 547, 590, 619 (Axe, Blunt, Spear) / `getToHitMod` 666, 709, 752 (Axe, Blunt, Spear) / `getWeaponSkill` 822 |
| `iso/IsoMovingObject.java` | `separate` 1270, 1271 (Fitness, Strength) |
| `iso/ISWorldObjectContextMenuLogic.java` | `createMenuEntries` 921 (Strength) / `doBarricadeMenu` 3060 (MetalWelding) / `doGeneratorMenu` 2155 (Electricity) |
| `iso/objects/IsoDoor.java` | `failForceOpen` 3529 (Maintenance) / `WeaponHit` 1068, 1101 (Fitness, Strength) |
| `iso/objects/IsoThumpable.java` | `failForceOpen` 2827 (Maintenance) |
| `network/fields/hit/Player.java` | `set` 88 (Aiming) |
| `network/GameClient.java` | `receiveSyncPerks` 2539, 2540, 2541 / `sendPerks` 2526, 2527, 2528 (Fitness, Sneak, Strength) |
| `network/GameServer.java` | `receiveSyncPerks` 4162, 4163, 4164 |
| `network/packets/connection/ConnectedPacket.java` | `parse` 199, 200, 201 / `write` 312, 313, 314 |
| `scripting/entity/components/crafting/CraftRecipe.java` | `canResearch` 1322, 1331, 1339, 1348, 1358 / `characterHasRequiredSkills` 1574 / `couldBenefitFromRecipeAtHand` 1503, 1505 / `getHighestRelevantSkill` 1113, 1115 / `getHighestRelevantSkillFromXpAward` 1128, 1130 / `getHighestRelevantSkillLevel` 1071, 1072, 1080, 1081, 1089, 1090, 1098, 1099 / `validateHasAutoLearnAllSkill` 918 / `validateHasAutoLearnAnySkill` 899 |
| `scripting/logic/RecipeCodeOnCreate.java` | `dismantleRadio` 505 (Electricity) / `dismantleRadioTV` 544 (Electricity) / `dismantleRadioTwoWay` 492 (Electricity) / `genericFixer` 1152 (Maintenance) / `knappFlake` 1278 (FlintKnapping) / `minorCondition` 1070 / `modifyLidCondition` 296 (Cooking) / `openCan` 700, 702, 704 (Cooking, SmallBlade) / `pickAramidThread` 1345 (Tailoring) / `radioCraft` 574 (Electricity) / `ripClothing` 601 (Tailoring) / `setRandomSpearCondition` 649 (Carving) / `sewHideJacket` 1332 (Tailoring) / `sharpenBladeGeneric` 1104 (Maintenance) |
| `scripting/objects/EvolvedRecipe.java` | `addItem` 228 (Cooking) / `getItemsCanBeUse` 116 (Cooking) |
| `scripting/objects/Fixing.java` | `getSkillLevel` 237 |
| `scripting/objects/TimedActionScript.java` | `applyMuscleStrain` 173 |

### Direct Lua skill reads

259 matching lines in 99 files.

| Source file | Functions, source lines, and literal perks |
| --- | --- |
| `client/DebugUIs/DebugMenu/General/ISStatsAndBody.lua` | `ISStatsAndBody:onSliderChange` 225 (Fitness) |
| `client/Entity/ISUI/CraftRecipe/ISCraftRecipeInfoBox.lua` | `ISCraftRecipeInfoBox:createDynamicChildren` 86 |
| `client/Farming/CFarmingSystem.lua` | `CFarmingSystem:getXp` 32 (Farming) |
| `client/Fishing/FishingDebugWindow.lua` | `FishingDebugWindow:render` 76, 79 (Fishing) |
| `client/Foraging/ISBaseIcon.lua` | `ISBaseIcon:updatePerkLevel` 695, 697 (PlantScavenging) |
| `client/Foraging/ISForageIcon.lua` | `ISForageIcon:checkIsIdentified` 118 (FromString) / `ISForageIcon:getNewCategoryItem` 38 (FromString) / `ISForageIcon:initialise` 128 |
| `client/Foraging/ISSearchManager.lua` | `ISSearchManager:new` 1266 (PlantScavenging) / `ISSearchManager:updateModifiers` 998 (PlantScavenging) |
| `client/Foraging/ISSearchWindow.lua` | `ISSearchWindow:updateSearchFocusCategories` 162 (FromString) |
| `client/Foraging/ISZoneDisplay.lua` | `ISZoneDisplay:getZoneTooltipText` 538 (FromString) / `ISZoneDisplay:new` 878 (PlantScavenging) / `ISZoneDisplay:showNextTip` 189 (PlantScavenging) / `ISZoneDisplay:showPrevTip` 197 (PlantScavenging) / `ISZoneDisplay:updateTips` 235 (PlantScavenging) |
| `client/ISUI/Animal/ISAnimalTracksUI.lua` | `ISAnimalTracksUI:new` 78 (Tracking) |
| `client/ISUI/Animal/ISAnimalUI.lua` | `ISAnimalUI:new` 627 (Husbandry) |
| `client/ISUI/ISGarmentUI.lua` | `ISGarmentUI:doPatch` 134, 136 (Tailoring) |
| `client/ISUI/ISInventoryPane.lua` | `ISInventoryPane:isLiteratureRead` 2616 |
| `client/ISUI/ISInventoryPaneContextMenu.lua` | `ISInventoryPaneContextMenu.addFixerSubOption` 2508, 2509, 2515 / `ISInventoryPaneContextMenu.buildFixingMenu` 2418 (FromString) / `ISInventoryPaneContextMenu.doClothingPatchMenu` 1548, 1550, 1558, 1560, 1568, 1570 (Tailoring) / `ISInventoryPaneContextMenu.doEvorecipeMenu` 4223 (Cooking) / `ISInventoryPaneContextMenu.doLiteratureMenu` 1061, 1068 / `ISInventoryPaneContextMenu.onLiteratureItems` 2803 |
| `client/ISUI/ISLiteratureUI.lua` | `ISLiteratureList:doDrawItem` 92 |
| `client/ISUI/ISWorldObjectContextMenu.lua` | `ISWorldObjectContextMenu.doLightSwitchOption` 1249 (Electricity) |
| `client/ISUI/PlayerStats/ISPlayerStatsUI.lua` | `ISPlayerStatsUI:onOptionMouseDown` 516, 534 / `ISPlayerStatsUI.loadPerks` 726 (fromIndex) / `ISPlayerStatsUI.loadTraits` 704, 705 (Fitness, Strength) |
| `client/PZAPI/ui/organisms/FishWindow.lua` | `onHover` 41 (Fishing) / `update` 161 (Fishing) |
| `client/TimedActions/Animal/ISInspectAnimalTrackAction.lua` | `ISInspectAnimalTrackAction:getDuration` 54 (Tracking) |
| `client/TimedActions/ISMedicalCheckAction.lua` | `ISMedicalCheckAction:new` 85 (Doctor) / `ISMedicalCheckAction:perform` 62 (Doctor) |
| `client/Vehicles/ISUI/ISVehicleMechanics.lua` | `ISVehicleMechanics:doMenuTooltip` 651, 654, 671, 674, 694, 697, 714, 717, 830 (FromString, Mechanics) / `ISVehicleMechanics:doPartContextMenu` 325, 333, 344, 355, 364 (Mechanics) |
| `client/Vehicles/ISUI/ISVehicleMenu.lua` | `ISVehicleMenu.showRadialMenu` 98, 116 (Electricity, Mechanics) |
| `client/Vehicles/ISUI/ISVehiclePartMenu.lua` | `ISVehiclePartMenu.onInstallPart` 194, 197 (Mechanics) |
| `client/Vehicles/TimedActions/ISOpenMechanicsUIAction.lua` | `ISOpenMechanicsUIAction:new` 46 (Mechanics) |
| `client/XpSystem/ISUI/ISCharacterScreen.lua` | `ISCharacterScreen.loadTraits` 614, 615 (Fitness, Strength) |
| `client/XpSystem/ISUI/ISHealthPanel.lua` | `ISHealthPanel:new` 973 (Doctor) |
| `client/XpSystem/ISUI/ISSkillProgressBar.lua` | `ISSkillProgressBar:new` 242 / `ISSkillProgressBar:onMouseUp` 52 / `ISSkillProgressBar:renderPerkRect` 133, 134 |
| `server/BuildingObjects/ISBuildingObject.lua` | `ISBuildingObject:tryBuild` 191 (Woodwork) |
| `server/BuildingObjects/ISBuildIsoEntity.lua` | `ISBuildIsoEntity:setInfo` 661 |
| `server/BuildingObjects/ISBuildUtil.lua` | `buildUtil.getWoodHealth` 47 (Woodwork) |
| `server/BuildingObjects/ISEmptyGraves.lua` | `ISEmptyGraves:create` 19 (Strength) |
| `server/CraftRecipeCode/CraftRecipe_BuildMenu.lua` | `brickWallLvl1Test` 339 (Masonry) / `brickWallLvl2Test` 347 (Masonry) / `composterLvl1Test` 355 (Woodwork) / `composterLvl2Test` 363 (Woodwork) / `metalCounterLvl1Test` 175 (MetalWelding) / `metalCounterLvl2Test` 183 (MetalWelding) / `metalCrateLvl1Test` 191 (MetalWelding) / `metalCrateLvl2Test` 199 (MetalWelding) / `metalDoorLvl1Test` 371 (MetalWelding) / `metalDoorLvl2Test` 379 (MetalWelding) / `metalLockedBigLvl1Test` 207 (MetalWelding) / `metalLockedBigLvl2Test` 215 (MetalWelding) / `metalLockedSmallLvl1Test` 223 (MetalWelding) / `metalLockedSmallLvl2Test` 231 (MetalWelding) / `metalWallLvl1Test` 387 (MetalWelding) / `metalWallLvl2Test` 395 (MetalWelding) / `woodenBarElementLvl1Test` 39 (Woodwork) / `woodenBarElementLvl2Test` 47 (Woodwork) / `woodenBarElementLvl3Test` 55 (Woodwork) / `woodenBookcaseLvl2Test` 63 (Woodwork) / `woodenChairLvl1Test` 71 (Woodwork) / `woodenChairLvl2Test` 79 (Woodwork) / `woodenChairLvl3Test` 87 (Woodwork) / `woodenCrateLvl1Test` 95 (Woodwork) / `woodenCrateLvl2Test` 103 (Woodwork) / `woodenDoorFrameLvl1Test` 243 (Woodwork) / `woodenDoorFrameLvl2Test` 251 (Woodwork) / `woodenDoorFrameLvl3Test` 259 (Woodwork) / `woodenDoorLvl1Test` 315 (Woodwork) / `woodenDoorLvl2Test` 323 (Woodwork) / `woodenDoorLvl3Test` 331 (Woodwork) / `woodenFenceLvl1Test` 267 (Woodwork) / `woodenFenceLvl2Test` 275 (Woodwork) / `woodenFenceLvl3Test` 283 (Woodwork) / `woodenFloorLvl1Test` 291 (Woodwork) / `woodenFloorLvl2Test` 299 (Woodwork) / `woodenFloorLvl3Test` 307 (Woodwork) / `woodenShelvesLvl1Test` 111 (Woodwork) / `woodenShelvesLvl2Test` 119 (Woodwork) / `woodenTableDrawerLvl1Test` 151 (Woodwork) / `woodenTableDrawerLvl2Test` 159 (Woodwork) / `woodenTableDrawerLvl3Test` 167 (Woodwork) / `woodenTableLvl1Test` 127 (Woodwork) / `woodenTableLvl2Test` 135 (Woodwork) / `woodenTableLvl3Test` 143 (Woodwork) / `woodenWallLvl1Test` 15 (Woodwork) / `woodenWallLvl2Test` 23 (Woodwork) / `woodenWallLvl3Test` 31 (Woodwork) |
| `server/Farming/SFarmingSystem.lua` | `SFarmingSystem:harvest` 334 (Farming) |
| `server/Foraging/forageServer.lua` | `applyFocus` 92 (FromString) |
| `server/Vehicles/Vehicles.lua` | `VehicleUtils.calculateInstallationSuccess` 1463, 1472 (FromString) / `VehicleUtils.getPerksTableForChr` 1489 (FromString) / `VehicleUtils.InstallPart` 1439 (Mechanics) / `VehicleUtils.testPerks` 1074 (FromString) / `VehicleUtils.UninstallPart` 1403 (Mechanics) |
| `server/XpSystem/XpUpdate.lua` | `xpUpdate.checkForLosingLevel` 287 / `xpUpdate.displayCharacterInfo` 157 (Doctor) / `xpUpdate.onLoad` 355, 363, 366, 369, 373, 376 (Cooking, Electricity, Farming, Mechanics) / `xpUpdate.onWeaponHitXp` 82 (Aiming) |
| `shared/Definitions/animal/ButcheringUtil.lua` | `ButcheringUtil.addAnimalPart` 228 (Butchering) / `ButcheringUtil.butcherAnimalFromGround` 71, 171 (Butchering) / `ButcheringUtil.getPartChance` 419 (Butchering) |
| `shared/Farming/TimedActions/ISCurePlantAction.lua` | `ISCurePlantAction:complete` 61, 63, 65, 67 (Farming) |
| `shared/Farming/TimedActions/ISFertilizeAction.lua` | `ISFertilizeAction:complete` 62 (Farming) |
| `shared/Farming/TimedActions/ISHarvestPlantAction.lua` | `ISHarvestPlantAction:complete` 56 (Farming) |
| `shared/Farming/TimedActions/ISPlowAction.lua` | `ISPlowAction:complete` 91 (Farming) |
| `shared/Farming/TimedActions/ISSeedActionNew.lua` | `ISSeedActionNew:complete` 57, 64 (Farming) |
| `shared/Farming/TimedActions/ISShovelAction.lua` | `ISShovelAction:update` 19 (Farming) |
| `shared/Fishing/Bobber.lua` | `o.renderFunc` 49 (Fishing) |
| `shared/Fishing/Fish.lua` | `Fish:new` 18 (Fishing) |
| `shared/Fishing/FishingRod.lua` | `FishingRod:new` 14, 15 (Fishing, Strength) |
| `shared/Foraging/forageSystem.lua` | `forageSystem.doPoisonItemSpawn` 2228 / `forageSystem.doRandomAgeSpawn` 2242 / `forageSystem.doWildFoodSpawn` 2268 / `forageSystem.getPerkLevel` 2040, 2045 (FromString) / `forageSystem.giveXP` 2176, 2189 (PlantScavenging) / `forageSystem.hasNeededPerks` 2056 |
| `shared/Logs/ISPerkLog.lua` | `getPerkLevels` 12 (fromIndex) |
| `shared/luautils.lua` | `luautils.updatePerksXp` 478 |
| `shared/Moveables/ISMoveableSpriteProps.lua` | `ISMoveableSpriteProps:getActionTime` 412 / `ISMoveableSpriteProps:getBreakChance` 334 / `ISMoveableSpriteProps:getChanceByDef` 3851 / `ISMoveableSpriteProps:getInfoPanelDescription` 656 / `ISMoveableSpriteProps:getRepairActionTime` 4528 / `ISMoveableSpriteProps:getRepairSkillChance` 4406 / `ISMoveableSpriteProps:getScrapActionTime` 4037 / `ISMoveableSpriteProps:getScrapSkillChance` 3982 / `ISMoveableSpriteProps:hasRequiredSkill` 442, 461, 489 / `ISMoveableSpriteProps:scrapGiveXp` 3830, 3834, 3835 (Electricity) / `ISThumpableSpriteProps:canScrapObject` 4388 (Woodwork) / `ISThumpableSpriteProps:getScrapActionTime` 4321 (Strength) |
| `shared/RadioCom/ISRadioInteractions.lua` | `doSkill` 7 |
| `shared/TimedActions/Animals/ISButcherAnimal.lua` | `ISButcherAnimal:new` 89 (Butchering) |
| `shared/TimedActions/Animals/ISCutAnimalOnHook.lua` | `ISCutAnimalOnHook:new` 90 (Butchering) |
| `shared/TimedActions/Animals/ISGatherBloodFromAnimal.lua` | `ISGatherBloodFromAnimal:new` 239 (Butchering) |
| `shared/TimedActions/Animals/ISMilkAnimal.lua` | `ISMilkAnimal:getDuration` 241 (Husbandry) / `ISMilkAnimal:stress` 17, 19 (Husbandry) |
| `shared/TimedActions/Animals/ISPutAnimalOnHook.lua` | `ISPutAnimalOnHook:new` 114 (Butchering) |
| `shared/TimedActions/Animals/ISRemoveAnimalFromHook.lua` | `ISRemoveAnimalFromHook:new` 101 (Butchering) |
| `shared/TimedActions/Animals/ISRemoveHeadFromAnimal.lua` | `ISRemoveHeadFromAnimal:new` 177 (Butchering) |
| `shared/TimedActions/Animals/ISRemoveLeatherFromAnimal.lua` | `ISRemoveLeatherFromAnimal:new` 144 (Butchering) |
| `shared/TimedActions/Animals/ISRemoveMeatFromAnimal.lua` | `ISRemoveMeatFromAnimal:new` 169 (Butchering) |
| `shared/TimedActions/Animals/ISShearAnimal.lua` | `ISShearAnimal:new` 159 (Husbandry) / `ISShearAnimal:stress` 16, 18 (Husbandry) |
| `shared/TimedActions/ISAddItemInRecipe.lua` | `ISAddItemInRecipe:getDuration` 228 (Cooking) |
| `shared/TimedActions/ISApplyBandage.lua` | `ISApplyBandage:new` 177 (Doctor) |
| `shared/TimedActions/ISBarricadeAction.lua` | `ISBarricadeAction:getDuration` 179, 181 (MetalWelding, Woodwork) |
| `shared/TimedActions/ISChamberRound.lua` | `ISChamberRound:chamberRound` 57 (Reloading) |
| `shared/TimedActions/ISCleanBurn.lua` | `ISCleanBurn:new` 98 (Doctor) |
| `shared/TimedActions/ISComfreyCataplasm.lua` | `ISComfreyCataplasm:new` 98 (Doctor) |
| `shared/TimedActions/ISDestroyStuffAction.lua` | `ISDestroyStuffAction:getDuration` 356 (Strength) |
| `shared/TimedActions/ISDisinfect.lua` | `ISDisinfect:new` 116 (Doctor) |
| `shared/TimedActions/ISDismantleAction.lua` | `ISDismantleAction:getDuration` 102 (Strength) |
| `shared/TimedActions/ISFillGrave.lua` | `ISFillGrave:update` 21 (Strength) |
| `shared/TimedActions/ISFixGenerator.lua` | `ISFixGenerator:complete` 70 (Electricity) / `ISFixGenerator:getDuration` 84 (Electricity) |
| `shared/TimedActions/ISForceOpen.lua` | `ISForceOpen:attempt` 72 (Strength) |
| `shared/TimedActions/ISGarlicCataplasm.lua` | `ISGarlicCataplasm:new` 96 (Doctor) |
| `shared/TimedActions/ISInsertMagazine.lua` | `ISInsertMagazine:animEvent` 84 (Reloading) |
| `shared/TimedActions/ISLightActions.lua` | `ISLightActions:isValidModifyLamp` 72 (Electricity) |
| `shared/TimedActions/ISLoadBulletsInMagazine.lua` | `ISLoadBulletsInMagazine:animEvent` 120 (Reloading) |
| `shared/TimedActions/ISPickAxeGroundCoverItem.lua` | `ISPickAxeGroundCoverItem:new` 210 (Strength) |
| `shared/TimedActions/ISPlantainCataplasm.lua` | `ISPlantainCataplasm:new` 99 (Doctor) |
| `shared/TimedActions/ISRackFirearm.lua` | `ISRackFirearm:start` 32 (Reloading) |
| `shared/TimedActions/ISReadABook.lua` | `ISReadABook:animEvent` 393, 403 / `ISReadABook:doHaloText` 83, 92 / `ISReadABook:update` 39, 50 / `ISReadABook.checkLevel` 128 |
| `shared/TimedActions/ISReloadWeaponAction.lua` | `ISReloadWeaponAction:animEvent` 207 (Reloading) / `ISReloadWeaponAction:loadAmmo` 256 (Reloading) / `ISReloadWeaponAction:perform` 156 (Reloading) / `ISReloadWeaponAction.setReloadSpeed` 79, 81 (Reloading) |
| `shared/TimedActions/ISRemoveBullet.lua` | `ISRemoveBullet:new` 97 (Doctor) |
| `shared/TimedActions/ISRemoveBush.lua` | `ISRemoveBush:complete` 120 (Farming) |
| `shared/TimedActions/ISRemoveGlass.lua` | `ISRemoveGlass:new` 104 (Doctor) |
| `shared/TimedActions/ISRemoveGrass.lua` | `ISRemoveGrass:complete` 43 (Farming) |
| `shared/TimedActions/ISRemovePatch.lua` | `ISRemovePatch:getDuration` 87 (Tailoring) / `ISRemovePatch.chanceToGetPatchBack` 78 (Tailoring) |
| `shared/TimedActions/ISRepairClothing.lua` | `ISRepairClothing:getDuration` 90 (Tailoring) |
| `shared/TimedActions/ISSplint.lua` | `ISSplint:new` 144 (Doctor) |
| `shared/TimedActions/ISStitch.lua` | `ISStitch:new` 159 (Doctor) |
| `shared/TimedActions/ISUnbarricadeAction.lua` | `ISUnbarricadeAction:getDuration` 158 (Woodwork) |
| `shared/Traps/TrapSystem.lua` | `TrapSystem.initObjectModData` 46 (Trapping) |
| `shared/Vehicles/TimedActions/ISHotwireVehicle.lua` | `ISHotwireVehicle:complete` 33 (Electricity) / `ISHotwireVehicle:getDuration` 47 (Electricity) |
| `shared/Vehicles/TimedActions/ISInstallVehiclePart.lua` | `ISInstallVehiclePart:complete` 94 (Mechanics) |
| `shared/Vehicles/TimedActions/ISRemoveBurntVehicle.lua` | `ISRemoveBurntVehicle:checkAddItem` 148, 151, 157 (Mechanics, MetalWelding) / `ISRemoveBurntVehicle:complete` 67 (MetalWelding) / `ISRemoveBurntVehicle:getDuration` 190 (MetalWelding) |
| `shared/Vehicles/TimedActions/ISRepairEngine.lua` | `ISRepairEngine:complete` 44 (Mechanics) |
| `shared/Vehicles/TimedActions/ISRepairLightbar.lua` | `ISRepairLightbar:complete` 46 (Mechanics) |
| `shared/Vehicles/TimedActions/ISTakeEngineParts.lua` | `ISTakeEngineParts:complete` 42 (Mechanics) |
| `shared/Vehicles/TimedActions/ISUninstallVehiclePart.lua` | `ISUninstallVehiclePart:getDuration` 106 (Mechanics) |

### Java modifier helper calls

132 matching lines in 28 files.

| Source file | Functions, source lines, and literal perks |
| --- | --- |
| `ai/states/ClimbDownState.java` | `fallChanceCalculation` 222 |
| `ai/states/ClimbState.java` | `debug` 349 / `fallChanceCalculation` 331 |
| `ai/states/OpenWindowState.java` | `onAttemptFinished` 155 |
| `characters/BodyDamage/BodyDamage.java` | `Update` 2144 / `UpdateStrength` 2006, 2068 |
| `characters/ILuaGameCharacter.java` | `(file scope or initializer)` 258, 260, 262 |
| `characters/ILuaGameCharacterHealth.java` | `(file scope or initializer)` 11 |
| `characters/IsoGameCharacter.java` | `addBlood` 13166 / `calcRunSpeedModByBag` 9793 / `calculateCombatSpeed` 9816 / `debugAim` 8040 (Aiming) / `DoFootstepSound` 5684, 5685, 5687 / `getBarricadeStrengthMod` 4423 / `getBarricadeTimeMod` 4354 / `getBaseForceOpenChance` 17142 / `getClimbingFailChanceFloat` 16560 / `getClimbingFailChanceInt` 16557 / `getFatigueMod` 4518 / `getHitChancesMod` 4757 / `getHittingMod` 4602 / `getLightfootMod` 4543 / `getMaintenanceMod` 11359, 11361 / `getMeleeCombatMod` 11284 / `getMetalBarricadeStrengthMod` 4379 / `getNimbleMod` 4492 / `getPacingMod` 4568 / `getRecoveryMod` 4652 / `getShovingMod` 4627 / `getSneakSpotMod` 4446 / `getSprintMod` 4782 / `getWeaponLevel` 11309, 11310, 11314 / `getWeightMod` 4732 / `processHitDamage` 6205 / `testDefense` 13551 |
| `characters/IsoPlayer.java` | `calculateCritChance` 3847 (Aiming) / `getAimingMod` 1797 / `getAimingRangeMod` 1827 / `getReloadingMod` 1822 / `updateEndurance` 3249, 3288, 3326, 3341 / `updateEnduranceWhileInVehicle` 3215 / `updateEnduranceWhileSitting` 3202 / `updateInternal2` 2444, 2479 / `updateStats_Sleeping` 3069 |
| `characters/IsoZombie.java` | `spottedNew` 2169 / `spottedOld` 2619 |
| `CombatManager.java` | `applyMeleeEnduranceLoss` 3961, 3962 / `applyWeaponLevelDamageModifier` 3925 / `calculateHitChanceData` 2648 (Aiming) / `getDamage` 813 / `processMaintenanceCheck` 525 / `processWeaponEndurance` 1278 |
| `core/TransactionManager.java` | `floorHasRoomFor` 298 / `isConsistent` 250, 274 |
| `debug/debugWindows/AimPlotter.java` | `doRangePlot` 205, 206 (Aiming) |
| `entity/components/crafting/recipe/CraftRecipeData.java` | `processKeepInputItem` 1269, 1276, 1283, 1290, 1299 |
| `inventory/InventoryItem.java` | `damageCheck` 4576 / `getMaintenanceMod` 4719, 4720, 4723, 4724, 4727, 4728, 4731, 4746 / `getWeaponLevel` 4754 / `headConditionCheck` 4821 / `sharpnessCheck` 4619 |
| `inventory/ItemContainer.java` | `canHumanCorpseFit` 870, 874 / `getEffectiveCapacity` 202 / `getFreeCapacity` 276 / `hasRoomFor` 228, 269, 271 |
| `inventory/types/HandWeapon.java` | `getAimingMod` 1208 / `getAimingPerkCritModifier` 1248 / `getAimingPerkHitChanceModifier` 1272 / `getAimingPerkMinAngleModifier` 1280 / `getAimingPerkRangeModifier` 1256 / `getDamageMod` 473 / `getFatigueMod` 525 / `getKnockbackMod` 540 / `getMaxRange` 901 (Aiming) / `getStaggerBackTimeMod` 2500 / `getToHitModifier` 1044 / `getWeaponSkill` 821 / `muscleStrainMod` 816 |
| `inventory/types/InventoryContainer.java` | `DoTooltip` 209, 212 / `getEffectiveCapacity` 134, 135 |
| `iso/objects/IForceableDoor.java` | `getBaseForceOpenChance` 13 |
| `iso/objects/IForceablePortal.java` | `(file scope or initializer)` 10 |
| `iso/objects/IsoBarricade.java` | `addMetal` 202 / `addMetalBar` 163 / `addPlank` 89 |
| `iso/objects/IsoDoor.java` | `getBaseForceOpenChance` 3475 |
| `iso/objects/IsoTree.java` | `WeaponHit` 214 |
| `iso/objects/IsoWindow.java` | `getBaseForceOpenChance` 1515 |
| `pathfind/nativeCode/PathFindRequest.java` | `(file scope or initializer)` 78 |
| `scripting/entity/components/crafting/CraftRecipe.java` | `getHighestRelevantSkill` 1107 / `getHighestRelevantSkillFromXpAward` 1122 / `getHighestRelevantSkillLevel` 1062, 1063, 1066 / `getTime` 199, 202 |
| `scripting/logic/RecipeCodeOnCreate.java` | `minorCondition` 1065, 1067 |
| `scripting/objects/Item.java` | `getToHitModifier` 750 / `InstanceItem` 1633 |
| `vehicles/VehiclePart.java` | `getContainerCapacity` 353 |

The Java debug panels also reference the native getter through method references. See `FirearmPanel.java` 112–115 and `ScenePanel.java` 285. Native perk-level writes and serialization are visible through `IsoGameCharacter.setPerkLevelDebug` and `IsoGameCharacter.XP.save` 17917.

