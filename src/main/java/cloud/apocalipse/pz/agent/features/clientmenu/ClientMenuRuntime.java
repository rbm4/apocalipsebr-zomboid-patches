package cloud.apocalipse.pz.agent.features.clientmenu;

import cloud.apocalipse.pz.agent.config.AgentConfiguration;
import com.google.gson.Gson;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.URI;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaCallFrame;
import zombie.Lua.LuaManager;
import zombie.core.znet.ServerBrowser;
import zombie.core.znet.SteamUser;
import zombie.core.znet.SteamUtils;
import zombie.debug.DebugLog;
import zombie.network.GameServer;
import zombie.network.GameClient;

/** Client-owned Lua bindings and Steam identity snapshot. Worker threads never access Lua or Steam. */
public final class ClientMenuRuntime {
    private static final String STEAM_AUTH_IDENTITY = "apocalipsebr-auth";
    private static final String STEAM_AUTH_PATH = "/api/v1/client-menu/auth";
    private static final String USERNAME_PATH = STEAM_AUTH_PATH + "/username";
    private static final String PROXY_PATH = STEAM_AUTH_PATH + "/proxy";
    private static final String PLAYER_API_PREFIX = "/api/v1/client-menu/player/";
    private static final long AUTH_REFRESH_MARGIN_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final Gson JSON = new Gson();
    private static final int MAX_IN_FLIGHT = 8;
    private static final int MAX_COMPLETED = 32;
    private static final int MAX_TICKET_RESULTS = 8;
    private static final int MAX_BODY_CHARS = 32_768;
    private static final long MAX_RESPONSE_BYTES = 65_536;
    private static volatile ClientMenuRuntime instance;

    public static boolean skipPhotosensitivityWarning() {
        return AgentConfiguration.clientMenuEnabled() && AgentConfiguration.clientMenuSkipPhotosensitivityWarning()
            && !GameServer.server;
    }

    /** Remove the initial logo entry before vanilla selects and enters its first state. */
    public static void skipStartupLogos(Object machine) {
        if (machine == null || GameServer.server || !AgentConfiguration.clientMenuEnabled()
                || !AgentConfiguration.clientMenuSkipLogos()) return;
        try {
            ClassLoader loader = machine.getClass().getClassLoader();
            Class<?> gameWindow = Class.forName("zombie.GameWindow", false, loader);
            if (gameWindow.getField("states").get(null) != machine) return;
            if (!machine.getClass().getField("firstrun").getBoolean(machine)
                    || machine.getClass().getField("stateIndex").getInt(machine) != 0) return;
            @SuppressWarnings("unchecked")
            java.util.List<Object> states = (java.util.List<Object>) machine.getClass().getField("states").get(machine);
            if (states.isEmpty() || !"zombie.gameStates.TISLogoState".equals(states.get(0).getClass().getName())) return;
            states.remove(0);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Startup must proceed normally if this build changes its state-machine shape.
        }
    }

    private final Thread luaOwner = Thread.currentThread();
    private final KahluaTable environment;
    private final ClientApiTransport transport;
    private final ConcurrentHashMap<String, Boolean> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Result> results = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, SteamWebApiTicketProbe.TicketResult> ticketResults = new ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<String> completedOrder = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<String> ticketResultOrder = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger pending = new AtomicInteger();
    private final ConcurrentLinkedQueue<AuthorizationExchange> queuedAuthorizations = new ConcurrentLinkedQueue<>();
    private AuthorizationExchange activeAuthorization;
    private AuthorizationExchange menuAuthorization;
    private SteamAuthorizationAttempt steamAuthorization;
    private volatile boolean steamReady;
    private volatile String steamId;
    private volatile boolean closed;

    private ClientMenuRuntime(KahluaTable environment, ClientApiTransport transport,
            boolean steamReady, String steamId) {
        this.environment = environment;
        this.transport = transport;
        this.steamReady = steamReady;
        this.steamId = steamId;
    }

