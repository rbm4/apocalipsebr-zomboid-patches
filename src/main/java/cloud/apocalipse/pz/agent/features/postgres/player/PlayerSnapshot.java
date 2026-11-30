package cloud.apocalipse.pz.agent.features.postgres.player;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.postgres.PlayerJournal;
import cloud.apocalipse.pz.agent.features.postgres.dictionary.*;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.*;
import se.krka.kahlua.vm.KahluaTable;
import zombie.inventory.InventoryItem;
import zombie.inventory.ItemContainer;
import static cloud.apocalipse.pz.agent.features.postgres.player.PlayerAccess.*;

/** Copies only export-owned state on the load thread. No game object escapes to the worker. */
final class PlayerSnapshot {
    /** Failure-only context: static field paths and runtime types, never copied values. */
    static final class CaptureFailure extends IllegalStateException {
        private final List<String> contexts=new ArrayList<>();
        CaptureFailure(Throwable cause){super(cause.getMessage(),cause);}
        String diagnostic(){return String.join("|",contexts);}
        void context(String stage,String path,Object source){
            if(contexts.size()<8)contexts.add(stage+":"+path+"@"+(source==null?"null":source.getClass().getName()).replaceAll("[^A-Za-z0-9_.$]","_"));
        }
    }
    private static <T>T capture(String stage,String path,Object source,java.util.function.Supplier<T> work) {
        try{return work.get();}
        catch(PlayerLimits.SizeExceeded error){throw error;}
        catch(RuntimeException|LinkageError error){
            CaptureFailure failure=error instanceof CaptureFailure context?context:new CaptureFailure(error);
            failure.context(stage,path,source);throw failure;
        }
    }
    record Snapshot(Node player,Instant capturedAt,int bytes) implements java.io.Serializable {}
    record Stat(String key,Object value) implements java.io.Serializable {}
    /** Bound only to detached owned state before publication; never retains an engine object. */
    static final class Reference implements java.io.Serializable {
        private static final long serialVersionUID=1L;
        private Node target;
        Node target(){return target;}
    }
    static final class Node implements java.io.Serializable {
        private static final long serialVersionUID=1L;
        private static final Object MISSING = new Object();
        final String runtimeClass;
        final List<String> types;
        // Optional for old journal compatibility; contains no live engine reference.
        UUID persistentItemId;
        // Optional for pre-weight journal records. Food consumption can change this
        // independently of actualWeight; never sample a computed subtype getter.
        Float itemWeight;
        // Optional for older journal records; these differ from col RGBA/tint.
        float[] itemRgb;
        private Map<String,Object> fields=new LinkedHashMap<>();
        private transient ItemLayout itemLayout;
        private transient Object[] itemFields;
        Node(Object source) {
            runtimeClass=source.getClass().getName();
            types=typeNames(source);
        }

        private void writeObject(java.io.ObjectOutputStream out) throws java.io.IOException {
            if (itemFields == null) {
                out.defaultWriteObject();
                writePayloadMetadata(out, fields);
                return;
            }
            // Keep the journal's existing named fields and payload metadata format.
            Map<String, Object> serialized = new LinkedHashMap<>();
            itemLayout.slots().forEach((path, slot) -> {
                if (itemFields[slot] != MISSING) serialized.put(path, itemFields[slot]);
            });
            serialized.putAll(fields);
            var output = out.putFields();
            output.put("runtimeClass", runtimeClass);
            output.put("types", types);
            output.put("persistentItemId", persistentItemId);
            output.put("itemWeight", itemWeight);
            output.put("itemRgb", itemRgb);
            output.put("fields", serialized);
            out.writeFields();
            writePayloadMetadata(out, serialized);
        }

