package cloud.apocalipse.pz.agent.features.npcbridge;

import cloud.apocalipse.pz.companion.Wire;
import java.util.Set;
import java.util.function.Supplier;
import zombie.characters.IsoPlayer;
import zombie.inventory.InventoryItem;
import zombie.iso.IsoGridSquare;
import zombie.iso.areas.SafeHouse;
import zombie.iso.objects.IsoBarricade;
import zombie.iso.objects.IsoWindow;
import zombie.network.ServerMap;
import zombie.scripting.objects.ItemTag;

/** Prepares one native wooden window barricade from root inventory materials. */
final class CompanionFortification {
    record Survey(long operation, IsoWindow window, IsoGridSquare square, IsoGridSquare post,
                  int index, int sprite, int health) {
        boolean matches(CompanionOutdoorWork.Request request) {
            return request.operation() == operation && request.x() == square.getX()
                    && request.y() == square.getY() && request.z() == square.getZ();
        }

        boolean valid(Set<Wire.ChunkPosition> streamed) {
            return loaded(square, streamed) && loaded(post, streamed)
                    && window.getSquare() == square && window.getObjectIndex() == index
                    && eligible(window) && window.getSprite().getID() == sprite && window.getHealth() == health
                    && (post == square || post == window.getOppositeSquare());
        }
    }

    private CompanionFortification() { }

    static Survey survey(IsoPlayer actor, CompanionOutdoorWork.Request job, Set<Wire.ChunkPosition> streamed) {
        if (actor == null || actor.isDead() || actor.isOnFloor() || actor.isAsleep()
                || actor.getZi() != job.z() || Math.hypot(actor.getX() - job.x() - .5, actor.getY() - job.y() - .5) > 18) {
            return null;
        }
        var square = ServerMap.instance.getGridSquare(job.x(), job.y(), job.z());
        if (!loaded(square, streamed)) return null;
        for (var object : square.getObjects()) {
            if (!(object instanceof IsoWindow window) || !eligible(window)) continue;
            var opposite = window.getOppositeSquare();
            // Only board exterior windows from the building side.
            IsoGridSquare post = square.getRoom() != null && opposite != null && opposite.getRoom() == null
                    ? square : opposite != null && opposite.getRoom() != null && square.getRoom() == null
                    ? opposite : null;
            if (!loaded(post, streamed) || post != actor.getCurrentSquare() && !post.isFree(true)) continue;
            return new Survey(job.operation(), window, square, post, window.getObjectIndex(),
                    window.getSprite().getID(), window.getHealth());
        }
        return null;
    }

    private static boolean loaded(IsoGridSquare square, Set<Wire.ChunkPosition> streamed) {
        return square != null && streamed.contains(Wire.ChunkPosition.at(square.getX(), square.getY()))
                && ServerMap.instance.getGridSquare(square.getX(), square.getY(), square.getZ()) == square
                && SafeHouse.getSafeHouse(square) == null;
    }

    private static boolean eligible(IsoWindow window) {
        return window.getSprite() != null && window.getHealth() > 0 && !window.isBarricaded()
                && !window.IsOpen() && !window.isSmashed() && !window.isInvincible()
                && !(window.hasModData() && Boolean.TRUE.equals(window.getModData().rawget("ProjectALifeOwnWay")));
    }

    static Supplier<String> prepare(IsoPlayer actor, Survey survey, Set<Wire.ChunkPosition> streamed) {
        var inventory = actor.getInventory();
        InventoryItem plank = null, nail = null, secondNail = null, hammer = null;
        var items = inventory.getItems();
        for (int index = 0; index < Math.min(items.size(), 256); index++) {
            var item = items.get(index);
            if (item.getContainer() != inventory) continue;
            if (plank == null && "Base.Plank".equals(item.getFullType())
                    && item.getCondition() > 0 && item.getConditionMax() > 0) plank = item;
            if ("Base.Nails".equals(item.getFullType())) {
                if (nail == null) nail = item;
                else if (secondNail == null) secondNail = item;
            }
            if (hammer == null && item.hasTag(ItemTag.HAMMER) && item.getCondition() > 0) hammer = item;
        }
        if (plank == null || nail == null || secondNail == null || hammer == null) return null;
        var supply = new Materials(plank, nail, secondNail, hammer);
        return () -> board(actor, survey, streamed, supply);
    }

    private record Materials(InventoryItem plank, InventoryItem nail, InventoryItem secondNail, InventoryItem hammer) { }

    private static String board(IsoPlayer actor, Survey survey, Set<Wire.ChunkPosition> streamed, Materials supply) {
        var inventory = actor.getInventory();
        var required = java.util.List.of(supply.plank(), supply.nail(), supply.secondNail(), supply.hammer());
        if (!survey.valid(streamed) || actor.getCurrentSquare() != survey.post()
                || supply.plank().getCondition() <= 0 || supply.hammer().getCondition() <= 0
                || required.stream().anyMatch(item -> item.getContainer() != inventory
                        || inventory.getItemWithID(item.getID()) != item)) return "failed";
        var consumed = required.subList(0, 3);
        if (consumed.stream().anyMatch(item -> item == actor.getPrimaryHandItem() || item == actor.getSecondaryHandItem())) {
            return "failed";
        }
        IsoBarricade barricade = null;
        boolean committed = false;
        try {
            for (var item : consumed) {
                inventory.Remove(item);
                if (item.getContainer() != null) return "failed";
            }
            barricade = IsoBarricade.AddBarricadeToObject(survey.window(), actor);
            if (barricade == null) return "failed";
            barricade.addPlank(actor, supply.plank());
            if (barricade.getNumPlanks() != 1) return "failed";
            committed = true;
        } finally {
            if (!committed) {
                if (barricade != null) survey.post().RemoveTileObject(barricade);
                for (var item : consumed) {
                    if (item.getContainer() == null) inventory.AddItem(item);
                }
            }
        }
        barricade.transmitCompleteItemToClients();
        return "built";
    }
}
