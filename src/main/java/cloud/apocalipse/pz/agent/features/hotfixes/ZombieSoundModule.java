package cloud.apocalipse.pz.agent.features.hotfixes;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.MemberSubstitution;
import zombie.core.network.ByteBufferWriter;

import static net.bytebuddy.matcher.ElementMatchers.*;

/** Matches the stock 42.23.0 client ZombieSound reader. */
public final class ZombieSoundModule implements AgentModule {
    private static final String TARGET = "zombie.network.GameServer";
    private static final String METHOD = "sendZombieSound";

    @Override public String name() { return "hotfixes.zombie-sound"; }

    @Override public List<HookCheck> hookChecks() {
        return List.of(new HookCheck("zombie-sound", TARGET, METHOD, getClass().getName(), "writeSound", true));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        try {
            var replacement = ZombieSoundModule.class.getMethod("writeSound", ByteBufferWriter.class, Enum.class);
            return builder.type(named(TARGET)).transform((dynamic, type, loader, module, domain) ->
                    dynamic.visit(MemberSubstitution.strict()
                            .method(named("putEnum")
                                    .and(isDeclaredBy(named("zombie.core.network.ByteBufferWriter")))
                                    .and(hasDescriptor("(Ljava/lang/Enum;)V")))
                            .replaceWith(replacement)
                            .on(named(METHOD).and(hasDescriptor(
                                    "(Lzombie/characters/IsoZombie$ZombieSound;Lzombie/characters/IsoZombie;)V")))));
        } catch (NoSuchMethodException failure) {
            throw new IllegalStateException(failure);
        }
    }

    public static <E extends Enum<E>> void writeSound(ByteBufferWriter output, E sound) {
        // The client reads the sound ID for logging, then the enum for playback.
        output.putByte(sound.ordinal() & 0xFF);
        output.putEnum(sound);
    }
}