    public static synchronized void steamInitialized() {
        if (GameServer.server) return;
        boolean ready = false;
        String id = null;
        try {
            ready = SteamUtils.isSteamModeEnabled();
            if (ready) {
                id = SteamUser.GetSteamIDString();
                ready = id != null && !id.isBlank() && !"0".equals(id);
            }
        } catch (RuntimeException | LinkageError failure) {
            ready = false;
        }
        ClientMenuRuntime current = instance;
        if (current != null) {
            current.steamReady = ready;
            current.steamId = id;
        }
        if (ready) SteamWebApiTicketProbe.start();
        else SteamWebApiTicketProbe.steamUnavailable();
    }

    /** Called after vanilla LuaManager.init(), before Lua scripts and the main-menu event load. */
    public static synchronized void luaInitialized() {
        if (GameServer.server || !AgentConfiguration.clientMenuEnabled() || LuaManager.env == null) return;
        ClientApiTransport transport = null;
        try { transport = ClientApiTransport.configured(); }
        catch (RuntimeException invalidConfiguration) {
            DebugLog.log("[ApocBR][ClientMenu] API endpoint not configured; Lua API exposed without transport");
        }
        ClientMenuRuntime previous = instance;
        if (previous != null && previous.environment == LuaManager.env) {
            if (transport != null) transport.close();
            return;
        }
        if (previous != null) previous.close();
        ClientMenuRuntime bridge = new ClientMenuRuntime(LuaManager.env, transport,
            SteamUtils.isSteamModeEnabled(), safeSteamId());
        bridge.bind();
        instance = bridge;
    }

    private static String safeSteamId() {
        try {
            return SteamUtils.isSteamModeEnabled() ? SteamUser.GetSteamIDString() : null;
        } catch (RuntimeException | LinkageError failure) {
            return null;
        }
    }

    private void bind() {
        KahluaTable api = LuaManager.platform.newTable();
        bind(api, "status", 0, frame -> status());
        bind(api, "request", 3, frame -> request(text(frame, 0), text(frame, 1), nullableText(frame, 2)));
        bind(api, "requestAuthenticated", 3,
            frame -> requestAuthenticated(text(frame, 0), text(frame, 1), nullableText(frame, 2)));
        bind(api, "poll", 1, frame -> poll(text(frame, 0)));
        bind(api, "requestSteamTicket", 1, frame -> requestSteamTicket(text(frame, 0)));
        bind(api, "pollSteamTicket", 1, frame -> pollSteamTicket(text(frame, 0)));
        bind(api, "requestSteamAuthorization", 0, frame -> requestSteamAuthorization());
        bind(api, "pollSteamAuthorization", 1, frame -> pollSteamAuthorization(text(frame, 0)));
        bind(api, "requestSteamUsername", 2, frame -> requestSteamUsername(text(frame, 0), text(frame, 1)));
        bind(api, "pollSteamUsername", 1, frame -> pollSteamUsername(text(frame, 0)));
        bind(api, "requestProxyStatus", 2, frame -> requestSteamMenu("GET", PROXY_PATH + "/status",
                text(frame, 0), text(frame, 1), null));
        bind(api, "requestProxyActivation", 4, frame -> requestProxyActivation(text(frame, 0), text(frame, 1),
                frame.get(2), frame.get(3)));
        bind(api, "pollProxy", 1, frame -> pollProxy(text(frame, 0)));
        bind(api, "requestProxyLease", 0, frame -> requestAuthenticated("GET", PROXY_PATH + "/status", null));
        bind(api, "requestProxyRenewal", 4, frame -> requestProxyRenewal(text(frame, 0), text(frame, 1),
                frame.get(2), frame.get(3)));
        bind(api, "proxyGameAddress", 0, frame -> GameClient.connection == null ? null : GameClient.ip);
        bind(api, "releaseProxyQuery", 2, frame -> {
            String ip = text(frame, 0);
            if (frame.get(1) instanceof Double port && validQuoteNumber(port, 1) && port <= 65535) {
                ServerBrowser.ReleaseServerQuery(ip, port.intValue());
            }
            return null;
        });
        this.environment.rawset("ApocBRClientApi", api);
    }

