package cloud.apocalipse.pz.agent.features.npc;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import zombie.characters.AttachedItems.AttachedItems;
import zombie.characters.AttachedItems.AttachedLocationGroup;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.network.ByteBufferReader;
import zombie.core.network.ByteBufferWriter;
import zombie.core.raknet.UdpConnection;
import zombie.inventory.InventoryItem;
import zombie.inventory.types.Drainable;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.packets.SyncItemActivatedPacket;
import zombie.scripting.ScriptParser;
import zombie.scripting.objects.Item;
import zombie.scripting.objects.ScriptModule;
import static org.junit.jupiter.api.Assertions.*;

class NpcLightTest {
    @Test
    void originalGameActivatesTheRemoteChestLampAndFindsItForLighting() throws Exception {
        var log = Path.of("target/npc-light-fixture.log");
        String classpath = System.getProperty("pz.game.jar") + File.pathSeparator + System.getProperty("java.class.path");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xverify:all", "-cp", classpath, NpcLightTest.class.getName())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "NPC lighting fixture timed out");
            assertEquals(0, process.exitValue(), Files.readString(log));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static void main(String[] args) throws Exception {
        GameServer.server = true;
        var path = Path.of("mods/ApocBRNpcLighting/42/media/scripts/apocbr_npc_lighting.txt");
        var moduleBlock = ScriptParser.parse(Files.readString(path)).children.getFirst();
        var module = new ScriptModule();
        module.name = moduleBlock.id;
        var script = new Item();
        script.setModule(module);
        var itemBlock = moduleBlock.children.getFirst();
        var scriptText = new StringBuilder();
        itemBlock.prettyPrint(0, scriptText);
        script.Load(itemBlock.id, scriptText.toString());

        var serverPlayer = actor();
        var serverItem = script.InstanceItem(null);
        serverItem.setID(401);
        assertEquals(ServerHumanLight.TYPE, serverItem.getFullType());
        assertFalse(serverItem instanceof Drainable);
        assertEquals(6, serverItem.getLightDistance());
        assertEquals(1.5F, serverItem.getLightStrength());
        assertTrue(serverItem.isTorchCone());
        assertEquals(0.75F, serverItem.getTorchDot());
        assertEquals("Base.FlashLight_AngleHead", serverItem.getStaticModel());

        var occupied = script.InstanceItem(null);
        serverPlayer.setAttachedItem(ServerHumanLight.RIGHT_CHEST, occupied);
        var light = ServerHumanLight.mount(serverPlayer, serverItem, 19.99F);
        assertNotNull(light);
        assertSame(serverItem, serverPlayer.getAttachedItem(ServerHumanLight.LEFT_CHEST));
        assertNull(serverPlayer.getPrimaryHandItem());
        assertNull(serverPlayer.getSecondaryHandItem());
        assertFalse(serverItem.isActivated());

        // ConnectedPlayer reconstructs the remote attachment by type, location and ID.
        var clientPlayer = actor();
        var clientItem = script.InstanceItem(null);
        clientItem.setID(serverItem.getID());
        clientPlayer.setAttachedItem(ServerHumanLight.LEFT_CHEST, clientItem);
        GameClient.IDToPlayerMap.put(clientPlayer.getOnlineID(), clientPlayer);
        var lights = new ArrayList<InventoryItem>();

        var viewer = new Viewer();
        var viewers = Set.<UdpConnection>of(viewer);
        light.tick(viewers, 20F, 0);
        assertEquals(1, viewer.sends);
        applyActivation(viewer.buffer);
        assertEquals(List.of(clientItem), clientPlayer.getActiveLightItems(lights));

        light.announced(viewer, 0);
        light.tick(viewers, 0F, ServerHumanFactory.UPDATE_NANOS - 1);
        assertEquals(1, viewer.sends);
        light.tick(viewers, 6.99F, ServerHumanFactory.UPDATE_NANOS);
        assertEquals(2, viewer.sends);
        applyActivation(viewer.buffer);
        light.tick(viewers, 7F, 2 * ServerHumanFactory.UPDATE_NANOS);
        assertEquals(3, viewer.sends);
        applyActivation(viewer.buffer);
        lights.clear();
        assertTrue(clientPlayer.getActiveLightItems(lights).isEmpty());

        light.tick(viewers, 20F, 3 * ServerHumanFactory.UPDATE_NANOS);
        assertTrue(serverItem.isActivated());
        light.close();
        light.close();
        assertFalse(serverItem.isActivated());
        assertNull(serverPlayer.getAttachedItem(ServerHumanLight.LEFT_CHEST));
        assertSame(occupied, serverPlayer.getAttachedItem(ServerHumanLight.RIGHT_CHEST));
        var nighttime = actor();
        assertNotNull(ServerHumanLight.mount(nighttime, script.InstanceItem(null), 0F));
        assertTrue(nighttime.getAttachedItem(ServerHumanLight.RIGHT_CHEST).isEmittingLight());
    }

    private static IsoPlayer actor() throws Exception {
        var unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) unsafeField.get(null);
        var player = (IsoPlayer) unsafe.allocateInstance(IsoPlayer.class);
        var group = new AttachedLocationGroup("Human");
        group.getOrCreateLocation(ServerHumanLight.RIGHT_CHEST);
        group.getOrCreateLocation(ServerHumanLight.LEFT_CHEST);
        var attachments = IsoGameCharacter.class.getDeclaredField("attachedItems");
        attachments.setAccessible(true);
        attachments.set(player, new AttachedItems(group));
        player.remote = true;
        player.playerIndex = -1;
        player.setOnlineID((short) 768);
        return player;
    }

    private static void applyActivation(ByteBuffer buffer) {
        buffer.flip();
        assertEquals(134, Byte.toUnsignedInt(buffer.get()));
        assertEquals(PacketTypes.PacketType.SyncItemActivated.getId(), buffer.getShort());
        GameServer.server = false;
        GameClient.client = true;
        try {
            var inbound = new SyncItemActivatedPacket();
            inbound.parse(new ByteBufferReader(buffer), null);
            assertTrue(inbound.isConsistent(null));
            inbound.processClient(null);
            assertFalse(buffer.hasRemaining());
        } finally {
            GameClient.client = false;
            GameServer.server = true;
        }
    }

    private static final class Viewer extends UdpConnection {
        private final ByteBuffer buffer = ByteBuffer.allocate(32);
        private int sends;

        Viewer() {
            super(null, 1, 0);
        }

        @Override public boolean isFullyConnected() { return true; }
        @Override public ByteBufferWriter startPacket() { return new ByteBufferWriter(buffer.clear()); }
        @Override public void endPacket(int priority, int reliability, byte ordering) { sends++; }
        @Override public void cancelPacket() { fail("NPC activation packet was cancelled"); }
    }
}
