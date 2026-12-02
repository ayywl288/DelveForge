package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentException;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Volume;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserSkillMountTest {
    @TempDir Path root;

    @Test
    void onlyTheExactReadOnlyBindIsAcceptedAndOldContainerCanStillBeInspectedForRecovery() {
        Path skills = root.resolve("user/skills");
        var settings = new DockerDevelopmentEnvironment.Settings("owner", "", "", root.resolve("projects/p").toString(),
                1, "local", "p", "", "", "state", Map.of(), 3, "gen", "");
        var project = new InspectContainerResponse.Mount().withDestination(new Volume("/projects/p"))
                .withSource(settings.parent()).withRw(true);
        var state = new InspectContainerResponse.Mount().withDestination(new Volume("/state")).withName("state").withRw(true);
        var mount = new InspectContainerResponse.Mount().withDestination(new Volume(WorkbenchSkills.USER_MOUNT))
                .withSource(skills.toString()).withRw(false);
        var dev = mock(InspectContainerResponse.class);
        when(dev.getHostConfig()).thenReturn(HostConfig.newHostConfig().withMounts(List.of(
                new Mount().withType(MountType.BIND).withTarget(WorkbenchSkills.USER_MOUNT).withReadOnly(true))));
        when(dev.getMounts()).thenReturn(List.of(project, state));
        assertDoesNotThrow(() -> DockerDevelopmentEnvironment.validateMounts(dev, settings, skills, false));
        assertEquals("SKILLS_MOUNT_REQUIRED", assertThrows(AgentException.class,
                () -> DockerDevelopmentEnvironment.validateMounts(dev, settings, skills, true)).code());
        when(dev.getMounts()).thenReturn(List.of(project, state, mount));
        assertDoesNotThrow(() -> DockerDevelopmentEnvironment.validateMounts(dev, settings, skills, true));
        mount.withRw(true);
        assertThrows(IllegalStateException.class, () -> DockerDevelopmentEnvironment.validateMounts(dev, settings, skills, false));
        mount.withRw(false).withSource(root.toString());
        assertThrows(IllegalStateException.class, () -> DockerDevelopmentEnvironment.validateMounts(dev, settings, skills, true));
    }
}
