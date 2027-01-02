package org.orchard.api.service;

import org.orchard.api.dto.CreateBeeRequest;
import org.orchard.api.event.BeeAttachedEvent;
import org.orchard.api.event.BeeRemovedEvent;
import org.orchard.api.event.BeeStateChangedEvent;
import org.orchard.apiary.BeeKeeper;
import org.orchard.apiary.BeeKeeperRegistry;
import org.orchard.core.model.*;
import org.orchard.nursery.GroveProvider;
import org.orchard.nursery.ProviderInstanceRegistry;
import org.orchard.vine.CommandRunner;
import org.orchard.roots.entity.BeeEntity;
import org.orchard.roots.entity.FruitEntity;
import org.orchard.roots.entity.GroveEntity;
import org.orchard.roots.repository.BeeRepository;
import org.orchard.roots.repository.FruitRepository;
import org.orchard.roots.repository.GroveRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class BeeService {

    private static final Logger log = LoggerFactory.getLogger(BeeService.class);

    private final BeeKeeperRegistry beeKeeperRegistry;
    private final BeeRepository beeRepository;
    private final GroveRepository groveRepository;
    private final CredentialResolver credentialResolver;
    private final ApplicationEventPublisher eventPublisher;
    private final ProviderInstanceRegistry registry;
    private final FruitRepository fruitRepository;

    public BeeService(BeeKeeperRegistry beeKeeperRegistry, BeeRepository beeRepository,
            GroveRepository groveRepository, CredentialResolver credentialResolver,
            ApplicationEventPublisher eventPublisher, ProviderInstanceRegistry registry,
            FruitRepository fruitRepository) {
        this.beeKeeperRegistry = beeKeeperRegistry;
        this.beeRepository = beeRepository;
        this.groveRepository = groveRepository;
        this.credentialResolver = credentialResolver;
        this.eventPublisher = eventPublisher;
        this.registry = registry;
        this.fruitRepository = fruitRepository;
    }

    @Transactional
    public Bee attachBee(UUID groveId, UUID cultivatorId, CreateBeeRequest request) {
        GroveEntity groveEntity = groveRepository.findById(groveId)
            .orElseThrow(() -> new NoSuchElementException("Grove not found: " + groveId));

        if (groveEntity.getState() != GroveState.FLOURISHING) {
            throw new IllegalStateException(
                "Grove " + groveId + " must be FLOURISHING to attach a bee, current state: " + groveEntity.getState());
        }

        BeeKeeper beeKeeper = beeKeeperRegistry.get(request.beeType())
            .orElseThrow(() -> new IllegalArgumentException(
                "No BeeKeeper registered for bee type: " + request.beeType()));

        Map<String, String> credentials = credentialResolver.resolve(cultivatorId, request.beeType());
        Map<String, String> configOverrides = request.configOverrides() != null ? request.configOverrides() : Map.of();
        Map<String, String> mergedConfig = new HashMap<>(configOverrides);
        mergedConfig.putAll(credentials);

        String containerWorkspace = containerWorkspaceFor(groveEntity);
        BeeSpec spec = new BeeSpec(request.beeType(), request.version(), mergedConfig);
        Bee bee = Bee.hatching(groveId, spec);

        BeeEntity entity = BeeEntity.fromModel(bee);
        beeRepository.save(entity);
        publishAfterCommit(new BeeAttachedEvent(
            bee.id(), groveId, spec.type(), spec.version(), bee.state(), bee.hatchedAt()));

        final Bee beeToProvision = bee;
        final BeeKeeper keeper = beeKeeper;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                CompletableFuture.runAsync(() ->
                    provisionBee(beeToProvision, keeper, groveEntity.plot(), containerWorkspace));
            }
        });

        return bee;
    }

    private Optional<BeeEntity> findInGrove(UUID groveId, UUID beeId) {
        return beeRepository.findById(beeId).filter(entity -> groveId.equals(entity.getGroveId()));
    }

    @Transactional(readOnly = true)
    public Optional<Bee> getBee(UUID groveId, UUID beeId) {
        return findInGrove(groveId, beeId).map(BeeEntity::toModel);
    }

    @Transactional(readOnly = true)
    public List<Bee> listBees(UUID groveId) {
        return beeRepository.findByGroveId(groveId).stream()
            .map(BeeEntity::toModel)
            .toList();
    }

    @Transactional
    public Optional<Bee> wake(UUID groveId, UUID beeId) {
        return findInGrove(groveId, beeId).map(entity -> {
            Bee bee = entity.toModel();
            if (bee.state() != BeeState.HIBERNATING) {
                log.warn("Cannot wake bee {} in state {}", beeId, bee.state());
                return bee;
            }

            BeeKeeper keeper = beeKeeperRegistry.get(bee.type()).orElse(null);
            if (keeper == null) {
                log.warn("No BeeKeeper registered for bee type {}", bee.type());
                return bee;
            }
            if (keeper.launchedByCultivator()) {
                log.info("Bee {} is launched by the cultivator; wake does nothing", beeId);
                return bee;
            }

            GroveEntity groveEntity = groveRepository.findById(bee.groveId()).orElse(null);
            if (groveEntity == null) {
                log.warn("Grove {} not found for bee {}, cannot wake", bee.groveId(), beeId);
                return bee;
            }
            if (!isReachable(groveEntity)) {
                log.warn("Grove {} is not reachable for bee {}, cannot wake", bee.groveId(), beeId);
                return bee;
            }
            Plot plot = groveEntity.plot();
            String containerWorkspace = containerWorkspaceFor(groveEntity);

            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    CompletableFuture.runAsync(() -> releaseBee(bee, keeper,
                            commandRunnerFor(plot), workspaceRootFor(plot, containerWorkspace)).join())
                        .exceptionally(ex -> {
                            log.error("Waking bee {} failed", beeId, ex);
                            return null;
                        });
                }
            });

            return bee;
        });
    }

    @Transactional
    public Optional<Bee> smoke(UUID groveId, UUID beeId) {
        return findInGrove(groveId, beeId).map(entity -> {
            Bee bee = entity.toModel();
            BeeState previousState = bee.state();

            BeeKeeper keeper = beeKeeperRegistry.get(bee.type()).orElse(null);
            GroveEntity groveEntity = keeper != null ? groveRepository.findById(bee.groveId()).orElse(null) : null;
            Plot reachablePlot = groveEntity != null && isReachable(groveEntity) ? groveEntity.plot() : null;

            entity.setState(BeeState.SMOKED);
            beeRepository.save(entity);

            Bee smokedBee = bee.withState(BeeState.SMOKED).withStoppedAt();

            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    if (keeper != null && reachablePlot != null) {
                        smokeQuietly(keeper, bee, reachablePlot);
                    } else {
                        log.warn("Skipping keeper.smoke() for bee {}: no registered keeper or grove", beeId);
                    }
                    publishAfterCommit(BeeStateChangedEvent.of(
                        smokedBee.id(), smokedBee.groveId(), previousState, BeeState.SMOKED));
                }
            });

            return smokedBee;
        });
    }

    private static final Set<BeeState> RUNNING_STATES =
        EnumSet.of(BeeState.HATCHING, BeeState.BUZZING, BeeState.POLLINATING);

    /**
     * Moves every running Bee in the Grove to HIBERNATING and clears its process id, because
     * stopping the Grove's plot kills the process. Joins the caller's transaction; events are
     * published only after it commits.
     */
    @Transactional
    public void hibernateAll(UUID groveId) {
        for (BeeEntity entity : beeRepository.findByGroveId(groveId)) {
            BeeState previousState = entity.getState();
            if (!RUNNING_STATES.contains(previousState)) {
                continue;
            }
            entity.setState(BeeState.HIBERNATING);
            entity.setProcessId(null);
            beeRepository.save(entity);
            publishAfterCommit(BeeStateChangedEvent.of(
                entity.getId(), groveId, previousState, BeeState.HIBERNATING));
        }
    }

    private static final Set<BeeState> REMOVABLE_STATES =
        EnumSet.of(BeeState.HIBERNATING, BeeState.SMOKED);

    /**
     * Removes a Bee record, but only while its recorded state is HIBERNATING or SMOKED, so a
     * Bee that the platform believes is running cannot be deleted out from under its process.
     * The state check is part of the delete statement rather than a preceding read, so a state
     * change committing concurrently cannot be missed.
     * <p>
     * This is not a no-orphan guarantee. {@code wake} does not persist a state change before
     * starting a process, and {@code SMOKED} is recorded before the stop command runs, so a
     * live process can sit behind a removable-looking row. Closing that needs changes to those
     * paths, tracked separately.
     *
     * @return {@code false} if no such Bee exists in the given Grove
     * @throws IllegalStateException if the Bee exists in that Grove but is not in a removable state
     */
    @Transactional
    public boolean removeBee(UUID groveId, UUID beeId) {
        if (beeRepository.deleteRemovable(beeId, groveId, REMOVABLE_STATES) > 0) {
            publishAfterCommit(new BeeRemovedEvent(beeId, groveId, Instant.now()));
            return true;
        }

        // Nothing was deleted. Re-read only to report why; the safety decision was already
        // made atomically above.
        BeeEntity entity = beeRepository.findById(beeId).orElse(null);
        if (entity == null || !groveId.equals(entity.getGroveId())) {
            return false;
        }
        throw new IllegalStateException(
            "Bee " + beeId + " was not in a removable state (HIBERNATING or SMOKED) when "
                + "removal was attempted; state now: " + entity.getState());
    }

    private void smokeQuietly(BeeKeeper keeper, Bee bee, Plot plot) {
        try {
            keeper.smoke(bee, commandRunnerFor(plot)).exceptionally(ex -> {
                log.warn("BeeKeeper smoke command failed for bee {}", bee.id(), ex);
                return null;
            });
        } catch (RuntimeException e) {
            log.warn("BeeKeeper smoke command failed for bee {}", bee.id(), e);
        }
    }

    private void provisionBee(Bee bee, BeeKeeper keeper, Plot plot, String containerWorkspace) {
        CompletableFuture.completedFuture(plot)
            .thenCompose(p -> {
                CommandRunner runner = commandRunnerFor(p);
                String workspaceRoot = workspaceRootFor(p, containerWorkspace);
                return installBee(bee, keeper, bee.spec(), runner, workspaceRoot)
                    .thenCompose(installedBee -> keeper.launchedByCultivator()
                        ? CompletableFuture.completedFuture(installedBee)
                        : releaseBee(installedBee, keeper, runner, workspaceRoot));
            })
            .exceptionally(ex -> {
                log.error("Bee provisioning failed for bee {}", bee.id(), ex);
                updateBeeState(bee.id(), BeeState.SMOKED, bee.state());
                return null;
            });
    }

    private CompletableFuture<Bee> installBee(Bee bee, BeeKeeper keeper, BeeSpec spec, CommandRunner runner,
            String workspaceRoot) {
        return keeper.install(bee, spec, runner, workspaceRoot).thenCompose(installedBee -> {
            updateBeeState(bee.id(), BeeState.HIBERNATING, bee.state());
            return CompletableFuture.completedFuture(installedBee);
        });
    }

    private CompletableFuture<Bee> releaseBee(Bee bee, BeeKeeper keeper, CommandRunner runner,
            String workspaceRoot) {
        return keeper.release(bee, runner, workspaceRoot).thenCompose(releasedBee -> {
            BeeState previousState = BeeState.HIBERNATING;
            BeeEntity entity = beeRepository.findById(bee.id()).orElseThrow();
            entity.setState(BeeState.BUZZING);
            entity.setProcessId(releasedBee.processId());
            entity.setStartedAt(releasedBee.startedAt());
            beeRepository.save(entity);

            publishAfterCommit(BeeStateChangedEvent.of(
                bee.id(), bee.groveId(), previousState, BeeState.BUZZING));

            return CompletableFuture.completedFuture(releasedBee);
        });
    }

    private void updateBeeState(UUID beeId, BeeState newState, BeeState previousState) {
        try {
            BeeEntity entity = beeRepository.findById(beeId).orElseThrow();
            entity.setState(newState);
            beeRepository.save(entity);
            publishAfterCommit(BeeStateChangedEvent.of(
                beeId, entity.getGroveId(), previousState, newState));
        } catch (Exception e) {
            log.error("Failed to update bee state for bee {}", beeId, e);
        }
    }

    /**
     * Publishes an event so no listener can run before the write that caused it has committed:
     * deferred when a transaction is in progress, published immediately when there is none.
     * <p>
     * Safe to call from any phase, including from inside another {@code afterCommit} callback.
     * Spring snapshots synchronizations before invoking {@code afterCommit}, so one registered
     * during that phase would never receive {@code afterCommit} -- it receives
     * {@code afterCompletion} instead, which is why both are implemented and guarded.
     * <p>
     * Delivery is best-effort: a throwing listener is logged, never propagated, so a failed
     * notification cannot invalidate an already-committed write.
     */
    void publishAfterCommit(Object event) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                private final AtomicBoolean published = new AtomicBoolean();

                @Override
                public void afterCommit() {
                    publishOnce(event, published);
                }

                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_COMMITTED) {
                        publishOnce(event, published);
                    }
                }
            });
            return;
        }
        publishOnce(event, new AtomicBoolean());
    }

    private void publishOnce(Object event, AtomicBoolean published) {
        if (!published.compareAndSet(false, true)) {
            return;
        }
        try {
            eventPublisher.publishEvent(event);
        } catch (RuntimeException e) {
            log.error("Failed to publish bee event {}", event, e);
        }
    }

    private static boolean isReachable(GroveEntity groveEntity) {
        return groveEntity.getState() == GroveState.FLOURISHING
            && groveEntity.plot().state() == PlotState.ROOTED;
    }

    /**
     * A container grove's workspace, read from its fruit row inside the transaction so a grove
     * without one is refused before anything changes; null for a VM plot, whose workspace comes
     * from its provider after commit.
     */
    private String containerWorkspaceFor(GroveEntity groveEntity) {
        return switch (groveEntity.plot()) {
            case VmPlot vm -> null;
            case ContainerPlot container -> fruitRepository.findByGroveId(groveEntity.getId()).stream()
                .findFirst()
                .map(FruitEntity::toModel)
                .map(Fruit::workspaceFolder)
                .orElseThrow(() -> new IllegalStateException("container grove has no fruit workspace yet"));
        };
    }

    private String workspaceRootFor(Plot plot, String containerWorkspace) {
        return switch (plot) {
            case VmPlot vm -> registry.provider(vm.providerId()).workspacePath(vm);
            case ContainerPlot container -> containerWorkspace;
        };
    }

    private CommandRunner commandRunnerFor(Plot plot) {
        GroveProvider provider = registry.provider(plot.providerId());
        return provider.vine(plot).commands();
    }
}
