package dev.orchard.nursery;

import dev.orchard.core.model.ProviderInstance;
import dev.orchard.core.model.ProviderType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class ProviderInstanceRegistryTest {

    private final List<GroveProvider> built = new CopyOnWriteArrayList<>();
    private ProviderFactory factory;
    private final List<Runnable> scheduledCloses = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService closer;
    private ProviderInstanceRegistry registry;

    @BeforeEach
    void setUp() {
        factory = mock(ProviderFactory.class);
        when(factory.build(any())).thenAnswer(invocation -> newProvider());
        closer = mock(ScheduledExecutorService.class);
        when(closer.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            scheduledCloses.add(invocation.getArgument(0));
            return null;
        });
        registry = new ProviderInstanceRegistry(factory, Duration.ofMinutes(10), closer);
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

        ProviderInstance renamed = versioned(instance.withNameAndConfig("renamed", withMarker(instance.config())), 1);
        registry.put(renamed);
        runScheduledCloses();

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
        runScheduledCloses();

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

    @Test
    void put_marksDefault_andDefaultInstanceReturnsIt() {
        ProviderInstance a = instance("a", ProviderType.QEMU_LOCAL).withDefault(true);
        ProviderInstance b = instance("b", ProviderType.CONTAINER);

        registry.put(a);
        registry.put(b);

        assertThat(registry.defaultInstance()).contains(a);
    }

    @Test
    void defaultInstance_emptyWhenNoneFlagged() {
        registry.put(instance("a", ProviderType.QEMU_LOCAL));

        assertThat(registry.defaultInstance()).isEmpty();
    }

    @Test
    void put_demotesPreviousDefault_whenAnotherIsPutAsDefault() {
        ProviderInstance a = instance("a", ProviderType.QEMU_LOCAL).withDefault(true);
        ProviderInstance b = instance("b", ProviderType.CONTAINER).withDefault(true);

        registry.put(a);
        registry.put(b);

        assertThat(registry.defaultInstance()).contains(b);
        assertThat(registry.get(a.id()).orElseThrow().isDefault()).isFalse();
    }

    @Test
    void put_demotionKeepsBuiltProviderOfPreviousDefault() {
        ProviderInstance a = instance("a", ProviderType.QEMU_LOCAL).withDefault(true);
        registry.put(a);
        GroveProvider built = registry.provider(a.id());

        registry.put(instance("b", ProviderType.CONTAINER).withDefault(true));

        assertThat(registry.provider(a.id())).isSameAs(built);
        assertThat(scheduledCloses).isEmpty();
    }

    @Test
    void promotionThenDemotion_convergesOnNewDefault() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL).withDefault(true), 5);
        ProviderInstance b = versioned(instance("b", ProviderType.CONTAINER).withDefault(true), 0);
        registry.put(a);

        registry.put(b);
        registry.put(versioned(a.withDefault(false), 6));

        assertThat(registry.defaultInstance()).contains(b);
        assertThat(registry.get(a.id()).orElseThrow().isDefault()).isFalse();
    }

    @Test
    void demotionThenPromotion_convergesOnNewDefault() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL).withDefault(true), 5);
        ProviderInstance b = versioned(instance("b", ProviderType.CONTAINER).withDefault(true), 0);
        registry.put(a);

        registry.put(versioned(a.withDefault(false), 6));
        assertThat(registry.defaultInstance()).isEmpty();
        registry.put(b);

        assertThat(registry.defaultInstance()).contains(b);
        assertThat(registry.get(a.id()).orElseThrow().isDefault()).isFalse();
    }

    @Test
    void putAll_isAtomicAgainstAnInterleavedStalePromotion() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL).withDefault(true), 1);
        ProviderInstance b = versioned(instance("b", ProviderType.CONTAINER), 1);
        List<ProviderInstance> pair = List.of(versioned(b.withDefault(true), 2), versioned(a.withDefault(false), 3));
        ProviderInstance staleUpdate = versioned(a.withDefault(true), 2);

        registry.put(a);
        registry.put(b);
        registry.putAll(pair);
        registry.put(staleUpdate);
        assertThat(registry.defaultInstance()).map(ProviderInstance::id).contains(b.id());

        ProviderInstanceRegistry reversed = new ProviderInstanceRegistry(factory, Duration.ofMinutes(10), closer);
        reversed.put(a);
        reversed.put(b);
        reversed.put(staleUpdate);
        reversed.putAll(pair);
        assertThat(reversed.defaultInstance()).map(ProviderInstance::id).contains(b.id());
        assertThat(reversed.get(a.id()).orElseThrow().isDefault()).isFalse();
    }

    @Test
    void put_withOnlyDefaultAndVersionChanged_keepsTheProviderAndSchedulesNoClose() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL), 1);
        registry.put(a);
        GroveProvider original = registry.provider(a.id());

        registry.put(versioned(a.withDefault(true), 2));

        assertThat(registry.provider(a.id())).isSameAs(original);
        assertThat(scheduledCloses).isEmpty();
        assertThat(registry.defaultInstance()).map(ProviderInstance::id).contains(a.id());
        assertThat(built).hasSize(1);
    }

    @Test
    void put_withARename_displacesTheProvider() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL), 1);
        registry.put(a);
        GroveProvider original = registry.provider(a.id());

        registry.put(versioned(a.withNameAndConfig("renamed", a.config()), 2));

        assertThat(registry.provider(a.id())).isNotSameAs(original);
        assertThat(scheduledCloses).hasSize(1);
    }

    @Test
    void put_withChangedConfig_stillDisplacesTheProvider() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL), 1);
        registry.put(a);
        GroveProvider original = registry.provider(a.id());

        registry.put(versioned(a.withNameAndConfig("a", withMarker(a.config())), 2));

        assertThat(registry.provider(a.id())).isNotSameAs(original);
        assertThat(scheduledCloses).hasSize(1);
    }

    @Test
    void put_staleInstance_isIgnoredIncludingItsDefaultFlag() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL), 3);
        registry.put(a);

        registry.put(versioned(a.withDefault(true), 2));

        assertThat(registry.defaultInstance()).isEmpty();
        assertThat(registry.get(a.id()).orElseThrow().isDefault()).isFalse();
    }

    @Test
    void put_withLowerOrEqualVersion_isIgnored() {
        ProviderInstance v2 = versioned(instance("a", ProviderType.QEMU_LOCAL), 2);
        registry.put(v2);
        GroveProvider built = registry.provider(v2.id());

        registry.put(versioned(v2.withNameAndConfig("older", v2.config()), 1));
        registry.put(v2.withNameAndConfig("same", v2.config()));

        assertThat(registry.get(v2.id()).orElseThrow().version()).isEqualTo(2);
        assertThat(registry.get(v2.id()).orElseThrow().name()).isEqualTo("a");
        assertThat(registry.provider(v2.id())).isSameAs(built);
        assertThat(scheduledCloses).isEmpty();
    }

    @Test
    void put_firstRegistration_acceptedWhateverItsVersion() {
        ProviderInstance instance = versioned(instance("a", ProviderType.QEMU_LOCAL), 0);

        registry.put(instance);

        assertThat(registry.get(instance.id())).contains(instance);
    }

    @Test
    void put_displacedProvider_closesOnlyAfterGrace() throws Exception {
        ProviderInstance v1 = instance("a", ProviderType.QEMU_LOCAL);
        registry.put(v1);
        GroveProvider displaced = registry.provider(v1.id());

        registry.put(versioned(v1.withNameAndConfig("a", withMarker(v1.config())), 2));

        verify(closer).schedule(any(Runnable.class), eq(Duration.ofMinutes(10).toMillis()), eq(TimeUnit.MILLISECONDS));
        verify((AutoCloseable) displaced, never()).close();
        runScheduledCloses();
        verify((AutoCloseable) displaced).close();
    }

    @Test
    void put_overUnbuiltEntry_schedulesNothing() {
        ProviderInstance v1 = instance("a", ProviderType.QEMU_LOCAL);
        registry.put(v1);

        registry.put(versioned(v1, 1));

        assertThat(scheduledCloses).isEmpty();
    }

    @Test
    void remove_displacedProvider_closesOnlyAfterGrace() throws Exception {
        ProviderInstance instance = instance("a", ProviderType.QEMU_LOCAL);
        registry.put(instance);
        GroveProvider provider = registry.provider(instance.id());

        registry.remove(instance.id());

        verify((AutoCloseable) provider, never()).close();
        runScheduledCloses();
        verify((AutoCloseable) provider).close();
    }

    @Test
    void remove_defaultClearsDefault() {
        ProviderInstance a = instance("a", ProviderType.QEMU_LOCAL).withDefault(true);
        registry.put(a);

        registry.remove(a.id());

        assertThat(registry.defaultInstance()).isEmpty();
    }

    @Test
    void close_closesDisplacedAndLiveProvidersImmediately() throws Exception {
        ProviderInstance v1 = instance("a", ProviderType.QEMU_LOCAL);
        ProviderInstance other = instance("b", ProviderType.CONTAINER);
        registry.put(v1);
        registry.put(other);
        GroveProvider displaced = registry.provider(v1.id());
        GroveProvider live = registry.provider(other.id());
        registry.put(versioned(v1.withNameAndConfig("a", withMarker(v1.config())), 1));

        registry.close();

        verify((AutoCloseable) displaced).close();
        verify((AutoCloseable) live).close();
        verify(closer).shutdownNow();
    }

    @Test
    void closeAfterClose_doesNotCloseDisplacedTwice() throws Exception {
        ProviderInstance v1 = instance("a", ProviderType.QEMU_LOCAL);
        registry.put(v1);
        GroveProvider displaced = registry.provider(v1.id());
        registry.put(versioned(v1.withNameAndConfig("a", withMarker(v1.config())), 1));

        registry.close();
        runScheduledCloses();

        verify((AutoCloseable) displaced, times(1)).close();
    }

    @Test
    void put_secondFlaggedInstance_demotesTheFirst() {
        ProviderInstance a = versioned(instance("a", ProviderType.QEMU_LOCAL).withDefault(true), 1);
        ProviderInstance b = versioned(instance("b", ProviderType.CONTAINER).withDefault(true), 3);

        registry.put(a);
        registry.put(b);

        assertThat(registry.defaultInstance()).contains(b);
        assertThat(registry.get(a.id()).orElseThrow().isDefault()).isFalse();
    }

    private void runScheduledCloses() {
        scheduledCloses.forEach(Runnable::run);
    }

    private GroveProvider newProvider() {
        GroveProvider provider = mock(GroveProvider.class, withSettings().extraInterfaces(AutoCloseable.class));
        built.add(provider);
        return provider;
    }

    private static java.util.Map<String, Object> withMarker(java.util.Map<String, Object> config) {
        java.util.Map<String, Object> changed = new java.util.HashMap<>(config);
        changed.put("marker", "changed");
        return changed;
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

    private static ProviderInstance versioned(ProviderInstance instance, long version) {
        return new ProviderInstance(instance.id(), instance.name(), instance.type(), instance.config(),
            instance.isDefault(), version, instance.createdAt(), instance.updatedAt());
    }
}
