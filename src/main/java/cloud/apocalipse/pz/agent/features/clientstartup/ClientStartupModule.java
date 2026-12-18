package cloud.apocalipse.pz.agent.features.clientstartup;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import cloud.apocalipse.pz.agent.features.optimization.OptimizationVisitor;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

public final class ClientStartupModule implements AgentModule {
    private static final String WINDOW = "zombie.GameWindow";
    private static final String LUA = "zombie.Lua.LuaManager";
    private static final String FILE_SYSTEM = "zombie.ZomboidFileSystem";
    private static final String RUN_LUA = "(Ljava/lang/String;Z)Ljava/lang/Object;";
    private static final String RENDER = "zombie.core.opengl.RenderThread";
    private boolean enabled;

    @Override public String name() { return "client-startup-screen"; }

    @Override public void initialize() { enabled = AgentConfiguration.clientStartupScreenEnabled(); }

    @Override public String disabledReason() {
        return enabled ? null : "Disabled by -Dapocbr.clientStartupScreen.enabled=false";
    }

    @Override public List<HookCheck> hookChecks() {
        String startup = ClientStartupScreen.class.getName();
        return List.of(
            new HookCheck("startup-screen-begin", WINDOW, "init", startup, "begin", false),
            new HookCheck("startup-screen-finalizing", WINDOW, "enter", startup, "beforeFinalization", false),
            new HookCheck("startup-screen-ready", WINDOW, "mainThreadStart", startup, "finish", false),
            new HookCheck("startup-screen-mod-files", FILE_SYSTEM, "loadMod", startup, "preparingMod", false),
            new HookCheck("startup-screen-mod-pack", WINDOW, "LoadTexturePack", startup, "preparingMod", false),
            new HookCheck("startup-screen-delay", LUA, "LoadDirBase", startup, "beforeLua", false),
            new HookCheck("startup-screen-lua-finished", LUA, "LoadDirBase", startup, "afterLua", false),
            new HookCheck("startup-screen-index-mod-lua", LUA, "LoadDirBase", startup, "indexingModLua", false),
            new HookCheck("startup-screen-index-finished", LUA, "LoadDirBase", startup, "indexingFinished", false),
            new HookCheck("startup-screen-mod", LUA, "RunLuaInternal", startup, "loadingMod", false),
            new HookCheck("startup-screen-lua-return", LUA, "RunLuaInternal", startup, "exitLuaFile", false),
            new HookCheck("startup-screen-idle", RENDER, "lockStepRenderStep", startup, "processMessages", false),
            new HookCheck("startup-screen-present", RENDER, "lockStepRenderStep", startup, "present", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        if (!enabled) return builder;
        return builder.type(named(WINDOW)).transform((type, description, loader, module, domain) -> type
                .visit(Advice.to(Begin.class).on(named("init").and(hasDescriptor("()V"))))
                .visit(Advice.to(Finalizing.class).on(named("enter").and(hasDescriptor("()V"))))
                .visit(Advice.to(PreparePack.class).on(named("LoadTexturePack").and(hasDescriptor("(Ljava/lang/String;ILjava/lang/String;)V"))))
                .visit(Advice.to(Finish.class).on(named("mainThreadStart").and(hasDescriptor("()V")))))
            .type(named(FILE_SYSTEM)).transform((type, description, loader, module, domain) -> type
                .visit(Advice.to(PrepareMod.class).on(named("loadMod").and(hasDescriptor("(Ljava/lang/String;)V")))))
            .type(named(LUA)).transform((type, description, loader, module, domain) -> type
                .visit(Advice.to(BeforeLua.class).on(named("LoadDirBase").and(hasDescriptor("()V"))))
                .visit(Advice.to(LuaFile.class).on(named("RunLuaInternal").and(hasDescriptor(RUN_LUA))))
                .visit(indexProgress())
                .visit(modProgress()))
            .type(named(RENDER)).transform((type, description, loader, module, domain) -> type.visit(renderCalls()));
    }

    private static AsmVisitorWrapper modProgress() {
        return OptimizationVisitor.method("RunLuaInternal", RUN_LUA,
            downstream -> new MethodVisitor(Opcodes.ASM9, downstream) {
                private int anchors;

                @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                        boolean isInterface) {
                    super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                    if (owner.equals("zombie/ZomboidFileSystem") && name.equals("getModIdForFile")
                            && descriptor.equals("(Ljava/lang/String;)Ljava/lang/String;")) {
                        super.visitInsn(Opcodes.DUP);
                        OptimizationVisitor.callStatic(mv, ClientStartupScreen.class, "loadingMod", "(Ljava/lang/String;)V");
                        anchors++;
                    }
                }

                @Override public void visitEnd() {
                    OptimizationVisitor.requireMatches("RunLuaInternal mod ID", anchors, 1);
                    super.visitEnd();
                }
            }).writerFlags(ClassWriter.COMPUTE_MAXS);
    }

    private static AsmVisitorWrapper indexProgress() {
        return OptimizationVisitor.method("LoadDirBase", "(Ljava/lang/String;Z)V",
            downstream -> new MethodVisitor(Opcodes.ASM9, downstream) {
                private int modLookups;
                private int sorts;

                @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                        boolean isInterface) {
                    if (owner.equals("zombie/gameStates/ChooseGameInfo") && name.equals("getAvailableModDetails")
                            && descriptor.equals("(Ljava/lang/String;)Lzombie/gameStates/ChooseGameInfo$Mod;")) {
                        super.visitInsn(Opcodes.DUP);
                        OptimizationVisitor.callStatic(mv, ClientStartupScreen.class, "indexingModLua", "(Ljava/lang/String;)V");
                        modLookups++;
                    } else if (owner.equals("java/util/Collections") && name.equals("sort")
                            && descriptor.equals("(Ljava/util/List;Ljava/util/Comparator;)V") && ++sorts == 2) {
                        // The second sort handles the base game list, after the per-mod folder loop.
                        OptimizationVisitor.callStatic(mv, ClientStartupScreen.class, "indexingFinished", "()V");
                    }
                    super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                }

                @Override public void visitEnd() {
                    OptimizationVisitor.requireMatches("LoadDirBase mod folder lookup", modLookups, 1);
                    OptimizationVisitor.requireMatches("LoadDirBase folder sorting", sorts, 2);
                    super.visitEnd();
                }
            }).writerFlags(ClassWriter.COMPUTE_MAXS);
    }

