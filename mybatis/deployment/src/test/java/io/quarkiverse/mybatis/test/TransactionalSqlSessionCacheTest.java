package io.quarkiverse.mybatis.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.inject.Inject;
import jakarta.transaction.Synchronization;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.TransactionSynchronizationRegistry;

import org.apache.ibatis.annotations.CacheNamespace;
import org.apache.ibatis.annotations.CacheNamespaceRef;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.One;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.cache.Cache;
import org.apache.ibatis.cache.impl.PerpetualCache;
import org.apache.ibatis.exceptions.PersistenceException;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.agroal.api.AgroalDataSource;
import io.quarkiverse.mybatis.runtime.TransactionalSqlSession;
import io.quarkus.test.QuarkusExtensionTest;

public class TransactionalSqlSessionCacheTest {
    private static final String URL = "jdbc:h2:mem:cache;DB_CLOSE_DELAY=-1";

    @RegisterExtension
    static final QuarkusExtensionTest extension = new QuarkusExtensionTest()
            .setArchiveProducer(
                    () -> ShrinkWrap.create(JavaArchive.class).addClasses(Accounts.class, Writer.class, Account.class,
                            Summary.class, UpdatePlugin.class))
            .overrideConfigKey("quarkus.datasource.db-kind", "h2")
            .overrideConfigKey("quarkus.datasource.jdbc.url", URL)
            .overrideConfigKey("quarkus.datasource.username", "sa")
            .overrideConfigKey("quarkus.datasource.jdbc.max-size", "2");

    public static class Account {
        public int amount;
    }

    public static class Summary {
        public Account account;
    }

    @Mapper
    @CacheNamespace(readWrite = false)
    public interface Accounts {
        @Select("SELECT amount FROM accounts WHERE id = 1")
        Account read();

        @Select("SELECT amount FROM accounts WHERE id = 1")
        @Options(useCache = false)
        Account local();

        @Select("SELECT id FROM accounts WHERE id = 1")
        @Options(useCache = false)
        @Results(@Result(column = "id", property = "account", one = @One(select = "read")))
        Summary summary();

        @Update("UPDATE accounts SET amount = #{amount} WHERE id = 1")
        int update(int amount);

        @Insert("INSERT INTO accounts (id, amount) VALUES (1, 300)")
        void insertDuplicate();

        @Select(value = "SELECT amount FROM FINAL TABLE (UPDATE accounts SET amount = 200 WHERE id = 1)", affectData = true)
        @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
        int updateReturning();

        @Select("SELECT amount FROM accounts WHERE id = 1")
        @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
        int refresh();
    }

    @Mapper
    @CacheNamespaceRef(Accounts.class)
    public interface Writer {
        @Update("UPDATE accounts SET amount = #{amount} WHERE id = 1")
        void update(int amount);
    }

    @Inject
    AgroalDataSource dataSource;
    @Inject
    TransactionManager transactions;
    @Inject
    TransactionSynchronizationRegistry registry;
    @Inject
    SqlSessionFactory factory;
    @Inject
    Accounts accounts;

    private Cache cache;

