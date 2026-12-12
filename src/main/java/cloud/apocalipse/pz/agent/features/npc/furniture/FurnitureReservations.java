package cloud.apocalipse.pz.agent.features.npc.furniture;

import java.util.List;
import cloud.apocalipse.pz.agent.features.npc.interactions.InteractionReservations;
import cloud.apocalipse.pz.agent.features.npc.furniture.FurnitureAffordances.Token;

/** Shares one square lease between furniture and ground seating on the same floor. */
public final class FurnitureReservations {
    private record TileKey(int x,int y,int z) { }
    private final InteractionReservations<TileKey> leases=new InteractionReservations<>(64);
    public static final class Lease {
        private final InteractionReservations.Lease<TileKey> delegate;
        private Lease(InteractionReservations.Lease<TileKey> delegate){this.delegate=delegate;}
    }
    public Lease acquire(Object incarnation,Token target,long now) {
        return acquire(incarnation,target.x(),target.y(),target.z(),now);
    }
    public Lease acquire(Object incarnation,int x,int y,int z,long now) {
        var claim=leases.acquire(incarnation,List.of(new TileKey(x,y,z)),now,5_000_000_000L);
        return claim==null?null:new Lease(claim);
    }
    public boolean renew(Lease lease,long now){return lease!=null&&leases.renew(lease.delegate,now,5_000_000_000L);}
    public boolean owns(Lease lease,long now){return lease!=null&&leases.owns(lease.delegate,now);}
    public void release(Lease lease){if(lease!=null)leases.release(lease.delegate);}
    public void releaseOwner(Object incarnation){leases.releaseOwner(incarnation);}
}
