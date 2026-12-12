package cloud.apocalipse.pz.agent.features.clientmenu;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicReference;
import zombie.core.znet.SteamUtils;
import zombie.debug.DebugLog;
import zombie.network.GameServer;

/** Java bridge for Steam Web API tickets, driven by the vanilla Steam callback pump. */
public final class SteamWebApiTicketProbe {
    private static final int CALLBACK_ID = 100 + 68;
    private static final int CALLBACK_BYTES = 12 + 2_560;
    private static final long TIMEOUT_NANOS = Duration.ofSeconds(30).toNanos();
    private static final AtomicReference<String> STATUS = new AtomicReference<>("NOT_STARTED");
    private static final AtomicReference<String> LAST_REQUEST_DIAGNOSTIC = new AtomicReference<>("NOT_REQUESTED");
    private static volatile Pending active;
    private static volatile Thread steamThread;

    private SteamWebApiTicketProbe() {}

    /**
     * Result delivered on the Steam callback-pump thread. Ticket bytes are copied from native callback
     * memory and belong to the caller, which should discard them after use.
     */
    public record TicketResult(boolean successful, int steamResult, byte[] ticket) {
        public TicketResult {
            ticket = ticket == null ? new byte[0] : ticket.clone();
        }

        @Override public byte[] ticket() { return ticket.clone(); }
    }

    public static String status() { return STATUS.get(); }
    public static String lastRequestDiagnostic() { return LAST_REQUEST_DIAGNOSTIC.get(); }
    static boolean isReadyForRequest() { return Thread.currentThread() == steamThread && active == null; }

    static void steamUnavailable() {
        STATUS.compareAndSet("NOT_STARTED", "STEAM_UNAVAILABLE");
    }

    static void start() {
        steamThread = Thread.currentThread();
        STATUS.set("READY");
    }

    /**
     * Requests a Web API ticket. Call from the thread that invokes SteamUtils.runLoop(); the completion
     * runs on that same thread after Steam dispatches the asynchronous callback. Only one ticket may be
     * pending because this bridge owns one native callback object.
     *
     * @return true if Steam accepted the request for callback delivery
     */
    public static synchronized boolean requestTicket(String identity, Consumer<TicketResult> completion) {
        return requestTicketForExchange(identity, completion == null ? null : result -> {
            completion.accept(result);
            return CompletableFuture.completedFuture(null);
        });
    }

    /** Keeps the successful ticket alive until the consumer finishes using it. */
    static synchronized boolean requestTicketForExchange(String identity,
            Function<TicketResult, CompletableFuture<?>> completion) {
        String rejection = null;
        if (GameServer.server) rejection = "SERVER_PROCESS";
        else if (!SteamUtils.isSteamModeEnabled()) rejection = "STEAM_MODE_DISABLED";
        else if (identity == null || identity.isBlank()) rejection = "IDENTITY_MISSING";
        else if (completion == null) rejection = "COMPLETION_MISSING";
        else if (steamThread == null) rejection = "STEAM_CALLBACK_THREAD_NOT_READY";
        else if (Thread.currentThread() != steamThread) rejection = "WRONG_THREAD";
        else if (active != null) rejection = "TICKET_REQUEST_ALREADY_ACTIVE";
        if (rejection != null) {
            LAST_REQUEST_DIAGNOSTIC.set(rejection);
            DebugLog.log("[ApocBR][ClientMenu] Steam ticket request rejected: " + rejection);
            return false;
        }
        Pending request = null;
        try {
            request = new Pending(identity, completion);
            active = request;
            request.register();
            int handle = (int) request.requestTicket();
            request.handle = handle;
            if (handle == 0) {
                finish(request, new TicketResult(false, -1, new byte[0]));
                LAST_REQUEST_DIAGNOSTIC.set("STEAM_RETURNED_INVALID_HANDLE");
                DebugLog.log("[ApocBR][ClientMenu] Steam ticket request returned an invalid handle");
                return false;
            }
            LAST_REQUEST_DIAGNOSTIC.set("REQUEST_ACCEPTED");
            STATUS.set("WAITING_FOR_CALLBACK");
            DebugLog.log("[ApocBR][ClientMenu] Steam accepted ticket request, waiting for callback");
            return true;
        } catch (Throwable failure) {
            if (request != null) finish(request, new TicketResult(false, -1, new byte[0]));
            LAST_REQUEST_DIAGNOSTIC.set("NATIVE_REQUEST_FAILED: " + failure.getClass().getSimpleName());
            DebugLog.log("[ApocBR][ClientMenu] Steam Web API ticket request could not start: " + failure);
            return false;
        }
    }

