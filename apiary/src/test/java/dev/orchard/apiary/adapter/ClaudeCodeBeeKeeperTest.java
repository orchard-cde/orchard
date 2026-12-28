package dev.orchard.apiary.adapter;

import dev.orchard.apiary.BeeProvisioningException;
import dev.orchard.core.model.Bee;
import dev.orchard.core.model.BeeHealth;
import dev.orchard.core.model.BeeSpec;
import dev.orchard.core.model.BeeType;
import dev.orchard.vine.CommandRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ClaudeCodeBeeKeeperTest {

    private static final String ROOT = "/workspace";
    private static final String BINARY = "/home/dev/.local/bin/claude";
    private static final String INSTALL_COMMAND =
        "curl -fsSL https://claude.ai/install.sh -o /tmp/claude-code-install.sh"
            + " && bash /tmp/claude-code-install.sh";

    @Mock private CommandRunner runner;

    private final ClaudeCodeBeeKeeper keeper = new ClaudeCodeBeeKeeper();
    private final UUID groveId = UUID.randomUUID();

    private void stubBinaryPresent() throws Exception {
        when(runner.execute(contains("command -v claude"))).thenReturn(BINARY);
    }

    private void stubBinaryMissingThenPresent() throws Exception {
        when(runner.execute(contains("command -v claude")))
            .thenThrow(new IOException("not found")).thenReturn(BINARY);
    }

    private Bee bee(String version, Map<String, String> overrides) {
        return Bee.hatching(groveId, new BeeSpec(BeeType.CLAUDE_CODE, version, overrides));
    }

    private Bee bee() {
        return bee(null, Map.of());
    }

    private Bee install(Bee bee) {
        return keeper.install(bee, bee.spec(), runner, ROOT).join();
    }

    private String capturedInstallCommand() throws Exception {
        ArgumentCaptor<String> command = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Long> timeout = ArgumentCaptor.forClass(Long.class);
        verify(runner).execute(command.capture(), timeout.capture());
        assertThat(timeout.getValue()).isGreaterThanOrEqualTo(180);
        return command.getValue();
    }

    @Test
    void typePrerequisitesAndLaunch() {
        assertThat(keeper.getBeeType()).isEqualTo(BeeType.CLAUDE_CODE);
        assertThat(keeper.prerequisites()).containsKeys("curl", "bash");
        assertThat(keeper.launchedByCultivator()).isTrue();
    }

    @Test
    void install_binaryPresent_skipsInstallScript() throws Exception {
        stubBinaryPresent();

        install(bee());

        verify(runner, never()).execute(contains("install.sh"), anyLong());
    }

    @Test
    void install_binaryMissing_runsInstallScriptWithTimeout() throws Exception {
        stubBinaryMissingThenPresent();

        install(bee());

        assertThat(capturedInstallCommand()).isEqualTo(INSTALL_COMMAND).doesNotContain("| bash");
    }

    @Test
    void install_withVersion_passesQuotedVersion() throws Exception {
        stubBinaryMissingThenPresent();

        install(bee("2.1.89", Map.of()));

        assertThat(capturedInstallCommand()).endsWith("/tmp/claude-code-install.sh '2.1.89'");
    }

    @Test
    void install_withStableVersion_passesQuotedVersion() throws Exception {
        stubBinaryMissingThenPresent();

        install(bee("stable", Map.of()));

        assertThat(capturedInstallCommand()).endsWith("/tmp/claude-code-install.sh 'stable'");
    }

    @Test
    void install_invalidVersion_failsBeforeAnyCommand() {
        Bee bee = bee("1.0; rm -rf /", Map.of());

        assertThatThrownBy(() -> install(bee)).hasCauseInstanceOf(BeeProvisioningException.class);
        verifyNoInteractions(runner);
    }

    @Test
    void install_headlessMode_failsBeforeAnyCommand() {
        Bee bee = bee(null, Map.of("mode", "headless"));

        assertThatThrownBy(() -> install(bee))
            .hasCauseInstanceOf(BeeProvisioningException.class)
            .hasMessageContaining("headless")
            .hasMessageContaining("interactive");
        verifyNoInteractions(runner);
    }

    @Test
    void install_interactiveModeAnyCase_succeeds() throws Exception {
        stubBinaryPresent();

        assertThat(install(bee(null, Map.of("mode", "INTERACTIVE")))).isNotNull();
        assertThat(install(bee())).isNotNull();
    }

    @Test
    void install_versionWithStrayWhitespace_isStripped() throws Exception {
        stubBinaryMissingThenPresent();

        install(bee(" 2.1.89 ", Map.of()));

        assertThat(capturedInstallCommand()).endsWith("/tmp/claude-code-install.sh '2.1.89'");
    }

    @Test
    void install_blankVersion_meansNoVersionArgument() throws Exception {
        stubBinaryMissingThenPresent();

        install(bee(" ", Map.of()));

        assertThat(capturedInstallCommand()).isEqualTo(INSTALL_COMMAND);
    }

    @Test
    void install_uppercaseLatest_isRejected() {
        Bee bee = bee("LATEST", Map.of());

        assertThatThrownBy(() -> install(bee)).hasCauseInstanceOf(BeeProvisioningException.class);
        verifyNoInteractions(runner);
    }

    @Test
    void install_modeWithStrayWhitespace_succeeds() throws Exception {
        stubBinaryPresent();

        assertThat(install(bee(null, Map.of("mode", " interactive ")))).isNotNull();
    }

    @Test
    void install_emptyResolveOutput_meansNotInstalled() throws Exception {
        when(runner.execute(contains("command -v claude"))).thenReturn("", BINARY);

        install(bee());

        assertThat(capturedInstallCommand()).isEqualTo(INSTALL_COMMAND);
    }

    @Test
    void install_scriptSucceedsButResolveStillEmpty_fails() throws Exception {
        when(runner.execute(contains("command -v claude"))).thenReturn("", "");
        when(runner.execute(contains("install.sh"), anyLong())).thenReturn("");

        assertThatThrownBy(() -> install(bee()))
            .hasCauseInstanceOf(BeeProvisioningException.class)
            .hasMessageContaining(".local/bin/claude");
    }

    @Test
    void install_scriptSucceedsButBinaryUnresolved_fails() throws Exception {
        when(runner.execute(contains("command -v claude"))).thenThrow(new IOException("not found"));
        when(runner.execute(contains("install.sh"), anyLong())).thenReturn("");

        assertThatThrownBy(() -> install(bee()))
            .hasCauseInstanceOf(BeeProvisioningException.class)
            .hasMessageContaining(".local/bin/claude");
        verify(runner, never()).execute(any(), any(byte[].class), anyLong());
    }

    @Test
    void install_noKey_touchesNoConfig() throws Exception {
        stubBinaryPresent();

        install(bee());

        assertThat(mockingDetails(runner).getInvocations())
            .extracting(invocation -> (String) invocation.getArgument(0))
            .noneMatch(command -> command.contains(".orchard") || command.contains("settings.json"));
        verify(runner, never()).execute(any(), any(byte[].class), anyLong());
    }

    @Test
    void releaseAndSmoke_runNothing() {
        Bee bee = bee();

        assertThat(keeper.release(bee, runner, ROOT).join()).isSameAs(bee);
        assertThat(keeper.smoke(bee, runner).join()).isSameAs(bee);
        verifyNoInteractions(runner);
    }

    @Test
    void inspect_reportsBinaryState() throws Exception {
        Bee bee = bee();
        String probe = "'" + BINARY + "' --version";

        when(runner.execute(contains("command -v claude"))).thenThrow(new IOException("not found"));
        assertHealth(keeper.inspect(bee, runner).join(), false, false);

        when(runner.execute(contains("command -v claude"))).thenReturn("");
        assertHealth(keeper.inspect(bee, runner).join(), false, false);

        when(runner.execute(contains("command -v claude"))).thenReturn(BINARY);
        when(runner.execute(eq(probe), eq(5L))).thenThrow(new IOException("boom"));
        assertHealth(keeper.inspect(bee, runner).join(), true, false);

        when(runner.execute(eq(probe), eq(5L))).thenReturn("2.1.89 (Claude Code)");
        assertHealth(keeper.inspect(bee, runner).join(), true, true);
    }

    private void assertHealth(BeeHealth health, boolean alive, boolean responsive) {
        assertThat(health.alive()).isEqualTo(alive);
        assertThat(health.responsive()).isEqualTo(responsive);
        assertThat(health.currentActivity()).isNull();
        assertThat(health.lastCheckedAt()).isNotNull();
    }

    @Test
    void install_interrupted_wrapsInterruptedException() throws Exception {
        when(runner.execute(contains("command -v claude"))).thenThrow(new InterruptedException("stop"));

        assertThatThrownBy(() -> install(bee()))
            .hasCauseInstanceOf(BeeProvisioningException.class)
            .cause().hasCauseInstanceOf(InterruptedException.class);
    }
}
