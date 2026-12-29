package io.quarkiverse.mybatis.runtime;

import java.lang.reflect.Field;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.transaction.RollbackException;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.SystemException;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;

import org.apache.ibatis.cache.Cache;
import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.cursor.Cursor;
import org.apache.ibatis.executor.CachingExecutor;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.InterceptorChain;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.managed.ManagedTransaction;
import org.apache.ibatis.transaction.managed.ManagedTransactionFactory;
import org.jboss.logging.Logger;

/**
 * A MyBatis session can commit or close before JTA decides the outcome of its JDBC writes.
 * Keep the session's local cache, but bypass the second-level cache throughout JTA.
 */
final class JtaCacheInterceptor implements Interceptor {
    private static final Logger LOG = Logger.getLogger(JtaCacheInterceptor.class);
    private final TransactionManager manager;
    private final Set<Cache> failedClears = ConcurrentHashMap.newKeySet();

    private JtaCacheInterceptor(TransactionManager manager) {
        this.manager = manager;
    }

    static void register(SqlSessionFactory factory, TransactionManager manager) {
        Configuration configuration;
        try {
            configuration = factory.getConfiguration();
        } catch (UnsupportedOperationException ignored) {
            // Some forwarding factories expose only openSession().
            return;
        }
        if (configuration == null || configuration.getEnvironment() == null
                || !(configuration.getEnvironment().getTransactionFactory() instanceof ManagedTransactionFactory)) {
            return;
        }
        synchronized (configuration) {
            List<Interceptor> plugins = configuration.getInterceptors();
            if (plugins.isEmpty()) {
                configuration.addInterceptor(new JtaCacheInterceptor(manager));
            } else if (!(plugins.get(0) instanceof JtaCacheInterceptor)) {
                prepend(configuration, new JtaCacheInterceptor(manager));
            }
        }
    }

    // MyBatis wraps in registration order and only exposes an unmodifiable list. Insert before
    // existing plugins so they wrap the JTA-aware executor in their original order.
    @SuppressWarnings("unchecked")
    private static void prepend(Configuration configuration, Interceptor plugin) {
        try {
            Field chain = Configuration.class.getDeclaredField("interceptorChain");
            Field plugins = InterceptorChain.class.getDeclaredField("interceptors");
            chain.setAccessible(true);
            plugins.setAccessible(true);
            ((List<Interceptor>) plugins.get(chain.get(configuration))).add(0, plugin);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot install the JTA cache interceptor before MyBatis plugins", e);
        }
    }

    @Override
    public Object plugin(Object target) {
        // Subclasses coordinate their own caches with JTA. Unwrapping them would discard their overrides.
        if (target == null || target.getClass() != CachingExecutor.class) {
            return target;
        }
        // CachingExecutor has no public accessor for the original executor. Its constructor sets the
        // executor wrapper used for nested selects, so those queries follow the same cache policy.
        Executor delegate = (Executor) SystemMetaObject.forObject(target).getValue("delegate");
        return new JtaCachingExecutor(delegate);
    }

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        return invocation.proceed();
    }

    private void clearCache(Cache cache) {
        // Serialize the clear and its outcome so a concurrent success cannot hide a later failure.
        synchronized (cache) {
            try {
                cache.clear();
                failedClears.remove(cache);
            } catch (RuntimeException e) {
                if (failedClears.add(cache)) {
                    LOG.warnf(e, "Bypassing MyBatis cache %s until it can be cleared", cache.getId());
                }
            }
        }
    }

    private Synchronization invalidateOnCompletion(Cache cache, boolean independent) {
        return new Synchronization() {
            @Override
            public void beforeCompletion() {
            }

            @Override
            public void afterCompletion(int status) {
                // A rollback only rules out changes made on an enlisted connection.
                if (independent || status != Status.STATUS_ROLLEDBACK) {
                    clearCache(cache);
                }
            }
        };
    }

    private final class JtaCachingExecutor extends CachingExecutor {
        private final Executor delegate;
        private final Set<Cache> invalidations = new HashSet<>();
        private Transaction owner;
        private boolean independent;

        JtaCachingExecutor(Executor delegate) {
            super(delegate);
            this.delegate = delegate;
        }

        @Override
        public <E> List<E> query(MappedStatement ms, Object parameter, RowBounds bounds, ResultHandler handler,
                CacheKey key, BoundSql sql) throws SQLException {
            return bypassCache(ms) ? delegate.query(ms, parameter, bounds, handler, key, sql)
                    : super.query(ms, parameter, bounds, handler, key, sql);
        }

        @Override
        public <E> Cursor<E> queryCursor(MappedStatement ms, Object parameter, RowBounds bounds) throws SQLException {
            return bypassCache(ms) ? delegate.queryCursor(ms, parameter, bounds)
                    : super.queryCursor(ms, parameter, bounds);
        }

        @Override
        public int update(MappedStatement ms, Object parameter) throws SQLException {
            return bypassCache(ms) ? delegate.update(ms, parameter) : super.update(ms, parameter);
        }

        @Override
        public void commit(boolean required) throws SQLException {
            try {
                super.commit(required);
            } finally {
                clearIndependentCaches();
            }
        }

        @Override
        public void rollback(boolean required) throws SQLException {
            try {
                super.rollback(required);
            } finally {
                clearIndependentCaches();
            }
        }

        @Override
        public void close(boolean forceRollback) {
            try {
                super.close(forceRollback);
            } finally {
                clearIndependentCaches();
            }
        }

        private void clearIndependentCaches() {
            // An independent connection may have committed part of a batch before a failure or rollback.
            if (independent) {
                invalidations.forEach(JtaCacheInterceptor.this::clearCache);
            }
        }

        private boolean independentConnection() throws SQLException {
            // ManagedTransaction constructed by openSession(connection) has no factory data source.
            // The caller controls its commit, even with auto-commit disabled.
            var jdbc = delegate.getTransaction();
            return !(jdbc instanceof ManagedTransaction)
                    || SystemMetaObject.forObject(jdbc).getValue("dataSource") == null
                    || jdbc.getConnection().getAutoCommit();
        }

        private boolean bypassCache(MappedStatement ms) throws SQLException {
            Cache cache = ms.getCache();
            if (cache == null && owner == null) {
                return false;
            }
            try {
                Transaction current = manager.getTransaction();
                int status = current == null ? Status.STATUS_NO_TRANSACTION : current.getStatus();
                Transaction tx = TransactionalSqlSession.isActive(status) ? current : null;
                // A manual session can still hold uncommitted JDBC and local cache results after suspension.
                if (owner != null && !owner.equals(tx)) {
                    throw new SQLException("Cannot reuse a MyBatis session across JTA transactions");
                }
                // Narayana can still expose the committed transaction in afterCompletion.
                // Another callback may read before our cache invalidation runs.
                if (tx == null && status != Status.STATUS_COMMITTED && (cache == null || !failedClears.contains(cache))) {
                    return false;
                }
                owner = tx;
                if (cache == null || !ms.isFlushCacheRequired() || invalidations.contains(cache)) {
                    return true;
                }
                if (invalidations.isEmpty()) {
                    independent = tx == null || independentConnection();
                }
                // Register before execution: JDBC may succeed even if a plugin or key generator then fails.
                if (tx != null && tx.getStatus() == Status.STATUS_ACTIVE) {
                    TransactionalSqlSession.registerSynchronization(tx, invalidateOnCompletion(cache, independent));
                }
                invalidations.add(cache);
                return true;
            } catch (SystemException | RollbackException e) {
                throw new SQLException("Cannot coordinate the MyBatis cache with JTA", e);
            }
        }
    }
}