    /** Runs after SteamUtils.runLoop returns, so native callback dispatch has unwound before freeing memory. */
    public static synchronized void afterSteamLoop() {
        Pending request = active;
        if (request == null) return;
        if (request.exchange != null) {
            if (request.exchange.isDone()) finish(request, null);
            return;
        }
        if (request.completed) {
            boolean success = request.result == 1 && request.ticketLength > 0 && request.ticket != null;
            STATUS.set(success ? "SUCCEEDED" : "FAILED");
            DebugLog.log("[ApocBR][ClientMenu] Steam ticket callback completed, result=" + request.result
                + ", ticketReceived=" + success);
            TicketResult result = new TicketResult(success, request.result, success ? request.ticket : null);
            if (!success) {
                finish(request, result);
                return;
            }
            try {
                request.exchange = request.completion.apply(result);
                if (request.exchange == null || request.exchange.isDone()) finish(request, null);
            } catch (RuntimeException failure) {
                finish(request, null);
                DebugLog.log("[ApocBR][ClientMenu] Steam ticket completion failed: " + failure.getClass().getSimpleName());
            }
        } else if (System.nanoTime() - request.startedNanos >= TIMEOUT_NANOS) {
            STATUS.set("CALLBACK_TIMED_OUT");
            DebugLog.log("[ApocBR][ClientMenu] Steam ticket callback timed out after 30 seconds");
            finish(request, new TicketResult(false, -1, new byte[0]));
        }
    }

    static synchronized void shutdown() {
        Pending request = active;
        if (request != null) finish(request, request.exchange == null ? new TicketResult(false, -1, null) : null);
        steamThread = null;
    }

    private static synchronized void finish(Pending request, TicketResult result) {
        if (active != request) return;
        active = null;
        try { request.unregisterAndCancel(); }
        catch (Throwable ignored) { /* Shutdown and probe diagnostics must not affect vanilla Steam teardown. */ }
        request.close();
        try { if (result != null) request.completion.apply(result); }
        catch (Throwable failure) { DebugLog.log("[ApocBR][ClientMenu] Steam ticket completion failed: " + failure); }
    }

    private static void callbackRun(MemorySegment self, MemorySegment data) {
        try {
            Pending request = active;
            if (request == null || request.completed || request.callbackObject.address() != self.address()
                    || data.address() == 0) return;
            MemorySegment payload = data.reinterpret(CALLBACK_BYTES);
            int callbackHandle = payload.get(ValueLayout.JAVA_INT, 0);
            int result = payload.get(ValueLayout.JAVA_INT, 4);
            int ticketLength = payload.get(ValueLayout.JAVA_INT, 8);
            if (callbackHandle != request.handle) return;
            request.result = result;
            request.ticketLength = Math.max(0, Math.min(ticketLength, 2_560));
            if (result == 1 && request.ticketLength > 0) {
                request.ticket = payload.asSlice(12, request.ticketLength).toArray(ValueLayout.JAVA_BYTE);
            }
            request.completed = true;
        } catch (Throwable failure) {
            STATUS.set("CALLBACK_FAILED");
            Pending request = active;
            if (request != null) {
                request.result = -1;
                request.ticketLength = 0;
                request.completed = true;
            }
        }
    }

    private static void callbackRunCallResult(MemorySegment self, MemorySegment data, boolean ioFailure, long call) {
        callbackRun(self, data);
    }

    private static int callbackSize(MemorySegment self) { return CALLBACK_BYTES; }

    private static final class Pending {
        final Linker linker = Linker.nativeLinker();
        final Arena arena = Arena.ofShared();
        final long startedNanos = System.nanoTime();
        final MemorySegment user;
        final MemorySegment callbackObject;
        final MemorySegment vtable;
        final MemorySegment callbackRunStub;
        final MemorySegment callbackResultStub;
        final MemorySegment callbackSizeStub;
        final String identity;
        final Function<TicketResult, CompletableFuture<?>> completion;
        CompletableFuture<?> exchange;
        final MethodHandle registerCallback;
        final MethodHandle unregisterCallback;
        final MethodHandle getAuthTicketForWebApi;
        final MethodHandle cancelAuthTicket;
        volatile int handle;
        volatile int result = -1;
        volatile int ticketLength;
        volatile boolean completed;
        volatile boolean registered;
        volatile byte[] ticket;

