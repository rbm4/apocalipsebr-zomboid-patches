package cloud.apocalipse.pz.agent.features.lua.login;
import cloud.apocalipse.pz.agent.features.postgres.ForegroundDatabase;
import cloud.apocalipse.pz.agent.config.AgentConfiguration;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import zombie.core.Core;
import zombie.core.raknet.UdpConnection;
import zombie.network.GameServer;

/** Bounded JDBC work; admission, continuations and connection state belong to the server thread. */
public final class ApocBRAsyncLogin {
    private static final int LIMIT=32;
    private static final ThreadLocal<Boolean> worker=ThreadLocal.withInitial(()->false);
    private static final ThreadPoolExecutor io=new ThreadPoolExecutor(2,2,0L,TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(LIMIT),r->{Thread t=new Thread(r,"ApocBR-Login-JDBC");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
    private static final ExecutorService remoteIo = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("ApocBR-Login-HTTP-", 0).inheritInheritableThreadLocals(false).factory());
    private static final Semaphore remoteSlots = new Semaphore(8);
    private static final Map<UdpConnection,Pending<?>> pending=new IdentityHashMap<>();
    private static boolean closed;
    private static volatile boolean simulationStarted;
    private record SecondFactor(String user,long expires) {}
    private static final Map<UdpConnection,SecondFactor> secondFactors=new IdentityHashMap<>();
    public static boolean onSimulationThread(){return simulationStarted&&Thread.currentThread()==GameServer.mainThread;}
    public static void expectSecondFactor(UdpConnection c,String user) {
        if(secondFactors.size()>=128){ApocBRLoginGuard.deny(c);return;}
        secondFactors.put(c,new SecondFactor(user,System.nanoTime()+TimeUnit.MINUTES.toNanos(5)));
    }
    public static boolean takeSecondFactor(UdpConnection c,String user) {
        SecondFactor proof=secondFactors.remove(c);
        return proof!=null&&proof.expires()>System.nanoTime()&&Objects.equals(proof.user(),user)&&c.googleAuth;
    }

    private static final class Pending<T> {
        final UdpConnection connection;
        final String phase,world,user,id;
        final long guid,steam,owner,expires=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
        final CompletableFuture<T> result=new CompletableFuture<>();
        final CountDownLatch consumed=new CountDownLatch(1);
        final Consumer<T> resume;
        Pending(UdpConnection c,String phase,Consumer<T> resume) {
            connection=c;this.phase=phase;this.resume=resume;world=Core.gameSaveWorld();
            guid=c.getConnectedGUID();user=c.getUserName();id=c.getIDStr();steam=c.getSteamId();owner=c.getOwnerId();
        }
        boolean current() {
            return GameServer.udpEngine!=null&&GameServer.udpEngine.getActiveConnection(guid)==connection
                &&!GameServer.isDelayedDisconnect(connection)&&Objects.equals(world,Core.gameSaveWorld())
                &&Objects.equals(user,connection.getUserName())&&Objects.equals(id,connection.getIDStr())
                &&steam==connection.getSteamId()&&owner==connection.getOwnerId();
        }
        void finish() { resume.accept(result.getNow(null)); }
    }
    public static boolean isWorker(){return worker.get();}
    public static boolean enabled(){return AsyncRuntime.enabled();}
    /** One in-flight phase per connection. Same-phase retransmissions are coalesced. */
    public static <T> void submit(UdpConnection c,String phase,String username,Callable<T> work,Consumer<T> resume) {
        submit(c, phase, username, work, resume, false);
    }

    static <T> void submitRemote(UdpConnection c, String phase, Callable<T> work, Consumer<T> resume) {
        submit(c, phase, null, work, resume, true);
    }

    private static <T> void submit(UdpConnection c,String phase,String username,Callable<T> work,Consumer<T> resume,
            boolean remote) {
        if(Thread.currentThread()!=GameServer.mainThread)throw new IllegalStateException("Server thread required");
        Pending<?> previous=pending.get(c);
        if(previous!=null) {
            SteamLoginDiagnostics.phase(c, phase, previous.phase.equals(phase) ? "DUPLICATE_PACKET" : "CONFLICTING_PHASE");
            if(!previous.phase.equals(phase)) {pending.remove(c);previous.result.cancel(false);previous.consumed.countDown();ApocBRLoginGuard.deny(c);}
            return;
        }
        if(closed||pending.size()>=LIMIT){
            SteamLoginDiagnostics.phase(c, phase, closed ? "SHUTTING_DOWN" : "LOGIN_QUEUE_FULL");
            ApocBRLoginGuard.deny(c);return;
        }
        if(!ApocBRLoginGuard.ready(c))return;
        Pending<T> entry=new Pending<>(c,phase,resume);pending.put(c,entry);
        if (remote) {
            if (!remoteSlots.tryAcquire()) {
                pending.remove(c);
                SteamLoginDiagnostics.phase(c, phase, "HTTP_QUEUE_FULL");
                ApocBRLoginGuard.deny(c);
                return;
            }
            try {
                remoteIo.execute(() -> {
                    try {
                        if (!entry.result.isDone()) entry.result.complete(work.call());
                    } catch (Exception failure) {
                        entry.result.completeExceptionally(failure);
                    } finally {
                        remoteSlots.release();
                    }
                });
                SteamLoginDiagnostics.phase(c, phase, "QUEUED");
            } catch (RejectedExecutionException stopped) {
                remoteSlots.release();
                pending.remove(c);
                SteamLoginDiagnostics.phase(c, phase, "WORKER_STOPPED");
                ApocBRLoginGuard.deny(c);
            }
            return;
        }
        WorkerContext.Snapshot roles=WorkerContext.capture(username);
        try {
            io.execute(()->{
                if(entry.result.isDone())return;
                worker.set(true);
                WorkerContext.install(roles);
                try(var budget=ForegroundDatabase.beginLogin(AgentConfiguration.postgresSettings())) {
                    if(System.nanoTime()>=entry.expires)throw new TimeoutException();
                    T value=work.call();ForegroundDatabase.verifySuccess();entry.result.complete(value);
                }catch(Throwable failure){entry.result.completeExceptionally(failure);}
                finally{worker.remove();WorkerContext.clear();}
                // Hold this worker's result capacity until the simulation consumes/discards it.
                // JDBC leases are closed. This bounds retained graphs to two, even during a slow tick.
                try{entry.consumed.await();}catch(InterruptedException stopped){Thread.currentThread().interrupt();}
            });
            SteamLoginDiagnostics.phase(c, phase, "QUEUED");
        }catch(RejectedExecutionException full){
            pending.remove(c);
            SteamLoginDiagnostics.phase(c, phase, "JDBC_QUEUE_UNAVAILABLE");
            ApocBRLoginGuard.deny(c);
        }
    }
    /** Called every server tick. No waiting, and at most two continuations / 2ms per tick. */
    public static void update() {
        simulationStarted=true;
        ApocBRAsyncServerDatabase.update();
        secondFactors.entrySet().removeIf(e->e.getValue().expires()<System.nanoTime()
            ||GameServer.udpEngine.getActiveConnection(e.getKey().getConnectedGUID())!=e.getKey());
        long started=System.nanoTime();int completed=0;
        for(Pending<?> entry:new ArrayList<>(pending.values())) {
            if(pending.get(entry.connection)!=entry)continue;
            if(!entry.current()){
                pending.remove(entry.connection);entry.result.cancel(false);entry.consumed.countDown();
                SteamLoginDiagnostics.phase(entry.connection, entry.phase, "STALE_CONNECTION");
                continue;
            }
            if(System.nanoTime()>=entry.expires){
                pending.remove(entry.connection);entry.result.cancel(false);entry.consumed.countDown();
                SteamLoginDiagnostics.phase(entry.connection, entry.phase, "PHASE_TIMEOUT");
                ApocBRLoginGuard.deny(entry.connection);continue;
            }
            if(!entry.result.isDone())continue;
            pending.remove(entry.connection);entry.consumed.countDown();
            try {if(ApocBRLoginGuard.ready(entry.connection))entry.finish();}
            catch(RuntimeException|LinkageError failure){
                SteamLoginDiagnostics.phase(entry.connection, entry.phase, SteamLoginDiagnostics.failureType(failure));
                ApocBRLoginGuard.deny(entry.connection);
            }
            if(++completed>=2||System.nanoTime()-started>=2_000_000L)break;
        }
    }
    public static void shutdown(){
        RuntimeException failure=null;
        try{ApocBRAsyncServerDatabase.shutdown();}catch(RuntimeException error){failure=error;}
        closed=true;simulationStarted=false;
        for(var p:pending.values()){p.result.cancel(false);p.consumed.countDown();}
        pending.clear();secondFactors.clear();remoteIo.shutdownNow();io.shutdownNow();
        try {
            if(!io.awaitTermination(12,TimeUnit.SECONDS))throw new IllegalStateException("JDBC workers failed to stop");
        }catch(InterruptedException error){Thread.currentThread().interrupt();if(failure==null)failure=new IllegalStateException("Interrupted JDBC shutdown");}
        catch(RuntimeException error){if(failure==null)failure=error;else failure.addSuppressed(error);}
        if(failure!=null)throw failure;
    }
    private ApocBRAsyncLogin(){}
}
