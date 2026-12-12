package cloud.apocalipse.pz.agent.integration;

import cloud.apocalipse.pz.agent.integration.probe.NpcZombieSimulationProbe;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

final class NpcZombieAnimationFixture {
    static String stage(Properties settings, Path cache) throws IOException {
        if (!Boolean.parseBoolean(settings.getProperty(NpcZombieSimulationProbe.SPRINT))) return "";
        if (!Boolean.parseBoolean(settings.getProperty(NpcZombieSimulationProbe.PROPERTY))) {
            throw new IllegalArgumentException("The sprint animation fixture requires -D" + NpcZombieSimulationProbe.PROPERTY + "=true");
        }
        String id = "apocbrIntegrationZombieSprint";
        Path mod = cache.resolve("mods").resolve(id);
        Files.createDirectories(mod.resolve("42"));
        Files.writeString(mod.resolve("42/mod.info"), "name=Integration zombie sprint animation\nid=" + id + "\n");
        Path lunge = Files.createDirectories(mod.resolve("common/media/AnimSets/zombie/lunge"));
        Files.writeString(lunge.resolve("sprint1.xml"), """
            <animNode>
                <m_Name>%s</m_Name>
                <m_AnimName>Zombie_Sprint06</m_AnimName>
                <m_BlendTime>0.35</m_BlendTime>
                <m_SpeedScale>1.25</m_SpeedScale>
                <m_Conditions>
                    <m_Name>intrees</m_Name>
                    <m_Type>BOOL</m_Type>
                    <m_Value>false</m_Value>
                </m_Conditions>
                <m_Conditions>
                    <m_Name>zombieWalkType</m_Name>
                    <m_Type>STRING</m_Type>
                    <m_Value>sprint1</m_Value>
                </m_Conditions>
            </animNode>
            """.formatted(NpcZombieSimulationProbe.SPRINT_NODE));
        return id;
    }

    private NpcZombieAnimationFixture() { }
}
