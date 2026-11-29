package net.microfalx.store.core;

import net.microfalx.lang.*;
import net.microfalx.lang.annotation.Provider;
import net.microfalx.lang.annotation.SizeOf;
import net.microfalx.resource.Resource;
import net.microfalx.service.api.Logger;
import net.microfalx.store.api.Store;
import net.microfalx.store.api.StoreException;
import net.microfalx.store.api.StoreFactory;
import net.microfalx.store.api.StoreService;
import net.microfalx.threadpool.AbstractRunnable;
import net.microfalx.threadpool.ThreadPool;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static java.util.Collections.unmodifiableCollection;
import static net.microfalx.lang.ArgumentUtils.requireNonNull;
import static net.microfalx.lang.FormatterUtils.formatDuration;
import static net.microfalx.lang.StringUtils.joinNames;
import static net.microfalx.lang.StringUtils.toIdentifier;

/**
 * A service responsible for managing a collection of {@link Store}.
 */
@Provider
public class StoreServiceImpl implements StoreService, Initializable, Releasable {

    private static final net.microfalx.service.api.Logger LOGGER = Logger.get(StoreServiceImpl.class);

    @SizeOf private volatile StoreSettings settings = new StoreSettings();

    private ThreadPool threadPool = ThreadPool.get();

    private StoreFactory<?, ?> storeFactory;
    private volatile Resource directory;
    private final Map<String, Store<?, ?>> stores = new ConcurrentHashMap<>();

    public StoreSettings getSettings() {
        return settings;
    }

    public void setSettings(StoreSettings settings) {
        requireNonNull(settings);
        this.settings = settings;
    }

    public ThreadPool getThreadPool() {
        if (threadPool == null) threadPool = ThreadPool.get();
        return threadPool;
    }

    @Override
    public StoreFactory<?, ?> getStoreFactory() {
        return storeFactory;
    }

    @Override
    public Resource getDirectory() {
        if (directory == null) {
            directory = Resource.directory(JvmUtils.getVariableDirectory("store"));
        }
        return directory;
    }

    @Override
    public void setResource(Resource directory) {
        requireNonNull(directory);
        LOGGER.info("Change storage directory to {}", directory);
        this.directory = directory;
    }

    /**
     * Registers a new store.
     *
     * @param options the options
     */
    @SuppressWarnings("unchecked")
    public <T extends Identifiable<ID>, ID> Store<T, ID> register(Store.Options options) {
        requireNonNull(options);
        Store<T, ID> store = findStore(options.getId());
        if (store != null) return logAlreadyRegistered(store);
        synchronized (stores) {
            store = findStore(options.getId());
            if (store != null) return logAlreadyRegistered(store);
            LOGGER.info("Register store '{}', retention '{}'", options.getName(), formatDuration(options.getRetention()));
            Resource resource = getDirectory().resolve(options.getId(), Resource.Type.DIRECTORY);
            try {
                store = (Store<T, ID>) storeFactory.create(options, resource);
                register(store);
                return store;
            } catch (Exception e) {
                throw new StoreException("Failed to register store '" + options.getName()
                        + "', directory '" + resource.toURI() + "'", e);
            }
        }
    }

    @Override
    public <T extends Identifiable<ID>, ID> Store<T, ID> register(Store<T, ID> store) {
        requireNonNull(store);
        LOGGER.info("Register external store '{}', retention '{}'", store.getName(), formatDuration(store.getOptions().getRetention()));
        stores.putIfAbsent(store.getId(), store);
        if (store instanceof AbstractStore<T, ID> abstractStore) {
            abstractStore.storeService = this;
        }
        return store;
    }

    /**
     * Returns a store with a given identifier.
     *
     * @param id   the store identifier
     * @param <ID> the identifier type
     * @param <T>  the item type
     * @return a non-null instance
     */
    public <T extends Identifiable<ID>, ID> Store<T, ID> getStore(String id) {
        Store<T, ID> store = findStore(id);
        if (store == null) throw new StoreException("A store with identifier '" + id + "' is not registered");
        return store;
    }

    /**
     * Flushes all stores to disk.
     */
    public void flush() {
        LOGGER.info("Flush stores");
        for (Store<?, ?> store : stores.values()) {
            try {
                store.flush();
            } catch (Exception e) {
                LOGGER.atError().setCause(e).log("Failed to flush store '{}'", store.getName());
            }
        }
    }

    /**
     * Returns registered stores.
     *
     * @return a non-null instance
     */
    public Collection<Store<?, ?>> getStores() {
        return unmodifiableCollection(stores.values());
    }

    @Override
    public void initialize(Object... context) {
        initTasks();
        discoverStoreFactory();
    }

    @Override
    public void release() {
        LOGGER.info("Shutdown stores:");
        for (Store<?, ?> store : stores.values()) {
            LOGGER.info(" - {}", store.getName());
            try {
                ((AbstractStore<?, ?>) store).close();
            } catch (Exception e) {
                LOGGER.error("Failed to close store '{}'", store.getName());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private <T extends Identifiable<ID>, ID> Store<T, ID> findStore(String id) {
        requireNonNull(id);
        return (Store<T, ID>) stores.get(toIdentifier(id));
    }

    private void initTasks() {
        threadPool.scheduleAtFixedRate(new MaintenanceTask(), Duration.ofSeconds(5));
        threadPool.scheduleAtFixedRate(new CleanupTask(), Duration.ofHours(1));
    }

    private <T extends Identifiable<ID>, ID> Store<T, ID> logAlreadyRegistered(Store<T, ID> store) {
        Store.Options options = store.getOptions();
        LOGGER.warn("Store '{}' is already registered, retention '{}', directory '{}'",
                options.getName(), formatDuration(options.getRetention()), getDirectory().resolve(options.getId(), Resource.Type.DIRECTORY));
        return store;
    }

    @SuppressWarnings("rawtypes")
    private void discoverStoreFactory() {
        Collection<StoreFactory> storeFactories = ClassUtils.resolveProviderInstances(StoreFactory.class);
        if (storeFactories.isEmpty()) {
            LOGGER.error("Not store factory was detected in the classpath");
        } else {
            storeFactory = storeFactories.iterator().next();
            LOGGER.info("Register store factory {}", ClassUtils.getName(storeFactory));
        }
    }


    class MaintenanceTask extends AbstractRunnable {

        public MaintenanceTask() {
            setName(joinNames("Store", "Maintenance"));
        }

        @Override
        public void run() {
            for (Store<?, ?> store : stores.values()) {
                try {
                    if (store.size(Store.Location.MEMORY) > settings.getMaximumMemorySize()) {
                        store.flush();
                    }
                } catch (Exception e) {
                    LOGGER.error("Failed to flush store '{}'", store.getName());
                }
            }
        }
    }

    class CleanupTask extends AbstractRunnable {

        public CleanupTask() {
            setName(joinNames("Store", "Cleanup"));
        }

        @Override
        public void run() {
            for (Store<?, ?> store : stores.values()) {
                try {
                    store.purge();
                } catch (Exception e) {
                    LOGGER.error("Failed to purge store '{}'", store.getName());
                }
            }
        }
    }
}
