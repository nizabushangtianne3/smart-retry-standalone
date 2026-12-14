package com.smart.retry.mybatis;

import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;

import java.sql.Connection;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @Author smart-retry
 * @Version H2DialectSqlPlugin.java, v 0.1 2026年12月14日 04:00 smart-retry
 * @Description: 将 H2 不支持的数据库时钟表达式转换为等价的可执行语句
 */
@Intercepts(@Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}))
class H2DialectSqlPlugin implements Interceptor {

    private static final Pattern MYSQL_DATE_SUB = Pattern.compile(
            "DATE_SUB\\(([^,]+), INTERVAL \\? (SECOND|MINUTE|HOUR)\\)", Pattern.CASE_INSENSITIVE);

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        BoundSql boundSql = ((StatementHandler) invocation.getTarget()).getBoundSql();
        String sql = boundSql.getSql();
        sql = sql.replaceAll("(?i)CURRENT_TIMESTAMP\\s*-\\s*make_interval\\(secs\\s*=>\\s*\\?\\)",
                "DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)");
        sql = sql.replaceAll("(?i)DATE_SUB\\(NOW\\(\\), INTERVAL \\? (HOUR|MINUTE)\\)",
                "DATEADD('$1', -1 * ?, CURRENT_TIMESTAMP)");
        sql = sql.replaceAll("(?i)NOW\\(\\)\\s*-\\s*INTERVAL \\? SECOND",
                "DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)");
        sql = sql.replaceAll("(?i)NOW\\(\\)\\s*-\\s*\\(\\?::text \\|\\| ' seconds'\\)::interval",
                "DATEADD('SECOND', -1 * ?, CURRENT_TIMESTAMP)");
        Matcher matcher = MYSQL_DATE_SUB.matcher(sql);
        if (matcher.find()) {
            sql = matcher.replaceAll("DATEADD('$2', -1 * ?, $1)");
        }
        if (!sql.equals(boundSql.getSql())) {
            java.lang.reflect.Field field = BoundSql.class.getDeclaredField("sql");
            field.setAccessible(true);
            field.set(boundSql, sql);
        }
        return invocation.proceed();
    }

    @Override
    public Object plugin(Object target) {
        return Interceptor.super.plugin(target);
    }

    @Override
    public void setProperties(Properties properties) {
    }
}
