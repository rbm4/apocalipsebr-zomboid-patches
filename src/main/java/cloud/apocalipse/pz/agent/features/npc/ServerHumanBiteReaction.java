package cloud.apocalipse.pz.agent.features.npc;

import zombie.characters.IsoPlayer;

/** A detached player never runs the native player animation state that clears a nonfatal bite reaction. */
final class ServerHumanBiteReaction {
    static final long HOLD_NANOS=750_000_000L;
    private String reaction;
    private long until;

    void begin(String reaction,long now){
        this.reaction=reaction;
        until=now+HOLD_NANOS;
    }

    void expire(IsoPlayer player,boolean dead,long now){
        if(reaction==null||now<until)return;
        if(!dead&&!player.isDeathDragDown()&&reaction.equals(player.getHitReaction()))player.setHitReaction("");
        reaction=null;
    }
}
