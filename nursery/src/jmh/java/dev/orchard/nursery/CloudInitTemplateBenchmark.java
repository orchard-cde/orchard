package dev.orchard.nursery;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Map;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
public class CloudInitTemplateBenchmark {

    private Map<String, String> vars;

    @Setup
    public void setUp() {
        vars = Map.of(
            "ssh_authorized_keys_block",
            "    ssh_authorized_keys:\n      - ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBench bench@orchard\n",
            "cli_version", "0.80.0",
            "woodshed_write_files", "",
            "woodshed_boot_check", "");
    }

    @Benchmark
    public String render() {
        return CloudInitTemplate.render("/cloud-init/qemu.yaml.tpl", vars);
    }
}
