package dev.orchard.nursery;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class ProviderInstanceRegistryTest {

    private final List<GroveProvider> built = new CopyOnWriteArrayList<>();
    private ProviderFactory factory;
    private ProviderInstanceRegistry registry;

    @BeforeEach
    void setUp() {
        factory = mock(ProviderFactory.class);
        when(factory.build(any())).thenAnswer(invocation -> newProvider());
        registry = new ProviderInstanceRegistry(factory);
    }

    @Test
    void put_thenGet_returnsInstance() {
        ProviderInstance instance = instance("qemu", ProviderType.QEMU_LOCAL);

        registry.put(instance);

        assertThat(registry.get(instance.id())).contains(instance);
        assertThat(built).isEmpty();
    }

    @Test
    void provider_buildsOnceAndCaches() {
        ProviderInstance instance = instance("qemu", ProviderType.QEMU_LOCAL);
        registry.put(instance);

        GroveProvider first = registry.provider(instance.id());
        GroveProvider second = registry.provider(instance.id());

        assertThat(second).isSameAs(first);
        assertThat(built).containsExactly(first);
        verify(factory).build(instance);
    }

    @Test
    void provider_twoThreads_buildOnce() throws Exception {
        ProviderInstance instance = instance("qemu", ProviderType.QEMU_LOCAL);
        registry.put(instance);
        CountDownLatch callersStarted = new CountDownLatch(2);
        CountDownLatch releaseBuild = new CountDownLatch(1);
        AtomicReference<Thread> builder = new AtomicReference<>();
        doAnswer(invocation -> {
            builder.compareAndSet(null, Thread.currentThread());
            releaseBuild.await(5, TimeUnit.SECONDS);
            return newProvider();
        }).when(factory).build(any());

        FutureTask<GroveProvider> callA = caller(instance.id(), callersStarted);
        FutureTask<GroveProvider> callB = caller(instance.id(), callersStarted);
        Thread threadA = Thread.ofPlatform().start(callA);
        Thread threadB = Thread.ofPlatform().start(callB);
        assertThat(callersStarted.await(5, TimeUnit.SECONDS)).isTrue();
        awaitOtherCallerParked(builder, threadA, threadB);
        releaseBuild.countDown();

        GroveProvider fromA = callA.get(5, TimeUnit.SECONDS);
        GroveProvider fromB = callB.get(5, TimeUnit.SECONDS);
        assertThat(fromB).isSameAs(fromA);
        assertThat(built).containsExactly(fromA);
    }

    @Test
    void put_sameId_closesBuiltProviderAndRebuilds() throws Exception {
        ProviderInstance instance = instance("qemu", ProviderType.QEMU_LOCAL);
        registry.put(instance);
        GroveProvider original = registry.provider(instance.id());
        AtomicReference<GroveProvider> builtDuringClose = new AtomicReference<>();
        doAnswer(invocation -> {
            builtDuringClose.set(CompletableFuture.supplyAsync(() -> registry.provider(instance.id()))
                .get(2, TimeUnit.SECONDS));
            return null;
        }).when((AutoCloseable) original).close();

        ProviderInstance renamed = instance.withNameAndConfig("renamed", instance.config());
        registry.put(renamed);

        verify((AutoCloseable) original).close();
        assertThat(builtDuringClose.get())
            .as("close runs outside compute, so another caller can rebuild meanwhile")
            .isNotNull()
            .isNotSameAs(original);
        assertThat(registry.get(instance.id())).contains(renamed);
        assertThat(registry.provider(instance.id())).isSameAs(builtDuringClose.get());
        verify(factory).build(renamed);
        assertThat(built).hasSize(2);
    }

    @Test
    void remove_closesAndReturnsTrue() throws Exception {
        ProviderInstance instance = instance("qemu", ProviderType.QEMU_LOCAL);
        registry.put(instance);
        GroveProvider provider = registry.provider(instance.id());

        assertThat(registry.remove(instance.id())).isTrue();

        verify((AutoCloseable) provider).close();
        assertThat(registry.get(instance.id())).isEmpty();
        assertThat(registry.all()).isEmpty();
    }

    @Test
    void remove_unknown_false() {
        assertThat(registry.remove(UUID.randomUUID())).isFalse();
    }

    @Test
    void provider_unknown_throwsExactMessage() {
        UUID id = UUID.randomUUID();

        assertThatThrownBy(() -> registry.provider(id))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Provider instance '" + id + "' is not registered");
    }

    @Test
    void close_closesAllAndContinuesPastFailure() throws Exception {
        ProviderInstance first = instance("first", ProviderType.QEMU_LOCAL);
        ProviderInstance second = instance("second", ProviderType.CONTAINER);
        registry.put(first);
        registry.put(second);
        GroveProvider firstProvider = registry.provider(first.id());
        GroveProvider secondProvider = registry.provider(second.id());
        doThrow(new IllegalStateException("boom")).when((AutoCloseable) firstProvider).close();
        doThrow(new IllegalStateException("boom")).when((AutoCloseable) secondProvider).close();

        registry.close();

        verify((AutoCloseable) firstProvider).close();
        verify((AutoCloseable) secondProvider).close();
    }

    @Test
    void all_returnsEveryInstance() {
        ProviderInstance first = instance("first", ProviderType.QEMU_LOCAL);
        ProviderInstance second = instance("second", ProviderType.AWS_EC2);
        registry.put(first);
        registry.put(second);

        assertThat(registry.all()).containsExactlyInAnyOrder(first, second);
    }

    private GroveProvider newProvider() {
        GroveProvider provider = mock(GroveProvider.class, withSettings().extraInterfaces(AutoCloseable.class));
        built.add(provider);
        return provider;
    }

    private static ProviderInstance instance(String name, ProviderType type) {
        return ProviderInstance.create(name, type, TestProviderConfigs.full(type));
    }

    private FutureTask<GroveProvider> caller(UUID id, CountDownLatch started) {
        return new FutureTask<>(() -> {
            started.countDown();
            return registry.provider(id);
        });
    }

    private static void awaitOtherCallerParked(AtomicReference<Thread> builder, Thread a, Thread b)
        throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread building = builder.get();
            if (building != null) {
                Thread.State state = (building == a ? b : a).getState();
                if (state == Thread.State.BLOCKED || state == Thread.State.WAITING
                    || state == Thread.State.TIMED_WAITING) {
                    return;
                }
            }
            Thread.sleep(5);
        }
        throw new AssertionError("the second caller never parked behind the first build");
    }
}