    private interface Call { Object run(LuaCallFrame frame); }

    private void bind(KahluaTable api, String name, int argumentCount, Call call) {
        api.rawset(name, (JavaFunction) (frame, count) -> {
            requireOwner();
            if (count != argumentCount) throw new IllegalArgumentException("Invalid ApocBRClientApi arguments");
            frame.push(call.run(frame));
            return 1;
        });
    }

    private Object status() {
        KahluaTable value = LuaManager.platform.newTable();
        value.rawset("ready", !this.closed);
        value.rawset("steamReady", this.steamReady);
        value.rawset("steamId", this.steamId);
        value.rawset("apiConfigured", this.transport != null);
        value.rawset("development", AgentConfiguration.developmentMode());
        value.rawset("customMenuEnabled", AgentConfiguration.customClientMenuEnabled());
        value.rawset("pending", (double) this.pending.get());
        value.rawset("steamTicketProbe", SteamWebApiTicketProbe.status());
        value.rawset("steamTicketRequest", SteamWebApiTicketProbe.lastRequestDiagnostic());
        return value;
    }

    private Object request(String method, String path, String body) {
        return request(method, path, body, null);
    }

    private Object requestAuthenticated(String method, String path, String body) {
        String steamId = this.steamId;
        String target = authenticatedPath(path, steamId);
        if (target == null) return null;
        return submitRequest(method, target, body,
            (verb, targetPath, payload) -> authenticatedRequest(steamId, verb, targetPath, payload));
    }

    private static String authenticatedPath(String path, String steamId) {
        if (!ClientApiTransport.validPath(path)) return null;
        int queryIndex = path.indexOf('?');
        String route = queryIndex < 0 ? path : path.substring(0, queryIndex);
        if (route.startsWith(PLAYER_API_PREFIX)
                && route.substring(PLAYER_API_PREFIX.length()).matches("[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")) {
            return path;
        }
        if (!route.equals(USERNAME_PATH) && !route.equals(PROXY_PATH + "/status")
                && !route.equals(PROXY_PATH + "/activate") && !route.equals(PROXY_PATH + "/renew")) return null;
        String query = queryIndex < 0 ? "" : "&" + path.substring(queryIndex + 1);
        return route + "?steamId=" + (steamId == null ? "" : steamId) + query;
    }

    private Object requestSteamUsername(String steamId, String token) {
        return requestSteamMenu("GET", USERNAME_PATH, steamId, token, null);
    }