        private void readObject(java.io.ObjectInputStream in)throws java.io.IOException,ClassNotFoundException {in.defaultReadObject();readPayloadMetadata(in);}
        Object get(String path) {
            Object value = lookup(path);
            if (value == MISSING) throw new IllegalStateException("Missing snapshot field " + path);
            return value;
        }
        Object optional(String path) {
            Object value = lookup(path);
            return value == MISSING ? null : value;
        }
        private Object lookup(String path) {
            int slot = slot(path);
            return slot < 0 ? fields.getOrDefault(path, MISSING) : itemFields[slot];
        }
        private int slot(String path) {
            return itemLayout == null ? -1 : itemLayout.slots().getOrDefault(path, -1);
        }
    }
    // Preserve Lua table identity and kind, including shared/cyclic references for codec rejection.
    static final class Table implements java.io.Serializable {
        private static final long serialVersionUID=1L;
        final String kind;
        private Map<Object,Object> entries=new LinkedHashMap<>();
        Table(String kind){this.kind=kind;}
        Map<Object,Object> entries(){return entries;}
        private void writeObject(java.io.ObjectOutputStream out)throws java.io.IOException {out.defaultWriteObject();writePayloadMetadata(out,entries);}
        private void readObject(java.io.ObjectInputStream in)throws java.io.IOException,ClassNotFoundException {in.defaultReadObject();readPayloadMetadata(in);}
    }
    private static void payloads(Object value,IdentityHashMap<Object,Boolean> seen,IdentityHashMap<byte[],PayloadProvenance.Metadata> found) {
        if(value==null||seen.put(value,true)!=null)return;
        if(value instanceof byte[] bytes){var metadata=PayloadProvenance.metadata(bytes);if(metadata!=null)found.put(bytes,metadata);}
        else if(value instanceof Map<?,?> map)for(Object child:map.values())payloads(child,seen,found);
        else if(value instanceof Iterable<?> list)for(Object child:list)payloads(child,seen,found);
        // Other Nodes/Tables serialize their own metadata; never walk back into cyclic graphs.
    }
    private static void writePayloadMetadata(java.io.ObjectOutputStream out,Object values)throws java.io.IOException {
        var found=new IdentityHashMap<byte[],PayloadProvenance.Metadata>();payloads(values,new IdentityHashMap<>(),found);
        out.writeInt(found.size());for(var entry:found.entrySet()){out.writeObject(entry.getKey());out.writeObject(entry.getValue());}
    }
    private static void readPayloadMetadata(java.io.ObjectInputStream in)throws java.io.IOException,ClassNotFoundException {
        int count=in.readInt();if(count<0||count>PlayerLimits.NODES)throw new java.io.IOException("Invalid payload metadata count");
        for(int i=0;i<count;i++)PayloadProvenance.remember((byte[])in.readObject(),(PayloadProvenance.Metadata)in.readObject());
    }
    private static final Set<String> GENERATED=Set.of("snapshot_id","id","character_id","item_id",
            "owner_character_id","owner_item_id","position","body_part_key");
    private record ItemField(String path, int slot, String context) { }
    private record ItemLayout(Map<String, Integer> slots, List<ItemField> base, List<ItemField> food) {
        private static ItemLayout forItem(boolean food) {
            Map<String, Integer> slots = new LinkedHashMap<>();
            var baseFields = fields(slots, "item", Set.of("runtime_class", "save_type", "recorded_media_id"));
            var foodFields = food ? fields(slots, "food_state", Set.of()) : List.<ItemField>of();
            return new ItemLayout(Collections.unmodifiableMap(slots), baseFields, foodFields);
        }

        private static List<ItemField> fields(Map<String, Integer> slots, String table, Set<String> excluded) {
            List<ItemField> fields = new ArrayList<>();
            for (var column : PlayerSchema.TABLES.get(table)) {
                if (GENERATED.contains(column.name()) || excluded.contains(column.name())) continue;
                String path = PlayerCapture.path(table, column.name());
                int slot = slots.computeIfAbsent(path, ignored -> slots.size());
                fields.add(new ItemField(path, slot, table + "." + column.name()));
            }
            return List.copyOf(fields);
        }
    }
    private static final ItemLayout ITEM_LAYOUT = ItemLayout.forItem(false);
    private static final ItemLayout FOOD_LAYOUT = ItemLayout.forItem(true);
    private final IdentityHashMap<Object,Object> copies=new IdentityHashMap<>();
    private final IdentityHashMap<Object,Reference> references=new IdentityHashMap<>();
    private Object playerSource;
    private int bytes,nodes;
    private boolean live;
    private void charge(int amount) {
        if(amount<0||amount>PlayerLimits.SNAPSHOT_BYTES-bytes)throw new PlayerLimits.SizeExceeded("SNAPSHOT_SIZE_BUDGET",(long)bytes+amount,PlayerLimits.SNAPSHOT_BYTES,0,0,nodes);
        bytes+=amount;
        if(++nodes>PlayerLimits.NODES)throw new PlayerLimits.SizeExceeded("SNAPSHOT_SIZE_BUDGET",bytes,PlayerLimits.SNAPSHOT_BYTES,0,0,nodes);
    }
    private Object scalar(Object value) {
        charge(32);
        if(value==null||value instanceof Boolean||value instanceof Byte||value instanceof Short||value instanceof Integer
                ||value instanceof Long||value instanceof Float||value instanceof Double)return value;
        if(value instanceof String text) {
            if(text.length()>65536)throw new IllegalStateException("Oversized text field");
            charge(text.length()*2);return text;
        }
        return scalar(key(value));
    }
    private void put(Node node, String path, Object value) {
        int slot = node.slot(path);
        if (slot >= 0) {
            charge(0); // Slot storage was charged when the item node was created.
            node.itemFields[slot] = value;
        } else {
            charge(64 + path.length() * 2);
            node.fields.put(path, value);
        }
    }
    private void fields(Node node,Object source,String... paths){for(String path:paths)put(node,path,capture("snapshot.field",path,source,()->scalar(get(source,path))));}
    private Node begin(Object source) {
        charge(128);Node node=new Node(source);copies.put(source,node);return node;
    }
    private void project(Node node,Object source,String table,String... excluded) {
        Set<String> skip=new HashSet<>(Arrays.asList(excluded));
        for(var column:PlayerSchema.TABLES.get(table)) {
            if(GENERATED.contains(column.name())||skip.contains(column.name()))continue;
            String path=PlayerCapture.path(table,column.name());
            put(node,path,capture("snapshot.project",table+"."+column.name(),source,()->scalar(get(source,path))));
        }
    }
    private Node projected(Object source,String table,String... excluded) {
        if(source==null)return null;
        Node node=begin(source);project(node,source,table,excluded);return node;
    }

