package cloud.apocalipse.pz.agent.features.postgres.player;

import cloud.apocalipse.pz.agent.features.postgres.dictionary.*;

import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.util.*;
import zombie.characters.CheatType;
import zombie.characters.IsoPlayer;
import zombie.characters.SurvivorDesc;
import zombie.inventory.InventoryItem;
import zombie.inventory.InventoryItemFactory;
import zombie.inventory.ItemContainer;
import zombie.inventory.types.InventoryContainer;
import zombie.inventory.types.Moveable;
import zombie.inventory.types.HandWeapon;
import zombie.inventory.types.Food;
import zombie.inventory.types.Clothing;
import zombie.inventory.types.Radio;
import zombie.iso.IsoWorld;
import static cloud.apocalipse.pz.agent.features.postgres.player.PlayerAccess.*;

/** Game-thread half of relational login. Never calls a native binary load method. */
final class PlayerReconstruction {
    private final PlayerReader.Profile source;
    private final Map<Integer,Object> objects=new HashMap<>();
    private final Set<String> handled=new HashSet<>();
    private final PlayerReconstructionLog.Attempt trace;
    private PlayerReconstruction(PlayerReader.Profile source,PlayerReconstructionLog.Attempt trace){this.source=source;this.trace=trace;}
    static IsoPlayer reconstruct(PlayerReader.Profile source,int slot) {
        try(var detached=PlayerConstruction.enter();var trace=PlayerReconstructionLog.begin("RESTORE_PLAYER",slot)) {
            trace.profile(source);if(source==null)return null;
            try {
                IsoPlayer result=new PlayerReconstruction(source,trace).player(slot);
                trace.event("RESTORED","");return result;
            }catch(RuntimeException|LinkageError failure){trace.failure(failure);throw failure;}
        }
    }
    private List<Map<String,Object>> rows(String table) {
        handled.add(table);var result=new ArrayList<>(source.rows(table));
        PlayerReconstructionLog.table(table,result.size());
        result.sort(Comparator.comparingInt(r->r.get("position") instanceof Number n?n.intValue():0));return result;
    }
    private static int id(Object id){return ((Number)Objects.requireNonNull(id,"Missing relational reference")).intValue();}
    private Object ref(Object id){return Objects.requireNonNull(objects.get(id(id)),"Unresolved relational reference");}
    private void register(Object id,Object object){if(objects.putIfAbsent(id(id),Objects.requireNonNull(object))!=null)throw new IllegalStateException("Duplicate relational identity");}
    private IsoPlayer player(int slot) {
        trace.stage("VALIDATE_OWNERSHIP");
        validateOwnership(source);
        trace.stage("CREATE_PLAYER");
        var descriptor=new SurvivorDesc(true);
        IsoPlayer player=new IsoPlayer(IsoWorld.instance.currentCell,descriptor,0,0,0);player.serverPlayerIndex=slot;
        var state=source.one("character_state");register(state.get("character_id"),player);
        set(player,"descriptor",descriptor);
        trace.stage("RESTORE_CHARACTER_FIELDS");
        apply("character_descriptor",descriptor,"character_id");descriptor.setInstance(player);
        apply("character_state",player,"character_id inventory_container_id is_dead source_offset_x source_offset_y on_fire direction");
        // Native load consumes world coordinates directly; source offsets are provenance, not a second translation.
        player.setX(player.setLastX(player.setNextX(((Number)state.get("x")).floatValue())));player.setY(player.setLastY(player.setNextY(((Number)state.get("y")).floatValue())));player.setZ(player.setLastZ(((Number)state.get("z")).floatValue()));
        player.setForwardIsoDirection(zombie.iso.IsoDirections.valueOf((String)state.get("direction")));
        apply("character_effects",player,"character_id");apply("character_presentation",player,"character_id");
        for(var r:rows("character_nutrition"))restoreNutrition(player.getNutrition(),r);
        for(var r:rows("descriptor_extra"))add(get(descriptor,"extra"),r.get("value"));
        for(var r:rows("character_stat"))call(get(player,"stats"),"set",staticCall("zombie.characters.CharacterStat","getById",r.get("stat_key")),((Number)r.get("value")).floatValue());
        traits(player);
        trace.stage("RESTORE_PERKS");perks(player,descriptor);
        trace.stage("RESTORE_SEQUENCES");sequences(player);
        trace.stage("RESTORE_HEALTH");health(player);
        trace.stage("RESTORE_VISUALS");visuals(player);
        trace.stage("RESTORE_INVENTORY");inventory(player);
        trace.stage("RESTORE_COMPONENTS");components();
        trace.stage("FINALIZE_ITEM_VISUALS");finalizeItemVisuals();
        trace.stage("RESTORE_EQUIPMENT");equipment(player);
        trace.stage("FINALIZE_PLAYER");
        for(var r:rows("character_vehicle_return")) {
            for(String name:List.of("x","y","seat","running"))set(player,"savedVehicle"+Character.toUpperCase(name.charAt(0))+name.substring(1),r.get(name));
            player.setZ(0);
        }
        handled.addAll(List.of("snapshot","object"));
        trace.stage("VERIFY_TABLE_COVERAGE");
        for(String table:source.tables().keySet())if(!handled.contains(table)&&!source.rows(table).isEmpty()){
            PlayerReconstructionLog.table(table,source.rows(table).size());throw new IllegalStateException("Unrestored relational table: "+table);
        }
        // Establish native owner references before finalization callbacks, without
        // letting temporary client-profile/migration players join simulation.
        restoreEquipmentState(player,false);
        validateDescriptorIdentity(player.getDescriptor());
        restoreProgressionBaseline(player);
        trace.stage("FINALIZE_PLAYER");
        player.setFemale(descriptor.isFemale());player.InitSpriteParts(descriptor);player.initSpritePartsEmpty();
        player.onWornItemsChanged();
        call(player,"setVariable","Weapon",call(staticCall("zombie.inventory.types.WeaponType","getWeaponType",player),"getType"));
        call(player.getBodyDamage(),"calculateOverallHealth");
        player.setHealth(player.getBodyDamage().getOverallBodyHealth());
        if(Boolean.TRUE.equals(state.get("is_dead"))){player.getBodyDamage().setOverallBodyHealth(0);player.setHealth(0);}
        // Restore persisted fire state without random burns or publishing a temporary burning character.
        if(Boolean.TRUE.equals(state.get("on_fire")))player.setOnFire(true);
        player.remote=true;
        return player;
    }
    private void traits(IsoPlayer player) {
        for(var r:rows("character_trait")) {
            PlayerReconstructionLog.field("trait_key");
            String key=(String)Objects.requireNonNull(r.get("trait_key"),"Missing trait key");
            Object trait=staticCall("zombie.scripting.objects.CharacterTrait","get",staticCall("zombie.scripting.objects.ResourceLocation","of",key));
            if(trait==null){PlayerReconstructionLog.missingTrait(key);continue;}
            // Native load uses CharacterTraits.add to restore both the flags and known list.
            call(get(player,"characterTraits"),"add",trait);
        }
    }
    private void perks(IsoPlayer player,SurvivorDesc descriptor) {
        for(var r:rows("character_perk")) {
            Object perk=staticCall("zombie.characters.skills.PerkFactory$Perks","FromString",r.get("perk_key"));
            if(perk==null||key(perk).equals("MAX"))throw new IllegalStateException("Missing saved perk");
            if(r.get("xp")!=null)put(get(player,"xp.xpMap"),perk,((Number)r.get("xp")).floatValue());
            if(r.get("level")!=null){Object info=create("zombie.characters.IsoGameCharacter$PerkInfo",player);set(info,"perk",perk);set(info,"level",r.get("level"));add(get(player,"perkList"),info);}
            if(r.get("descriptor_xp_boost")!=null)put(get(descriptor,"XPBoostMap"),perk,r.get("descriptor_xp_boost"));
            if(r.get("multiplier")!=null)call(get(player,"xp"),"addXpMultiplier",perk,((Number)r.get("multiplier")).floatValue(),id(r.get("multiplier_min_level")),id(r.get("multiplier_max_level")));
        }
    }
    private void sequences(IsoPlayer player) {
        String[][] sequences={{"character_recipe","knownRecipes","recipe_key"},{"character_read_book","alreadyReadBook","full_type"},
            {"character_print_media","readPrintMedia","media_id"},{"character_media_line","knownMediaLines","line_guid"},{"fitness_body_part","fitness.bodypartToIncStiffness","body_part_key"}};
        for(var sequence:sequences)for(var r:rows(sequence[0]))add(get(player,sequence[1]),r.get(sequence[2]));
        for(var r:rows("character_book_progress")){Object book=create("zombie.characters.IsoGameCharacter$ReadBook");project("character_book_progress",book,r,"character_id position");add(get(player,"readBooks"),book);}
        for(var r:rows("character_literature"))put(get(player,"readLiterature"),r.get("title"),r.get("day"));
        for(var r:rows("character_mechanics"))put(get(player,"mechanicsItem"),((Number)r.get("native_item_key")).longValue(),((Number)r.get("native_value")).longValue());
        for(var r:rows("character_craft_history")){Object entry=create("zombie.characters.PlayerCraftHistory$CraftHistoryEntry");project("character_craft_history",entry,r,"character_id recipe_key");put(get(player,"craftHistory.craftHistory"),r.get("recipe_key"),entry);}
        for(var r:rows("fitness_value")) {
            String name=(String)r.get("map_name");if(!Set.of("stiffnessIncMap","stiffnessTimerMap","regularityMap","exeTimer").contains(name))throw new IllegalStateException("Unknown fitness map");
            Object value;
            if(name.equals("exeTimer"))value=((Number)r.get("integer_value")).longValue();
            else if(name.equals("stiffnessTimerMap"))value=id(r.get("integer_value"));
            else value=((Number)r.get("real_value")).floatValue();
            put(get(player,"fitness."+name),r.get("key"),value);
        }
        restoreCheats(player, rows("character_cheat"));
    }