    private Object requestSteamMenu(String method, String path, String steamId, String token, String body) {
        if (!steamId.matches("[0-9]{17,20}")
                || !token.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return null;
        return request(method, path + "?steamId=" + steamId, body, token);
    }

    private Object requestProxyActivation(String steamId, String token, Object hours, Object credits) {
        if (!(hours instanceof Double duration) || !(credits instanceof Double cost)
                || !validQuoteNumber(duration, 1) || !validQuoteNumber(cost, 0)) return null;
        return requestSteamMenu("POST", PROXY_PATH + "/activate", steamId, token,
                JSON.toJson(new ProxyActivationQuote(duration.intValue(), cost.intValue())));
    }

    private Object requestProxyRenewal(String activationId, String expiryVersion, Object hours, Object credits) {
        if (!activationId.matches("[1-9][0-9]{0,18}") || !expiryVersion.matches("[0-9T:.-]{16,29}")
                || !(hours instanceof Double duration) || !(credits instanceof Double cost)
                || !validQuoteNumber(duration, 1) || !validQuoteNumber(cost, 0)) return null;
        try {
            return requestAuthenticated("POST", PROXY_PATH + "/renew", JSON.toJson(
                    new ProxyRenewalQuote(Long.parseLong(activationId), expiryVersion, duration.intValue(), cost.intValue())));
        } catch (NumberFormatException invalidId) {
            return null;
        }
    }

    private static boolean validQuoteNumber(double value, int minimum) {
        return value >= minimum && value <= Integer.MAX_VALUE && value == Math.rint(value);
    }

    private Object request(String method, String path, String body, String bearerToken) {
        return submitRequest(method, path, body, (verb, targetPath, payload) -> {
            Result result = this.transport.request(verb, targetPath, payload, bearerToken);
            return bearerToken != null && targetPath.startsWith(USERNAME_PATH + "?")
                ? steamUsernameResult(result) : result;
        });
    }

    @FunctionalInterface
    private interface HttpCall {
        Result execute(String method, String path, String body) throws IOException, InterruptedException;
    }

    private Object submitRequest(String method, String path, String body, HttpCall call) {
        if (this.closed) return null;
        if (method == null || path == null) return null;
        String normalizedMethod = method.toUpperCase(java.util.Locale.ROOT);
        if (!normalizedMethod.equals("GET") && !normalizedMethod.equals("POST")) return null;
        if (body != null && body.length() > MAX_BODY_CHARS) return null;
        if (normalizedMethod.equals("GET") && body != null && !body.isEmpty()) return null;
        String requestId = UUID.randomUUID().toString();
        if (this.transport == null) {
            storeResult(requestId, new Result(false, 0, "API_NOT_CONFIGURED"));
            return requestId;
        }
        if (this.pending.incrementAndGet() > MAX_IN_FLIGHT) {
            this.pending.decrementAndGet();
            return null;
        }
        this.inFlight.put(requestId, Boolean.TRUE);
        String requestBody = body == null ? "" : body;
        try {
            Thread.ofVirtual().name("ApocBR-Client-API").inheritInheritableThreadLocals(false)
                .start(() -> execute(requestId, normalizedMethod, path, requestBody, call));
        } catch (RuntimeException failure) {
            this.inFlight.remove(requestId);
            this.pending.decrementAndGet();
            storeResult(requestId, new Result(false, 0, "WORKER_START_FAILED"));
        }
        return requestId;
    }

    private void execute(String requestId, String method, String path, String body, HttpCall call) {
        Result result;
        try {
            result = call.execute(method, path, body);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            result = new Result(false, 0, "INTERRUPTED");
        } catch (IOException | RuntimeException failure) {
            result = new Result(false, 0, "TRANSPORT_ERROR");
        } finally {
            this.inFlight.remove(requestId);
            this.pending.decrementAndGet();
        }
        if (!this.closed) storeResult(requestId, result);
    }

    private Result authenticatedRequest(String steamId, String method, String path, String body)
            throws IOException, InterruptedException {
        String rejectedToken = null;
        for (int attempt = 0; ; attempt++) {
            SteamAuthorization credential = menuAuthorization(steamId, rejectedToken).join();
            if (credential.token() == null) return new Result(false, credential.status(), credential.error());
            if (!isCurrentSteamUser(steamId)) return new Result(false, 0, "STEAM_UNAVAILABLE");
            Result result = this.transport.request(method, path, body, credential.token());
            if (!result.steamChallenge()) return result;
            rejectedToken = credential.token();
            if (attempt == 1) {
                invalidateMenuAuthorization(rejectedToken);
                return result;
            }
        }
    }

    private boolean isCurrentSteamUser(String id) {
        return !this.closed && this.steamReady && id != null && id.equals(this.steamId)
            && id.matches("[0-9]{17,20}");
    }

    private synchronized CompletableFuture<SteamAuthorization> menuAuthorization(String steamId, String rejectedToken) {
        if (!isCurrentSteamUser(steamId)) {
            return CompletableFuture.completedFuture(SteamAuthorization.failed("STEAM_UNAVAILABLE", 0));
        }
        if (this.menuAuthorization != null && steamId.equals(this.menuAuthorization.steamId())) {
            var pending = this.menuAuthorization.result();
            var cached = pending.getNow(null);
            if (cached == null || cached.token() != null && !cached.token().equals(rejectedToken)
                    && cached.expiresAtNanos() - System.nanoTime() > AUTH_REFRESH_MARGIN_NANOS) return pending;
        }
        this.menuAuthorization = queueAuthorization(steamId);
        return this.menuAuthorization.result();
    }

    private synchronized void invalidateMenuAuthorization(String token) {
        var cached = this.menuAuthorization == null ? null : this.menuAuthorization.result().getNow(null);
        if (cached != null && token.equals(cached.token())) this.menuAuthorization = null;
    }

    private void storeResult(String requestId, Result result) {
        this.results.put(requestId, result);
        this.completedOrder.add(requestId);
        while (this.results.size() > MAX_COMPLETED) {
            String oldest = this.completedOrder.poll();
            if (oldest == null) break;
            this.results.remove(oldest);
        }
    }

    private Object poll(String requestId) {
        Result result = takeResult(requestId);
        if (result == null) return null;
        KahluaTable value = LuaManager.platform.newTable();
        value.rawset("ok", result.ok());
        value.rawset("status", (double) result.status());
        value.rawset("body", result.body());
        return value;
    }

    private Result takeResult(String requestId) {
        Result result = this.results.remove(requestId);
        if (result != null) this.completedOrder.remove(requestId);
        return result;
    }

    private static Result steamUsernameResult(Result response) {
        if (response.status() != 200 || !response.ok()) {
            return new Result(false, response.status(), "USERNAME_LOOKUP_FAILED");
        }
        try {
            var decoded = JSON.fromJson(response.body(), SteamUsernameResponse.class);
            if (decoded != null && decoded.username() != null && !decoded.username().isBlank()) {
                return new Result(true, 200, decoded.username());
            }
        } catch (com.google.gson.JsonParseException ignored) {
            // The client reports a fixed error code for invalid response bodies.
        }
        return new Result(false, 200, "INVALID_USERNAME_RESPONSE");
    }

    private Object pollSteamUsername(String requestId) {
        Result result = takeResult(requestId);
        if (result == null) return null;
        KahluaTable value = LuaManager.platform.newTable();
        value.rawset("ok", result.ok());
        value.rawset("status", (double) result.status());
        if (result.ok()) value.rawset("username", result.body());
        else value.rawset("error", result.body());
        return value;
    }

    private Object pollProxy(String requestId) {
        Result result = takeResult(requestId);
        if (result == null) return null;
        KahluaTable value = LuaManager.platform.newTable();
        value.rawset("status", (double) result.status());
        value.rawset("ok", false);
        if (!result.ok()) return value;
        try {
            var response = JSON.fromJson(result.body(), ProxyStatusResponse.class);
            if (response != null && response.state() != null && response.hours() > 0 && response.credits() >= 0) {
                value.rawset("state", response.state());
                value.rawset("hours", (double) response.hours());
                value.rawset("credits", (double) response.credits());
                if ("ACTIVE".equals(response.state()) && response.ip() != null) {
                    value.rawset("ip", Inet4Address.ofLiteral(response.ip()).getHostAddress());
                }
                if (response.activationId() != null && response.expiryVersion() != null
                        && response.remainingMillis() != null && response.remainingMillis() >= 0) {
                    value.rawset("activationId", response.activationId().toString());
                    value.rawset("expiryVersion", response.expiryVersion());
                    value.rawset("remainingMillis", response.remainingMillis().doubleValue());
                }
                value.rawset("ok", true);
            }
        } catch (com.google.gson.JsonParseException | IllegalArgumentException ignored) {
            // A malformed proxy response must not authorize activation or login.
        }
        return value;
    }

    private Object requestSteamTicket(String identity) {
        if (this.closed || !this.steamReady || identity.isBlank()) return null;
        String requestId = UUID.randomUUID().toString();
        boolean accepted = SteamWebApiTicketProbe.requestTicket(identity,
            result -> storeTicketResult(requestId, result));
        return accepted ? requestId : null;
    }

    private void storeTicketResult(String requestId, SteamWebApiTicketProbe.TicketResult result) {
        if (this.closed) return;
        this.ticketResults.put(requestId, result);
        this.ticketResultOrder.add(requestId);
        while (this.ticketResults.size() > MAX_TICKET_RESULTS) {
            String oldest = this.ticketResultOrder.poll();
            if (oldest == null) break;
            this.ticketResults.remove(oldest);
        }
    }

    private Object pollSteamTicket(String requestId) {
        SteamWebApiTicketProbe.TicketResult result = this.ticketResults.remove(requestId);
        if (result == null) return null;
        this.ticketResultOrder.remove(requestId);
        KahluaTable value = LuaManager.platform.newTable();
        value.rawset("ok", result.successful());
        value.rawset("steamResult", (double) result.steamResult());
        value.rawset("ticket", result.successful()
            ? java.util.Base64.getEncoder().encodeToString(result.ticket()) : null);
        return value;
    }

    private synchronized Object requestSteamAuthorization() {
        String steamId = this.steamId;
        if (!isCurrentSteamUser(steamId) || this.transport == null || this.steamAuthorization != null) return null;
        var attempt = new SteamAuthorizationAttempt(UUID.randomUUID().toString(), queueAuthorization(steamId).result());
        this.steamAuthorization = attempt;
        return attempt.id();
    }

    private AuthorizationExchange queueAuthorization(String steamId) {
        var result = new CompletableFuture<SteamAuthorization>().completeOnTimeout(
            SteamAuthorization.failed("STEAM_AUTHORIZATION_TIMED_OUT", 0), 90, TimeUnit.SECONDS);
        var exchange = new AuthorizationExchange(steamId, result);
        this.queuedAuthorizations.add(exchange);
        result.whenComplete((credential, failure) -> this.queuedAuthorizations.remove(exchange));
        return exchange;
    }

    public static void afterSteamLoop() {
        SteamWebApiTicketProbe.afterSteamLoop();
        ClientMenuRuntime runtime = instance;
        if (runtime != null && !runtime.queuedAuthorizations.isEmpty() && SteamWebApiTicketProbe.isReadyForRequest()) {
            runtime.pumpAuthorization(SteamWebApiTicketProbe::requestTicketForExchange);
        }
    }

    @FunctionalInterface
    interface TicketRequester {
        boolean request(String identity,
            java.util.function.Function<SteamWebApiTicketProbe.TicketResult, CompletableFuture<?>> completion);
    }

    synchronized void pumpAuthorization(TicketRequester tickets) {
        if (this.closed || this.activeAuthorization != null && !this.activeAuthorization.result().isDone()) return;
        this.activeAuthorization = null;
        AuthorizationExchange exchange = this.queuedAuthorizations.poll();
        if (exchange == null || exchange.result().isDone()) return;
        var completion = exchange.result();
        if (!isCurrentSteamUser(exchange.steamId())) {
            completion.complete(SteamAuthorization.failed("STEAM_UNAVAILABLE", 0));
            return;
        }
        this.activeAuthorization = exchange;
        if (!tickets.request(STEAM_AUTH_IDENTITY, ticket -> {
            if (!ticket.successful()) {
                completion.complete(SteamAuthorization.failed("STEAM_TICKET_FAILED", ticket.steamResult()));
            } else if (this.closed) {
                completion.complete(SteamAuthorization.failed("CLIENT_CLOSED", 0));
            } else {
                startSteamExchange(completion, ticket);
            }
            return completion;
        })) completion.complete(SteamAuthorization.failed("STEAM_TICKET_NOT_STARTED", 0));
    }

    private void startSteamExchange(CompletableFuture<SteamAuthorization> completion,
            SteamWebApiTicketProbe.TicketResult ticket) {
        try {
            Thread worker = Thread.ofVirtual().name("ApocBR-Steam-Authorization")
                .inheritInheritableThreadLocals(false)
                .unstarted(() -> completion.complete(exchangeSteamTicket(ticket)));
            completion.completeOnTimeout(SteamAuthorization.failed("BACKEND_TIMEOUT", 0), 15, TimeUnit.SECONDS)
                .whenComplete((result, failure) -> {
                    if (failure != null || "BACKEND_TIMEOUT".equals(result.error())) worker.interrupt();
                });
            worker.start();
        } catch (RuntimeException failure) {
            completion.complete(SteamAuthorization.failed("WORKER_START_FAILED", 0));
        }
    }

    private SteamAuthorization exchangeSteamTicket(SteamWebApiTicketProbe.TicketResult ticket) {
        Result response;
        try {
            String body = JSON.toJson(java.util.Map.of("ticket", Base64.getEncoder().encodeToString(ticket.ticket())));
            response = this.transport.request("POST", STEAM_AUTH_PATH, body);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return SteamAuthorization.failed("INTERRUPTED", 0);
        } catch (IOException | RuntimeException failure) {
            return SteamAuthorization.failed("TRANSPORT_ERROR", 0);
        }

        if (response.status() != 201 || !response.ok()) {
            return SteamAuthorization.failed("BACKEND_REJECTED", response.status());
        }
        try {
            var body = JSON.fromJson(response.body(), SteamAuthorizationResponse.class);
            if (body != null && body.token() != null && !body.token().isBlank() && body.expiresInSeconds() > 0) {
                long expiresAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(body.expiresInSeconds());
                return new SteamAuthorization(body.token(), expiresAt, null, 201);
            }
        } catch (com.google.gson.JsonParseException ignored) {
            // Backend response bodies can contain credentials and are omitted from diagnostics.
        }
        return SteamAuthorization.failed("INVALID_BACKEND_RESPONSE", 201);
    }

    private synchronized Object pollSteamAuthorization(String requestId) {
        SteamAuthorizationAttempt attempt = this.steamAuthorization;
        if (attempt == null || !attempt.id().equals(requestId) || !attempt.result().isDone()) return null;
        this.steamAuthorization = null;
        SteamAuthorization result = attempt.result().join();
        double remainingSeconds = 0;
        if (result.token() != null) {
            remainingSeconds = (result.expiresAtNanos() - System.nanoTime()) / 1_000_000_000.0;
            if (remainingSeconds <= 0) result = SteamAuthorization.failed("AUTHORIZATION_EXPIRED", 0);
        }
        KahluaTable value = LuaManager.platform.newTable();
        value.rawset("ok", result.token() != null);
        value.rawset("token", result.token());
        value.rawset("expiresInSeconds", Math.max(0, remainingSeconds));
        value.rawset("error", result.error());
        value.rawset("status", (double) result.status());
        return value;
    }

    private void requireOwner() {
        if (this.closed || Thread.currentThread() != this.luaOwner || LuaManager.env != this.environment)
            throw new IllegalStateException("ApocBRClientApi must be called on the active client Lua thread");
    }

    private static String text(LuaCallFrame frame, int index) {
        Object value = frame.get(index);
        if (!(value instanceof String text)) throw new IllegalArgumentException("Expected string argument");
        return text;
    }

    private static String nullableText(LuaCallFrame frame, int index) {
        Object value = frame.get(index);
        if (value == null) return null;
        if (!(value instanceof String text)) throw new IllegalArgumentException("Expected string argument");
        return text;
    }

    public static synchronized void shutdown() {
        SteamWebApiTicketProbe.shutdown();
        ClientMenuRuntime bridge = instance;
        instance = null;
        if (bridge != null) bridge.close();
    }

    private synchronized void close() {
        if (this.closed) return;
        this.closed = true;
        var closed = SteamAuthorization.failed("CLIENT_CLOSED", 0);
        if (this.activeAuthorization != null) this.activeAuthorization.result().complete(closed);
        AuthorizationExchange exchange;
        while ((exchange = this.queuedAuthorizations.poll()) != null) exchange.result().complete(closed);
        this.activeAuthorization = null;
        this.menuAuthorization = null;
        this.steamAuthorization = null;
        if (this.transport != null) this.transport.close();
        this.inFlight.clear();
        this.results.clear();
        this.ticketResults.clear();
        this.completedOrder.clear();
        this.ticketResultOrder.clear();
    }

    private record Result(boolean ok, int status, String body, boolean steamChallenge) {
        Result(boolean ok, int status, String body) {
            this(ok, status, body, false);
        }
    }
    private record SteamUsernameResponse(String username) {}
    private record ProxyStatusResponse(String state, int hours, int credits, String ip, Long activationId,
            String expiryVersion, Long remainingMillis) {}
    private record ProxyRenewalQuote(long activationId, String expiryVersion, int hours, int credits) {}
    private record ProxyActivationQuote(int hours, int credits) {}
    private record SteamAuthorizationAttempt(String id, CompletableFuture<SteamAuthorization> result) {}
    private record AuthorizationExchange(String steamId, CompletableFuture<SteamAuthorization> result) {}
    private record SteamAuthorizationResponse(String token, long expiresInSeconds) {}
    private record SteamAuthorization(String token, long expiresAtNanos, String error, int status) {
        static SteamAuthorization failed(String error, int status) {
            return new SteamAuthorization(null, 0, error, status);
        }
    }

    private static final class ClientApiTransport implements AutoCloseable {
        private final URI base;
        private final java.net.http.HttpClient client;
        private volatile boolean closed;

        private ClientApiTransport(URI base) {
            this.base = base;
            this.client = java.net.http.HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .version(java.net.http.HttpClient.Version.HTTP_2)
                .build();
        }

        static ClientApiTransport configured() {
            String configured = AgentConfiguration.clientMenuApiBaseUrl();
            if (configured == null || configured.isBlank())
                throw new IllegalArgumentException("Missing client API base URL");
            URI endpoint = URI.create(configured);
            String host = endpoint.getHost();
            boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "::1".equals(host) || "[::1]".equals(host);
            String endpointPath = endpoint.getRawPath();
            boolean supportedPath = endpointPath == null || endpointPath.isEmpty() || "/".equals(endpointPath)
                || STEAM_AUTH_PATH.equals(endpointPath);
            if (host == null || endpoint.getUserInfo() != null || endpoint.getRawQuery() != null
                    || endpoint.getRawFragment() != null || !supportedPath
                    || !("https".equalsIgnoreCase(endpoint.getScheme())
                        || ("http".equalsIgnoreCase(endpoint.getScheme()) && loopback)))
                throw new IllegalArgumentException(
                    "Client API URL must be HTTPS and contain only an origin or the client-menu auth endpoint");

            // The transport receives individual /api/v1/... paths, so normalize the configured
            // endpoint back to its origin before resolving those paths.
            URI base = endpoint.resolve("/");
            return new ClientApiTransport(base);
        }

        Result request(String method, String path, String body) throws IOException, InterruptedException {
            return request(method, path, body, null);
        }

        Result request(String method, String path, String body, String bearerToken)
                throws IOException, InterruptedException {
            if (this.closed) return new Result(false, 0, "CLIENT_CLOSED");
            if (!validPath(path)) return new Result(false, 0, "INVALID_PATH");
            URI uri = this.base.resolve(path);
            java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10)).header("Accept", "application/json");
            if (bearerToken != null) builder.header("Authorization", "Bearer " + bearerToken);
            if (method.equals("POST")) {
                builder.header("Content-Type", "application/json; charset=utf-8")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body));
            } else {
                builder.GET();
            }
            java.net.http.HttpResponse<java.io.InputStream> response = this.client.send(builder.build(),
                java.net.http.HttpResponse.BodyHandlers.ofInputStream());
            try (java.io.InputStream input = response.body()) {
                byte[] payload = input.readNBytes((int) MAX_RESPONSE_BYTES + 1);
                if (payload.length > MAX_RESPONSE_BYTES) return new Result(false, response.statusCode(), "RESPONSE_TOO_LARGE");
                int status = response.statusCode();
                boolean steamChallenge = status == 401 && response.headers().allValues("WWW-Authenticate")
                    .stream().anyMatch(value -> "Bearer".equalsIgnoreCase(value));
                return new Result(status >= 200 && status < 300, status,
                    new String(payload, java.nio.charset.StandardCharsets.UTF_8), steamChallenge);
            }
        }

        private static boolean validPath(String path) {
            return path != null && path.matches("/api/v1/[A-Za-z0-9_./?=&%-]{1,512}")
                && !path.contains("..") && !path.contains("//") && !path.contains("#");
        }

        @Override public void close() {
            this.closed = true;
            this.client.shutdownNow();
        }
    }
}