    private static AsmVisitorWrapper renderCalls() {
        return OptimizationVisitor.method("lockStepRenderStep", "()Z", downstream -> new MethodVisitor(Opcodes.ASM9, downstream) {
            private int idleCalls;
            private int presentCalls;

            @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                    boolean isInterface) {
                if (owner.equals("org/lwjglx/opengl/Display") && name.equals("processMessages") && descriptor.equals("()V")) {
                    OptimizationVisitor.callStatic(mv, ClientStartupScreen.class, "processMessages", descriptor);
                    idleCalls++;
                } else if (owner.equals("org/lwjglx/opengl/Display") && name.equals("update") && descriptor.equals("(Z)V")) {
                    OptimizationVisitor.callStatic(mv, ClientStartupScreen.class, "present", descriptor);
                    presentCalls++;
                } else {
                    super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                }
            }

            @Override public void visitEnd() {
                OptimizationVisitor.requireMatches("lockStepRenderStep idle display", idleCalls, 1);
                OptimizationVisitor.requireMatches("lockStepRenderStep frame present", presentCalls, 1);
                super.visitEnd();
            }
        });
    }

    public static final class Begin {
        @Advice.OnMethodEnter(suppress = RuntimeException.class)
        public static void enter() { ClientStartupScreen.begin(); }
    }

    public static final class Finalizing {
        @Advice.OnMethodEnter(suppress = RuntimeException.class)
        public static void enter() { ClientStartupScreen.beforeFinalization(); }
    }

    public static final class BeforeLua {
        @Advice.OnMethodEnter(suppress = RuntimeException.class)
        public static void enter() { ClientStartupScreen.beforeLua(); }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = RuntimeException.class)
        public static void exit() { ClientStartupScreen.afterLua(); }
    }

    public static final class PrepareMod {
        @Advice.OnMethodEnter(suppress = RuntimeException.class)
        public static String enter(@Advice.Argument(0) String modId) { return ClientStartupScreen.preparingMod(modId); }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Enter String previous) { ClientStartupScreen.resumeStatus(previous); }
    }

    public static final class PreparePack {
        @Advice.OnMethodEnter(suppress = RuntimeException.class)
        public static String enter(@Advice.Argument(2) String modId) { return ClientStartupScreen.preparingMod(modId); }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Enter String previous) { ClientStartupScreen.resumeStatus(previous); }
    }

    public static final class LuaFile {
        @Advice.OnMethodEnter
        public static String enter() { return ClientStartupScreen.enterLuaFile(); }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Enter String previous) { ClientStartupScreen.exitLuaFile(previous); }
    }

    public static final class Finish {
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = RuntimeException.class)
        public static void exit(@Advice.Thrown Throwable failure) { ClientStartupScreen.finish(failure); }
    }
}
