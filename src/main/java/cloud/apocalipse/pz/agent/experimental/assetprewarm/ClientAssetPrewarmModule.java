package cloud.apocalipse.pz.agent.experimental.assetprewarm;

import cloud.apocalipse.pz.agent.AgentModule;
import cloud.apocalipse.pz.agent.HookCheck;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import org.w3c.dom.Element;
import zombie.scripting.ScriptParser;

import static net.bytebuddy.matcher.ElementMatchers.hasDescriptor;
import static net.bytebuddy.matcher.ElementMatchers.named;

/** Installs parser reuse for ordinary startup and multiplayer reload. */
public final class ClientAssetPrewarmModule implements AgentModule {
    private static final String XML = "zombie.util.PZXmlUtil";
    private static final String SCRIPT = "zombie.scripting.ScriptParser";
    private static final String CORE = "zombie.core.Core";
    private static final String WINDOW = "zombie.GameWindow";
    private boolean enabled;

    @Override public String name() { return "client-asset-prewarm"; }
    @Override public void initialize() { enabled = AgentConfiguration.clientAssetPrewarmEnabled(); }
    @Override public String disabledReason() {
        return enabled ? null : "Client asset prewarm disabled by configuration";
    }

    @Override public List<HookCheck> hookChecks() {
        String helper = ClientAssetPrewarm.class.getName();
        return List.of(
            new HookCheck("animation-xml", XML, "parseXmlInternal", helper, "findXml", false),
            new HookCheck("animation-startup", WINDOW, "init", helper, "prepareAnimationXml", false),
            new HookCheck("script-comments", SCRIPT, "stripComments", helper, "findComments", false),
            new HookCheck("script-tokens", SCRIPT, "parseTokens", helper, "findTokens", false),
            new HookCheck("script-blocks", SCRIPT, "parse", helper, "findBlock", false),
            new HookCheck("asset-reload", CORE, "ResetLua", helper, "endReload", false));
    }

    @Override public AgentBuilder configure(AgentBuilder builder) {
        if (!enabled) return builder;
        return builder.type(named(XML)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(Xml.class).on(named("parseXmlInternal").and(hasDescriptor("(Ljava/lang/String;)Lorg/w3c/dom/Element;")))))
            .type(named(SCRIPT)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(Comments.class).on(named("stripComments").and(hasDescriptor("(Ljava/lang/String;)Ljava/lang/String;"))))
                .visit(Advice.to(Tokens.class).on(named("parseTokens").and(hasDescriptor("(Ljava/lang/String;)Ljava/util/ArrayList;"))))
                .visit(Advice.to(Block.class).on(named("parse").and(hasDescriptor("(Ljava/lang/String;)Lzombie/scripting/ScriptParser$Block;")))))
            .type(named(CORE)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(Reload.class).on(named("ResetLua").and(hasDescriptor("(Ljava/lang/String;Ljava/lang/String;)V")))))
            .type(named(WINDOW)).transform((dynamic, type, loader, module, domain) -> dynamic
                .visit(Advice.to(Startup.class).on(named("init").and(hasDescriptor("()V")))));
    }

    public static final class Startup {
        @Advice.OnMethodExit(suppress = RuntimeException.class)
        public static void exit() { ClientAssetPrewarm.prepareAnimationXml(); }
    }

    public static final class Xml {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = RuntimeException.class)
        public static Element enter(@Advice.Argument(0) String filename,
                @Advice.Local("input") ClientAssetPrewarm.XmlInput input) {
            input = ClientAssetPrewarm.xmlInput(filename);
            return ClientAssetPrewarm.findXml(input);
        }

        @Advice.OnMethodExit(suppress = RuntimeException.class)
        public static void exit(@Advice.Enter Element cached, @Advice.Local("input") ClientAssetPrewarm.XmlInput input,
                @Advice.Return(readOnly = false) Element result) {
            if (cached != null) result = cached;
            else ClientAssetPrewarm.rememberXml(input, result);
        }
    }

    public static final class Comments {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = RuntimeException.class)
        public static String enter(@Advice.Argument(0) String source) { return ClientAssetPrewarm.findComments(source); }

        @Advice.OnMethodExit(suppress = RuntimeException.class)
        public static void exit(@Advice.Argument(0) String source, @Advice.Enter String cached,
                @Advice.Return(readOnly = false) String result) {
            if (cached != null) result = cached;
            else ClientAssetPrewarm.rememberComments(source, result);
        }
    }

    public static final class Tokens {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = RuntimeException.class)
        public static ArrayList<String> enter(@Advice.Argument(0) String source) { return ClientAssetPrewarm.findTokens(source); }

        @Advice.OnMethodExit(suppress = RuntimeException.class)
        public static void exit(@Advice.Argument(0) String source, @Advice.Enter ArrayList<String> cached,
                @Advice.Return(readOnly = false) ArrayList<String> result) {
            if (cached != null) result = cached;
            else ClientAssetPrewarm.rememberTokens(source, result);
        }
    }

    public static final class Block {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = RuntimeException.class)
        public static ScriptParser.Block enter(@Advice.Argument(0) String source,
                @Advice.Local("input") ClientAssetPrewarm.ScriptInput input) {
            input = ClientAssetPrewarm.scriptInput(source);
            return ClientAssetPrewarm.findBlock(input);
        }

        @Advice.OnMethodExit(suppress = RuntimeException.class)
        public static void exit(@Advice.Enter ScriptParser.Block cached,
                @Advice.Local("input") ClientAssetPrewarm.ScriptInput input,
                @Advice.Return(readOnly = false) ScriptParser.Block result) {
            if (cached != null) result = cached;
            else ClientAssetPrewarm.rememberBlock(input, result);
        }
    }

    public static final class Reload {
        @Advice.OnMethodEnter(suppress = RuntimeException.class)
        public static ClientAssetPrewarm.Reload enter(@Advice.Argument(1) String reason) {
            return ClientAssetPrewarm.beginReload(reason);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = RuntimeException.class)
        public static void exit(@Advice.Enter ClientAssetPrewarm.Reload reload) { ClientAssetPrewarm.endReload(reload); }
    }
}
