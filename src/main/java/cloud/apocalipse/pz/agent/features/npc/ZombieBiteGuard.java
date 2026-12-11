package cloud.apocalipse.pz.agent.features.npc;

/** Only the live zombie incarnation struck by the latest standing hit can be deflected. */
final class ZombieBiteGuard {
    private short onlineId;
    private int instanceId;
    private long until=Long.MIN_VALUE;

    void hit(short onlineId,int instanceId,long until){
        this.onlineId=onlineId;
        this.instanceId=instanceId;
        this.until=until;
    }

    void clear(){until=Long.MIN_VALUE;}

    boolean matches(short onlineId,int instanceId,long now){
        return now<until&&onlineId==this.onlineId&&instanceId==this.instanceId;
    }
}