    private static void restoreCheats(IsoPlayer player, List<Map<String,Object>> rows) {
        player.getCheats().clear();
        player.getExtraInfoFlags().clear();
        Object cheats = get(player, "cheats.cheats");
        Object extra = get(player, "extraInfoFlags.cheats");
        for (var row : rows) {
            if (!Boolean.TRUE.equals(row.get("enabled"))) continue;
            String key = (String) row.get("cheat_key");
            if (key.startsWith("set.")) {
                add(cheats, CheatType.valueOf(key.substring(4)));
            } else if (key.startsWith("extra.set.")) {
                add(extra, CheatType.valueOf(key.substring(10)));
            } else {
                // Old snapshots stored individual booleans and an extra-info byte. The admin
                // tag is derived by 42.23, and the old ghost flag aliases invisibility.
                switch (key) {
                    case "legacy.UnlimitedCarry" -> add(cheats, CheatType.UNLIMITED_CARRY);
                    case "legacy.BuildCheat" -> add(cheats, CheatType.BUILD);
                    case "legacy.HealthCheat" -> add(cheats, CheatType.HEALTH);
                    case "legacy.MechanicsCheat" -> add(cheats, CheatType.MECHANICS);
                    case "legacy.MovablesCheat" -> add(cheats, CheatType.MOVABLES);
                    case "legacy.FarmingCheat" -> add(cheats, CheatType.FARMING);
                    case "legacy.FishingCheat" -> add(cheats, CheatType.FISHING);
                    case "legacy.CanUseBrushTool" -> add(cheats, CheatType.BRUSH_TOOL);
                    case "legacy.FastMoveCheat" -> add(cheats, CheatType.FAST_MOVE);
                    case "legacy.TimedActionInstantCheat" -> add(cheats, CheatType.TIMED_ACTION_INSTANT);
                    case "legacy.UnlimitedEndurance" -> add(cheats, CheatType.UNLIMITED_ENDURANCE);
                    case "legacy.UnlimitedAmmo" -> add(cheats, CheatType.UNLIMITED_AMMO);
                    case "legacy.KnowAllRecipes" -> add(cheats, CheatType.KNOW_ALL_RECIPES);
                    case "extra.GodMod" -> add(cheats, CheatType.GOD_MODE);
                    case "extra.GhostMode", "extra.Invisible" -> add(cheats, CheatType.INVISIBLE);
                    case "extra.NoClip" -> add(cheats, CheatType.NO_CLIP);
                    case "extra.CanHearAll" -> add(cheats, CheatType.CAN_HEAR_EVERYONE);
                    case "extra.ShowAdminTag" -> { }
                    default -> throw new IllegalStateException("Unknown saved cheat: " + key);
                }
            }
        }
    }
    private void health(IsoPlayer player) {
        Object body=player.getBodyDamage();apply("body_damage",body,"character_id");
        for(var r:rows("body_part")) {
            Object part=list(get(body,"bodyParts")).stream().filter(p->key(get(p,"type")).equals(r.get("body_part_key"))).findFirst().orElseThrow();
            project("body_part",part,r,"character_id body_part_key");
        }
        player.getBodyDamage().setBodyPartsLastState();
        if(!source.rows("thermoregulator").isEmpty()) {
            Object thermo=get(body,"thermoregulator");if(thermo==null){thermo=create("zombie.characters.BodyDamage.Thermoregulator",body);set(body,"thermoregulator",thermo);}
            apply("thermoregulator",thermo,"character_id");
            for(var r:rows("thermal_node")) {
                Object node=list(get(thermo,"nodes")).stream().filter(n->key(get(n,"bodyPartType")).equals(r.get("body_part_key"))).findFirst().orElseThrow();
                project("thermal_node",node,r,"character_id body_part_key");
            }
        } else {rows("thermoregulator");rows("thermal_node");}
    }
    private void visuals(IsoPlayer player) {
        Object human=player.getVisual();
        for(var r:rows("human_visual")) {
            project("human_visual",human,r,"character_id hair_r hair_g hair_b beard_r beard_g beard_b skin_r skin_g skin_b natural_hair_r natural_hair_g natural_hair_b natural_beard_r natural_beard_g natural_beard_b");
            for(String color:List.of("hair","beard","skin","natural_hair","natural_beard"))set(human,camel(color)+"Color",color(r,color));
        }
        for(var r:rows("visual")) {
            Object visual=create("zombie.core.skinnedmodel.visual.ItemVisual");register(r.get("id"),visual);
            project("visual",visual,r,"id owner_character_id owner_item_id position tint_r tint_g tint_b hue full_type");
            call(visual,"setItemType",r.get("full_type"));set(visual,"tint",color(r,"tint"));
            set(visual,"hue",r.get("hue")==null?Float.POSITIVE_INFINITY:r.get("hue"));
            if(r.get("owner_character_id")!=null)add(get(human,"bodyVisuals"),visual);
        }
        for(var r:rows("visual_body_value")) {
            Object owner=r.get("character_id")!=null?human:ref(r.get("visual_id"));String channel=(String)r.get("channel");
            if(!Set.of("blood","dirt","holes","basicPatches","denimPatches","leatherPatches").contains(channel))throw new IllegalStateException("Unknown visual channel");
            Object part=convert(type("zombie.characterTextures.BloodBodyPartType"),r.get("body_part_key"));int index=((Number)staticCall("zombie.characterTextures.BloodBodyPartType","ToIndex",part)).intValue();
            byte[] array=(byte[])get(owner,channel);if(array==null){array=new byte[zombie.characterTextures.BloodBodyPartType.MAX.ordinal()];set(owner,channel,array);}
            array[index]=(byte)id(r.get("value"));
        }
    }
    private static Object color(Map<String,Object> row,String prefix) {
        if(row.get(prefix+"_r")==null)return null;
        return new zombie.core.ImmutableColor(id(row.get(prefix+"_r")),id(row.get(prefix+"_g")),id(row.get(prefix+"_b")));
    }
    private void inventory(IsoPlayer player) {
        int inventory=id(source.one("character_state").get("inventory_container_id"));
        for(var r:rows("container")) {
            Object container=id(r.get("id"))==inventory?player.getInventory():new ItemContainer();
            project("container",container,r,"id owner_character_id owner_item_id");register(r.get("id"),container);
        }
        Set<Integer> nativeIds=new HashSet<>();
        Map<Integer,Map<String,Object>> moveables=new HashMap<>();
        for(var r:rows("moveable_state"))if(moveables.put(id(r.get("item_id")),r)!=null)throw new IllegalStateException("Duplicate Moveable state");
        for(var r:rows("item")) {
            PlayerReconstructionLog.subject("item",r.get("id"),r.get("full_type"));
            InventoryItem item=createSavedItem(r,moveables.get(id(r.get("id"))),InventoryItemFactory::CreateItem);
            // One line only when the saved definition cannot be resolved locally.
            if(item==null||!item.getClass().getName().equals(r.get("runtime_class")))trace.event("ITEM_TYPE_MISMATCH","; fullType="+PlayerReconstructionLog.token(r.get("full_type"))+"; expectedClass="+PlayerReconstructionLog.token(r.get("runtime_class"))+"; actualClass="+(item==null?"MISSING":item.getClass().getName()));
            validateItemType(item,r);
            if(item instanceof HandWeapon weapon)weapon.clearAllWeaponParts();
            if(!nativeIds.add(id(r.get("native_id"))))throw new IllegalStateException("Invalid saved item type or identity");
            register(r.get("id"),item);
            project("item",item,r,"id full_type runtime_class save_type source_registry_id texture_name recorded_media_id source_recorded_media_index");
            // Old SQL/journal rows cannot recover independent RGB. Preserve their
            // known custom col color instead of whitening it during final sync.
            restoreItemRgb(item,null);
            if(r.get("texture_name")!=null)set(item,"texture",staticCall("zombie.core.textures.Texture","getSharedTexture",r.get("texture_name")));
            set(item,"recordedMediaIndex",mediaIndex(r.get("recorded_media_id")));
        }
        for(var r:rows("bag_state"))restoreBag((InventoryContainer)ref(r.get("item_id")),(ItemContainer)ref(r.get("container_id")),id(r.get("weight_reduction")));
        for(var r:rows("item_location")) {
            InventoryItem item=(InventoryItem)ref(r.get("item_id"));
            if("container".equals(r.get("relation"))) {
                ItemContainer container=(ItemContainer)ref(r.get("container_id"));
                restoreContainerItem(container,item);
            }
            else if("weapon_attachment".equals(r.get("relation"))) {
                set(item,"partType",r.get("attachment_slot"));call(ref(r.get("parent_item_id")),"attachWeaponPart",item,false);
            }
            else throw new IllegalStateException("Unknown inventory relation");
        }
        for(var r:rows("visual"))if(r.get("owner_item_id")!=null){Object item=ref(r.get("owner_item_id")),visual=ref(r.get("id"));set(item,"visual",visual);call(visual,"setInventoryItem",item);}
        for(String table:List.of("weapon_state","food_state","clothing_state","literature_state","alarm_state","key_state","moveable_state"))for(var r:rows(table)) {
            InventoryItem item=(InventoryItem)ref(r.get("item_id"));
            PlayerReconstructionLog.subject("item",r.get("item_id"),item.getFullType());
            project(table,item,r,"item_id");
        }
        String[][] extras={{"item_extra","extraItems","full_type"},{"food_spice","spices","full_type"},{"literature_recipe","learnedRecipes","recipe_key"}};
        for(var e:extras) {
            Set<Object> initialized=new HashSet<>();
            for(var r:rows(e[0]))restoreItemSequence(e,r,initialized.add(r.get("item_id")));
        }
        for(var r:rows("literature_page")){Object item=ref(r.get("item_id"));Object pages=get(item,"customPages");if(pages==null){pages=new HashMap<>();set(item,"customPages",pages);}put(pages,r.get("page_key"),r.get("text"));}
        for(var r:rows("clothing_patch")){Object item=ref(r.get("item_id")),patch=create("zombie.inventory.types.Clothing$ClothingPatch");project("clothing_patch",patch,r,"item_id body_part_key");Object patches=get(item,"patches");if(patches==null){patches=new HashMap<>();set(item,"patches",patches);}Object part=convert(type("zombie.characterTextures.BloodBodyPartType"),r.get("body_part_key"));put(patches,staticCall("zombie.characterTextures.BloodBodyPartType","ToIndex",part),patch);}
        for(var r:rows("animal_track")){Object track=create("zombie.characters.animals.AnimalTracks");project("animal_track",track,r,"item_id");set(ref(r.get("item_id")),"animalTracks",track);}
        itemMaps();radios();eggs();
        for(var r:rows("container"))set(ref(r.get("id")),"dirty",false);
        call(get(player,"savedInventoryItems"),"addAll",player.getInventory().items);
    }
    static InventoryItem createSavedItem(Map<String,Object> row,Map<String,Object> state,
                                         java.util.function.Function<String,InventoryItem> factory) {
        String fullType=(String)row.get("full_type");
        String sprite=state==null?null:(String)state.get("world_sprite");
        // Moveable.load changes Base.Moveable's runtime full type to Base.<worldSprite>.
        // That derived name is not a script definition and must not be sent to the factory.
        boolean dynamic=Moveable.class.getName().equals(row.get("runtime_class"))
            &&sprite!=null&&!sprite.isBlank()&&("Base."+sprite).equals(fullType);
        InventoryItem item=factory.apply(dynamic?"Base.Moveable":fullType);
        if(item instanceof Moveable furniture&&sprite!=null&&!sprite.isBlank()) {
            if(!furniture.ReadFromWorldSprite(sprite)&&dynamic) {
                PlayerReconstructionLog.moveableFailure(fullType,sprite);
                throw new IllegalStateException("Invalid saved Moveable sprite");
            }
            // Initialize sprite/grid/name properties before projecting saved scalar, light,
            // visual and component state, so sprite defaults cannot overwrite saved values.
            if(get(furniture,"customItem")==null&&!sprite.equalsIgnoreCase((String)get(furniture,"type"))) {
                set(furniture,"type",sprite);set(furniture,"fullType",get(furniture,"module")+"."+sprite);
            }
        }
        return item;
    }
    private void restoreItemSequence(String[] mapping,Map<String,Object> row,boolean first) {
        InventoryItem item=(InventoryItem)ref(row.get("item_id"));Object list=null,value=row.get(mapping[2]);
        PlayerReconstructionLog.subject("item",row.get("item_id"),item.getFullType());
        PlayerReconstructionLog.field(mapping[1]);
        try {
            list=get(item,mapping[1]);
            // Factory/script defaults may be immutable. Native load replaces saved sequences;
            // build each item's own list once, without appending duplicate constructor defaults.
            if(first||list==null){list=new ArrayList<>();set(item,mapping[1],list);}
            add(list,value);
        }catch(RuntimeException failure) {
            trace.event("ITEM_SEQUENCE_FAILED","; table="+mapping[0]+"; field="+mapping[1]
                +"; itemOrdinal="+id(row.get("item_id"))+"; nativeId="+item.getID()
                +"; fullType="+PlayerReconstructionLog.token(item.getFullType())
                +"; collectionClass="+(list==null?"NONE":list.getClass().getName())
                +"; valueClass="+(value==null?"NONE":value.getClass().getName()));
            throw failure;
        }
    }
    static void restoreBag(InventoryContainer bag,ItemContainer contents,int weightReduction) {
        bag.setItemContainer(contents);
        contents.containingItem=bag;contents.inventoryContainer=bag;
        bag.setWeightReduction(weightReduction);
    }
    static void restoreContainerItem(ItemContainer parent,InventoryItem item) {
        parent.items.add(item);parent.includingObsoleteItems.add(item);
        // InventoryContainer.container is its contents, hiding InventoryItem.container (its parent).
        item.setContainer(parent);
    }
    static void validateItemType(InventoryItem item,Map<String,Object> row) {
        if(item==null||!item.getClass().getName().equals(row.get("runtime_class")))throw new IllegalStateException("Invalid saved item type or identity");
        // 42.21.0 InventoryItem.save writes a constant -1 byte; no item saveType accessor exists.
        // Capture persists that sentinel. The factory result's runtime class validates the subtype.
        if(id(row.get("save_type"))!=-1)throw new IllegalStateException("Saved item type changed");
    }
    /** Validate single ownership and bounded root reachability before creating engine objects. */
    static void validateOwnership(PlayerReader.Profile source) {
        int root=id(source.one("character_state").get("inventory_container_id"));
        Map<Integer,Integer> parents=new HashMap<>();Set<Integer> items=new HashSet<>(),containers=new HashSet<>();
        for(var r:source.rows("item"))if(!items.add(id(r.get("id"))))throw new IllegalStateException("Duplicate item");
        for(var r:source.rows("container")) {
            int container=id(r.get("id"));if(!containers.add(container)||items.contains(container))throw new IllegalStateException("Duplicate container");
            if(container!=root){int owner=id(r.get("owner_item_id"));if(!items.contains(owner)||parents.put(container,owner)!=null)throw new IllegalStateException("Invalid container owner");}
        }
        if(!containers.contains(root))throw new IllegalStateException("Missing root inventory");
        Set<Integer> bags=new HashSet<>(),bagContainers=new HashSet<>();
        for(var r:source.rows("bag_state")) {
            int bag=id(r.get("item_id")),contents=id(r.get("container_id"));
            if(!items.contains(bag)||contents==root||!containers.contains(contents)||!Objects.equals(parents.get(contents),bag)
                    ||!bags.add(bag)||!bagContainers.add(contents))throw new IllegalStateException("Invalid bag contents ownership");
        }
        if(bagContainers.size()!=containers.size()-1)throw new IllegalStateException("Missing bag contents ownership");
        Set<String> positions=new HashSet<>();
        for(var r:source.rows("item_location")) {
            int item=id(r.get("item_id")),parent;
            if("container".equals(r.get("relation"))&&r.get("parent_item_id")==null){parent=id(r.get("container_id"));if(!containers.contains(parent))throw new IllegalStateException("Unknown container");}
            else if("weapon_attachment".equals(r.get("relation"))&&r.get("container_id")==null){parent=id(r.get("parent_item_id"));if(!items.contains(parent))throw new IllegalStateException("Unknown weapon");}
            else throw new IllegalStateException("Invalid inventory relation");
            if(!items.contains(item)||parents.put(item,parent)!=null||!positions.add(parent+":"+id(r.get("position"))))throw new IllegalStateException("Duplicate inventory ownership or position");
        }
        for(int item:items) {
            Set<Integer> seen=new HashSet<>();int current=item;
            while(current!=root){if(!seen.add(current)||seen.size()>64)throw new IllegalStateException("Cyclic or oversized inventory");current=Objects.requireNonNull(parents.get(current),"Unreachable inventory item");}
        }
    }
    private static short mediaIndex(Object media) {
        if(media==null)return -1;
        Object recorded=call(staticCall("zombie.radio.ZomboidRadio","getInstance"),"getRecordedMedia");
        Object data=call(recorded,"getMediaData",media);if(data==null)throw new IllegalStateException("Missing saved recorded media");
        return ((Number)get(data,"index")).shortValue();
    }
    private void itemMaps() {
        for(var r:rows("map_state"))set(ref(r.get("item_id")),"mapId",r.get("map_id"));
        for(var r:rows("map_symbol")) {
            Object symbols=get(ref(r.get("item_id")),"symbols"),symbol;
            float x=((Number)r.get("x")).floatValue(),y=((Number)r.get("y")).floatValue();
            float red=id(r.get("color_r"))/255f,green=id(r.get("color_g"))/255f,blue=id(r.get("color_b"))/255f,alpha=id(r.get("color_a"))/255f;
            if("text".equals(r.get("kind")))symbol=call(symbols,Boolean.TRUE.equals(r.get("translated"))?"addTranslatedText":"addUntranslatedText",r.get("text"),r.get("layer_id"),x,y,red,green,blue,alpha);
            else if("texture".equals(r.get("kind")))symbol=call(symbols,"addTexture",r.get("symbol_id"),x,y,red,green,blue,alpha);
            else throw new IllegalStateException("Unknown map symbol");
            project("map_symbol",symbol,r,"item_id position kind color_r color_g color_b color_a text translated layer_id symbol_id");
            restoreMapSymbolBaseline(symbol);
        }
    }
    private void radios() {
        for(var r:rows("radio_state")) {
            Object device=restoreRadioDevice((Radio)ref(r.get("item_id")));
            project("radio_state",device,r,"item_id max_presets recorded_media_id source_media_index");set(device,"mediaIndex",mediaIndex(r.get("recorded_media_id")));
            if(r.get("max_presets")!=null){Object presets=get(device,"presets");call(presets,"clearPresets");set(presets,"maxPresets",r.get("max_presets"));}
        }
        for(var r:rows("radio_preset"))call(get(ref(r.get("item_id")),"deviceData.presets"),"addPreset",r.get("name"),id(r.get("frequency")));
    }
    private void eggs() {
        for(var r:rows("egg_gene")){Object food=ref(r.get("item_id")),genome=get(food,"eggGenome");if(genome==null){genome=new HashMap<>();set(food,"eggGenome",genome);}Object gene=create("zombie.characters.animals.AnimalGene");set(gene,"id",r.get("native_gene_id"));set(gene,"name",r.get("gene_key"));put(genome,r.get("gene_key"),gene);}
        for(var r:rows("egg_allele")){Object gene=call(get(ref(r.get("item_id")),"eggGenome"),"get",r.get("gene_key"));Object allele=create("zombie.characters.animals.AnimalAllele");project("egg_allele",allele,r,"item_id gene_key allele_index");set(gene,"allele"+id(r.get("allele_index")),allele);}
    }
    private void equipment(IsoPlayer player) {
        for(var r:rows("equipment")) {
            InventoryItem item=(InventoryItem)ref(r.get("item_id"));String slot=(String)r.get("slot");
            switch((String)r.get("kind")) {
                // Match IsoPlayer.load: deserialization must not fire OnEquip* callbacks,
                // which may replace restored attachments and reapply gameplay modifiers.
                case "hand" -> {if(slot.equals("primary"))set(player,"primaryHandItem",item);else if(slot.equals("secondary"))set(player,"secondaryHandItem",item);else throw new IllegalStateException("Unknown hand slot");}
                case "worn" -> call(player.getWornItems(),"setItem",registry("zombie.scripting.objects.ItemBodyLocation",slot),item);
                case "attached" -> call(player.getAttachedItems(),"setItem",slot,item);
                default -> throw new IllegalStateException("Unknown equipment relation");
            }
        }
    }
    private void components() {
        Map<Integer,List<Map<String,Object>>> children=new HashMap<>();Map<Integer,Map<String,Object>> roots=new HashMap<>();
        Map<InventoryItem,Object> weights=new IdentityHashMap<>();
        Map<InventoryItem,Object> rgbs=new IdentityHashMap<>();
        Map<Object,Map<String,Object>> entities=new IdentityHashMap<>();
        Map<Object,Set<String>> kinds=new IdentityHashMap<>();
        for(var r:rows("value_node")){if(r.get("parent_id")==null){if(roots.put(id(r.get("component_id")),r)!=null)throw new IllegalStateException("Duplicate component root");}else children.computeIfAbsent(id(r.get("parent_id")),k->new ArrayList<>()).add(r);}
        for(var r:rows("component")) {
            PlayerReconstructionLog.subject("component",r.get("id"),r.get("kind"));
            if(!"complete".equals(r.get("coverage"))||id(r.get("codec_version"))!=PlayerCapture.CODEC_VERSION)throw new IllegalStateException("Incomplete component");
            Object owner=ref(r.get("owner_object_id")),value=value(Objects.requireNonNull(roots.get(id(r.get("id")))),children,new HashSet<>(),0,objects);
            String kind=(String)r.get("kind");
            if(!kinds.computeIfAbsent(owner,k->new HashSet<>()).add(kind))throw new IllegalStateException("Duplicate saved component kind");
            if(kind.equals("lua.modData"))set(owner,"table",value);
            else if(kind.equals("item.weight"))weights.put((InventoryItem)owner,value);
            else if(kind.equals("item.rgb"))rgbs.put((InventoryItem)owner,value);
            else if(kind.equals("item.entityComponents")) {
                if(!(owner instanceof InventoryItem)||!Boolean.TRUE.equals(value))throw new IllegalStateException("Invalid saved component membership");
                entities.computeIfAbsent(owner,k->new LinkedHashMap<>());
            }
            else if(kind.equals("item.byteData")) {
                ByteBuffer buffer=ByteBuffer.wrap((byte[])value);
                PayloadProvenance.copy(value,buffer);set(owner,"byteData",buffer);
            }
            else if(kind.startsWith("entity.")) {
                if(!(owner instanceof InventoryItem))throw new IllegalStateException("Invalid saved component owner");
                entities.computeIfAbsent(owner,k->new LinkedHashMap<>()).put(kind.substring(7),value);
            }
            else if(kind.equals("item.embeddedAnimal"))restoreAnimal(owner,value);
            else throw new IllegalStateException("Unsupported saved component");
        }
        // Decode every payload before membership changes; connect only after all
        // saved fields and final membership are available on the owner.
        entities.forEach(PlayerReconstruction::restoreEntityComponents);
        rgbs.forEach(PlayerReconstruction::restoreItemRgb);
        // Embedded animals and other components may initialize derived item state.
        // The explicit live weight override is applied after all of them, once.
        weights.forEach(PlayerReconstruction::restoreItemWeight);
    }
    static void restoreItemRgb(InventoryItem item,Object value) {
        if(value==null) {
            var color=item.getColor();
            item.setColorRed(item.isCustomColor()?color.r:1);
            item.setColorGreen(item.isCustomColor()?color.g:1);
            item.setColorBlue(item.isCustomColor()?color.b:1);
            return;
        }
        if(!(value instanceof Map<?,?> rgb)||rgb.size()!=3)throw new IllegalStateException("Invalid saved item RGB");
        float[] channels=new float[3];int index=0;
        for(String name:List.of("r","g","b")) {
            Object channel=rgb.get(name);
            if(!(channel instanceof Number number)||!Float.isFinite(number.floatValue())||number.floatValue()<0||number.floatValue()>1)
                throw new IllegalStateException("Invalid saved item RGB");
            channels[index++]=number.floatValue();
        }
        item.setColorRed(channels[0]);item.setColorGreen(channels[1]);item.setColorBlue(channels[2]);
    }
    private void finalizeItemVisuals() {
        float now=(float)zombie.GameTime.getInstance().getWorldAgeHours();
        for(var row:source.rows("item")) {
            InventoryItem item=(InventoryItem)ref(row.get("id"));
            restoreSubtypeBaseline(item,now,zombie.network.GameServer.server);
            item.synchWithVisual();
        }
    }
    static Object restoreRadioDevice(Radio item) {
        Object device=get(item,"deviceData");
        if(device==null){device=create("zombie.radio.devices.DeviceData",item);set(item,"deviceData",device);}
        call(device,"setParent",item);return device;
    }
    static void restoreSubtypeBaseline(InventoryItem item,float now,boolean server) {
        if(item instanceof HandWeapon weapon) {
            if(get(weapon,"magazineType")==null||get(weapon,"magazineType").toString().isBlank())weapon.setContainsClip(false);
            set(weapon,"isMelee",!list(get(weapon,"weaponCategories")).isEmpty());
            set(weapon,"isExplosive","Explosives".equals(get(weapon,"scriptItem.displayCategory")));
        }
        if(item instanceof Clothing)set(item,"lastWetnessUpdate",now);
        if(item instanceof Food food) {
            if(server&&((Number)get(food,"lastAged")).floatValue()==-1)set(food,"lastAged",now);
            if(food.is(zombie.scripting.objects.ItemKey.Food.CORPSE_ANIMAL))invokeDeclared(food,"initAnimalIcons");
        }
        if(item instanceof Radio radio)restoreRadioDevice(radio);
    }
    static void restoreMapSymbolBaseline(Object symbol) {
        call(symbol,"setRotation",((Number)get(symbol,"rotation")).floatValue());
        for(String field:List.of("minZoom","maxZoom"))set(symbol,field,zombie.core.math.PZMath.clamp(((Number)get(symbol,field)).floatValue(),0,24));
    }
    static void restoreNutrition(zombie.characters.BodyDamage.Nutrition nutrition,Map<String,Object> row) {
        nutrition.setCalories(((Number)row.get("calories")).floatValue());
        nutrition.setProteins(((Number)row.get("proteins")).floatValue());
        nutrition.setLipids(((Number)row.get("lipids")).floatValue());
        nutrition.setCarbohydrates(((Number)row.get("carbohydrates")).floatValue());
        // Normalize the native lower bound before invoking the setter. Health is
        // restored separately; loading temporary copies must not replay LOWWEIGHT damage.
        nutrition.setWeight(Math.max(35,((Number)row.get("weight")).doubleValue()));
    }
    static void restoreProgressionBaseline(IsoPlayer player) {
        var xp=player.getXp();
        if(xp.getTotalXp()>player.getXpForLevel(xp.getLevel()+1))xp.setTotalXP(player.getXpForLevel(xp.getLevel()));
        var ai=Objects.requireNonNull(player.getNetworkCharacterAI(),"Missing reconstructed XP checker");
        // Fresh native load normally starts with empty checker maps. Explicitly
        // replace constructor entries so removed perks cannot survive putAll.
        for(String field:List.of("xpMap","xpBoostMap","xpMapMultiplier"))call(get(ai,"xpChecker."+field),"clear");
        ai.updateXpChecker();
        // No LogLevelPerk replay: restoration is not a new gameplay level gain,
        // and temporary profile/migration reconstruction must not fire hooks.
    }
    private static void validateDescriptorIdentity(SurvivorDesc descriptor) {
        if(descriptor.getID()<0||descriptor.getID()==Integer.MAX_VALUE)throw new IllegalStateException("Invalid saved descriptor identity");
    }
    static void publishDescriptorIdentity(IsoPlayer player) {
        SurvivorDesc descriptor=player.getDescriptor();validateDescriptorIdentity(descriptor);
        IsoWorld.instance.survivorDescriptors.put(descriptor.getID(),descriptor);
        // Constructors allocate idCount++, so the watermark must be the next ID.
        if(SurvivorDesc.getIDCount()<=descriptor.getID())SurvivorDesc.setIDCount(descriptor.getID()+1);
    }
    static void restoreEquipmentState(IsoPlayer player,boolean register) {
        InventoryItem primary=player.getPrimaryHandItem(),secondary=player.getSecondaryHandItem();
        // These native load helpers establish item owners without OnEquip* Lua
        // callbacks. A shared two-hand item registers exactly once.
        invokeDeclared(player,"setEquipParent",null,primary,register);
        invokeDeclared(player,"setEquipParent",null,secondary,register&&secondary!=primary);
        player.setUseHandWeapon(primary instanceof HandWeapon weapon?weapon:null);
    }
    static void restoreEntityComponents(Object owner,Map<String,Object> states) {
        // Resolve every saved kind before removing any factory component.
        for(String name:states.keySet()) {
            boolean known=false;
            for(var kind:zombie.entity.ComponentType.values())if(kind.GetComponentClass()!=null&&kind.GetComponentClass().getSimpleName().equals(name)){known=true;break;}
            if(!known)throw new IllegalStateException("Unknown saved component: "+name);
        }
        for(int i=number(get(owner,"componentSize"))-1;i>=0;i--) {
            Object component=call(owner,"getComponentForIndex",i);
            if(!states.containsKey(component.getClass().getSimpleName())
                    &&!Boolean.TRUE.equals(invokeDeclared(owner,"releaseComponent",component)))
                throw new IllegalStateException("Could not release factory component");
        }
        for(var entry:states.entrySet())restoreComponent(owner,entry.getKey(),entry.getValue());
        invokeDeclared(owner,"connectComponents");
    }
    static void restoreItemWeight(InventoryItem item,Object value) {
        if(!(value instanceof Number number)||!Float.isFinite(number.floatValue())||number.floatValue()<0||!item.isCustomWeight())
            throw new IllegalStateException("Invalid saved item weight");
        item.setWeight(number.floatValue());
    }
    private static Object value(Map<String,Object> row,Map<Integer,List<Map<String,Object>>> children,Set<Integer> visited,int depth) {
        return value(row,children,visited,depth,Map.of());
    }
    private static Object value(Map<String,Object> row,Map<Integer,List<Map<String,Object>>> children,Set<Integer> visited,int depth,Map<Integer,Object> references) {
        if(depth>64||!visited.add(id(row.get("id"))))throw new IllegalStateException("Cyclic structured value");
        String kind=(String)row.get("value_kind");
        switch(kind) {
            case "null":return null;case "string":return row.get("text_value");case "boolean":return row.get("boolean_value");
            case "integer":return ((Number)row.get("integer_value")).longValue();case "number":return ((Number)row.get("number_value")).doubleValue();
            case "reference":return Objects.requireNonNull(references.get(id(row.get("reference_object_id"))),"Unresolved structured reference");
            case "opaque": {
                byte[] bytes=HexFormat.of().parseHex((String)row.get("opaque_value"));
                var origin=DictionaryOrigin.of(row.get("source_server_id"),row.get("source_dictionary_namespace_id"),row.get("source_dictionary_view_id"));
                Integer version=row.get("payload_world_version")==null?null:((Number)row.get("payload_world_version")).intValue();
                PayloadProvenance.remember(bytes,new PayloadProvenance.Metadata(origin,version));
                return bytes;
            }
            case "object", "array", "table": {
                Object result=kind.equals("array")?new ArrayList<>():kind.equals("table")?zombie.Lua.LuaManager.platform.newTable():new LinkedHashMap<>();
                for(var child:children.getOrDefault(id(row.get("id")),List.of())) {
                    Object v=value(child,children,visited,depth+1,references);
                    if(result instanceof List<?>){add(result,v);continue;}
                    Object key=switch((String)child.get("key_kind")){case "string"->child.get("key_text");case "number"->((Number)child.get("key_number")).doubleValue();case "boolean"->child.get("key_boolean");default->throw new IllegalStateException("Invalid structured key");};
                    if(kind.equals("table"))call(result,"rawset",key,v);else put(result,key,v);
                }
                return result;
            }
            default:throw new IllegalStateException("Unknown structured value");
        }
    }
    private static void restoreComponent(Object owner,String name,Object state) {
        Object component=null;
        for(int i=0;i<number(get(owner,"componentSize"));i++){Object c=call(owner,"getComponentForIndex",i);if(c.getClass().getSimpleName().equals(name)){component=c;break;}}
        boolean added=component==null;
        if(added)for(var kind:zombie.entity.ComponentType.values())if(kind.GetComponentClass()!=null&&kind.GetComponentClass().getSimpleName().equals(name)){component=kind.CreateComponent();break;}
        if(component==null)throw new IllegalStateException("Unknown saved component: "+name);
        restoreComponentState(component,name,state);
        if(added&&!Boolean.TRUE.equals(invokeDeclared(owner,"addComponent",component)))throw new IllegalStateException("Could not attach saved component: "+name);
    }
    @SuppressWarnings("unchecked")
    private static void restoreComponentState(Object component,String name,Object state) {
        Map<String,Object> fields=(Map<String,Object>)state;
        if(fields.get("nativeFallbackType") instanceof String type){
            PlayerCodecs.restoreFallbackComponent(component,type,(byte[])fields.get("nativePayload"));
            return;
        }
        if(name.equals("SpriteConfig")){restoreSpriteConfig(component,fields);return;}
        if(name.equals("SpriteOverlayConfig")){
            String scriptName=(String)fields.get("scriptFullType");
            String style=(String)fields.get("appliedStyle");
            Object script=scriptName==null?null:zombie.world.ScriptsDictionary.spriteOverlayConfigs.get(scriptName);
            if(scriptName!=null&&script==null)throw new IllegalStateException("Missing sprite overlay script: "+scriptName);
            set(component,"configScript",script);
            set(component,"appliedStyle",null);
            if(style!=null){
                if(script==null||!list(call(script,"getAllStyleNames")).contains(style))throw new IllegalStateException("Missing saved sprite overlay style");
                invokeDeclared(component,"setStyle",style);
            }
            return;
        }
        if(name.equals("Resources")||name.equals("DryingCraftLogic")){
            PlayerCodecs.restoreNativeComponent(component,(byte[])fields.get("nativePayload"));
            return;
        }
        if(name.equals("AttributeContainer")){restoreAttributes(component,(List<Object>)fields.get("attributes"));return;}
        if(name.equals("FluidContainer")){restoreFluid(component,fields);return;}
        for(var e:fields.entrySet()) {
            if(name.equals("CraftBench")&&e.getValue() instanceof Map<?,?> channel){Object target=get(component,e.getKey());set(target,"bits",channel.get("nativeBits"));}
            else set(component,e.getKey(),e.getValue());
        }
        if(name.equals("UiConfig"))invokeDeclared(component,"setSkin",fields.get("xuiSkinName"));
        if(name.equals("EntityScriptInfo"))restoreEntityScriptReference(component);
    }
    static void restoreEntityScriptReference(Object component) {
        String name=(String)get(component,"originalScript");Object script=null;
        if(name!=null) {
            script=Boolean.TRUE.equals(get(component,"originalIsItem"))?
                zombie.scripting.ScriptManager.instance.getItem(name):zombie.scripting.ScriptManager.instance.getGameEntityScript(name);
            if(script==null)throw new IllegalStateException("Missing saved entity script: "+name);
        }
        set(component,"script",script);
    }
    private static void restoreSpriteConfig(Object component,Map<String,Object> state) {
        if(!(state.get("hasScript") instanceof Boolean present))throw new IllegalStateException("Missing SpriteConfig script presence");
        Object script=null;
        boolean master=false;
        if(present) {
            if(!(state.get("scriptFullType") instanceof String fullType)||fullType.isBlank()
                    ||!(state.get("scriptVersion") instanceof Long)||!(state.get("wasLoadedAsMaster") instanceof Boolean))
                throw new IllegalStateException("Invalid saved SpriteConfig state");
            script=zombie.world.ScriptsDictionary.spriteConfigs.get(fullType);
            if(script==null)throw new IllegalStateException("Missing SpriteConfig script: "+fullType);
            master=(Boolean)state.get("wasLoadedAsMaster");
        }
        // Match native load: resolve the current script and retain the saved master flag.
        // Native 42.22.0 reads scriptVersion but does not reject a version mismatch.
        if(script!=null)invokeDeclared(component,"readFromScript",script);
        else set(component,"configScript",null);
        set(component,"wasLoadedAsMaster",master);
        // Restore into an existing component as well as a newly allocated one. These
        // caches belong to the current owner/sprite and must never come from SQL.
        invokeDeclared(component,"initObjectInfo");
    }
    @SuppressWarnings("unchecked")
    private static void restoreAttributes(Object component,List<Object> attributes) {
        call(component,"clear");
        for(Object entry:attributes) {
            var a=(Map<String,Object>)entry;Object attribute=staticCall("zombie.entity.components.attributes.Attribute","TypeFromName",a.get("name"));
            if(attribute==null||!key(get(attribute,"valueType")).equals(a.get("value_type")))throw new IllegalStateException("Attribute registry changed");
            Object value=a.get("value");String kind=(String)a.get("value_type");
            if(kind.equals("Enum"))value=convert(type((String)a.get("enum_class")),((Map<?,?>)value).get("name"));
            else if(kind.equals("EnumSet"))value=enumSet((String)a.get("enum_class"),(List<?>)value);
            else if(kind.equals("EnumStringSet")) {
                Map<?,?> saved=(Map<?,?>)value;Object collection=create("zombie.entity.components.attributes.EnumStringObj");
                set(collection,"enumValues",enumSet((String)a.get("enum_class"),(List<?>)saved.get("enums")));
                for(Object text:(List<?>)saved.get("strings"))add(get(collection,"stringValues"),text);value=collection;
            }
            if(kind.equals("Byte"))value=((Number)value).byteValue();if(kind.equals("Short"))value=((Number)value).shortValue();if(kind.equals("Int"))value=((Number)value).intValue();if(kind.equals("Float"))value=((Number)value).floatValue();
            call(component,"put",attribute,value);
        }
    }
    @SuppressWarnings("unchecked")
    private static void restoreFluid(Object component,Map<String,Object> state) {
        call(component,"Empty",false);
        for(var e:state.entrySet())if(!Set.of("fluids","whitelist","blacklist").contains(e.getKey()))set(component,e.getKey(),e.getValue());
        for(Object entry:(List<?>)state.get("fluids")) {
            var f=(Map<String,Object>)entry;Object fluid=staticCall("zombie.entity.components.fluids.Fluid","Get",f.get("type"));if(fluid==null)throw new IllegalStateException("Missing fluid type");
            Object instance=create("zombie.entity.components.fluids.FluidInstance");set(instance,"fluid",fluid);set(instance,"amount",f.get("amount"));set(instance,"parent",component);
            var color=(Map<String,Object>)f.get("colorOverride");for(var channel:color.entrySet())set(instance,"color."+channel.getKey(),channel.getValue());add(get(component,"fluids"),instance);
        }
        for(String name:List.of("whitelist","blacklist")) {
            Object filter=null;
            if(state.get(name) instanceof Map<?,?> f) {
                filter=create("zombie.entity.components.fluids.FluidFilter");set(filter,"filterType",f.get("filterType"));
                for(Object value:(List<?>)f.get("fluidTypes"))add(get(filter,"fluidEnums"),convert(type("zombie.entity.components.fluids.FluidType"),value));
                for(Object value:(List<?>)f.get("fluidStrings"))add(get(filter,"fluidStrings"),value);
                for(Object value:(List<?>)f.get("categories"))add(get(filter,"categories"),convert(type("zombie.entity.components.fluids.FluidCategory"),value));
            }
            set(component,name,filter);
        }
        invokeDeclared(component,"recalculateCaches",true);
    }
    @SuppressWarnings({"rawtypes","unchecked"})
    private static Object enumSet(String name,List<?> values) {
        Class type=type(name);EnumSet set=EnumSet.noneOf(type);
        for(Object entry:values)set.add((Enum)convert(type,((Map<?,?>)entry).get("name")));return set;
    }
    @SuppressWarnings("unchecked")
    private static void restoreAnimal(Object owner,Object state) {
        Map<String,Object> saved=(Map<String,Object>)state;
        Object animal=create("zombie.characters.animals.IsoAnimal",IsoWorld.instance.currentCell,
                ((Number)saved.get("x")).intValue(),((Number)saved.get("y")).intValue(),((Number)saved.get("z")).intValue(),saved.get("type"),saved.get("breed"));
        for(var e:saved.entrySet())if(!Set.of("x","y","z","wild","breed","female","stats","modData","genome","data","zoneId","direction","savedAtGameTimeMillis","motherAnimalId","attachedTree","hook","playerAcceptance","onlineID").contains(e.getKey()))set(animal,e.getKey(),e.getValue());
        var actor=(zombie.characters.animals.IsoAnimal)animal;
        actor.setX(actor.setLastX(actor.setNextX(((Number)saved.get("x")).floatValue())));
        actor.setY(actor.setLastY(actor.setNextY(((Number)saved.get("y")).floatValue())));
        actor.setZ(actor.setLastZ(((Number)saved.get("z")).floatValue()));
        call(get(animal,"descriptor"),"setFemale",saved.get("female"));set(animal,"table",saved.get("modData"));
        call(animal,"setForwardIsoDirection",convert(type("zombie.iso.IsoDirections"),saved.get("direction")));
        Object zone=saved.get("zoneId");set(animal,"animalZone",zone==null?null:call(IsoWorld.instance.metaGrid.animalZoneHandler,"getZone",UUID.fromString((String)zone)));
        for(var stat:((Map<String,Object>)saved.get("stats")).entrySet())call(get(animal,"stats"),"set",staticCall("zombie.characters.CharacterStat","getById",stat.getKey()),((Number)stat.getValue()).floatValue());
        Object genome=get(animal,"fullGenome");call(genome,"clear");
        for(var e:((Map<?,?>)saved.get("genome")).entrySet()) {
            var g=(Map<String,Object>)e.getValue();Object gene=create("zombie.characters.animals.AnimalGene");set(gene,"id",g.get("id"));set(gene,"name",g.get("name"));
            for(String name:List.of("allele1","allele2")){Object allele=create("zombie.characters.animals.AnimalAllele");for(var field:((Map<String,Object>)g.get(name)).entrySet())set(allele,field.getKey(),field.getValue());set(gene,name,allele);}put(genome,e.getKey(),gene);
        }
        staticCall("zombie.characters.animals.AnimalGene","checkGeneticDisorder",animal);
        Map<String,Object> data=(Map<String,Object>)saved.get("data");Object target=get(animal,"data");
        restoreAnimalData(target,data);
        set(animal,"timeSinceLastUpdate",saved.get("savedAtGameTimeMillis"));
        if(saved.get("motherAnimalId")!=null)set(animal,"attachBackToMother",saved.get("motherAnimalId"));
        var tree=(Map<String,Object>)saved.get("attachedTree");set(animal,"attachBackToTreeX",tree==null?Integer.MAX_VALUE:tree.get("x"));set(animal,"attachBackToTreeY",tree==null?Integer.MAX_VALUE:tree.get("y"));
        var hook=(Map<String,Object>)saved.get("hook");call(animal,"setOnHook",hook!=null);
        if(hook!=null)for(var e:hook.entrySet())set(animal,"attachBackToHook"+e.getKey().toUpperCase(Locale.ROOT),e.getValue());
        Object acceptance=get(animal,"playerAcceptanceList");call(acceptance,"clear");
        for(var e:((Map<?,?>)saved.get("playerAcceptance")).entrySet())put(acceptance,((Number)e.getKey()).shortValue(),((Number)e.getValue()).floatValue());
        restoreAnimalWildState(animal,(Boolean)saved.get("wild"));
        set(owner,"animal",animal);invokeDeclared(owner,"initAnimalData");
    }
    static void restoreAnimalData(Object target,Map<String,Object> data) {
        call(target,"setAge",((Number)data.get("age")).intValue());call(target,"setSize",((Number)data.get("size")).floatValue());
        for(var e:data.entrySet())if(!Set.of("age","size","milkQuantity","preferredHutchPosition").contains(e.getKey()))set(target,e.getKey(),e.getValue());
        float maximum=((Number)get(target,"maxMilkActual")).floatValue();
        float quantity=((Number)data.get("milkQuantity")).floatValue();
        if(!Float.isFinite(maximum)||maximum<0||!Float.isFinite(quantity))throw new IllegalStateException("Invalid saved animal milk state");
        // A decrease relative to a constructor's milkQty would replay milking
        // timers/random capacity growth. Start at zero; retain saved timers/capacity.
        set(target,"milkQty",0f);call(target,"setMilkQuantity",Math.max(0,quantity));
        call(target,"setPreferredHutchPosition",((Number)data.get("preferredHutchPosition")).intValue());
    }
    static void restoreAnimalWildState(Object animal,boolean wild) {
        // Native setWild(true) randomizes stress. Preserve saved stress while
        // applying the native domestication/migration consistency rules.
        if(wild||Boolean.TRUE.equals(get(animal,"adef.canBeDomesticated"))) {
            set(animal,"wild",wild);
            if(!wild){set(animal,"migrationGroup",null);set(animal,"virtualId",0d);}
        }
    }
    private void apply(String table,Object target,String skip){for(var row:rows(table))project(table,target,row,skip);}
    static void project(String table,Object target,Map<String,Object> row,String skip) {
        PlayerReconstructionLog.table(table,1);
        Set<String> ignored=new HashSet<>(Arrays.asList(skip.split(" ")));ignored.add("snapshot_id");
        // Reader supplies this server-only identity seed for Sync.registerPostgresPlayer.
        // Keep it in the profile; InventoryItem has no corresponding native field.
        if(table.equals("item"))ignored.add("persisted_item_id");
        if(table.equals("item"))ignored.addAll(List.of("current_uses","actual_weight","custom_weight","condition"));
        for(var entry:row.entrySet())if(!ignored.contains(entry.getKey()))set(target,PlayerCapture.path(table,entry.getKey()),entry.getValue());
        if(table.equals("item"))restoreItemScalars((InventoryItem)target,row);
    }
    static void restoreItemScalars(InventoryItem item,Map<String,Object> row) {
        // Follow native InventoryItem.load ordering. Drainable setters derive mass
        // from uses; a saved custom override must win regardless of JSON key order.
        item.setCurrentUses(1);
        item.setCustomWeight(false);
        int uses=((Number)Objects.requireNonNull(row.get("current_uses"))).intValue();
        if(uses!=1)item.setCurrentUses(uses);
        item.setConditionWhileLoading(((Number)Objects.requireNonNull(row.get("condition"))).intValue());
        if(Boolean.TRUE.equals(row.get("custom_weight"))) {
            float weight=((Number)Objects.requireNonNull(row.get("actual_weight"))).floatValue();
            if(!Float.isFinite(weight)||weight<0)throw new IllegalStateException("Invalid saved custom item weight");
            item.setActualWeight(weight);item.setWeight(weight);item.setCustomWeight(true);
        }
        // Non-custom mass follows current factory/script defaults, as native load
        // does. Food's remaining hunger/thirst and subtype getters stay authoritative.
    }
    static void set(Object object,String path,Object value) {
        PlayerReconstructionLog.field(path);
        int dot=path.lastIndexOf('.');if(dot>=0){object=get(object,path.substring(0,dot));path=path.substring(dot+1);}
        Objects.requireNonNull(object,"Missing reconstruction target: "+path);
        String name=path;
        // Capture can address getters; reconstruction resolves the corresponding storage or setter.
        for(String prefix:List.of("get","is","Is"))if(name.startsWith(prefix)&&name.length()>prefix.length()&&Character.isUpperCase(name.charAt(prefix.length()))){name=Character.toLowerCase(name.charAt(prefix.length()))+name.substring(prefix.length()+1);break;}
        for(Class<?> c=object.getClass();c!=null;c=c.getSuperclass())for(String candidate:List.of(path,name))try {
            Field field=c.getDeclaredField(candidate);field.setAccessible(true);
            if(value==null&&field.getType().isPrimitive())return; // Nullable native conditional fields retain constructor defaults.
            field.set(object,convert(field.getType(),value));return;
        }catch(NoSuchFieldException ignored){}catch(ReflectiveOperationException error){throw new IllegalStateException("Cannot reconstruct "+path,error);}
        String cap=Character.toUpperCase(name.charAt(0))+name.substring(1);
        for(String setter:List.of("set"+cap,"Set"+cap))for(Method method:object.getClass().getMethods())if(method.getName().equals(setter)&&method.getParameterCount()==1)try {
            method.invoke(object,convert(method.getParameterTypes()[0],value));return;
        }catch(ReflectiveOperationException error){throw new IllegalStateException("Cannot reconstruct "+path,error);}
        throw new IllegalStateException("Missing reconstruction field "+object.getClass().getName()+"."+path);
    }
    @SuppressWarnings({"unchecked","rawtypes"})
    static Object convert(Class<?> type,Object value) {
        if(value==null||type.isInstance(value))return value;
        if(value instanceof Number n){if(type==byte.class||type==Byte.class)return n.byteValue();if(type==short.class||type==Short.class)return n.shortValue();if(type==int.class||type==Integer.class)return n.intValue();if(type==long.class||type==Long.class)return n.longValue();if(type==float.class||type==Float.class)return n.floatValue();if(type==double.class||type==Double.class)return n.doubleValue();}
        if(type.isEnum())return Enum.valueOf((Class)type,value.toString());
        if(value instanceof String&&type.getName().startsWith("zombie.")) {
            return registry(type.getName(),value);
        }
        return value;
    }
    private static Object invokeDeclared(Object target,String name,Object... args) {
        for(Class<?> type=target.getClass();type!=null;type=type.getSuperclass())for(Method m:type.getDeclaredMethods())if(m.getName().equals(name)&&m.getParameterCount()==args.length)try{m.setAccessible(true);return m.invoke(target,args);}catch(IllegalArgumentException mismatch){}catch(ReflectiveOperationException e){throw new IllegalStateException("Cannot restore native state: "+name,e);}
        throw new IllegalStateException("Missing native method: "+name);
    }
    private static Object registry(String name,Object key){
        if(key==null)return null;
        Object location=staticCall("zombie.scripting.objects.ResourceLocation","of",key);
        Object result=staticCall(name,"get",location);
        if(result==null){
            PlayerReconstructionLog.subject("registry",null,name);
            PlayerReconstructionLog.missingRegistry(name,location);
            throw new IllegalStateException("Missing registry key");
        }
        return result;
    }
    private static Class<?> type(String name){try{return Class.forName(name);}catch(ClassNotFoundException e){throw new IllegalStateException(e);}}
    static Object create(String name,Object... args) {
        for(Constructor<?> constructor:type(name).getDeclaredConstructors())if(constructor.getParameterCount()==args.length)try {
            for(int i=0;i<args.length;i++)if(args[i]!=null&&!constructor.getParameterTypes()[i].isPrimitive()&&!constructor.getParameterTypes()[i].isInstance(args[i]))throw new IllegalArgumentException("Constructor type mismatch");
            Object[] converted=new Object[args.length];for(int i=0;i<args.length;i++)converted[i]=convert(constructor.getParameterTypes()[i],args[i]);constructor.setAccessible(true);return constructor.newInstance(converted);
        }catch(IllegalArgumentException mismatch){}catch(ReflectiveOperationException e){throw new IllegalStateException("Cannot construct "+name,e);}
        throw new IllegalStateException("Missing constructor: "+name);
    }
    private static Object staticCall(String name,String method,Object... args) {
        for(Method m:type(name).getMethods())if(m.getName().equals(method)&&Modifier.isStatic(m.getModifiers())&&m.getParameterCount()==args.length)try{return m.invoke(null,args);}catch(IllegalArgumentException mismatch){}catch(ReflectiveOperationException e){throw new IllegalStateException("Cannot resolve "+name+"."+method,e);}
        throw new IllegalStateException("Missing registry method "+name+"."+method);
    }
    private static void add(Object target,Object value){call(target,"add",value);}
    private static void put(Object target,Object key,Object value){call(target,"put",key,value);}
}
