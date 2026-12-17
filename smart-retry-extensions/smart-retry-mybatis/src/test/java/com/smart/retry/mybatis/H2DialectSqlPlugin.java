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
 * @Version H2DialectSqlPlugin.java, v 0.2 2026年12月14日 smart-retry
 * @Description: 将 H2 不支持的数据库时钟表达式转换为等价的可执行语句
 *
 * 本插件只服务于测试环境，绝不参与生产执行链。它在每条语句执行前用正则改写
 * BoundSql 里的时钟表达式，因此**任何漏掉的分支都会静默失去超时语义**：
 * H2 的 `/` 是整型除法，Oracle 的 `/` 是 NUMBER 实数除法，所以 Oracle 的
 * `SYSDATE - (? / 86400)` 若不经改写，会先在数据库侧被整除成 0，
 * 使超时窗口恒等于 SYSDATE（实测：1 秒前更新的行也会被判定为已超时，
 * 见 H2DialectSqlPluginTest.oracleDivisionKeepsSubSecondTimeout）。
 * 新增方言时钟写法时，必须同时为该写法补一条正则和一个负向测试用例。
 */
@Intercepts(@Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class}))
class H2DialectSqlPlugin implements Interceptor {

    private static final Pattern MYSQL_DATE_SUB = Pattern.compile(
            "DATE_SUB\\(([^,]+), INTERVAL \\? (SECOND|MINUTE|HOUR)\\)", Pattern.CASE_INSENSITIVE);

    /**
     * Oracle 用「天数」表达间隔，写法是 {@code SYSDATE - (? / 86400)}。
     * {@code 86400} 是整型字面量，H2 的 {@code /} 按整型除法求值，
     * 秒数小于一天时结果必然是 0，所以必须显式改写成秒粒度运算。
     */
    private static final Pattern ORACLE_SYSDATE_DAYS = Pattern.compile(
            "(?i)SYSDATE\\s*-\\s*\\(\\s*\\?\\s*/\\s*86400\\s*\\)");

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
        sql = sql.replaceAll(ORACLE_SYSDATE_DAYS.pattern(),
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
