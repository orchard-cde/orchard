package dev.orchard.apiary.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.orchard.apiary.BeeProvisioningException;
import dev.orchard.core.model.Bee;
import dev.orchard.core.model.BeeHealth;
import dev.orchard.core.model.BeeSpec;
import dev.orchard.core.model.BeeType;
import dev.orchard.vine.CommandRunner;
import dev.orchard.vine.ShellQuote;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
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

    private static final String KEY = "sk-ant-api03-test-key";
    private static final String HOME = "/home/dev";
    private static final String HOME_READ = "printf %s \"$HOME\"";
    private static final String SETTINGS_READ =
        "if [ -e \"$HOME/.claude/settings.json\" ]; then cat \"$HOME/.claude/settings.json\"; fi";
    private static final String KEY_WRITE = "umask 077 && mkdir -p \"$HOME/.orchard/claude-code\""
        + " && chmod 700 \"$HOME/.orchard/claude-code\" && rm -f \"$HOME/.orchard/claude-code/api-key\""
        + " && cat > \"$HOME/.orchard/claude-code/api-key\" && chmod 600 \"$HOME/.orchard/claude-code/api-key\"";
    private static final String SETTINGS_WRITE = "mkdir -p \"$HOME/.claude\""
        + " && cat > \"$HOME/.claude/settings.json.orchard-tmp\""
        + " && cat \"$HOME/.claude/settings.json.orchard-tmp\" > \"$HOME/.claude/settings.json\""
        + " && rm -f \"$HOME/.claude/settings.json.orchard-tmp\"";
    private static final String REMOVE_KEY = "rm -f \"$HOME/.orchard/claude-code/api-key\"";
    private static final ObjectMapper MAPPER = new ObjectMapper();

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
        assertThat(timeout.getValue()).isEqualTo(600L);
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

    private Bee beeWithKey(String key) {
        return bee(null, Map.of("ANTHROPIC_API_KEY", key));
    }

    private void stubHome(String home) throws Exception {
        when(runner.execute(HOME_READ)).thenReturn(home);
    }

    private void stubSettings(String content) throws Exception {
        when(runner.execute(SETTINGS_READ)).thenReturn(content);
    }

    private void stubKeyWriteOk() throws Exception {
        when(runner.execute(eq(KEY_WRITE), any(byte[].class), eq(60L))).thenReturn("");
    }

    private List<String> capturedCommands() {
        return mockingDetails(runner).getInvocations().stream()
            .map(invocation -> (String) invocation.getArgument(0))
            .toList();
    }

    private List<byte[]> capturedStdins() {
        List<byte[]> stdins = new ArrayList<>();
        mockingDetails(runner).getInvocations().forEach(invocation -> {
            if (invocation.getArguments().length == 3 && invocation.getArgument(1) instanceof byte[] bytes) {
                stdins.add(bytes);
            }
        });
        return stdins;
    }

    private String commandForStdin(int index) {
        return mockingDetails(runner).getInvocations().stream()
            .filter(invocation -> invocation.getArguments().length == 3
                && invocation.getArgument(1) instanceof byte[])
            .map(invocation -> (String) invocation.getArgument(0))
            .toList().get(index);
    }

    private BeeProvisioningException provisioningFailure(Bee bee) {
        Throwable thrown = catchThrowable(() -> install(bee));
        assertThat(thrown).isInstanceOf(CompletionException.class);
        assertThat(thrown.getCause()).isInstanceOf(BeeProvisioningException.class);
        return (BeeProvisioningException) thrown.getCause();
    }

    private void assertNoMessageContains(Throwable thrown, String secret) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            assertThat(String.valueOf(t.getMessage())).doesNotContain(secret);
        }
    }

    private static JsonNode parse(byte[] json) throws IOException {
        return MAPPER.readTree(json);
    }

    @Test
    void install_withKey_keyOnlyOnStdin() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");

        install(beeWithKey(KEY));

        assertThat(capturedCommands()).noneMatch(command -> command.contains(KEY));
        assertThat(capturedStdins()).filteredOn(stdin -> Arrays.equals(stdin, KEY.getBytes(StandardCharsets.UTF_8)))
            .hasSize(1);
        int keyIndex = capturedStdins().stream()
            .map(stdin -> Arrays.equals(stdin, KEY.getBytes(StandardCharsets.UTF_8)))
            .toList().indexOf(true);
        assertThat(commandForStdin(keyIndex)).isEqualTo(KEY_WRITE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"home", "settingsRead", "keyWrite", "settingsWrite"})
    void install_withKey_failuresNeverLeakKey(String failingStep) throws Exception {
        stubBinaryPresent();
        IOException boom = new IOException("boom");
        switch (failingStep) {
            case "home" -> when(runner.execute(HOME_READ)).thenThrow(boom);
            case "settingsRead" -> {
                stubHome(HOME);
                when(runner.execute(SETTINGS_READ)).thenThrow(boom);
            }
            case "keyWrite" -> {
                stubHome(HOME);
                stubSettings("");
                when(runner.execute(eq(KEY_WRITE), any(byte[].class), eq(60L))).thenThrow(boom);
            }
            default -> {
                stubHome(HOME);
                stubSettings("");
                stubKeyWriteOk();
                when(runner.execute(eq(SETTINGS_WRITE), any(byte[].class), eq(60L))).thenThrow(boom);
            }
        }

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertNoMessageContains(failure, KEY);
    }

    @Test
    void install_withKey_mergesExistingSettings() throws Exception {
        String existing = "{\"permissions\":{\"allow\":[\"Bash(ls)\"]},\"env\":{\"X\":\"1\"},"
            + "\"apiKeyHelper\":\"/opt/old-helper.sh\"}";
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings(existing);

        install(beeWithKey(KEY));

        byte[] written = capturedStdins().get(1);
        JsonNode merged = parse(written);
        JsonNode original = MAPPER.readTree(existing);
        assertThat(merged.get("permissions")).isEqualTo(original.get("permissions"));
        assertThat(merged.get("env")).isEqualTo(original.get("env"));
        assertThat(merged.get("apiKeyHelper").asText())
            .isEqualTo("cat '/home/dev/.orchard/claude-code/api-key'");
        assertThat(new String(written, StandardCharsets.UTF_8)).doesNotContain("/opt/old-helper.sh");
        assertThat(commandForStdin(1)).isEqualTo(SETTINGS_WRITE).doesNotContain("mv ");
    }

    @Test
    void install_withKey_settingsReadFails_writesNothing() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        when(runner.execute(SETTINGS_READ)).thenThrow(new IOException("denied"));

        provisioningFailure(beeWithKey(KEY));

        verify(runner, never()).execute(any(), any(byte[].class), anyLong());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[1]", "{\"a\":1}{\"b\":2}", "{\"a\":1} garbage"})
    void install_withKey_unparseableSettings_writesNothing(String content) throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings(content);

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertThat(failure.getMessage()).contains("settings.json").doesNotContain(content);
        assertNoMessageContains(failure, content);
        verify(runner, never()).execute(any(), any(byte[].class), anyLong());
        verify(runner, never()).execute(REMOVE_KEY);
    }

    @Test
    void install_withKey_keyWriteFails_removesKeyAndNeverLeaksIt() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");
        when(runner.execute(eq(KEY_WRITE), any(byte[].class), eq(60L))).thenThrow(new IOException("chmod failed"));

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertThat(failure.getCause()).hasMessage("chmod failed");
        assertNoMessageContains(failure, KEY);
        verify(runner).execute(REMOVE_KEY);
        assertThat(capturedCommands()).doesNotContain(SETTINGS_WRITE);
    }

    @Test
    void install_withKey_keyWriteInterrupted_removesKeyAndKeepsCause() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");
        InterruptedException interrupted = new InterruptedException("stop");
        when(runner.execute(eq(KEY_WRITE), any(byte[].class), eq(60L))).thenThrow(interrupted);

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertThat(failure.getCause()).isSameAs(interrupted);
        verify(runner).execute(REMOVE_KEY);
    }

    @Test
    void install_withKey_settingsWriteFails_removesKey() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");
        stubKeyWriteOk();
        when(runner.execute(eq(SETTINGS_WRITE), any(byte[].class), eq(60L))).thenThrow(new IOException("disk"));

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertThat(failure.getCause()).hasMessage("disk");
        verify(runner).execute(REMOVE_KEY);
    }

    @Test
    void install_withKey_settingsWriteFailsAndCleanupFails_keepsOriginalFailure() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");
        stubKeyWriteOk();
        when(runner.execute(eq(SETTINGS_WRITE), any(byte[].class), eq(60L))).thenThrow(new IOException("disk"));
        when(runner.execute(REMOVE_KEY)).thenThrow(new IOException("rm failed"));

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertThat(failure.getCause()).hasMessage("disk");
    }

    @Test
    void install_withKey_settingsWriteInterrupted_removesKeyAndKeepsCause() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");
        stubKeyWriteOk();
        InterruptedException interrupted = new InterruptedException("stop");
        when(runner.execute(eq(SETTINGS_WRITE), any(byte[].class), eq(60L))).thenThrow(interrupted);

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertThat(failure.getCause()).isSameAs(interrupted);
        verify(runner).execute(REMOVE_KEY);
    }

    @Test
    void install_withKey_homeWithTrailingNewline_isTrimmed() throws Exception {
        stubBinaryPresent();
        stubHome("/home/dev\n");
        stubSettings("");

        install(beeWithKey(KEY));

        assertThat(parse(capturedStdins().get(1)).get("apiKeyHelper").asText())
            .isEqualTo("cat '/home/dev/.orchard/claude-code/api-key'");
    }

    @Test
    void install_withKey_stripsWhitespace() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");

        install(beeWithKey(" sk-ant-x\n"));

        assertThat(capturedStdins().get(0)).isEqualTo("sk-ant-x".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void install_withBlankKey_behavesAsNoKey() throws Exception {
        stubBinaryPresent();

        install(beeWithKey("   "));

        assertThat(capturedCommands())
            .noneMatch(command -> command.contains(".orchard") || command.contains("settings.json"));
        verify(runner, never()).execute(any(), any(byte[].class), anyLong());
    }

    @Test
    void install_withKey_quotesAwkwardHome() throws Exception {
        stubBinaryPresent();
        stubHome("/home/o'brien dev");
        stubSettings("");

        install(beeWithKey(KEY));

        assertThat(parse(capturedStdins().get(1)).get("apiKeyHelper").asText())
            .isEqualTo("cat " + ShellQuote.quote("/home/o'brien dev/.orchard/claude-code/api-key"));
    }

    @Test
    void install_withKey_whitespaceOnlySettings_startsEmpty() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("  \n");

        install(beeWithKey(KEY));

        JsonNode written = parse(capturedStdins().get(1));
        assertThat(written.size()).isEqualTo(1);
        assertThat(written.has("apiKeyHelper")).isTrue();
    }

    @Test
    void install_withKey_runnerCannotFeedStdin_fails() throws Exception {
        stubBinaryPresent();
        stubHome(HOME);
        stubSettings("");
        when(runner.execute(eq(KEY_WRITE), any(byte[].class), eq(60L)))
            .thenThrow(new UnsupportedOperationException("no stdin"));

        BeeProvisioningException failure = provisioningFailure(beeWithKey(KEY));

        assertNoMessageContains(failure, KEY);
        assertThat(capturedCommands()).noneMatch(command -> command.contains(KEY));
        assertThat(capturedCommands()).doesNotContain(SETTINGS_WRITE);
    }

    @Test
    void install_withKey_emptyHome_fails() throws Exception {
        stubBinaryPresent();
        stubHome("");

        provisioningFailure(beeWithKey(KEY));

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
