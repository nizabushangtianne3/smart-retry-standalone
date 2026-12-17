package com.smart.retry.mybatis;

import org.apache.ibatis.cursor.Cursor;
import org.apache.ibatis.executor.parameter.ParameterHandler;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class H2DialectSqlPluginTest {

    private static final String REWRITTEN = "DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)";

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "oracle  ; and gmt_modified < SYSDATE - (? / 86400) ; and gmt_modified < DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)",
            "oracle  ; and gmt_modified < SYSDATE - (?/86400) ; and gmt_modified < DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)",
            "postgresql ; and gmt_modified < CURRENT_TIMESTAMP - make_interval(secs => ?) ; and gmt_modified < DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)",
            "postgresql ; and last_heartbeat < NOW() - (?::text || ' seconds')::interval ; and last_heartbeat < DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)",
            "postgresql ; and gmt_modified < NOW() - INTERVAL ? SECOND ; and gmt_modified < DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)",
            "mysql   ; and gmt_modified < DATE_SUB(CURRENT_TIMESTAMP, INTERVAL ? SECOND) ; and gmt_modified < DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)",
            "mysql   ; and gmt_modified < DATE_SUB(NOW(), INTERVAL ? MINUTE) ; and gmt_modified < DATEADD('MINUTE', -1 * ?, CURRENT_TIMESTAMP)",
            "mysql   ; and gmt_modified < DATE_SUB(#{clockColumn}, INTERVAL ? HOUR) ; and gmt_modified < DATEADD('HOUR', -1 * ?, #{clockColumn})"
    })
    void clockSubtractionIsRewrittenToSecondGranularity(String database, String bindable, String expected) throws Throwable {
        assertEquals(expected, rewrite(bindable),
                database + " 的时钟减法必须改写为秒粒度，否则 H2 会按整型或特定模式求值：" + bindable);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "AND gmt_modified < SYSDATE - (? / 86400)",
            "AND gmt_modified < CURRENT_TIMESTAMP - make_interval(secs => ?)",
            "AND gmt_modified < DATE_SUB(CURRENT_TIMESTAMP, INTERVAL ? SECOND)",
            "AND last_heartbeat < NOW() - (?::text || ' seconds')::interval",
            "AND gmt_modified < DATE_SUB(?, INTERVAL ? HOUR)"
    })
    void rewriteKeepsPlaceholderCount(String condition) throws Throwable {
        String rewritten = rewrite(condition);
        assertEquals(countPlaceholders(condition), countPlaceholders(rewritten),
                "改写前后占位符数量必须一致：" + condition + " -> " + rewritten);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE retry_task SET status = ? WHERE id = ?",
            "SELECT id, task_code FROM retry_task WHERE sharding_key IN (?, ?) ORDER BY id",
            "DELETE FROM retry_task WHERE id = ? AND retry_num = ?",
            "UPDATE retry_task SET next_plan_time = SYSDATE WHERE id = ?",
            "UPDATE retry_task SET gmt_modified = CURRENT_TIMESTAMP WHERE id = ?"
    })
    void statementsWithoutClockSubtractionAreUntouched(String sql) throws Throwable {
        assertEquals(sql, rewrite(sql), "非时钟减法语句不应被改写");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE retry_task SET gmt_modified = SYSDATE, next_plan_time = SYSDATE WHERE id = ?",
            "INSERT INTO retry_task (id, gmt_create) VALUES (?, SYSDATE)"
    })
    void bareClockReferencesAreLeftAlone(String sql) throws Throwable {
        assertEquals(sql, rewrite(sql), "裸时钟表达式不属于本插件的职责");
    }

    private static int countPlaceholders(String sql) {
        int count = 0;
        for (int index = 0; index < sql.length(); index++) {
            if (sql.charAt(index) == '?') {
                count++;
            }
        }
        return count;
    }

    private static String rewrite(String sql) throws Throwable {
        BoundSql boundSql = new BoundSql(new Configuration(), sql, Collections.emptyList(), null);
        RecordingStatementHandler handler = new RecordingStatementHandler(boundSql);
        Method prepare = StatementHandler.class.getMethod("prepare", Connection.class, Integer.class);
        Invocation invocation = new Invocation(handler, prepare, new Object[]{null, 0});
        new H2DialectSqlPlugin().intercept(invocation);
        handler.verifyProceeded();
        return boundSql.getSql();
    }

    private static final class RecordingStatementHandler implements StatementHandler {

        private final BoundSql boundSql;
        private boolean proceeded;

        private RecordingStatementHandler(BoundSql boundSql) {
            this.boundSql = boundSql;
        }

        private void verifyProceeded() {
            assertTrue(proceeded, "插件必须继续执行 prepare，否则改写不会生效");
        }

        @Override
        public Statement prepare(Connection connection, Integer transactionTimeout) {
            proceeded = true;
            return null;
        }

        @Override
        public BoundSql getBoundSql() {
            return boundSql;
        }

        @Override
        public void parameterize(Statement statement) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void batch(Statement statement) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int update(Statement statement) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <E> List<E> query(Statement statement, ResultHandler resultHandler) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <E> Cursor<E> queryCursor(Statement statement) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ParameterHandler getParameterHandler() {
            throw new UnsupportedOperationException();
        }
    }
}