    private void projectItemFields(Node node, Object source, List<ItemField> fields) {
        for (ItemField field : fields) {
            Object value = capture("snapshot.project", field.context(), source, () -> scalar(get(source, field.path())));
            charge(0);
            node.itemFields[field.slot()] = value;
        }
    }
    private Object sequence(Object source,java.util.function.Function<Object,Object> copy) {
        ArrayList<Object> result=new ArrayList<>();
        for(Object value:list(source)){charge(16);String path="element["+result.size()+"]";result.add(capture("snapshot.sequence",path,value,()->copy.apply(value)));}
        return Collections.unmodifiableList(result);
    }
    private Object mapping(Object source,java.util.function.Function<Object,Object> copy) {
        Map<Object,Object> result=new LinkedHashMap<>();
        for(var entry:map(source).entrySet()){charge(64);String path="value["+result.size()+"]";result.put(scalar(entry.getKey()),capture("snapshot.mapping",path,entry.getValue(),()->copy.apply(entry.getValue())));}
        return Collections.unmodifiableMap(result);
    }
    private Object structured(Object source,int depth) {
        return capture("snapshot.structured","depth["+depth+"]",source,()->structuredValue(source,depth));
    }
    private Object structuredValue(Object source,int depth) {
        if(depth>64)throw new IllegalStateException("SNAPSHOT_DEPTH_BUDGET");
        if(source==null||source instanceof String||source instanceof Number||source instanceof Boolean)return scalar(source);
        if(source instanceof InventoryItem||source instanceof ItemContainer||source==playerSource) {
            Reference reference=references.get(source);
            if(reference==null){charge(64);reference=new Reference();references.put(source,reference);}
            return reference;
        }
        if(!(source instanceof byte[]||source instanceof List<?>||source instanceof Map<?,?>||source instanceof KahluaTable))
            throw new IllegalStateException("UNSUPPORTED_STRUCTURED_VALUE");
        Object existing=copies.get(source);if(existing!=null)return existing;
        if(source instanceof byte[] array){charge(array.length);byte[] copy=array.clone();PayloadProvenance.copy(array,copy);return copy;}
        if(source instanceof List<?> values){
            ArrayList<Object> result=new ArrayList<>();List<Object> view=Collections.unmodifiableList(result);copies.put(source,view);
            if(values.size()>10_000)throw new IllegalStateException("SNAPSHOT_SIZE_BUDGET");
            for(Object value:values){charge(16);result.add(structured(value,depth+1));}return view;
        }
        Table result=new Table(source instanceof Map<?,?>?"object":"table");copies.put(source,result);charge(128);
        if(source instanceof Map<?,?> map) {
            if(map.size()>10_000)throw new IllegalStateException("SNAPSHOT_SIZE_BUDGET");
            for(var entry:map.entrySet()){charge(64);result.entries.put(tableKey(entry.getKey()),structured(entry.getValue(),depth+1));}
        } else if(source instanceof KahluaTable table) {
            var iterator=table.iterator();int count=0;
            while(iterator.advance()) {
                if(++count>10_000)throw new IllegalStateException("SNAPSHOT_SIZE_BUDGET");
                charge(64);result.entries.put(tableKey(iterator.getKey()),structured(iterator.getValue(),depth+1));
            }
        }
        result.entries=Collections.unmodifiableMap(result.entries);return result;
    }
    private Object tableKey(Object key) {
        if(key!=null&&!(key instanceof String||key instanceof Number||key instanceof Boolean))throw new IllegalStateException("Unsupported Lua key");
        return scalar(key);
    }
    private Object color(Object source) {
        if(source==null)return null;Node node=begin(source);fields(node,source,"r","g","b");return node;
    }
    private Object visual(Object source,boolean human) {
        if(source==null)return null;Node node=begin(source);
        if(human) {
            project(node,source,"human_visual","hair_r","hair_g","hair_b","beard_r","beard_g","beard_b",
                    "skin_r","skin_g","skin_b","natural_hair_r","natural_hair_g","natural_hair_b",
                    "natural_beard_r","natural_beard_g","natural_beard_b");
            for(String channel:new String[]{"hair","beard","skin","naturalHair","naturalBeard"})put(node,channel+"Color",color(get(source,channel+"Color")));
            put(node,"bodyVisuals",sequence(get(source,"bodyVisuals"),v->visual(v,false)));
        } else {
            project(node,source,"visual","tint_r","tint_g","tint_b","hue");fields(node,source,"hue");put(node,"tint",color(get(source,"tint")));
        }
        for(String path:human?new String[]{"blood","dirt","holes"}:new String[]{"blood","dirt","holes","basicPatches","denimPatches","leatherPatches"})
            put(node,path,sequence(get(source,path),this::scalar));
        return node;
    }
    private Object container(Object source,int depth) {
        if(source==null)return null;
        if(depth>64)throw new IllegalStateException("SNAPSHOT_DEPTH_BUDGET");
        if(copies.containsKey(source))return copies.get(source);
        Node node=projected(source,"container");put(node,"items",sequence(get(source,"items"),v->item(v,depth+1)));return node;
    }
    private Object item(Object source,int depth) {
        try {
            return capture("snapshot.item","depth["+depth+"]",source,()->itemState(source,depth));
        } catch(CaptureFailure failure) {
            if(!live||!(source instanceof InventoryItem)||failure.getCause() instanceof LinkageError)throw failure;
            Node rejected=copies.get(source) instanceof Node existing?existing:begin(source);
            put(rejected,"itemCaptureFailure",failure.diagnostic());
            put(rejected,"id",scalar(get(source,"id")));
            put(rejected,"getFullType",scalar(get(source,"getFullType")));
            inventoryCaptureFailed=true;
            return rejected;
        }
    }
    private Object itemState(Object source,int depth) {
        if(source==null)return null;
        if(depth>64)throw new IllegalStateException("SNAPSHOT_DEPTH_BUDGET");
        if(copies.containsKey(source))return copies.get(source);
        Node node = begin(source);
        node.itemLayout = node.types.contains("Food") ? FOOD_LAYOUT : ITEM_LAYOUT;
        int slots = node.itemLayout.slots().size();
        charge(24 + 8 * slots); // Charge the array and references once, independent of JVM pointer compression.
        node.itemFields = new Object[slots];
        Arrays.fill(node.itemFields, Node.MISSING);
        projectItemFields(node, source, node.itemLayout.base());
        charge(16);node.itemWeight=((Number)get(source,"weight")).floatValue();
        charge(32);node.itemRgb=new float[]{((Number)get(source,"colorRed")).floatValue(),((Number)get(source,"colorGreen")).floatValue(),((Number)get(source,"colorBlue")).floatValue()};
        fields(node,source,"id","recordedMediaIndex","componentSize");
        put(node,"resolvedMedia",PlayerCapture.media(get(source,"recordedMediaIndex")));
        put(node,"visual",visual(get(source,"visual"),false));put(node,"table",structured(get(source,"table"),0));
        put(node,"extraItems",sequence(get(source,"extraItems"),this::scalar));
        ByteBuffer data=(ByteBuffer)get(source,"byteData");
        if(data==null)put(node,"byteData",null);
        else {ByteBuffer view=data.duplicate();view.rewind();charge(view.remaining());byte[] copy=new byte[view.remaining()];view.get(copy);PayloadProvenance.copy(data,copy);put(node,"byteData",copy);}
        put(node,"animalTracks",projected(get(source,"animalTracks"),"animal_track"));
        boolean supported=true;
        if(source instanceof zombie.inventory.InventoryItem)try {
            supported=Set.of("InventoryItem","InventoryContainer","HandWeapon","Food","Clothing","Literature","AlarmClock","AlarmClockClothing","Key","Moveable","MapItem","Radio","AnimalInventoryItem")
                    .contains(source.getClass().getMethod("save",ByteBuffer.class,boolean.class).getDeclaringClass().getSimpleName());
        }catch(NoSuchMethodException error){throw new IllegalStateException("Missing item writer",error);}
        put(node,"supportedWriter",supported);
        for(String type:node.types)switch(type) {
            case "InventoryContainer" -> {fields(node,source,"weightReduction");put(node,"container",container(get(source,"container"),depth+1));}
            case "HandWeapon" -> {project(node,source,"weapon_state");put(node,"attachmentList",sequence(get(source,"attachmentList"),v->attachment(v,depth+1)));}
            case "Food" -> {
                projectItemFields(node, source, node.itemLayout.food());
                put(node,"spices",sequence(get(source,"spices"),this::scalar));
                put(node,"eggGenome",mapping(get(source,"eggGenome"),v->{Node gene=begin(v);fields(gene,v,"id");for(String allele:new String[]{"allele1","allele2"})put(gene,allele,projected(get(v,allele),"egg_allele","gene_key","allele_index"));return gene;}));
            }
            case "Clothing" -> {project(node,source,"clothing_state");put(node,"patches",mapping(get(source,"patches"),v->projected(v,"clothing_patch")));}
            case "Literature" -> {project(node,source,"literature_state");put(node,"customPages",mapping(get(source,"customPages"),this::scalar));put(node,"learnedRecipes",sequence(get(source,"learnedRecipes"),this::scalar));}
            case "AlarmClock","AlarmClockClothing" -> project(node,source,"alarm_state");
            case "Key" -> project(node,source,"key_state");
            case "Moveable" -> project(node,source,"moveable_state");
            case "MapItem" -> {
                fields(node,source,"mapId");
                put(node,"symbols.symbols",sequence(get(source,"symbols.symbols"),v->{
                    Node symbol=begin(v);fields(symbol,v,"isUserDefined");put(symbol,"networkInfo",get(v,"networkInfo")==null?null:true);
                    if(!(boolean)get(v,"isUserDefined")||get(v,"networkInfo")!=null)return symbol;
                    project(symbol,v,"map_symbol","kind","color_r","color_g","color_b","color_a","text","translated","layer_id","symbol_id");fields(symbol,v,"r","g","b","a");
                    fields(symbol,v,symbol.types.contains("WorldMapTextSymbol")?new String[]{"text","translated","layerId"}:new String[]{"symbolId"});return symbol;
                }));
            }
            case "Radio" -> {
                Object device=get(source,"deviceData");Node radio=projected(device,"radio_state","max_presets","recorded_media_id");
                if(radio!=null){fields(radio,device,"mediaIndex");put(radio,"resolvedMedia",PlayerCapture.media(get(device,"mediaIndex")));
                    Object presets=get(device,"presets");Node p=presets==null?null:begin(presets);
                    if(p!=null){fields(p,presets,"maxPresets");put(p,"presets",sequence(get(presets,"presets"),v->projected(v,"radio_preset")));}put(radio,"presets",p);}
                put(node,"deviceData",radio);
            }
            case "AnimalInventoryItem" -> {
                Object animal=get(source,"animal");long clock=live?zombie.GameTime.getInstance().getCalender().getTimeInMillis():((Number)get(animal,"timeSinceLastUpdate")).longValue();
                put(node,"animalState",structured(PlayerCodecs.animal(animal,clock),0));
            }
            default -> { }
        }
        ArrayList<Object> components=new ArrayList<>();
        for(int i=0;i<number(get(source,"componentSize"));i++) {
            Object component=call(source,"getComponentForIndex",i);Node c=begin(component);
            if(!copyComponent(c,component)) {
                try { put(c,"fallbackState",structured(PlayerCodecs.fallbackComponent(component),0)); }
                catch(PlayerLimits.SizeExceeded limit) { throw limit; }
                catch(RuntimeException failure) {
                    var reason=failure.getMessage();
                    put(c,"captureFailure",reason!=null&&reason.matches("NATIVE_COMPONENT_[A-Z_]+|UNREGISTERED_NATIVE_COMPONENT")
                        ?reason:failure.getClass().getSimpleName());
                }
            }
            components.add(c);
        }
        put(node,"components",List.copyOf(components));return node;
    }
    private boolean copyComponent(Node c,Object component) {
        try {
            switch(typeName(component)) {
                case "AttributeContainer","EntityScriptInfo" -> put(c,"state",structured(componentState(component),0));
                case "Durability" -> {fields(c,component,"currentHitPoints","maxHitPoints");put(c,"material",scalar(get(component,"material").toString()));}
                case "FluidContainer" -> {
                    fields(c,component,"capacity","inputLocked","canPlayerEmpty","containerName","hiddenAmount","rainCatcher");
                    put(c,"fluids",sequence(get(component,"fluids"),v->{Node f=begin(v);fields(f,v,"amount");Node type=begin(get(v,"fluid"));fields(type,get(v,"fluid"),"fluidTypeString");put(f,"fluid",type);put(f,"color",color(get(v,"color")));return f;}));
                    for(String filter:new String[]{"whitelist","blacklist"}) {
                        Object value=get(component,filter);Node f=value==null?null:begin(value);
                        if(f!=null){fields(f,value,"filterType");for(String path:new String[]{"fluidEnums","fluidStrings","categories"})put(f,path,sequence(get(value,path),this::scalar));}put(c,filter,f);
                    }
                }
                default -> {
                    if(!PlayerCodecs.supports(component))return false;
                    put(c,"state",structured(PlayerCodecs.component(component),0));
                }
            }
            return true;
        } catch(PlayerLimits.SizeExceeded limit) { throw limit; }
        catch(RuntimeException failure) {
            c.fields.clear();
            return false;
        }
    }
    private Object attachment(Object source,int depth) {
        Object result=item(source,depth);if(result instanceof Node node)fields(node,source,"partType");return result;
    }
    /** Native saved fields only. Called before enqueue; the worker reads the copied state. */
    static Map<String,Object> componentState(Object component) {
        if(component instanceof Node){throw new IllegalArgumentException("Snapshot state is already detached");}
        var budget=new PlayerSnapshot();
        Map<String,Object> state=new LinkedHashMap<>();
        if(typeName(component).equals("EntityScriptInfo")) {
            state.put("originalIsItem",budget.scalar((Boolean)Objects.requireNonNull(get(component,"originalIsItem"))));
            state.put("originalScript",budget.scalar((String)get(component,"originalScript")));
            return state;
        }
        if(!typeName(component).equals("AttributeContainer"))throw new IllegalStateException("UNSUPPORTED_COMPONENT_STATE");
        int size=number(get(component,"size"));
        if(size<0||size>10_000)throw new IllegalStateException("SNAPSHOT_SIZE_BUDGET");
        List<Object> attributes=new ArrayList<>();Set<String> names=new HashSet<>();Set<Integer> ids=new HashSet<>();
        for(int i=0;i<size;i++) {
            budget.charge(512);
            Object attribute=call(component,"getAttribute",i),type=get(attribute,"type");
            String name=(String)get(type,"name"),kind=key(get(type,"valueType"));int id=number(get(type,"id"));
            if(name==null||!names.add(name)||!ids.add(id))throw new IllegalStateException("INVALID_ATTRIBUTE_IDENTITY");
            Object value=get(attribute,"value");
            Map<String,Object> entry=new LinkedHashMap<>();
            entry.put("name",budget.scalar(name));entry.put("native_id",id);entry.put("value_type",budget.scalar(kind));
            Object saved=switch(kind) {
                case "Boolean" -> (Boolean)Objects.requireNonNull(value);
                case "String" -> (String)value;
                case "Byte" -> (Byte)Objects.requireNonNull(value);
                case "Short" -> (Short)Objects.requireNonNull(value);
                case "Int" -> (Integer)Objects.requireNonNull(value);
                case "Long" -> (Long)Objects.requireNonNull(value);
                case "Float" -> (Float)Objects.requireNonNull(value);
                case "Double" -> (Double)Objects.requireNonNull(value);
                case "Enum" -> enumValue(value,budget);
                case "EnumSet" -> enumValues(value,budget);
                case "EnumStringSet" -> {
                    Map<String,Object> values=new LinkedHashMap<>();
                    values.put("enums",enumValues(get(value,"enumValues"),budget));
                    ArrayList<String> strings=new ArrayList<>();
                    for(Object text:list(get(value,"stringValues")))strings.add((String)budget.scalar((String)Objects.requireNonNull(text)));
                    values.put("strings",strings);yield values;
                }
                default -> throw new IllegalStateException("UNSUPPORTED_ATTRIBUTE_VALUE_TYPE");
            };
            if(kind.startsWith("Enum"))entry.put("enum_class",budget.scalar(((Class<?>)get(type,"enumClass")).getName()));
            else budget.scalar(saved);
            entry.put("value",saved);attributes.add(entry);
        }
        state.put("attributes",attributes);return state;
    }
    private static Map<String,Object> enumValue(Object value,PlayerSnapshot budget) {
        budget.charge(256);
        Enum<?> option=(Enum<?>)Objects.requireNonNull(value);
        return Map.of("name",budget.scalar(option.name()),"native_byte_id",number(call(option,"getByteId")));
    }
    private static List<Object> enumValues(Object value,PlayerSnapshot budget) {
        ArrayList<Object> values=new ArrayList<>();
        for(Object option:list(Objects.requireNonNull(value)))values.add(enumValue(option,budget));
        return values;
    }
    static List<Stat> stats(Object player) {
        if(player instanceof Node node){@SuppressWarnings("unchecked") List<Stat> stats=(List<Stat>)node.get("stats");return stats;}
        try {
            ArrayList<Stat> result=new ArrayList<>();Object stats=get(player,"stats");
            Class<?> stat=Class.forName("zombie.characters.CharacterStat");
            for(Object type:list(stat.getField("ORDERED_STATS").get(null)))result.add(new Stat(key(get(type,"id")),call(stats,"get",type)));
            return List.copyOf(result);
        }catch(ReflectiveOperationException error){throw new IllegalStateException(error);}
    }
    /** Simulation-thread, player-scoped identity continuity. Weak observations never own items. */
    private static final java.util.concurrent.atomic.AtomicLong nativeIdChanges=new java.util.concurrent.atomic.AtomicLong();
    static long nativeIdChanges(){return nativeIdChanges.get();}
    static final class ItemTracker {
        private record Seen(java.lang.ref.WeakReference<Object> item,int nativeId,UUID id) {}
        private List<Seen> previous;
        ItemTracker(Object player) {
            previous=ownedItems(player).stream().map(item->new Seen(new java.lang.ref.WeakReference<>(item),number(get(item,"id")),null)).toList();
        }
        void identify(Object player,PlayerSnapshot copy,UUID character,Map<Integer,UUID> aliases) {
            List<Object> owned=ownedItems(player);Set<Object> present=Collections.newSetFromMap(new IdentityHashMap<>());present.addAll(owned);
            IdentityHashMap<Object,Seen> byObject=new IdentityHashMap<>();Map<Integer,Seen> byNative=new HashMap<>();
            for(Seen seen:previous) {
                Object item=seen.item.get();if(item!=null)byObject.put(item,seen);
                // Native-ID reconstruction is evidence only if the old instance has left.
                if(item==null||!present.contains(item))byNative.putIfAbsent(seen.nativeId,seen);
            }
            List<Seen> next=new ArrayList<>();Set<Seen> used=Collections.newSetFromMap(new IdentityHashMap<>());long changed=0;
            // Reserve exact-instance matches before considering native-ID reconstruction.
            for(Object item:owned){Seen seen=byObject.get(item);if(seen!=null)used.add(seen);}
            for(Object item:owned) {
                int nativeId=number(get(item,"id"));Seen seen=byObject.get(item);
                if(seen==null){Seen reconstructed=byNative.get(nativeId);if(reconstructed!=null&&used.add(reconstructed))seen=reconstructed;}
                UUID id=seen==null?UUID.randomUUID():seen.id!=null?seen.id:aliases.getOrDefault(seen.nativeId,PlayerDatabase.named("item:"+character+":"+seen.nativeId));
                Node node=(Node)copy.copies.get(item);if(node==null)throw new IllegalStateException("Missing owned snapshot item");
                copy.charge(64);node.persistentItemId=id;next.add(new Seen(new java.lang.ref.WeakReference<>(item),nativeId,id));
                if(seen!=null&&seen.nativeId!=nativeId)changed++;
            }
            // A successful detached capture ends every absent lifecycle, even if later coalesced.
            previous=List.copyOf(next);
            nativeIdChanges.addAndGet(changed);
        }
    }
    /** Inventory ownership only: equipment/mod-data references never add owners. */
    private static List<Object> ownedItems(Object player) {
        List<Object> result=new ArrayList<>();Set<Object> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Integer> ids=new HashSet<>();Deque<Object> pending=new ArrayDeque<>();
        for(Object item:list(get(get(player,"inventory"),"items")))pending.addLast(item);
        while(!pending.isEmpty()) {
            Object item=pending.removeFirst();if(!seen.add(item)||!ids.add(number(get(item,"id"))))continue;
            if(result.size()>=10_000)throw new IllegalStateException("LIVE_ITEM_LIMIT");result.add(item);
            // Match capture's depth-first keep-first order, including duplicate native IDs.
            List<Object> children=new ArrayList<>();var types=typeNames(item);
            if(types.contains("InventoryContainer"))children.addAll(list(get(get(item,"container"),"items")));
            if(types.contains("HandWeapon"))children.addAll(list(get(item,"attachmentList")));
            for(int i=children.size()-1;i>=0;i--)pending.addFirst(children.get(i));
        }
        return result;
    }
    /** Worker-only identity lookup from the detached inventory, bounded independently of alias history. */
    static List<Integer> nativeItemIds(Snapshot snapshot) {
        Set<Node> seen=Collections.newSetFromMap(new IdentityHashMap<>());Set<Integer> ids=new LinkedHashSet<>();Deque<Node> pending=new ArrayDeque<>();
        Node inventory=(Node)snapshot.player().get("inventory");for(Object item:list(inventory.get("items")))pending.add((Node)item);
        while(!pending.isEmpty()) {
            Node item=pending.removeFirst();if(!seen.add(item)||item.optional("itemCaptureFailure")!=null)continue;
            if(seen.size()>10_000)throw new IllegalStateException("LIVE_ITEM_LIMIT");ids.add(number(item.get("id")));
            if(item.types.contains("InventoryContainer")){Node bag=(Node)item.get("container");for(Object child:list(bag.get("items")))pending.add((Node)child);}
            if(item.types.contains("HandWeapon"))for(Object child:list(item.get("attachmentList")))pending.add((Node)child);
        }
        return List.copyOf(ids);
    }
    static Snapshot copy(Object player) {return copy(player,false);}
    static Snapshot copyLive(Object player) {return copy(player,true);}
    static Snapshot copyLive(Object player,ItemTracker tracker,UUID character,Map<Integer,UUID> aliases) {
        return capture("snapshot.player","live",player,()->copyPlayer(player,true,tracker,character,aliases));
    }
    private static Snapshot copy(Object player,boolean live) {
        return capture("snapshot.player",live?"live":"initial",player,()->copyPlayer(player,live));
    }
    private static Snapshot copyPlayer(Object player,boolean live) {
        return copyPlayer(player,live,null,null,Map.of());
    }
    private static Snapshot copyPlayer(Object player,boolean live,ItemTracker tracker,UUID character,Map<Integer,UUID> aliases) {
        var copy=new PlayerSnapshot();copy.live=live;copy.playerSource=player;Instant captured=Instant.now();Node p=copy.begin(player);
        copy.project(p,player,"character_state","inventory_container_id");
        copy.fields(p,player,"extraInfoFlags");
        copy.project(p,player,"character_effects");copy.project(p,player,"character_presentation","tag_r","tag_g","tag_b");
        copy.fields(p,player,"tagColor.r","tagColor.g","tagColor.b");
        if(live) {
            // IsoPlayer.save writes the current vehicle; savedVehicle* only describes the previous load.
            Object vehicle=get(player,"vehicle");int seat=vehicle==null?-1:number(call(vehicle,"getSeat",player));copy.put(p,"savedVehicleSeat",seat);
            if(seat>=0){copy.put(p,"savedVehicleX",copy.scalar(get(vehicle,"x")));copy.put(p,"savedVehicleY",copy.scalar(get(vehicle,"y")));copy.put(p,"savedVehicleRunning",copy.scalar(get(vehicle,"isEngineRunning")));}
        } else {
            copy.fields(p,player,"savedVehicleSeat");
            if(number(get(player,"savedVehicleSeat"))>=0)copy.fields(p,player,"savedVehicleX","savedVehicleY","savedVehicleRunning");
        }
        copy.put(p,"inventory",copy.container(get(player,"inventory"),0));
        Object descriptor=get(player,"descriptor");Node desc=copy.projected(descriptor,"character_descriptor");
        if(desc!=null){copy.put(desc,"extra",copy.sequence(get(descriptor,"extra"),copy::scalar));copy.put(desc,"XPBoostMap",copy.mapping(get(descriptor,"XPBoostMap"),copy::scalar));}copy.put(p,"descriptor",desc);
        copy.put(p,"nutrition",copy.projected(get(player,"nutrition"),"character_nutrition"));
        ArrayList<Stat> stats=new ArrayList<>();for(Stat stat:stats(player))stats.add(new Stat((String)copy.scalar(stat.key()),copy.scalar(stat.value())));copy.put(p,"stats",List.copyOf(stats));
        for(String path:new String[]{"characterTraits.knownTraits","knownRecipes","alreadyReadBook","readPrintMedia","knownMediaLines","cheats.cheats"})copy.put(p,path,copy.sequence(get(player,path),copy::scalar));
        for(String path:new String[]{"readLiterature","mechanicsItem","xp.xpMap"})copy.put(p,path,copy.mapping(get(player,path),copy::scalar));
        copy.put(p,"xp.xpMapMultiplier",copy.mapping(get(player,"xp.xpMapMultiplier"),v->{Node n=copy.begin(v);copy.fields(n,v,"multiplier","minLevel","maxLevel");return n;}));
        copy.put(p,"perkList",copy.sequence(get(player,"perkList"),v->{Node n=copy.begin(v);copy.fields(n,v,"perk","level");return n;}));
        copy.put(p,"readBooks",copy.sequence(get(player,"readBooks"),v->copy.projected(v,"character_book_progress")));
        copy.put(p,"craftHistory.craftHistory",copy.mapping(get(player,"craftHistory.craftHistory"),v->copy.projected(v,"character_craft_history","recipe_key")));
        Object fitness=get(player,"fitness");Node fit=copy.begin(fitness);
        for(String path:new String[]{"stiffnessIncMap","stiffnessTimerMap","regularityMap","exeTimer"})copy.put(fit,path,copy.mapping(get(fitness,path),copy::scalar));
        copy.put(fit,"bodypartToIncStiffness",copy.sequence(get(fitness,"bodypartToIncStiffness"),copy::scalar));copy.put(p,"fitness",fit);
        for(String flag:new String[]{"UnlimitedCarry","BuildCheat","HealthCheat","MechanicsCheat","MovablesCheat","FarmingCheat","FishingCheat","CanUseBrushTool","FastMoveCheat","TimedActionInstantCheat","UnlimitedEndurance","UnlimitedAmmo","KnowAllRecipes"})copy.fields(p,player,Character.toLowerCase(flag.charAt(0))+flag.substring(1));
        Object damage=get(player,"bodyDamage");Node body=copy.projected(damage,"body_damage");
        copy.put(body,"bodyParts",copy.sequence(get(damage,"bodyParts"),v->{Node n=copy.projected(v,"body_part");copy.fields(n,v,"type");return n;}));
        Object thermo=get(damage,"thermoregulator");Node therm=copy.projected(thermo,"thermoregulator");
        if(therm!=null)copy.put(therm,"nodes",copy.sequence(get(thermo,"nodes"),v->{Node n=copy.projected(v,"thermal_node");copy.fields(n,v,"bodyPartType");return n;}));copy.put(body,"thermoregulator",therm);copy.put(p,"bodyDamage",body);
        copy.put(p,"visual",copy.visual(get(player,"visual"),true));
        for(String hand:new String[]{"primaryHandItem","secondaryHandItem"})copy.put(p,hand,copy.item(get(player,hand),0));
        for(String path:new String[]{"wornItems","attachedItems"})copy.put(p,path,copy.sequence(get(player,path),v->{Node n=copy.begin(v);copy.fields(n,v,"location");copy.put(n,"item",copy.item(get(v,"item"),0));return n;}));
        copy.put(p,"table",copy.structured(get(player,"table"),0));
        for(var entry:copy.references.entrySet()) {
            // External Lua references are valid runtime state, but not player-owned data.
            Object target=copy.copies.get(entry.getKey());entry.getValue().target=target instanceof Node node?node:null;
        }
        if(tracker!=null&&!copy.inventoryCaptureFailed)tracker.identify(player,copy,Objects.requireNonNull(character),aliases);
        for(Object value:copy.copies.values())if(value instanceof Node node)node.fields=Collections.unmodifiableMap(node.fields);
        return new Snapshot(p,captured,copy.bytes);
    }
    private boolean inventoryCaptureFailed;
    private PlayerSnapshot() {}
}
