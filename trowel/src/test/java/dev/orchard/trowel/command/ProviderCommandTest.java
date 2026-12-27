package dev.orchard.trowel.command;

import java.util.ArrayList;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.orchard.trowel.Trowel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderCommandTest {

    private static final String AWS_ID = "11111111-1111-1111-1111-111111111111";
    private static final String AWS_PROD_ID = "22222222-2222-2222-2222-222222222222";
    private static final String CREATED_ID = "33333333-3333-3333-3333-333333333333";
    private static final String BASE = "/api/nursery/providers";
    private static final String STAMPS = "\"version\":1,\"createdAt\":\"2026-12-01T10:00:00Z\",\"updatedAt\":\"2026-12-01T11:00:00Z\"";
    private static final String STORED = "{\"id\":\"" + AWS_ID + "\",\"type\":\"container\",\"name\":\"aws\","
        + "\"config\":{\"workspaceRoot\":\"/tmp/plots\",\"engineUrl\":null},\"isDefault\":true," + STAMPS + "}";
    private static final String EC2_CONFIG = "{\"region\":\"us-east-1\",\"amiId\":\"ami-0abc\","
        + "\"keyPairName\":\"orchard\",\"securityGroupId\":\"sg-0abc\",\"subnetId\":\"subnet-0abc\","
        + "\"machineTypeMapping\":{\"2\":\"t3.small\"},\"ipMode\":\"AUTO\",\"sshKeyPath\":null}";
    private static final String STORED_EC2 = "{\"id\":\"" + AWS_PROD_ID + "\",\"type\":\"aws-ec2\","
        + "\"name\":\"aws-prod\",\"isDefault\":false,\"config\":" + EC2_CONFIG + "," + STAMPS + "}";
    private static final String LIST = "[" + STORED + "," + STORED_EC2 + "]";
    private static final String CREATED = "{\"id\":\"" + CREATED_ID + "\",\"type\":\"aws-ec2\",\"name\":\"x\",\"isDefault\":false,"
        + "\"config\":{}," + STAMPS + "}";
    private static final String BAD_REQUEST =
        "{\"status\":400,\"error\":\"Bad Request\",\"message\":\"container config: workspaceRoot is not writable\"}";

    private HttpServer server;
    private final AtomicReference<String> body = new AtomicReference<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile String listBody = LIST;
    private volatile boolean badRequest;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;
    private PrintStream origOut;
    private PrintStream origErr;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(BASE, exchange -> {
            String m = exchange.getRequestMethod();
            String p = exchange.getRequestURI().getPath();
            String b = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(m + " " + p);
            body.set(b);
            if (badRequest && !m.equals("GET")) {
                respond(exchange, 400, BAD_REQUEST);
            } else if (m.equals("GET") && p.equals(BASE)) {
                respond(exchange, 200, listBody);
            } else if (m.equals("GET")) {
                respond(exchange, 200, p.endsWith(AWS_PROD_ID) ? STORED_EC2 : STORED);
            } else if (m.equals("POST")) {
                respond(exchange, 201, CREATED);
            } else if (m.equals("PUT") && p.endsWith("/default")) {
                respond(exchange, 200, STORED);
            } else if (m.equals("PUT")) {
                respond(exchange, 200, STORED);
            } else if (m.equals("DELETE")) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            } else {
                respond(exchange, 405, "{}");
            }
        });
        server.start();
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        origOut = System.out;
        origErr = System.err;
        System.setOut(new PrintStream(out));
        System.setErr(new PrintStream(err));
    }

    @AfterEach
    void tearDown() {
        System.setOut(origOut);
        System.setErr(origErr);
        server.stop(0);
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] resp = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, resp.length);
        exchange.getResponseBody().write(resp);
        exchange.close();
    }

    private int run(String... args) {
        String[] base = {"-s", "http://127.0.0.1:" + server.getAddress().getPort(),
            "--cultivator", UUID.randomUUID().toString(), "provider"};
        String[] all = new String[base.length + args.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(args, 0, all, base.length, args.length);
        return new CommandLine(new Trowel()).execute(all);
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void list_empty_printsHint() {
        listBody = "[]";

        int exit = run("list");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).isEqualTo("No provider instances. Use 'provider add' to create one." + System.lineSeparator());
    }

    @Test
    void list_printsIdNameType() {
        int exit = run("ls");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).isEqualTo(
            "* " + AWS_ID + "  aws  container" + System.lineSeparator()
                + "  " + AWS_PROD_ID + "  aws-prod  aws-ec2" + System.lineSeparator());
    }

    @Test
    void show_byId_printsConfigJson() {
        int exit = run("show", AWS_ID);

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "GET " + BASE + "/" + AWS_ID);
        assertThat(stdout())
            .contains("id: " + AWS_ID)
            .contains("name: aws")
            .contains("type: container")
            .contains("default: true")
            .contains("created: 2026-12-01T10:00:00Z")
            .contains("updated: 2026-12-01T11:00:00Z")
            .contains("\"workspaceRoot\" : \"/tmp/plots\"")
            .contains("\"engineUrl\" : null");
    }

    @Test
    void show_byName_exactMatchOnly() {
        int exit = run("show", "aws");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).contains("id: " + AWS_ID).contains("name: aws");
    }

    @Test
    void show_nonCanonicalUuidLikeName_resolvesByName() {
        String id = "44444444-4444-4444-4444-444444444444";
        listBody = "[{\"id\":\"" + id + "\",\"type\":\"container\",\"name\":\"1-2-3-4-5\",\"isDefault\":false,"
            + "\"config\":{}," + STAMPS + "}]";

        int exit = run("show", "1-2-3-4-5");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stdout()).contains("id: " + id);
    }

    @Test
    void show_unknownName_exit2_noGet() {
        int exit = run("show", "aw");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stderr()).contains("no provider instance named 'aw'");
    }

    @Test
    void add_awsEc2_sendsEveryFieldAndNestedMachineTypes() {
        int exit = run("add", "aws-ec2", "--name", "sandbox", "--region", "us-east-1", "--ami-id", "ami-0abc",
            "--key-pair-name", "orchard", "--security-group-id", "sg-0abc", "--subnet-id", "subnet-0abc",
            "--ip-mode", "PRIVATE", "--ssh-key-path", "/home/me/.ssh/k",
            "--machine-type", "cpu-count=2,type=t3.small", "--machine-type", "type=t3.medium,cpu-count=4");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("POST " + BASE);
        assertThat(body.get()).isEqualTo("{\"name\":\"sandbox\",\"type\":\"aws-ec2\",\"config\":{"
            + "\"region\":\"us-east-1\",\"amiId\":\"ami-0abc\",\"keyPairName\":\"orchard\","
            + "\"securityGroupId\":\"sg-0abc\",\"subnetId\":\"subnet-0abc\","
            + "\"machineTypeMapping\":{\"2\":\"t3.small\",\"4\":\"t3.medium\"},"
            + "\"ipMode\":\"PRIVATE\",\"sshKeyPath\":\"/home/me/.ssh/k\",\"woodshedUrl\":null,\"woodshedRegistries\":null}}");
        assertThat(stdout()).isEqualTo("Created provider instance " + CREATED_ID + System.lineSeparator());
    }

    @Test
    void add_container_omittedOptionalsSendNull() {
        int exit = run("add", "container", "--name", "local", "--workspace-root", "/srv/plots");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("POST " + BASE);
        assertThat(body.get()).isEqualTo("{\"name\":\"local\",\"type\":\"container\",\"config\":{"
            + "\"workspaceRoot\":\"/srv/plots\",\"engineUrl\":null,\"machineTypeMapping\":null}}");
    }

    @Test
    void add_qemu_machineTypeNestedShape() {
        int exit = run("add", "qemu-local", "--name", "lab",
            "--qemu-binary", "/usr/bin/qemu-system-aarch64", "--qemu-img-binary", "/usr/bin/qemu-img",
            "--base-image-path", "/var/lib/orchard/base.qcow2", "--vm-storage-path", "/var/lib/orchard/vms",
            "--cloud-init-template-path", "/etc/orchard/cloud-init.yaml",
            "--ssh-port-range-start", "10022", "--ssh-port-range-end", "10099", "--vnc-port-range-start", "5900",
            "--no-enable-kvm", "--ssh-public-key", "ssh-ed25519 AAAA", "--serial-output", "file",
            "--auto-provision", "--machine-type", "cpu-count=2,memory-mb=4096,disk-gb=50");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("POST " + BASE);
        assertThat(body.get()).isEqualTo("{\"name\":\"lab\",\"type\":\"qemu-local\",\"config\":{"
            + "\"qemuBinary\":\"/usr/bin/qemu-system-aarch64\",\"qemuImgBinary\":\"/usr/bin/qemu-img\","
            + "\"baseImagePath\":\"/var/lib/orchard/base.qcow2\",\"vmStoragePath\":\"/var/lib/orchard/vms\","
            + "\"cloudInitTemplatePath\":\"/etc/orchard/cloud-init.yaml\","
            + "\"sshPortRangeStart\":\"10022\",\"sshPortRangeEnd\":\"10099\",\"vncPortRangeStart\":\"5900\","
            + "\"machineTypeMapping\":{\"2\":{\"memoryMb\":\"4096\",\"diskGb\":\"50\"}},"
            + "\"enableKvm\":\"false\",\"sshPublicKey\":\"ssh-ed25519 AAAA\",\"serialOutput\":\"file\","
            + "\"autoProvision\":\"true\",\"sshKeyPath\":null,"
            + "\"woodshedUrl\":null,\"woodshedRegistries\":null}}");
    }

    @Test
    void add_qemu_woodshedOptionsSent() {
        int exit = run("add", "qemu-local", "--name", "lab",
            "--qemu-binary", "q", "--qemu-img-binary", "i", "--base-image-path", "b", "--vm-storage-path", "v",
            "--cloud-init-template-path", "c", "--ssh-port-range-start", "1", "--ssh-port-range-end", "2",
            "--vnc-port-range-start", "3", "--ssh-public-key", "k", "--serial-output", "s", "--enable-kvm",
            "--auto-provision", "--woodshed-url", "http://10.0.2.2:5050", "--woodshed-registries", "docker.io");

        assertThat(exit).isZero();
        assertThat(body.get()).contains(
            "\"woodshedUrl\":\"http://10.0.2.2:5050\",\"woodshedRegistries\":\"docker.io\"");
    }

    @Test
    void edit_qemu_unrelatedOption_keepsWoodshedSettings() {
        listBody = "[{\"id\":\"" + AWS_ID + "\",\"type\":\"qemu-local\",\"name\":\"lab\",\"isDefault\":false,"
            + "\"config\":{\"sshKeyPath\":\"/k\",\"serialOutput\":\"file\","
            + "\"woodshedUrl\":\"http://10.0.2.2:5050\",\"woodshedRegistries\":\"docker.io\"}," + STAMPS + "}]";

        int exit = run("edit", "qemu-local", "lab", "--serial-output", "x");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"lab\",\"type\":\"qemu-local\",\"config\":"
            + "{\"sshKeyPath\":\"/k\",\"serialOutput\":\"x\","
            + "\"woodshedUrl\":\"http://10.0.2.2:5050\",\"woodshedRegistries\":\"docker.io\"}}");
    }

    @Test
    void edit_qemu_woodshedUrlWithClearFlag_exit2_noRequest() {
        int exit = run("edit", "qemu-local", "lab", "--woodshed-url", "http://10.0.2.2:5050",
            "--clear-woodshed-url");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("--woodshed-url and --clear-woodshed-url are mutually exclusive");
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws-ec2", "kubernetes"})
    void add_woodshedOptionsSent(String type) {
        List<String> args = new ArrayList<>(List.of("add", type, "--name", "lab",
            "--woodshed-url", "http://cache:5050", "--woodshed-registries", "docker.io"));
        args.addAll(type.equals("aws-ec2")
            ? List.of("--region", "r", "--ami-id", "a", "--key-pair-name", "k", "--security-group-id", "s",
                "--subnet-id", "n", "--ip-mode", "AUTO")
            : List.of("--namespace", "groves"));

        int exit = run(args.toArray(String[]::new));

        assertThat(exit).isZero();
        assertThat(body.get()).contains(
            "\"woodshedUrl\":\"http://cache:5050\",\"woodshedRegistries\":\"docker.io\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws-ec2", "kubernetes"})
    void edit_clearsWoodshedSettings(String type) {
        listBody = "[{\"id\":\"" + AWS_ID + "\",\"type\":\"" + type + "\",\"name\":\"lab\",\"isDefault\":false,"
            + "\"config\":{\"woodshedUrl\":\"http://cache:5050\",\"woodshedRegistries\":\"docker.io\"},"
            + STAMPS + "}]";

        int exit = run("edit", type, "lab", "--clear-woodshed-url", "--clear-woodshed-registries");

        assertThat(exit).isZero();
        assertThat(body.get()).contains("\"config\":{\"woodshedUrl\":null,\"woodshedRegistries\":null}");
    }

    @Test
    void add_kubernetes_sendsEveryFieldWithNullForOmittedOptionals() {
        int exit = run("add", "kubernetes", "--name", "lab", "--namespace", "groves");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"lab\",\"type\":\"kubernetes\",\"config\":"
            + "{\"namespace\":\"groves\",\"builderImage\":null,"
            + "\"buildkitImage\":null,\"pauseImage\":null,\"storageClass\":null,\"kubeconfig\":null,"
            + "\"readyTimeoutSeconds\":null,\"setupTimeoutSeconds\":null,\"buildTimeoutSeconds\":null,"
            + "\"deleteTimeoutSeconds\":null,\"closeDrainTimeoutSeconds\":null,\"apiRetries\":null,"
            + "\"apiRetryDelayMillis\":null,\"apiRetryTimeoutSeconds\":null,"
            + "\"woodshedUrl\":null,\"woodshedRegistries\":null}}");
    }

    @Test
    void add_kubernetes_sendsImagesAndTimeouts() {
        int exit = run("add", "kubernetes", "--name", "lab", "--namespace", "groves",
            "--buildkit-image", "buildkit:1", "--pause-image", "pause:1", "--ready-timeout-seconds", "1",
            "--setup-timeout-seconds", "2", "--build-timeout-seconds", "3", "--delete-timeout-seconds", "4",
            "--close-drain-timeout-seconds", "5", "--api-retries", "6", "--api-retry-delay-millis", "7",
            "--api-retry-timeout-seconds", "8");

        assertThat(exit).isZero();
        assertThat(body.get()).contains("\"buildkitImage\":\"buildkit:1\",\"pauseImage\":\"pause:1\"",
            "\"readyTimeoutSeconds\":\"1\",\"setupTimeoutSeconds\":\"2\",\"buildTimeoutSeconds\":\"3\","
                + "\"deleteTimeoutSeconds\":\"4\",\"closeDrainTimeoutSeconds\":\"5\",\"apiRetries\":\"6\","
                + "\"apiRetryDelayMillis\":\"7\",\"apiRetryTimeoutSeconds\":\"8\"");
    }

    @Test
    void edit_kubernetes_clearsImagesAndTimeouts() {
        storedKubernetes();

        int exit = run("edit", "kubernetes", "lab", "--clear-buildkit-image", "--clear-pause-image",
            "--clear-ready-timeout-seconds", "--clear-setup-timeout-seconds", "--clear-build-timeout-seconds",
            "--clear-delete-timeout-seconds", "--clear-close-drain-timeout-seconds", "--clear-kubeconfig",
            "--clear-api-retries", "--clear-api-retry-delay-millis", "--clear-api-retry-timeout-seconds");

        assertThat(exit).isZero();
        assertThat(body.get()).contains("\"builderImage\":\"builder:1\"", "\"storageClass\":\"fast\"",
            "\"kubeconfig\":null", "\"buildkitImage\":null", "\"pauseImage\":null",
            "\"readyTimeoutSeconds\":null", "\"setupTimeoutSeconds\":null", "\"buildTimeoutSeconds\":null",
            "\"deleteTimeoutSeconds\":null", "\"closeDrainTimeoutSeconds\":null", "\"apiRetries\":null",
            "\"apiRetryDelayMillis\":null", "\"apiRetryTimeoutSeconds\":null");
    }

    @Test
    void add_kubernetes_sendsBuilderImage() {
        int exit = run("add", "kubernetes", "--name", "lab", "--namespace", "groves",
            "--builder-image", "builder:1");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"lab\",\"type\":\"kubernetes\",\"config\":"
            + "{\"namespace\":\"groves\",\"builderImage\":\"builder:1\","
            + "\"buildkitImage\":null,\"pauseImage\":null,\"storageClass\":null,\"kubeconfig\":null,"
            + "\"readyTimeoutSeconds\":null,\"setupTimeoutSeconds\":null,\"buildTimeoutSeconds\":null,"
            + "\"deleteTimeoutSeconds\":null,\"closeDrainTimeoutSeconds\":null,\"apiRetries\":null,"
            + "\"apiRetryDelayMillis\":null,\"apiRetryTimeoutSeconds\":null,"
            + "\"woodshedUrl\":null,\"woodshedRegistries\":null}}");
    }

    private void storedKubernetes() {
        listBody = "[{\"id\":\"" + AWS_ID + "\",\"type\":\"kubernetes\",\"name\":\"lab\",\"isDefault\":false,"
            + "\"config\":{\"namespace\":\"groves\",\"builderImage\":\"builder:1\","
            + "\"buildkitImage\":\"buildkit:1\",\"pauseImage\":\"pause:1\",\"storageClass\":\"fast\","
            + "\"kubeconfig\":\"/k\",\"readyTimeoutSeconds\":\"1\",\"setupTimeoutSeconds\":\"2\","
            + "\"buildTimeoutSeconds\":\"3\",\"deleteTimeoutSeconds\":\"4\",\"closeDrainTimeoutSeconds\":\"5\"},"
            + STAMPS + "}]";
    }

    @Test
    void edit_kubernetes_overlaysOneKeyAndClearsStorageClass() {
        storedKubernetes();

        int exit = run("edit", "kubernetes", "lab", "--builder-image", "builder:2", "--clear-storage-class");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"lab\",\"type\":\"kubernetes\",\"config\":"
            + "{\"namespace\":\"groves\",\"builderImage\":\"builder:2\","
            + "\"buildkitImage\":\"buildkit:1\",\"pauseImage\":\"pause:1\",\"storageClass\":null,"
            + "\"kubeconfig\":\"/k\",\"readyTimeoutSeconds\":\"1\",\"setupTimeoutSeconds\":\"2\","
            + "\"buildTimeoutSeconds\":\"3\",\"deleteTimeoutSeconds\":\"4\",\"closeDrainTimeoutSeconds\":\"5\"}}");
    }

    @Test
    void edit_kubernetes_clearsBuilderImage() {
        storedKubernetes();

        int exit = run("edit", "kubernetes", "lab", "--clear-builder-image");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"lab\",\"type\":\"kubernetes\",\"config\":"
            + "{\"namespace\":\"groves\",\"builderImage\":null,"
            + "\"buildkitImage\":\"buildkit:1\",\"pauseImage\":\"pause:1\",\"storageClass\":\"fast\","
            + "\"kubeconfig\":\"/k\",\"readyTimeoutSeconds\":\"1\",\"setupTimeoutSeconds\":\"2\","
            + "\"buildTimeoutSeconds\":\"3\",\"deleteTimeoutSeconds\":\"4\",\"closeDrainTimeoutSeconds\":\"5\"}}");
    }

    @Test
    void add_gcpCompute_sendsEveryField() {
        int exit = run("add", "gcp-compute", "--name", "g", "--project", "p", "--zone", "us-central1-a",
            "--image-family", "ubuntu-2204-lts", "--image-project", "ubuntu-os-cloud",
            "--machine-type", "cpu-count=8,type=e2-standard-8");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"g\",\"type\":\"gcp-compute\",\"config\":{"
            + "\"project\":\"p\",\"zone\":\"us-central1-a\",\"machineTypeMapping\":{\"8\":\"e2-standard-8\"},"
            + "\"imageFamily\":\"ubuntu-2204-lts\",\"imageProject\":\"ubuntu-os-cloud\"}}");
    }

    @Test
    void add_azureVm_sendsEveryField() {
        int exit = run("add", "azure-vm", "--name", "az", "--subscription-id", "s", "--resource-group", "g",
            "--location", "eastus");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"az\",\"type\":\"azure-vm\",\"config\":{"
            + "\"subscriptionId\":\"s\",\"resourceGroup\":\"g\",\"location\":\"eastus\",\"machineTypeMapping\":null}}");
    }

    @Test
    void add_missingRequiredOption_exit2_noRequest() {
        int exit = run("add", "aws-ec2", "--name", "sandbox", "--region", "us-east-1", "--ami-id", "ami-0abc",
            "--key-pair-name", "orchard", "--security-group-id", "sg-0abc");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr())
            .startsWith("missing required options: --subnet-id, --ip-mode" + System.lineSeparator())
            .contains("Usage:");
    }

    @Test
    void add_missingFlag_namesBothForms() {
        int exit = run("add", "qemu-local", "--name", "lab",
            "--qemu-binary", "q", "--qemu-img-binary", "i", "--base-image-path", "b", "--vm-storage-path", "v",
            "--cloud-init-template-path", "c", "--ssh-port-range-start", "1", "--ssh-port-range-end", "2",
            "--vnc-port-range-start", "3", "--ssh-public-key", "k", "--serial-output", "s", "--auto-provision");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("missing required option: --[no-]enable-kvm" + System.lineSeparator());
    }

    @Test
    void add_machineTypeMissingPart_exit2() {
        int exit = run("add", "container", "--name", "local", "--workspace-root", "/srv/plots",
            "--machine-type", "cpu-count=2");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("--machine-type: missing part 'memory-mb' in 'cpu-count=2'");
    }

    @Test
    void add_machineTypeBadCpuCount_exit2() {
        int exit = run("add", "azure-vm", "--name", "az", "--subscription-id", "s", "--resource-group", "g",
            "--location", "eastus", "--machine-type", "cpu-count=two,type=Standard_B2s");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith(
            "--machine-type: cpu-count must be a positive integer, got 'two' in 'cpu-count=two,type=Standard_B2s'");
    }

    @Test
    void add_machineTypeZeroCpuCount_exit2() {
        int exit = run("add", "container", "--name", "local", "--machine-type", "cpu-count=0,memory-mb=4096");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith(
            "--machine-type: cpu-count must be a positive integer, got '0' in 'cpu-count=0,memory-mb=4096'");
    }

    @Test
    void add_machineTypeNegativeMemory_exit2() {
        int exit = run("add", "container", "--name", "local", "--machine-type", "cpu-count=2,memory-mb=-1");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith(
            "--machine-type: memory-mb must be a positive integer, got '-1' in 'cpu-count=2,memory-mb=-1'");
    }

    @Test
    void add_machineTypeEmptyEntry_exit2() {
        int exit = run("add", "container", "--name", "local", "--machine-type", "  ");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("empty --machine-type entry");
    }

    @Test
    void add_machineTypeRepeatedCpuCount_exit2() {
        int exit = run("add", "container", "--name", "local",
            "--machine-type", "cpu-count=2,memory-mb=4096", "--machine-type", "cpu-count=02,memory-mb=8192");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("--machine-type: cpu-count 2 given twice in 'cpu-count=02,memory-mb=8192'");
    }

    @Test
    void add_machineTypeSpacesTrimmed() {
        int exit = run("add", "aws-ec2", "--name", "sandbox", "--region", "us-east-1", "--ami-id", "ami-0abc",
            "--key-pair-name", "orchard", "--security-group-id", "sg-0abc", "--subnet-id", "subnet-0abc",
            "--ip-mode", "AUTO", "--machine-type", " cpu-count=2 , type=x ");

        assertThat(exit).isZero();
        assertThat(body.get()).contains("\"machineTypeMapping\":{\"2\":\"x\"}");
    }

    @Test
    void add_container_withoutWorkspaceRoot_sendsNull() {
        int exit = run("add", "container", "--name", "local");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"local\",\"type\":\"container\",\"config\":{"
            + "\"workspaceRoot\":null,\"engineUrl\":null,\"machineTypeMapping\":null}}");
    }

    @Test
    void edit_keepsStoredNullableWhenNotGiven() {
        String ec2Config = EC2_CONFIG.replace("\"sshKeyPath\":null", "\"sshKeyPath\":\"/home/me/.ssh/k\"");
        listBody = "[{\"id\":\"" + AWS_PROD_ID + "\",\"type\":\"aws-ec2\",\"name\":\"aws-prod\",\"isDefault\":false,\"config\":"
            + ec2Config + "," + STAMPS + "}]";

        int exit = run("edit", "aws-ec2", "aws-prod", "--region", "eu-west-1");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "PUT " + BASE + "/" + AWS_PROD_ID);
        assertThat(body.get()).isEqualTo("{\"name\":\"aws-prod\",\"type\":\"aws-ec2\",\"config\":"
            + ec2Config.replace("us-east-1", "eu-west-1") + "}");
    }

    @Test
    void edit_keepsStoredEngineUrlWhenNotGiven() {
        listBody = "[{\"id\":\"" + AWS_ID + "\",\"type\":\"container\",\"name\":\"local\",\"isDefault\":false,\"config\":"
            + "{\"workspaceRoot\":\"/tmp/plots\",\"engineUrl\":\"unix:///run/podman.sock\",\"machineTypeMapping\":null},"
            + STAMPS + "}]";

        int exit = run("edit", "container", "local", "--workspace-root", "/srv/plots");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"local\",\"type\":\"container\",\"config\":"
            + "{\"workspaceRoot\":\"/srv/plots\",\"engineUrl\":\"unix:///run/podman.sock\",\"machineTypeMapping\":null}}");
    }

    @Test
    void edit_clearMachineTypes_sendsNull() {
        int exit = run("edit", "aws-ec2", "aws-prod", "--clear-machine-types");

        assertThat(exit).isZero();
        assertThat(body.get()).isEqualTo("{\"name\":\"aws-prod\",\"type\":\"aws-ec2\",\"config\":"
            + EC2_CONFIG.replace("{\"2\":\"t3.small\"}", "null") + "}");
    }

    @Test
    void edit_clearMachineTypesWithMachineType_exit2_noRequest() {
        int exit = run("edit", "aws-ec2", "aws-prod", "--clear-machine-types",
            "--machine-type", "cpu-count=2,type=t3.small");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("--machine-type and --clear-machine-types are mutually exclusive");
    }

    @Test
    void add_machineTypePartOfAnotherType_exit2() {
        int exit = run("add", "container", "--name", "local", "--workspace-root", "/srv/plots",
            "--machine-type", "cpu-count=2,memory-mb=4096,disk-gb=50");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith(
            "--machine-type: unknown part 'disk-gb' in 'cpu-count=2,memory-mb=4096,disk-gb=50'");
    }

    @Test
    void add_withoutType_exit2_noRequest() {
        int exit = run("add", "--name", "x");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
    }

    @Test
    void edit_sendsOnlyGivenOptionsOverStored() {
        int exit = run("edit", "aws-ec2", "aws-prod", "--region", "eu-west-1", "--name", "prod");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "PUT " + BASE + "/" + AWS_PROD_ID);
        assertThat(body.get()).isEqualTo("{\"name\":\"prod\",\"type\":\"aws-ec2\","
            + "\"config\":" + EC2_CONFIG.replace("us-east-1", "eu-west-1") + "}");
        assertThat(stdout()).isEqualTo("Updated prod" + System.lineSeparator());
    }

    @Test
    void edit_storedNullRetained() {
        int exit = run("edit", "container", "aws", "--workspace-root", "/srv/plots");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "PUT " + BASE + "/" + AWS_ID);
        assertThat(body.get()).isEqualTo("{\"name\":\"aws\",\"type\":\"container\","
            + "\"config\":{\"workspaceRoot\":\"/srv/plots\",\"engineUrl\":null}}");
    }

    @Test
    void edit_clearEngineUrl_sendsNull() {
        listBody = "[{\"id\":\"" + AWS_ID + "\",\"type\":\"container\",\"name\":\"local\",\"isDefault\":false,"
            + "\"config\":{\"workspaceRoot\":\"/tmp/plots\",\"engineUrl\":\"unix:///run/podman.sock\"}," + STAMPS + "}]";

        int exit = run("edit", "container", "local", "--clear-engine-url");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "PUT " + BASE + "/" + AWS_ID);
        assertThat(body.get()).isEqualTo("{\"name\":\"local\",\"type\":\"container\","
            + "\"config\":{\"workspaceRoot\":\"/tmp/plots\",\"engineUrl\":null}}");
    }

    @Test
    void edit_clearWoodshedOptions_sendsNull() {
        listBody = "[{\"id\":\"" + AWS_ID + "\",\"type\":\"qemu-local\",\"name\":\"lab\",\"isDefault\":false,"
            + "\"config\":{\"woodshedUrl\":\"http://10.0.2.2:5050\",\"woodshedRegistries\":\"docker.io\"},"
            + STAMPS + "}]";

        int exit = run("edit", "qemu-local", "lab", "--clear-woodshed-url", "--clear-woodshed-registries");

        assertThat(exit).isZero();
        assertThat(body.get()).contains("\"config\":{\"woodshedUrl\":null,\"woodshedRegistries\":null}");
    }

    @Test
    void edit_valueAndClear_exit2_noRequest() {
        int exit = run("edit", "container", "aws", "--engine-url", "tcp://h:2375", "--clear-engine-url");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("--engine-url and --clear-engine-url are mutually exclusive");
    }

    @Test
    void edit_badMachineType_exit2_noRequest() {
        int exit = run("edit", "aws-ec2", "aws-prod", "--machine-type", "cpu-count=4");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).startsWith("--machine-type: missing part 'type' in 'cpu-count=4'");
    }

    @Test
    void add_clearFlag_rejected() {
        int exit = run("add", "container", "--name", "local", "--workspace-root", "/srv/plots",
            "--clear-engine-url");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).isEmpty();
        assertThat(stderr()).contains("Unknown option: '--clear-engine-url'");
    }

    @Test
    void edit_wrongType_exit2_noPut() {
        int exit = run("edit", "aws-ec2", "aws", "--region", "eu-west-1");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stderr()).startsWith("aws is a container instance; use 'provider edit container'");
    }

    @Test
    void edit_machineTypeReplacesWholeMapping() {
        int exit = run("edit", "aws-ec2", AWS_PROD_ID, "--machine-type", "cpu-count=4,type=t3.large");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "GET " + BASE + "/" + AWS_PROD_ID,
            "PUT " + BASE + "/" + AWS_PROD_ID);
        assertThat(body.get()).isEqualTo("{\"name\":\"aws-prod\",\"type\":\"aws-ec2\",\"config\":"
            + EC2_CONFIG.replace("{\"2\":\"t3.small\"}", "{\"4\":\"t3.large\"}") + "}");
    }

    @Test
    void remove_byName_deletesRightId() {
        int exit = run("rm", "aws-prod");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "DELETE " + BASE + "/" + AWS_PROD_ID);
        assertThat(stdout()).isEqualTo("Removed aws-prod" + System.lineSeparator());
    }

    @Test
    void serverBadRequest_printsBodyExit1() {
        badRequest = true;

        int exit = run("edit", "container", "aws", "--workspace-root", "/srv/plots");

        assertThat(exit).isEqualTo(1);
        assertThat(requests).containsExactly("GET " + BASE, "PUT " + BASE + "/" + AWS_ID);
        assertThat(stderr())
            .startsWith("Failed to update provider instance: Server returned 400: ")
            .contains("container config: workspaceRoot is not writable");
    }

    @Test
    void list_marksTheDefaultWithAStar() {
        run("list");

        String[] lines = stdout().split(System.lineSeparator());
        assertThat(lines[0]).startsWith("* " + AWS_ID);
        assertThat(lines[1]).startsWith("  " + AWS_PROD_ID);
    }

    @Test
    void show_printsDefaultTrueOrFalse() {
        run("show", AWS_ID);
        assertThat(stdout()).contains("default: true");
        out.reset();

        run("show", AWS_PROD_ID);
        assertThat(stdout()).contains("default: false");
    }

    @Test
    void default_byName_callsSetDefaultWithTheResolvedId() {
        int exit = run("default", "aws-prod");

        assertThat(exit).isZero();
        assertThat(requests).containsExactly("GET " + BASE, "PUT " + BASE + "/" + AWS_PROD_ID + "/default");
        assertThat(stdout()).contains("Default provider instance: aws");
    }

    @Test
    void default_unknownName_exits2WithoutCalling() {
        int exit = run("default", "nope");

        assertThat(exit).isEqualTo(2);
        assertThat(requests).containsExactly("GET " + BASE);
        assertThat(stderr()).contains("no provider instance named 'nope'");
    }
}
