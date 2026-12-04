package dev.orchard.api.service;

import dev.orchard.core.model.Grove;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.PlotSizes;
import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.SeedlingSpec;
import dev.orchard.core.model.VmPlot;
import dev.orchard.nursery.ProviderConfigurations;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.nursery.qemu.QemuConfig;
import dev.orchard.roots.entity.GroveEntity;
import dev.orchard.roots.repository.GroveRepository;
import dev.orchard.roots.repository.ProviderInstanceRepository;
import dev.orchard.trellis.OrchardApplication;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.Ordered;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = OrchardApplication.class)
@ActiveProfiles("devserver")
class ProviderInstanceCommitOrderingTest {

    @DynamicPropertySource
    static void overrideProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:orchard-provider-instance-ordering-" + System.nanoTime());
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        registry.add("orchard.security.oauth2.enabled", () -> "false");
    }

    private static final Duration BOUND = Duration.ofSeconds(10);

    @Autowired private ProviderInstanceService service;
    @Autowired private ProviderInstanceRepository repository;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private ProviderInstanceRegistry registry;
    @Autowired private GroveRepository groveRepository;

    @Test
    void createIsVisibleInRegistryOnlyAfterOuterCommit() {
        UUID id = transactionTemplate.execute(status -> {
            ProviderInstance created = service.create(uniqueName(), "container", containerConfig());
            assertThat(registry.get(created.id()))
                .as("the registry may not see an instance before its transaction commits")
                .isEmpty();
            return created.id();
        });

        assertThat(registry.get(id)).isPresent();
    }

    @Test
    void rolledBackCreateNeverReachesRegistry() {
        UUID id = transactionTemplate.execute(status -> {
            UUID created = service.create(uniqueName(), "container", containerConfig()).id();
            status.setRollbackOnly();
            return created;
        });

        assertThat(id).isNotNull();
        assertThat(registry.get(id)).isEmpty();
        assertThat(repository.findById(id)).isEmpty();
    }

    @Test
    void deleteLeavesRegistryAfterCommit() {
        UUID id = service.create(uniqueName(), "container", containerConfig()).id();
        assertThat(registry.get(id)).isPresent();

        transactionTemplate.execute(status -> {
            service.delete(id);
            assertThat(registry.get(id))
                .as("the registry must keep the instance until the delete commits")
                .isPresent();
            return null;
        });

        assertThat(registry.get(id)).isEmpty();
        assertThat(repository.findById(id)).isEmpty();
    }

    @Test
    void twoUpdates_withReversedAfterCommitOrder_leaveRegistryAtTheHigherVersion() throws Exception {
        UUID id = service.create(uniqueName(), "container", containerConfig()).id();
        String firstName = uniqueName();
        String secondName = uniqueName();
        CountDownLatch firstCommitted = new CountDownLatch(1);
        CountDownLatch releaseFirstCallbacks = new CountDownLatch(1);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ProviderInstance> first = executor.submit(() -> transactionTemplate.execute(status -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public int getOrder() {
                        return Ordered.HIGHEST_PRECEDENCE;
                    }

                    @Override
                    public void afterCommit() {
                        firstCommitted.countDown();
                        await(releaseFirstCallbacks);
                    }
                });
                return service.update(id, firstName, "container", containerConfig());
            }));
            await(firstCommitted);

            ProviderInstance second = service.update(id, secondName, "container", containerConfig());
            assertThat(registry.get(id)).contains(second);

            releaseFirstCallbacks.countDown();
            assertThat(first.get(BOUND.toSeconds(), TimeUnit.SECONDS).version()).isLessThan(second.version());
        } finally {
            releaseFirstCallbacks.countDown();
            executor.shutdownNow();
        }

        ProviderInstance registered = registry.get(id).orElseThrow();
        assertThat(registered.name()).isEqualTo(secondName);
        assertThat(registered.version()).isEqualTo(repository.findById(id).orElseThrow().getVersion());
        assertThat(repository.findById(id).orElseThrow().getName()).isEqualTo(secondName);
    }

    @Test
    void setDefault_concurrentCalls_leaveExactlyOneDefault() throws Exception {
        service.setDefault(service.create(uniqueName(), "container", containerConfig()).id());
        UUID first = service.create(uniqueName(), "container", containerConfig()).id();
        UUID second = service.create(uniqueName(), "container", containerConfig()).id();

        race(() -> service.setDefault(first), () -> service.setDefault(second));

        assertThat(repository.findDefaultIds()).containsExactly(second);
        assertThat(registry.defaultInstance()).map(ProviderInstance::id).contains(second);
    }

    @Test
    void setDefault_racingDelete_endsWithExactlyOneDefault_andTheLoserGetsAHandledError() throws Exception {
        for (boolean setDefaultFirst : new boolean[] {true, false}) {
            UUID target = service.create(uniqueName(), "container", containerConfig()).id();
            Runnable setDefault = () -> service.setDefault(target);
            Runnable delete = () -> service.delete(target);

            List<Throwable> failures = setDefaultFirst ? race(setDefault, delete) : race(delete, setDefault);

            assertThat(failures).singleElement().isInstanceOfAny(
                NoSuchElementException.class, OptimisticLockingFailureException.class, IllegalStateException.class);
            assertThat(repository.findDefaultIds()).hasSize(1);
        }
    }

    @Test
    void update_blockedByADelete_thenFindsTheRowGone() throws Exception {
        UUID target = service.create(uniqueName(), "container", containerConfig()).id();

        List<Throwable> failures = race(() -> service.delete(target),
            () -> service.update(target, uniqueName(), "container", containerConfig()));

        assertThat(failures).singleElement(InstanceOfAssertFactories.THROWABLE)
            .isInstanceOf(NoSuchElementException.class)
            .hasMessage("provider instance " + target + " not found");
        assertThat(repository.findById(target)).isEmpty();
        assertThat(registry.get(target)).isEmpty();
    }

    @Test
    void vmStoragePathUpdate_blocksUntilAPausedPlantCommits_thenSeesItsGrove() throws Exception {
        UUID target = service.create(uniqueName(), "qemu-local", qemuConfig("/tmp/orchard-vms-a")).id();

        List<Throwable> failures = race(plantPausedOn(target),
            () -> service.update(target, uniqueName(), "qemu-local", qemuConfig("/tmp/orchard-vms-b")));

        assertThat(failures).singleElement(InstanceOfAssertFactories.THROWABLE)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("vmStoragePath cannot change while the instance owns groves");
        assertThat(repository.findById(target).orElseThrow().toModel().config())
            .containsEntry("vmStoragePath", "/tmp/orchard-vms-a");
    }

    @Test
    void delete_blocksUntilAPausedPlantCommits_thenSeesItsGrove() throws Exception {
        UUID target = service.create(uniqueName(), "container", containerConfig()).id();

        List<Throwable> failures = race(plantPausedOn(target), () -> service.delete(target));

        assertThat(failures).singleElement(InstanceOfAssertFactories.THROWABLE)
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("provider instance owns 1 grove(s) that are not CLEARED");
        assertThat(repository.findById(target)).isPresent();
        assertThat(registry.get(target)).isPresent();
    }

    /** What {@code plantGrove} does inside its transaction: lock the instance row, then save a grove on it. */
    private Runnable plantPausedOn(UUID instanceId) {
        return () -> {
            repository.findForUpdate(instanceId).orElseThrow();
            Grove grove = Grove.plant(UUID.randomUUID(), "paused", "https://example.com/r.git", "main");
            groveRepository.save(GroveEntity.fromModel(grove
                .withPlot(VmPlot.germinate(grove.id(), instanceId, SeedlingSpec.of("small", PlotSizes.DEFAULT.small(), null)))
                .withState(GroveState.PLANTING)));
        };
    }

    private static Map<String, Object> qemuConfig(String vmStoragePath) {
        Map<String, Object> config = new LinkedHashMap<>(ProviderConfigurations.toConfig(QemuConfig.platformDefaults()));
        config.put("vmStoragePath", vmStoragePath);
        config.put("autoProvision", "false");
        return config;
    }

    /**
     * Runs {@code first} in a transaction that pauses before committing, starts {@code second} in its own
     * transaction, waits until it is blocked on a row lock, then lets {@code first} commit.
     *
     * @return the failures of both, in no particular order
     */
    private List<Throwable> race(Runnable first, Runnable second) throws Exception {
        CountDownLatch paused = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Worker holder = start(() -> transactionTemplate.executeWithoutResult(status -> {
                first.run();
                paused.countDown();
                await(release);
            }));
            await(paused);
            Worker waiter = start(() -> transactionTemplate.executeWithoutResult(status -> second.run()));
            awaitBlockedOnLock(waiter.thread());
            release.countDown();
            return Stream.of(holder.failure(), waiter.failure()).filter(Objects::nonNull).toList();
        } finally {
            release.countDown();
        }
    }

    private record Worker(Thread thread, CompletableFuture<Void> outcome) {

        Throwable failure() throws Exception {
            return outcome.handle((ignored, failure) -> failure).get(BOUND.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static Worker start(Runnable body) {
        CompletableFuture<Void> outcome = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                body.run();
                outcome.complete(null);
            } catch (Throwable failure) {
                outcome.completeExceptionally(failure);
            }
        });
        thread.start();
        return new Worker(thread, outcome);
    }

    private static void awaitBlockedOnLock(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + BOUND.toNanos();
        while (!blockedInH2(thread)) {
            if (!thread.isAlive()) {
                throw new AssertionError("worker finished without blocking on a row lock");
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for the worker to block on a row lock");
            }
            Thread.sleep(10);
        }
    }

    private static boolean blockedInH2(Thread thread) {
        Thread.State state = thread.getState();
        return (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
            && Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getClassName().startsWith("org.h2."));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(BOUND.toSeconds(), TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting for a latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static String uniqueName() {
        return "ordering-" + UUID.randomUUID();
    }

    private static Map<String, Object> containerConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("workspaceRoot", "/tmp/plots");
        config.put("engineUrl", null);
        config.put("machineTypeMapping", Map.of("2", Map.of("memoryMb", "4096")));
        return config;
    }
}