    @BeforeEach
    void reset() throws Exception {
        cache = factory.getConfiguration().getCache(Accounts.class.getName());
        cache.clear();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS accounts (id INT PRIMARY KEY, amount INT)");
            statement.executeUpdate("MERGE INTO accounts KEY(id) VALUES (1, 100)");
        }
    }

    @AfterEach
    void cleanup() throws Exception {
        if (transactions.getTransaction() != null) {
            transactions.rollback();
        }
    }

    @Test
    void uncommittedAndRolledBackValuesNeverReachOtherReaders() throws Exception {
        Account cached = accounts.read();
        assertSame(cached, accounts.read());
        transactions.begin();
        assertNotSame(cached, accounts.read());
        accounts.update(200);
        assertEquals(200, accounts.read().amount);
        assertEquals(200, accounts.summary().account.amount, "nested selects must also bypass the warm cache");
        Transaction writer = transactions.suspend();
        try {
            assertSame(cached, accounts.read());
            assertEquals(100, accounts.read().amount);
        } finally {
            transactions.resume(writer);
        }
        transactions.rollback();
        assertSame(cached, accounts.read());
    }

    @Test
    void manualSessionKeepsOnlyLocalResultsDuringJta() throws Exception {
        transactions.begin();
        try (SqlSession session = factory.openSession()) {
            Accounts mapper = session.getMapper(Accounts.class);
            assertSame(mapper.read(), mapper.read());
            session.commit();
            assertEquals(100, mapper.read().amount);
        }
        assertEquals(0, cache.getSize());
        transactions.commit();
        assertEquals(0, cache.getSize());
    }

    @Test
    void suspendedSessionCannotPublishItsLocalCache() throws Exception {
        transactions.begin();
        try (SqlSession session = factory.openSession()) {
            Accounts mapper = session.getMapper(Accounts.class);
            mapper.update(200);
            assertEquals(200, mapper.read().amount);
            Transaction writer = transactions.suspend();
            try {
                assertThrows(PersistenceException.class, mapper::read);
                assertEquals(100, accounts.read().amount);
            } finally {
                transactions.resume(writer);
            }
        }
        transactions.rollback();
        assertEquals(100, accounts.read().amount);
    }

    @Test
    void committedBatchClearsTheReferencedCacheEvenAfterSessionRollback() throws Exception {
        assertEquals(100, accounts.read().amount);
        transactions.begin();
        try (SqlSession session = factory.openSession(ExecutorType.BATCH)) {
            session.getMapper(Writer.class).update(200);
            session.flushStatements();
            session.rollback(true); // MANAGED cannot undo the JDBC write.
        }
        assertEquals(1, cache.getSize());
        transactions.commit();
        assertEquals(0, cache.getSize());
        assertEquals(200, accounts.read().amount);
    }

    @Test
    void clearOnSelectFollowsJtaCompletion() throws Exception {
        Account cached = accounts.read();
        transactions.begin();
        accounts.refresh();
        transactions.rollback();
        assertSame(cached, accounts.read());
        transactions.begin();
        accounts.refresh();
        assertEquals(1, cache.getSize());
        transactions.commit();
        assertEquals(0, cache.getSize());
    }

    @Test
    void commitClearsAValueCachedWhileTheWriterWasSuspended() throws Exception {
        transactions.begin();
        accounts.update(200);
        Transaction writer = transactions.suspend();
        try {
            assertEquals(100, accounts.read().amount);
            assertEquals(1, cache.getSize());
        } finally {
            transactions.resume(writer);
        }
        transactions.commit();
        assertEquals(0, cache.getSize());
        assertEquals(200, accounts.read().amount);
    }

    @Test
    void anotherTransactionDoesNotChangeLocalCacheKeys() throws Exception {
        transactions.begin();
        try (SqlSession reader = factory.openSession()) {
            Accounts mapper = reader.getMapper(Accounts.class);
            Account original = mapper.local();
            Transaction outer = transactions.suspend();
            try {
                transactions.begin();
                accounts.update(200);
                transactions.commit();
            } finally {
                transactions.resume(outer);
            }
            assertSame(original, mapper.local());
            reader.clearCache();
            assertEquals(200, mapper.local().amount);
        }
        transactions.rollback();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void jtaRollbackCannotUndoAnIndependentCommit(boolean autoCommit) throws Exception {
        assertEquals(100, accounts.read().amount);
        transactions.begin();
        try (Connection connection = DriverManager.getConnection(URL, "sa", "")) {
            connection.setAutoCommit(autoCommit);
            try (SqlSession session = factory.openSession(connection)) {
                session.getMapper(Accounts.class).update(200);
                session.commit();
                Transaction outer = transactions.suspend();
                try {
                    // A reader can refill the old value between MyBatis commit and an independent JDBC commit.
                    assertEquals(autoCommit ? 200 : 100, accounts.read().amount);
                } finally {
                    transactions.resume(outer);
                }
                if (!autoCommit) {
                    connection.commit();
                }
            }
            if (!autoCommit) {
                assertEquals(0, cache.getSize(), "closing the session must discard the value cached before JDBC commit");
            }
        }
        transactions.rollback();
        assertEquals(200, accounts.read().amount);
    }

    @ParameterizedTest(name = "flushOnCommit={0}")
    @ValueSource(booleans = { true, false })
    void partialBatchOnIndependentConnectionClearsCacheBeforeClose(boolean flushOnCommit) throws Exception {
        assertEquals(100, accounts.read().amount);
        transactions.begin();
        try (Connection connection = DriverManager.getConnection(URL, "sa", "");
                SqlSession session = factory.openSession(ExecutorType.BATCH, connection)) {
            assertTrue(connection.getAutoCommit());
            Accounts mapper = session.getMapper(Accounts.class);
            mapper.update(200);
            mapper.insertDuplicate();
            if (flushOnCommit) {
                assertThrows(PersistenceException.class, session::commit);
            } else {
                assertThrows(PersistenceException.class, session::flushStatements);
                session.rollback(true);
            }

            Transaction outer = transactions.suspend();
            try {
                assertEquals(200, accounts.local().amount, "the first update was auto-committed");
                assertEquals(200, accounts.read().amount, "the session is still open");
            } finally {
                transactions.resume(outer);
            }
        }
        transactions.rollback();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void independentReturningClearsTheCacheBeforeJtaCompletion(boolean rollbackOnly) throws Exception {
        assertEquals(100, accounts.read().amount);
        transactions.begin();
        if (rollbackOnly) {
            transactions.setRollbackOnly();
        }
        try (Connection connection = DriverManager.getConnection(URL, "sa", "");
                SqlSession session = factory.openSession(connection)) {
            assertTrue(connection.getAutoCommit());
            assertEquals(200, session.getMapper(Accounts.class).updateReturning());
            session.commit();
            assertEquals(0, cache.getSize());
        }
        Transaction outer = transactions.suspend();
        try {
            assertEquals(200, accounts.read().amount);
        } finally {
            transactions.resume(outer);
        }
        transactions.rollback();
        assertEquals(200, accounts.read().amount);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void firstWriteInInterposedBeforeCompletion(boolean manual) throws Exception {
        assertEquals(100, accounts.read().amount);
        transactions.begin();
        registry.registerInterposedSynchronization(new Synchronization() {
            @Override
            public void beforeCompletion() {
                if (manual) {
                    try (SqlSession session = factory.openSession()) {
                        session.getMapper(Accounts.class).update(200);
                        session.commit();
                    }
                } else {
                    accounts.update(200);
                }
                assertEquals(1, cache.getSize());
            }

            @Override
            public void afterCompletion(int status) {
            }
        });
        transactions.commit();
        assertEquals(0, cache.getSize());
        assertEquals(200, accounts.read().amount);
    }

    @ParameterizedTest(name = "interposed={0}, registerBeforeWrite={1}")
    @CsvSource({ "false, false", "false, true", "true, false", "true, true" })
    void afterCompletionReadsTheCommittedValueRegardlessOfCallbackOrder(boolean interposed, boolean registerBeforeWrite)
            throws Exception {
        assertEquals(100, accounts.read().amount);
        AtomicInteger observed = new AtomicInteger();
        Synchronization reader = new Synchronization() {
            @Override
            public void beforeCompletion() {
            }

            @Override
            public void afterCompletion(int status) {
                observed.set(accounts.read().amount);
            }
        };
        transactions.begin();
        if (!registerBeforeWrite) {
            accounts.update(200);
        }
        if (interposed) {
            registry.registerInterposedSynchronization(reader);
        } else {
            transactions.getTransaction().registerSynchronization(reader);
        }
        if (registerBeforeWrite) {
            accounts.update(200);
        }
        transactions.commit();
        assertEquals(200, observed.get());
        assertEquals(0, cache.getSize(), "the callback must not repopulate the shared cache");
        assertEquals(200, accounts.read().amount);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void afterCompletionWritesOutsideTheFinishedTransaction(boolean commit) throws Exception {
        assertEquals(100, accounts.read().amount);
        transactions.begin();
        transactions.getTransaction().registerSynchronization(new Synchronization() {
            @Override
            public void beforeCompletion() {
            }

            @Override
            public void afterCompletion(int status) {
                if (commit) {
                    accounts.update(200);
                } else {
                    // Agroal rejects enlisted connections in a rolled-back transaction.
                    try (Connection connection = DriverManager.getConnection(URL, "sa", "");
                            SqlSession session = factory.openSession(connection)) {
                        session.getMapper(Accounts.class).update(200);
                        session.commit();
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        });
        if (commit) {
            transactions.commit();
        } else {
            transactions.rollback();
        }
        assertEquals(200, accounts.read().amount);
    }

    public static class FailingCache extends PerpetualCache {
        private boolean failOnce = true;

        public FailingCache(String id) {
            super(id);
        }

        @Override
        public void clear() {
            if (failOnce) {
                failOnce = false;
                throw new IllegalStateException("Cache unavailable");
            }
            super.clear();
        }
    }

    @CacheNamespace(implementation = FailingCache.class)
    public interface FailingAccounts {
        @Select("SELECT amount FROM accounts WHERE id = 1")
        int read();

        @Update("UPDATE accounts SET amount = 200 WHERE id = 1")
        void update();
    }

    @Test
    void failedInvalidationBypassesTheCacheUntilTheNextSuccessfulClear() throws Exception {
        Configuration config = new Configuration(factory.getConfiguration().getEnvironment());
        config.addMapper(FailingAccounts.class);
        SqlSessionFactory sessions = new SqlSessionFactoryBuilder().build(config);
        FailingAccounts mapper = new TransactionalSqlSession(sessions, transactions).getMapper(FailingAccounts.class);
        Cache shared = config.getCache(FailingAccounts.class.getName());
        assertEquals(100, mapper.read());
        assertEquals(1, shared.getSize());
        transactions.begin();
        mapper.update();
        transactions.commit();
        assertEquals(200, mapper.read());
        mapper.update();
        assertEquals(0, shared.getSize());
        assertEquals(200, mapper.read());
        assertEquals(1, shared.getSize());
    }

    @Intercepts(@Signature(type = Executor.class, method = "update", args = { MappedStatement.class, Object.class }))
    public static class UpdatePlugin implements Interceptor {
        boolean called;

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            called = true;
            return invocation.proceed();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void programmaticFactoryNeverPublishesRolledBackResults(boolean pluginFirst) throws Exception {
        Configuration config = new Configuration(factory.getConfiguration().getEnvironment());
        config.addMapper(Accounts.class);
        UpdatePlugin plugin = new UpdatePlugin();
        if (pluginFirst) {
            config.addInterceptor(plugin);
        }
        SqlSessionFactory sessions = new SqlSessionFactoryBuilder().build(config);
        Accounts mapper = new TransactionalSqlSession(sessions, transactions).getMapper(Accounts.class);
        if (!pluginFirst) {
            config.addInterceptor(plugin);
        }
        transactions.begin();
        mapper.update(200);
        assertTrue(plugin.called);
        assertEquals(200, mapper.read().amount);
        transactions.rollback();
        assertEquals(100, mapper.read().amount);
    }
}
