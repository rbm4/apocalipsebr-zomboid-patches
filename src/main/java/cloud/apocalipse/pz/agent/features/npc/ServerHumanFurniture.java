package cloud.apocalipse.pz.agent.features.npc;

import java.util.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.*;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Frame;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoCell;

/** Composition/lifecycle for demanded native sensing; contains no rest or movement policy. */
final class ServerHumanFurniture {
    private final Thread owner=Thread.currentThread();
    private final FurnitureCaptureScheduler scheduler=new FurnitureCaptureScheduler();
    private final ServerHumanFurnitureWorld world;
    private final Map<ServerHuman,Observer> actors=new IdentityHashMap<>();
    private final Set<ServerHuman> retained=Collections.newSetFromMap(new IdentityHashMap<>());
    final FurnitureReservations reservations=new FurnitureReservations();
    boolean available(ServerHuman human){check();var observer=actors.get(human);return actors.containsKey(human)&&(observer==null||!observer.failed&&!observer.closed);}
    void retain(ServerHuman human){check();if(!actors.containsKey(human))throw new IllegalStateException("Unknown furniture actor");retained.add(human);}
    void release(ServerHuman human){check();retained.remove(human);if(scheduler.size()==0&&retained.isEmpty())world.clear();}
    void invalidate(Object object) { world.invalidate(object); }
    void removedFromWorld(Object object, Object square) { world.removedFromWorld(object, square); }
    ServerHumanFurnitureWorld.Unload beginCellUnload(int x, int y) { return world.beginCellUnload(x, y); }
    List<IsoPlayer> bodies(){check();return actors.keySet().stream().map(h->h.player).toList();}
    boolean blockedBySeat(zombie.iso.IsoGridSquare square){return world.blockedBySeat(square);}
    zombie.iso.IsoObject resolve(cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Token token){check();return world.resolve(token);}
    cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Candidate candidate(cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Token token,long now){check();return world.candidate(token,now);}
    cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Candidate candidateAt(ServerHuman human,int x,int y,int z,String side,long now){
        check();human.requireAuthority();
        if(!available(human))return null;
        if(z!=human.definition.z()||Math.abs((long)x-human.player.getXi())>12||Math.abs((long)y-human.player.getYi())>12)return null;
        world.beginPass(human.player.getCell(),zombie.network.GameServer.Players,bodies());
        var area=human.profile.walkingPatterns().stream().filter(p->p.slot().equals("background")).map(p->p.area()).filter(Objects::nonNull).findFirst().orElse(null);
        var view=world.view(human.player.getCell(),z,area);view.begin(human.player.getXi(),human.player.getYi(),human.player.getZi());
        int size=view.objectCount(x,y,z);if(size<0||size>128)return null;
        for(int i=0;i<size;i++){
            var candidate=view.inspect(x,y,z,i,Set.of(cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Kind.SIT),now);
            if(candidate!=null&&!candidate.occupied()&&candidate.seat().sides().contains(side))return candidate;
        }
        return null;
    }
    ServerHumanFurniture(){this(new ServerHumanFurnitureWorld());}
    ServerHumanFurniture(ServerHumanFurnitureWorld world){this.world=Objects.requireNonNull(world);}
    private void check(){if(Thread.currentThread()!=owner)throw new IllegalStateException("Furniture composition requires server owner");}
    Observer register(ServerHuman human){
        check();human.requireAuthority();if(actors.containsKey(human))throw new IllegalStateException("Furniture actor already registered");
        if(actors.size()==64)throw new IllegalStateException("Too many furniture actors");
        var demand=human.activity.behavior().furnitureDemand();
        if(HumanLog.SEATING_DEBUG)HumanLog.seating("profile key="+human.definition.key()+"; profile="+human.profile.id()
            +"; revision="+human.profile.revision()+"; seatDiscovery="+demand.kinds().contains(FurnitureAffordances.Kind.SIT)
            +"; radius="+demand.radius());
        var observer=demand.kinds().isEmpty()?null:new Observer(human,demand);
        if(observer!=null)scheduler.add(observer);actors.put(human,observer);return observer;
    }
    void remove(ServerHuman human){
        check();var observer=actors.remove(human);
        if(observer!=null){observer.close();scheduler.remove(observer);}
        retained.remove(human);if(scheduler.size()==0&&retained.isEmpty())world.clear();
    }
    void capture(long now,IsoCell cell,List<IsoPlayer> players){
        check();if(scheduler.size()==0&&retained.isEmpty())return;
        var bodies=new ArrayList<IsoPlayer>(actors.size());for(var human:actors.keySet())bodies.add(human.player);
        world.beginPass(cell,players,bodies);scheduler.capture(now);
    }
    final class Observer implements FurnitureCaptureScheduler.Participant {
        private final ServerHuman human;
        private final FurnitureScanner scanner;
        private final ServerHumanFurnitureWorld.View view;
        private Object room;
        private long nextSeatingReport;
        private boolean closed,failed;
        Observer(ServerHuman human,FurnitureDemand demand){
            this.human=human;scanner=new FurnitureScanner(demand);
            var area=human.profile.walkingPatterns().stream().filter(p->p.slot().equals("background")).map(p->p.area()).filter(Objects::nonNull).findFirst().orElse(null);
            view=world.view(human.player.getCell(),human.definition.z(),area,demand.nearbyRooms());
        }
        public void capture(long now,FurnitureScanBudget budget){
            check();human.requireAuthority();if(closed||failed)return;
            if(human.player.isDead()||human.state.snapshot().dead()){scanner.clear();view.clear();room=null;return;}
            try{
                var current=view.begin(human.player.getXi(),human.player.getYi(),human.player.getZi());
                if(current!=room){scanner.clear();room=current;}
                scanner.update(human.player.getXi(),human.player.getYi(),human.player.getZi(),now,view,budget);
                if(HumanLog.SEATING_DEBUG&&now>=nextSeatingReport){
                    nextSeatingReport=now+5_000_000_000L;
                    var frame=scanner.snapshot();
                    long occupied=frame.candidates().stream().filter(FurnitureAffordances.Candidate::occupied).count();
                    var awareness=human.perception.awarenessSnapshot();
                    double nearestZombie=Double.POSITIVE_INFINITY;
                    for(var contact:awareness.contacts()){
                        if(contact.identity().kind()==cloud.apocalipse.pz.agent.features.npc.brain.HumanSenses.Kind.ZOMBIE)
                            nearestZombie=Math.min(nearestZombie,contact.distanceSquared());
                    }
                    HumanLog.seating("scan key="+human.definition.key()+"; tile="+human.player.getXi()+","+human.player.getYi()+","+human.player.getZi()
                        +"; room="+(room!=null)+"; coverage="+frame.coverage()+"; fresh="+frame.fresh(now,2_000_000_000L)
                        +"; seats="+frame.candidates().size()+"; occupied="+occupied+"; truncated="+frame.truncated()
                        +"; movementAvailable="+human.walking.available()+"; activity="+human.activity.mode()
                        +"; zombieCoverage="+awareness.zombies()+"; zombieContactsTruncated="+awareness.contactsTruncated()
                        +"; nearestKnownZombieTiles="+(Double.isFinite(nearestZombie)?Math.sqrt(nearestZombie):"none")
                        +"; squares="+frame.work().squares()+"; objects="+frame.work().objects());
                }
            }catch(RuntimeException problem){
                scanner.clear();view.clear();room=null;failed=true;scheduler.remove(this);
                if(scheduler.size()==0&&retained.isEmpty())world.clear();
                HumanLog.log(HumanLog.Level.ERROR,()->"furniture sensing disabled until reactivation key="+human.definition.key()+"; issue="+problem.getClass().getSimpleName());
            }
        }
        Frame snapshot(){check();return closed||failed?Frame.EMPTY:scanner.snapshot();}
        void close(){check();closed=true;scanner.clear();view.clear();room=null;}
    }
}