        Pending(String identity, Function<TicketResult, CompletableFuture<?>> completion) throws Throwable {
            this.identity = identity;
            this.completion = completion;
            SymbolLookup symbols = SymbolLookup.loaderLookup();
            MemorySegment userAccessor = symbol(symbols, "SteamAPI_SteamUser_v023");
            MemorySegment userPointer = (MemorySegment) this.linker.downcallHandle(userAccessor,
                FunctionDescriptor.of(ValueLayout.ADDRESS)).invokeExact();
            if (userPointer.address() == 0) throw new IllegalStateException("SteamUser interface unavailable");
            this.user = userPointer;
            this.registerCallback = downcall(this.linker, symbols, "SteamAPI_RegisterCallback",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            this.unregisterCallback = downcall(this.linker, symbols, "SteamAPI_UnregisterCallback",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            this.getAuthTicketForWebApi = downcall(this.linker, symbols, "SteamAPI_ISteamUser_GetAuthTicketForWebApi",
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            this.cancelAuthTicket = downcall(this.linker, symbols, "SteamAPI_ISteamUser_CancelAuthTicket",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));

            MethodHandles.Lookup lookup = MethodHandles.lookup();
            this.callbackRunStub = this.linker.upcallStub(
                lookup.findStatic(SteamWebApiTicketProbe.class, "callbackRun",
                    MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class)),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), this.arena);
            this.callbackResultStub = this.linker.upcallStub(
                lookup.findStatic(SteamWebApiTicketProbe.class, "callbackRunCallResult",
                    MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                        boolean.class, long.class)),
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_BOOLEAN, ValueLayout.JAVA_LONG), this.arena);
            this.callbackSizeStub = this.linker.upcallStub(
                lookup.findStatic(SteamWebApiTicketProbe.class, "callbackSize",
                    MethodType.methodType(int.class, MemorySegment.class)),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS), this.arena);

            this.vtable = this.arena.allocate(3 * ValueLayout.ADDRESS.byteSize(), ValueLayout.ADDRESS.byteAlignment());
            this.vtable.set(ValueLayout.ADDRESS, 0, this.callbackRunStub);
            this.vtable.set(ValueLayout.ADDRESS, ValueLayout.ADDRESS.byteSize(), this.callbackResultStub);
            this.vtable.set(ValueLayout.ADDRESS, 2L * ValueLayout.ADDRESS.byteSize(), this.callbackSizeStub);
            this.callbackObject = this.arena.allocate(16, 8);
            this.callbackObject.set(ValueLayout.ADDRESS, 0, this.vtable);
            this.callbackObject.set(ValueLayout.JAVA_BYTE, 8, (byte) 0);
            this.callbackObject.set(ValueLayout.JAVA_INT, 12, CALLBACK_ID);
        }

        void register() throws Throwable {
            this.registerCallback.invokeExact(this.callbackObject, CALLBACK_ID);
            this.registered = true;
        }

        int requestTicket() throws Throwable {
            MemorySegment identityAddress = this.arena.allocateFrom(this.identity);
            return (int) this.getAuthTicketForWebApi.invokeExact(this.user, identityAddress);
        }

        void unregisterAndCancel() throws Throwable {
            if (this.registered) this.unregisterCallback.invokeExact(this.callbackObject);
            this.registered = false;
            if (this.handle != 0) this.cancelAuthTicket.invokeExact(this.user, this.handle);
        }

        void close() {
            if (this.arena.scope().isAlive()) this.arena.close();
        }
    }

    private static MethodHandle downcall(Linker linker, SymbolLookup symbols, String name, FunctionDescriptor descriptor) {
        return linker.downcallHandle(symbol(symbols, name), descriptor);
    }

    private static MemorySegment symbol(SymbolLookup symbols, String name) {
        Optional<MemorySegment> address = symbols.find(name);
        return address.orElseThrow(() -> new IllegalStateException("Missing Steamworks export: " + name));
    }
}
