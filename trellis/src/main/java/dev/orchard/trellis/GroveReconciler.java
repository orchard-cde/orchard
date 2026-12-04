package dev.orchard.trellis;

import dev.orchard.api.event.GroveStateChangedEvent;
import dev.orchard.api.event.ProviderInstanceChanged;
import dev.orchard.core.model.GroveState;
import dev.orchard.core.model.Plot;
import dev.orchard.core.model.PlotState;
import dev.orchard.nursery.GroveProvider;
import dev.orchard.nursery.ProviderInstanceRegistry;
import dev.orchard.roots.entity.GroveEntity;
import dev.orchard.roots.repository.GroveRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class GroveReconciler implements ApplicationRunner, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GroveReconciler.class);

    private static final int DORMANT_TIMEOUT_MULTIPLIER = 6;

    private final GroveRepository groveRepository;
    private final ProviderInstanceRegistry registry;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate transactionTemplate;
    private final Duration inspectTimeout;
    private final ExecutorService executor;
    private final ReentrantLock lock = new ReentrantLock();

    @Autowired
    public GroveReconciler(GroveRepository groveRepository, ProviderInstanceRegistry registry,
                           ApplicationEventPublisher eventPublisher, TransactionTemplate transactionTemplate) {
        this(groveRepository, registry, eventPublisher, transactionTemplate, Duration.ofSeconds(10));
    }

    GroveReconciler(GroveRepository groveRepository, ProviderInstanceRegistry registry,
                    ApplicationEventPublisher eventPublisher, TransactionTemplate transactionTemplate,
                    Duration inspectTimeout) {
        this(groveRepository, registry, eventPublisher, transactionTemplate, inspectTimeout,
            Executors.newVirtualThreadPerTaskExecutor());
    }

    GroveReconciler(GroveRepository groveRepository, ProviderInstanceRegistry registry,
                    ApplicationEventPublisher eventPublisher, TransactionTemplate transactionTemplate,
                    Duration inspectTimeout, ExecutorService executor) {
        this.groveRepository = groveRepository;
        this.registry = registry;
        this.eventPublisher = eventPublisher;
        this.transactionTemplate = transactionTemplate;
        this.inspectTimeout = inspectTimeout;
        this.executor = executor;
    }

    @Override
    public void run(ApplicationArguments args) {
        lock.lock();
        try {
            reconcileAll();
        } finally {
            lock.unlock();
        }
    }

    @EventListener
    public void onProviderInstanceChanged(ProviderInstanceChanged event) {
        UUID instanceId = event.instanceId();
        executor.submit(() -> {
            try {
                reconcileInstance(instanceId);
            } catch (Exception e) {
                log.error("Reconciliation after a change to provider instance '{}' failed", instanceId, e);
            }
        });
    }

    void reconcileInstance(UUID instanceId) {
        lock.lock();
        try {
            List<GroveEntity> groves = new ArrayList<>(groveRepository.findByState(GroveState.FLOURISHING));
            groves.addAll(groveRepository.findByState(GroveState.DORMANT));
            int alive = 0;
            int blighted = 0;
            int total = 0;
            for (GroveEntity grove : groves) {
                Plot plot = grove.plot();
                if (plot == null || !instanceId.equals(plot.providerId())) {
                    continue;
                }
                total++;
                boolean ok = grove.getState() == GroveState.FLOURISHING
                    ? reconcileFlourishing(grove)
                    : reconcileDormant(grove);
                if (ok) {
                    alive++;
                } else {
                    blighted++;
                }
            }
            log.info("Provider instance '{}' reconciliation complete: {} alive, {} blighted (of {} total)",
                    instanceId, alive, blighted, total);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private void reconcileAll() {
        log.info("Starting grove reconciliation...");

        List<GroveEntity> activeGroves = groveRepository.findActiveGroves();
        List<GroveEntity> preparingGroves = groveRepository.findByState(GroveState.PREPARING);
        List<GroveEntity> clearingGroves = groveRepository.findByState(GroveState.CLEARING);
        List<GroveEntity> dormantGroves = groveRepository.findByState(GroveState.DORMANT);

        List<GroveEntity> allGroves = new ArrayList<>(activeGroves);
        allGroves.addAll(preparingGroves);
        allGroves.addAll(clearingGroves);
        allGroves.addAll(dormantGroves);

        if (allGroves.isEmpty()) {
            log.info("No groves require reconciliation");
            return;
        }

        int blighted = 0;
        int orphaned = 0;
        int alive = 0;

        for (GroveEntity grove : allGroves) {
            switch (grove.getState()) {
                case FLOURISHING -> {
                    if (reconcileFlourishing(grove)) {
                        alive++;
                    } else {
                        blighted++;
                    }
                }
                case PREPARING, PLANTING, GROWING -> {
                    GroveState stuck = grove.getState();
                    if (transition(grove, stuck, GroveState.BLIGHTED, null)) {
                        blighted++;
                        log.warn("Grove '{}' [{}] was stuck in {} — marked BLIGHTED",
                                grove.getName(), grove.getId(), stuck);
                    }
                }
                case CLEARING -> {
                    if (transition(grove, GroveState.CLEARING, GroveState.ORPHANED, null)) {
                        orphaned++;
                        log.warn("Grove '{}' [{}] had interrupted teardown and no teardown was "
                            + "re-attempted — marked ORPHANED; operator action required",
                            grove.getName(), grove.getId());
                    }
                }
                case DORMANT -> {
                    if (reconcileDormant(grove)) {
                        alive++;
                    } else {
                        blighted++;
                    }
                }
                default -> log.debug("Grove '{}' [{}] in state {} — skipping",
                        grove.getName(), grove.getId(), grove.getState());
            }
        }

        log.info("Grove reconciliation complete: {} alive, {} blighted, {} orphaned "
                + "(of {} total)", alive, blighted, orphaned, allGroves.size());
    }

    private boolean reconcileFlourishing(GroveEntity grove) {
        Plot inspected = inspect(grove);
        if (inspected != null && inspected.state() == PlotState.ROOTED) {
            log.info("Grove '{}' [{}] is still reachable — leaving FLOURISHING",
                    grove.getName(), grove.getId());
            return true;
        }
        boolean poweredOff = inspected != null && inspected.state() == PlotState.DORMANT;
        Plot plot = poweredOff ? inspected : null;
        if (!transition(grove, GroveState.FLOURISHING, GroveState.BLIGHTED, plot)) {
            return true;
        }
        if (poweredOff) {
            log.warn("Grove '{}' [{}] plot was powered off outside Orchard — marked BLIGHTED "
                    + "with a DORMANT plot; start can resume it",
                    grove.getName(), grove.getId());
        } else {
            log.warn("Grove '{}' [{}] is unreachable — marked BLIGHTED",
                    grove.getName(), grove.getId());
        }
        return false;
    }

    private boolean reconcileDormant(GroveEntity grove) {
        UUID providerId = null;
        try {
            Plot plot = grove.plot();
            providerId = plot.providerId();
            GroveProvider provider = registry.provider(providerId);
            Plot inspected = provider.inspect(plot)
                .orTimeout(inspectTimeout.toMillis(), TimeUnit.MILLISECONDS).join();
            Plot dormant = inspected;
            if (inspected.state() == PlotState.ROOTED || inspected.state() == PlotState.WILTING) {
                if (!stillInState(grove)) {
                    log.info("Grove '{}' [{}] is no longer {} — leaving it alone",
                            grove.getName(), grove.getId(), grove.getState());
                    return true;
                }
                dormant = provider.dormant(inspected)
                    .orTimeout(inspectTimeout.toMillis() * DORMANT_TIMEOUT_MULTIPLIER, TimeUnit.MILLISECONDS).join();
            }
            if (dormant.state() != PlotState.DORMANT) {
                throw new IllegalStateException("plot is " + dormant.state() + ", expected DORMANT");
            }
            if (transition(grove, GroveState.DORMANT, GroveState.DORMANT, dormant)) {
                log.info("Grove '{}' [{}] is DORMANT with a DORMANT plot", grove.getName(), grove.getId());
            }
            return true;
        } catch (Exception e) {
            log.error("Grove '{}' [{}] dormant reconciliation failed (provider '{}') — marking BLIGHTED",
                    grove.getName(), grove.getId(), providerId, e);
            transition(grove, GroveState.DORMANT, GroveState.BLIGHTED, null);
            return false;
        }
    }

    private boolean stillInState(GroveEntity snapshot) {
        return groveRepository.findById(snapshot.getId())
            .map(GroveEntity::getState)
            .filter(snapshot.getState()::equals)
            .isPresent();
    }

    private boolean transition(GroveEntity grove, GroveState expected, GroveState next, Plot newPlot) {
        String plotJson = newPlot == null ? grove.getPlotJson() : GroveEntity.serializePlot(newPlot);
        Integer rows = transactionTemplate.execute(status ->
            groveRepository.transitionIfState(grove.getId(), expected, next, plotJson));
        if (rows == null) {
            rows = 0;
        }
        if (rows != 1) {
            log.info("Grove '{}' [{}] is no longer {} — leaving it alone",
                    grove.getName(), grove.getId(), expected);
            return false;
        }
        grove.setState(next);
        if (newPlot != null) {
            grove.setPlot(newPlot);
        }
        if (expected != next) {
            eventPublisher.publishEvent(GroveStateChangedEvent.of(
                grove.getId(), grove.getCultivatorId(), grove.getName(), expected, next));
        }
        return true;
    }

    private Plot inspect(GroveEntity grove) {
        UUID providerId = null;
        try {
            Plot plot = grove.plot();
            providerId = plot.providerId();
            return registry.provider(providerId).inspect(plot)
                .orTimeout(inspectTimeout.toMillis(), TimeUnit.MILLISECONDS).join();
        } catch (Exception e) {
            log.error("Grove '{}' [{}] liveness inspection failed (provider '{}') — treating as unreachable",
                    grove.getName(), grove.getId(), providerId, e);
            return null;
        }
    }
}
