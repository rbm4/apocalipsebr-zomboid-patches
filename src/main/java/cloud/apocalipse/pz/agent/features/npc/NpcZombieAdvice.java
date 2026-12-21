package cloud.apocalipse.pz.agent.features.npc;

import net.bytebuddy.asm.Advice;
import cloud.apocalipse.pz.agent.features.npc.zombies.ZombieHandoffTrace;
import java.util.Set;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

public final class NpcZombieAdvice {
    public static class NativeVariables {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class)
        public static Object enter(@Advice.This Object character) { return NpcZombieHooks.animationVariables(character); }
        @Advice.OnMethodExit
        public static void exit(@Advice.Enter Object variables, @Advice.Return(readOnly=false,typing=Assigner.Typing.DYNAMIC) Object value) {
            if (variables != null) value=variables;
        }
    }
    public static class NativeAnimationEvent {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This Object character,@Advice.Argument(2) Object event) {
            NpcZombieHooks.applyNativeAnimationVariableEvent(character,event);
        }
    }
    public static class ScheduleNative {
        @Advice.OnMethodExit
        public static void exit(@Advice.FieldValue("simulationLevels") Object buckets) { NpcZombieHooks.scheduleNative(buckets); }
    }
    public static class NativeLocal {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object character, @Advice.Return(readOnly=false) boolean value) {
            if (!value && NpcZombieHooks.nativeSimulation(character)) value = true;
        }
    }
    public static class NativeRemote {
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object character, @Advice.Return(readOnly=false) boolean value) {
            if (value && NpcZombieHooks.nativeSimulation(character)) value = false;
        }
    }
    public static class NativeGui {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object character) { return NpcZombieHooks.nativeSimulation(character); }
    }
    public static class NativeRetarget {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object character,@Advice.Argument(0) Object target) {
            return NpcZombieHooks.blocksNativeRetarget(character,target);
        }
    }
    public static class NativeTargetVisibility {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This Object character) { return NpcZombieHooks.nativeSimulation(character); }
        @Advice.OnMethodExit
        public static void exit(@Advice.This Object character,@Advice.Enter boolean nativeEncounter,
                                @Advice.Return(readOnly=false) boolean visible) {
            if (nativeEncounter) visible=NpcZombieHooks.nativeTargetVisible(character);
        }
    }
    public static class NativeLunge {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(0) Object character) { NpcZombieHooks.keepLungeDirection(character); }
    }
    public static class NativeAttackStart {
        @Advice.OnMethodExit public static void exit(@Advice.Argument(0) Object character) {
            NpcZombieHooks.beginNativeAttack(character);
        }
    }
    public static class NativeAttackContact {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.Argument(0) String reaction, @Advice.Argument(1) Object character) {
            return NpcZombieHooks.nativeAttackContact(character, reaction);
        }
    }
    public static class CompanionSimulation {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.This zombie.characters.IsoZombie body, @Advice.Origin("#m") String phase) {
            if (!cloud.apocalipse.pz.agent.features.npcbridge.CompanionZombies.owns(body)) return false;
            if (phase.equals("update") && !body.indoorZombie && body.legsSprite != null) {
                // Keep the dedicated server's Lua observation while the companion integrates movement.
                zombie.Lua.LuaEventManager.triggerEvent("OnZombieUpdate", body);
            }
            return true;
        }
    }

    public static class Auth {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class) public static boolean enter(@Advice.Argument(0) Object z){return NpcZombieHooks.auth(z);}
    }
    public static class Move {
        @Advice.OnMethodEnter(skipOn=Advice.OnNonDefaultValue.class)
        public static boolean enter(@Advice.Argument(0) Object zombie, @Advice.Argument(1) Object owner,
                @Advice.Local("previousOwner") Object previous) {
            previous = NpcZombieHooks.ownerBeforeMove(zombie);
            return NpcZombieHooks.move(zombie,owner);
        }
        @Advice.OnMethodExit
        public static void exit(@Advice.Argument(0) Object zombie, @Advice.Local("previousOwner") Object previous) {
            NpcZombieHooks.ownershipChanged(zombie, previous);
        }
    }
    public static class Frame {
        @Advice.OnMethodEnter public static void enter(){NpcZombieHooks.beginFrame();}
        @Advice.OnMethodExit public static void exit(){NpcZombieHooks.endFrame();}
    }
    public static class ClientAuthorization {
        @Advice.OnMethodEnter public static void enter(@Advice.FieldValue("authoriseZombiesCurrent") Set<Short> current,
                @Advice.FieldValue("authoriseZombiesLast") Set<Short> previous) {
            ZombieHandoffTrace.authorization(current, previous);
        }
    }
    public static class ClientLocal {
        @Advice.OnMethodExit public static void exit(@Advice.Argument(0) Object zombie) {
            ZombieHandoffTrace.becameLocal(zombie);
        }
    }
    public static class ClientRemote {
        @Advice.OnMethodExit public static void exit(@Advice.Argument(0) Object zombie) {
            ZombieHandoffTrace.becameRemote(zombie);
        }
    }
    public static class ClientUpload {
        @Advice.OnMethodExit public static void exit(@Advice.FieldValue("id") short id) {
            ZombieHandoffTrace.ownerUpdateEncoded(id);
        }
    }
    public static class ClientReset {
        @Advice.OnMethodExit public static void exit() { ZombieHandoffTrace.resetClient(); }
    }
    public static class Packet {
        @Advice.OnMethodExit public static void exit(@Advice.This Object packet,@Advice.Argument(0) Object z){NpcZombieHooks.prepare(packet,z);}
    }
    public static class Send {
        @Advice.OnMethodExit public static void exit(@Advice.This Object packer,@Advice.Argument(0) Object connection,@Advice.Argument(1) Object packet,@Advice.Return(readOnly=false) int count){count+=NpcZombieHooks.append(packer,connection,packet);}
    }
    public static class Hit {
        @Advice.OnMethodEnter public static void enter(@Advice.This Object character){NpcZombieHooks.hit(character);}
    }
}
