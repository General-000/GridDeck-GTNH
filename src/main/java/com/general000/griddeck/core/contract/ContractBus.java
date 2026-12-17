package com.general000.griddeck.core.contract;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.router.ErrorCodes;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.spi.ContextContractHandler;
import com.general000.griddeck.core.spi.ContractCallContext;
import com.general000.griddeck.core.spi.ContractHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;

/**
 * Decoupled cross-extension contract bus implementing D-P0-3:
 * - Async-first {@link #call(String, String, Object, long)} returning {@link CompletableFuture} with hard timeout
 * - Provider-declared {@link ExecutionMode#MAIN_THREAD} or {@link ExecutionMode#ASYNC}
 * - Fast {@link #callOnMainSync(String, Object)} with main-thread check, ASYNC rejection, and
 *   {@code ThreadLocal<Boolean> inMainSyncCall} nested-call protection
 * - Fires {@code onContractProvided} listener whenever a contract is registered so {@code WAITING_DEP}
 *   extensions automatically re-evaluate and recover
 */
public final class ContractBus {

    private static final class Entry {
        final String key;
        final String ownerExtId;
        final ExecutionMode mode;
        final ContextContractHandler handler;

        Entry(String key, String ownerExtId, ExecutionMode mode, ContextContractHandler handler) {
            this.key = key;
            this.ownerExtId = ownerExtId;
            this.mode = mode;
            this.handler = handler;
        }
    }

    private final Logger log;
    private final CoreConfig config;
    private final CoreScheduler scheduler;
    private final Map<String, Entry> contracts = new ConcurrentHashMap<String, Entry>();
    private final ThreadLocal<Boolean> inMainSyncCall = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private volatile Consumer<String> onContractProvided;
    private volatile CoreScheduler.ExtensionFaultSink faultSink;

    public ContractBus(Logger log, CoreConfig config, CoreScheduler scheduler) {
        this.log = log;
        this.config = config;
        this.scheduler = scheduler;
    }

    public void setOnContractProvided(Consumer<String> listener) {
        this.onContractProvided = listener;
    }

    public void setFaultSink(CoreScheduler.ExtensionFaultSink sink) {
        this.faultSink = sink;
    }

    public void provide(String ownerExtId, String name, int version, ExecutionMode mode, ContractHandler handler) {
        if (handler == null) {
            throw new IllegalArgumentException("Invalid contract registration arguments");
        }
        provideWithContext(ownerExtId, name, version, mode, (callCtx, payload) -> handler.handle(payload));
    }

    public void provideWithContext(String ownerExtId, String name, int version, ExecutionMode mode,
        ContextContractHandler handler) {
        if (name == null || name.trim().isEmpty() || version < 1 || mode == null || handler == null) {
            throw new IllegalArgumentException("Invalid contract registration arguments");
        }
        String key = ownerExtId + "." + name.trim() + ".v" + version;
        contracts.put(key, new Entry(key, ownerExtId, mode, handler));
        Consumer<String> cb = onContractProvided;
        if (cb != null) {
            cb.accept(key);
        }
    }

    public void unregisterAllForExtension(String ownerExtId) {
        Iterator<Map.Entry<String, Entry>> it = contracts.entrySet().iterator();
        while (it.hasNext()) {
            if (ownerExtId.equals(it.next().getValue().ownerExtId)) {
                it.remove();
            }
        }
    }

    public boolean isAvailable(String contractKey) {
        return contractKey != null && contracts.containsKey(contractKey);
    }

