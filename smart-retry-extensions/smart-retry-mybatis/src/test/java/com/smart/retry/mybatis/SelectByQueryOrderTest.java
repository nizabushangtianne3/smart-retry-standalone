package com.smart.retry.mybatis;

import com.smart.retry.mybatis.dao.RetryTaskDao;
import com.smart.retry.mybatis.entity.query.RetryTaskQuery;
import org.apache.ibatis.builder.xml.XMLConfigBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.Reader;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @Author smart-retry
 * @Version SelectByQueryOrderTest.java, v 0.1 2026年12月18日 smart-retry
 * @Description: 校验 selectByQuery 的 choose 两个排序分支，避免键集分页被静默改成按 id 推进
 */
class SelectByQueryOrderTest {

    private static final String STATEMENT = RetryTaskDao.class.getName() + ".selectByQuery";

    /**
     * 全仓只有 listAllWaitingRetryTaskAfter 一处设 scheduleOrder=true，其余调用都必须走 otherwise。
         *
     * * <p>不能断言"整段 SQL 不含 next_plan_time"：base_columns 本身就 select 这一列，
     * 全文检索必然命中。只锁 ORDER BY 子句才不会被列选择误伤。
     */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void defaultQueryOrdersByIdOnly(String database) throws Exception {
        assertTrue(rendersOrderBy(database, new RetryTaskQuery()).contains("order by id"),
                database + " 的默认查询必须按 id 排序");
        assertFalse(orderByClauseOf(database, new RetryTaskQuery()).contains("next_plan_time"),
                database + " 的默认查询不得掺入 next_plan_time 排序");
    }

    /**
     * when 分支必须按 (next_plan_time, id) 字典序排列：mapper 的游标条件是
     * {@code next_plan_time > ? or (next_plan_time = ? and id > ?)}，
     * 这个 seek 语义只有叠加同序 ORDER BY 才等于"游标之后的全部行"。
     */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void scheduleOrderQueryOrdersByPlanTimeThenId(String database) throws Exception {
        RetryTaskQuery query = new RetryTaskQuery();
        query.setScheduleOrder(true);

        String orderBy = orderByClauseOf(database, query);
        assertTrue(orderBy.contains("next_plan_time") && orderBy.contains("id"),
                database + " 的 scheduleOrder 查询必须同时按计划时间与 id 排序，实际: " + orderBy);
    }

    /**
     * 两个分支必须真的不同：只锁各自特征还不够，还要挡住"choose 退化成无条件排序"，
     * 否则 scheduleOrder 会彻底失灵（when 与 otherwise 渲染成同一串）。
     */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void twoBranchesRenderDifferentOrderBy(String database) throws Exception {
        RetryTaskQuery byId = new RetryTaskQuery();
        RetryTaskQuery byPlanTime = new RetryTaskQuery();
        byPlanTime.setScheduleOrder(true);

        String defaultClause = orderByClauseOf(database, byId);
        String scheduleClause = orderByClauseOf(database, byPlanTime);
        assertFalse(defaultClause.equals(scheduleClause),
                database + " 的两个排序分支渲染结果必须不同，否则 choose 已失效，实际: " + defaultClause);
    }

    /**
     * 键集分页的组合契约：游标条件与 ORDER BY 必须引用同一组列，否则
     * "排在前面的行"与"游标之后的行"两套语义各自为政，翻页会漏行或重复取同一批。
     */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "postgresql", "oracle"})
    void cursorPredicateAndOrderByAgreeOnKeySetColumns(String database) throws Exception {
        RetryTaskQuery query = new RetryTaskQuery();
        query.setScheduleOrder(true);
        query.setCursorNextPlanTime(new java.util.Date(1000L));
        query.setCursorId(42L);

        String sql = renders(database, query);
        assertTrue(sql.contains("next_plan_time") && sql.contains("id >"),
                database + " 的游标条件必须同时比较计划时间与 id，实际: " + sql);
        assertTrue(orderByClauseOf(database, query).contains("next_plan_time"),
                database + " 的游标查询必须按计划时间排序，否则键集分页不成立");
    }

    private static String renders(String database, RetryTaskQuery query) throws Exception {
        MappedStatement statement = configuration(database).getMappedStatement(STATEMENT);
        BoundSql boundSql = statement.getBoundSql(query);
        return boundSql.getSql();
    }

    private static String rendersOrderBy(String database, RetryTaskQuery query) throws Exception {
        return renders(database, query).toLowerCase(Locale.ROOT);
    }

    /**
     * 切出 ORDER BY 子句：selectByQuery 之后紧跟分页（mysql/pg 的 LIMIT、oracle 的
     * ROWNUM 包装），所以从句尾截取到 order by 或包装结束位置即可。
     */
    private static String orderByClauseOf(String database, RetryTaskQuery query) throws Exception {
        String sql = rendersOrderBy(database, query);
        int start = sql.lastIndexOf("order by");
        assertTrue(start >= 0, database + " 的 selectByQuery 必须包含 ORDER BY，实际: " + sql);
        return sql.substring(start);
    }

    private static Configuration configuration(String database) throws Exception {
        try (Reader reader = Resources.getResourceAsReader("smart-mybatis-config-" + database + ".xml")) {
            return new XMLConfigBuilder(reader).parse();
        }
    }
}
