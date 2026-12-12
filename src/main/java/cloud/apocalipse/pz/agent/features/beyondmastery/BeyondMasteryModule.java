package cloud.apocalipse.pz.agent.features.beyondmastery;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.lua.HookPreflight;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.modifier.FieldPersistence;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.dynamic.DynamicType;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

/** Installs the server-side BeyondTen rank projection and gameplay hooks. */
public final class BeyondMasteryModule implements AgentModule {
    static final String RANK_FIELD = "apocbrBeyondMasteryRanks";
    private static final String PLAYER = "zombie.characters.IsoPlayer";
    private static final String BODY_DAMAGE = "zombie.characters.BodyDamage.BodyDamage";
    private static final String LUA = "zombie.Lua.LuaManager";
    private static final String SERVER = "zombie.network.GameServer";
    private static final String CONTAINER = "zombie.inventory.ItemContainer";
    private static final List<String> TARGETS = targets();

    private static List<String> targets() {
        var targets = new ArrayList<>(List.of(PLAYER, BODY_DAMAGE, LUA, SERVER, CONTAINER));
        targets.addAll(MasteryGameplay.targets());
        return List.copyOf(targets);
    }

    @Override
    public String name() {
        return "beyond-mastery";
    }

    @Override
    public String disabledReason() {
        return AgentConfiguration.beyondMasteryEnabled() ? null : "Disabled by -D" + AgentConfiguration.BEYOND_MASTERY_ENABLED;
    }

    @Override
    public List<HookCheck> hookChecks() {
        String runtime = "cloud.apocalipse.pz.agent.features.beyondmastery.BeyondMasteryRuntime";
        var checks = new ArrayList<>(List.of(
                new HookCheck("beyond-mastery-lua", LUA, "init", runtime, "install", false),
                new HookCheck("beyond-mastery-carry", BODY_DAMAGE, "UpdateStrength", runtime, "afterUpdateStrength", false),
                new HookCheck("beyond-mastery-inventory-capacity", CONTAINER, "getCapacity", runtime, "inventoryCapacity", false),
                new HookCheck("beyond-mastery-death", PLAYER, "OnDeath", runtime, "clear", false),
                new HookCheck("beyond-mastery-disconnect", SERVER, "disconnectPlayer", runtime, "clear", false),
                MasteryLuaSources.hookCheck()));
        checks.addAll(MasteryGameplay.hookChecks());
        return List.copyOf(checks);
    }

    @Override
    public void initialize() {
        if (disabledReason() == null) {
            HookPreflight.validate(TARGETS, hookChecks(), BeyondMasteryModule::transform);
        }
    }

    @Override
    public AgentBuilder configure(AgentBuilder builder) {
        if (disabledReason() != null) return builder;
        return builder
                .with((type, byteBuddy, locator, names, loader, module, domain) -> {
                    // Allow the extra player field at initial definition. Keep all other classes frozen.
                    var strategy = type.getName().equals(PLAYER)
                            ? AgentBuilder.TypeStrategy.Default.REDEFINE
                            : AgentBuilder.TypeStrategy.Default.REDEFINE_FROZEN;
                    return strategy.builder(type, byteBuddy, locator, names, loader, module, domain);
                })
                .type(namedOneOf(TARGETS.toArray(String[]::new)))
                .transform((dynamic, type, loader, module, domain) -> transform(type.getName(), dynamic));
    }

    private static DynamicType.Builder<?> transform(String type, DynamicType.Builder<?> dynamic) {
        return switch (type) {
            case PLAYER -> MasteryGameplay.transform(type, dynamic
                    .defineField(RANK_FIELD, Map.class, Visibility.PRIVATE, FieldPersistence.TRANSIENT)
                    .visit(Advice.to(BeyondMasteryAdvice.PlayerDeath.class).on(named("OnDeath").and(takesArguments(0)))));
            case BODY_DAMAGE -> dynamic.visit(Advice.to(BeyondMasteryAdvice.Strength.class)
                    .on(named("UpdateStrength").and(takesArguments(0))));
            case CONTAINER -> dynamic.visit(Advice.to(BeyondMasteryAdvice.InventoryCapacity.class)
                    .on(named("getCapacity").and(takesArguments(0))));
            case LUA -> dynamic.visit(Advice.to(BeyondMasteryAdvice.LuaInit.class).on(named("init").and(takesArguments(0))))
                    .visit(MasteryLuaSources.visitor());
            case SERVER -> dynamic.visit(Advice.to(BeyondMasteryAdvice.Disconnect.class).on(named("disconnectPlayer")
                    .and(takesArguments(2)).and(takesArgument(0, named(PLAYER)))
                    .and(takesArgument(1, named("zombie.network.IConnection")))));
            default -> MasteryGameplay.transform(type, dynamic);
        };
    }
}