    public CompletableFuture<ContractResult> call(String callerExtId, final String contractKey, final Object payload,
        long timeoutMs) {
        final Entry entry = contractKey == null ? null : contracts.get(contractKey);
        if (entry == null) {
            return CompletableFuture.completedFuture(
                ContractResult.error(ErrorCodes.EXTENSION_UNAVAILABLE, "Contract unavailable: " + contractKey));
        }

        final long effectiveTimeout = timeoutMs > 0 ? timeoutMs : config.defaultContractTimeoutMs;
        final CompletableFuture<ContractResult> resultFuture = new CompletableFuture<ContractResult>();

        final ScheduledFuture<?> timeoutTask = scheduler.getAsyncPool().schedule(new Runnable() {
            @Override
            public void run() {
                if (!resultFuture.isDone()) {
                    resultFuture.complete(
                        ContractResult.error(
                            ErrorCodes.TIMEOUT,
                            "Contract '" + contractKey + "' timed out after " + effectiveTimeout + "ms"));
                }
            }
        }, effectiveTimeout, TimeUnit.MILLISECONDS);

        resultFuture.whenComplete((r, ex) -> timeoutTask.cancel(false));

        final ContractCallContext callCtx = new ContractCallContext(callerExtId, contractKey, false);
        if (entry.mode == ExecutionMode.MAIN_THREAD) {
            scheduler.runOnMainThread(entry.ownerExtId, "contract:" + contractKey, new Callable<CompletableFuture<ContractResult>>() {
                @Override
                public CompletableFuture<ContractResult> call() throws Exception {
                    return entry.handler.handle(callCtx, payload);
                }
            }).whenComplete((innerFuture, err) -> {
                if (err != null) {
                    Throwable cause = unwrap(err);
                    completeWithException(entry, contractKey, cause, resultFuture);
                } else if (innerFuture == null) {
                    resultFuture.complete(ContractResult.ok(null));
                } else {
                    innerFuture.whenComplete((res, innerErr) -> {
                        if (innerErr != null) {
                            completeWithException(entry, contractKey, unwrap(innerErr), resultFuture);
                        } else {
                            resultFuture.complete(res != null ? res : ContractResult.ok(null));
                        }
                    });
                }
            });
        } else {
            scheduler.getAsyncPool().execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        CompletableFuture<ContractResult> inner = entry.handler.handle(callCtx, payload);
                        if (inner == null) {
                            resultFuture.complete(ContractResult.ok(null));
                        } else {
                            inner.whenComplete((res, innerErr) -> {
                                if (innerErr != null) {
                                    completeWithException(entry, contractKey, unwrap(innerErr), resultFuture);
                                } else {
                                    resultFuture.complete(res != null ? res : ContractResult.ok(null));
                                }
                            });
                        }
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                        completeWithException(entry, contractKey, t, resultFuture);
                    }
                }
            });
        }

        return resultFuture;
    }

    public ContractResult callOnMainSync(String contractKey, Object payload) {
        return callOnMainSync("core", contractKey, payload);
    }

    public ContractResult callOnMainSync(String callerExtId, String contractKey, Object payload) {
        if (!scheduler.isOnMainThread()) {
            throw new IllegalStateException("callOnMainSync must be called on the server main thread");
        }
        if (Boolean.TRUE.equals(inMainSyncCall.get())) {
            throw new IllegalStateException("nested callOnMainSync is not allowed");
        }
        Entry entry = contractKey == null ? null : contracts.get(contractKey);
        if (entry == null) {
            return ContractResult.error(ErrorCodes.EXTENSION_UNAVAILABLE, "Contract unavailable: " + contractKey);
        }
        if (entry.mode != ExecutionMode.MAIN_THREAD) {
            throw new IllegalStateException(
                "callOnMainSync cannot invoke ASYNC contract '" + contractKey + "' (deadlock prevention)");
        }

        inMainSyncCall.set(Boolean.TRUE);
        long start = System.nanoTime();
        try {
            ContractCallContext callCtx = new ContractCallContext(callerExtId, contractKey, true);
            CompletableFuture<ContractResult> future = entry.handler.handle(callCtx, payload);
            if (future == null) {
                return ContractResult.ok(null);
            }
            if (!future.isDone()) {
                throw new IllegalStateException(
                    "MAIN_THREAD contract '" + contractKey + "' returned an incomplete CompletableFuture in callOnMainSync");
            }
            ContractResult res = future.getNow(ContractResult.ok(null));
            return res != null ? res : ContractResult.ok(null);
        } catch (IllegalStateException ise) {
            throw ise;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            CoreScheduler.ExtensionFaultSink sink = faultSink;
            if (sink != null) {
                sink.onExtensionException(entry.ownerExtId, "contract-sync:" + contractKey, t);
            }
            return ContractResult.error(ErrorCodes.INTERNAL_ERROR, t.getMessage());
        } finally {
            inMainSyncCall.set(Boolean.FALSE);
            long elapsed = System.nanoTime() - start;
            CoreScheduler.ExtensionFaultSink sink = faultSink;
            if (sink != null && elapsed > CoreScheduler.WATCHDOG_THRESHOLD_NS) {
                sink.onExtensionWatchdogSlow(entry.ownerExtId, "contract-sync:" + contractKey, elapsed / 1_000_000.0D);
            }
        }
    }

    public ContractRegistry scoped(final String extId) {
        return new ContractRegistry() {
            @Override
            public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {
                ContractBus.this.provide(extId, name, version, mode, handler);
            }

            @Override
            public void provideWithContext(String name, int version, ExecutionMode mode, ContextContractHandler handler) {
                ContractBus.this.provideWithContext(extId, name, version, mode, handler);
            }

            @Override
            public boolean isAvailable(String contractKey) {
                return ContractBus.this.isAvailable(contractKey);
            }

            @Override
            public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                return ContractBus.this.call(extId, contractKey, payload, timeoutMs);
            }

            @Override
            public ContractResult callOnMainSync(String contractKey, Object payload) {
                return ContractBus.this.callOnMainSync(extId, contractKey, payload);
            }
        };
    }

    private void completeWithException(Entry entry, String contractKey, Throwable t,
        CompletableFuture<ContractResult> resultFuture) {
        CoreScheduler.ExtensionFaultSink sink = faultSink;
        if (sink != null) {
            sink.onExtensionException(entry.ownerExtId, "contract:" + contractKey, t);
        } else {
            log.warn("Contract '" + contractKey + "' failed", t);
        }
        resultFuture.complete(ContractResult.error(ErrorCodes.INTERNAL_ERROR, t.getMessage()));
    }

    private static Throwable unwrap(Throwable t) {
        if (t instanceof java.util.concurrent.CompletionException && t.getCause() != null) {
            return t.getCause();
        }
        return t;
    }
}
