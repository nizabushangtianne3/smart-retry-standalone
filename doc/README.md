# Smart-Retry 数据库脚本文档

## 概述

本目录包含 Smart-Retry 框架支持的三种数据库的建表脚本：

1. **MySQL** - `smart_retry_mysql.sql`
2. **Oracle** - `smart_retry_oracle.sql`
3. **PostgreSQL** - `smart_retry_pg.sql`

## 表结构说明

### 1. retry_sharding 表（分片元数据表）

| 字段名 | 类型 | 必填 | 描述 |
|--------|------|------|------|
| id | BIGINT/NUMBER(20) | 是 | 主键，自增ID |
| gmt_create | DATETIME(3)/TIMESTAMP(3) | 是 | 创建时间 |
| status | TINYINT(4)/NUMBER(3)/SMALLINT | 是 | 状态：0-未分配，1-已分配 |
| creator_id | VARCHAR(128) | 否 | 创建分片的实例ID |
| instance_id | VARCHAR(128) | 否 | 当前持有分片的实例ID |
| last_heartbeat | DATETIME/DATE/TIMESTAMP | 否 | 最后心跳时间 |

**索引**：
- `idx_instance_id` - 实例ID索引
- `idx_last_heartbeat` - 最后心跳时间索引

### 2. retry_task 表（重试任务表）

| 字段名 | 类型 | 必填 | 描述 |
|--------|------|------|------|
| id | BIGINT/NUMBER(20) | 是 | 主键，自增ID |
| gmt_create | DATETIME/DATE/TIMESTAMP | 是 | 创建时间 |
| gmt_modified | DATETIME/DATE/TIMESTAMP | 是 | 修改时间 |
| sharding_key | BIGINT/NUMBER(20) | 是 | 分片键 |
| task_desc | VARCHAR(128) | 否 | 任务描述 |
| task_code | VARCHAR(128)/VARCHAR2(128 CHAR) | 否 | 需要执行的任务编码 |
| parameters | TEXT/CLOB | 否 | 参数数据 |
| attribute | TEXT/CLOB | 否 | 属性 |
| status | TINYINT/NUMBER(3)/SMALLINT | 是 | 执行状态：0-待执行，1-执行中，2-执行成功，3-执行失败 |
| interval_second | INT/NUMBER(10)/INTEGER | 否 | 执行间隔秒，默认600秒（十分钟） |
| delay_second | INT/NUMBER(10)/INTEGER | 否 | 初次创建任务延迟时间，默认100秒 |
| max_execute_time | INT/NUMBER(10)/INTEGER | 否 | 任务最大执行时间 |
| next_plan_time | DATETIME/DATE/TIMESTAMP | 否 | 下次执行时间 |
| retry_num | INT/NUMBER(10)/INTEGER | 否 | 重试次数 |
| creator | VARCHAR(64) | 否 | 创建者（默认IP） |
| executor | VARCHAR(64) | 否 | 执行者 |
| origin_retry_num | INT/NUMBER(10)/INTEGER | 否 | 存放任务原始的次数 |
| current_log_id | BIGINT/NUMBER(20) | 否 | 当前运行日志id |
| unique_key | VARCHAR(64)/VARCHAR2(64 CHAR) | 否 | 唯一标识 |
| active_dedup_key | VARCHAR(196)/VARCHAR2(196 CHAR) | 否 | 活动任务去重键：`CHAR_LENGTH(task_code):task_code+unique_key`，终态为 NULL |
| next_plan_time_strategy | INT/NUMBER(10)/INTEGER | 否 | 下次计划时间策略（对应 NextPlanTimeStrategyEnum 枚举） |

**索引**：
- `idx_next_plan_time` - 下次执行时间索引
- `idx_status_sharding_key_next_plan_time_retry_num` - 状态-分片键-下次执行时间-重试次数联合索引
- `idx_gmt_create_sharding_key` - 创建时间-分片键索引
- `idx_unique_key` - 业务唯一标识普通索引
- `uk_retry_task_active_dedup` - `active_dedup_key` 单列唯一索引；同一业务键仅允许一个活动任务

### 活动任务唯一性

活动任务是 `WAITING`（0）、`RUNNING`（1）或还有剩余次数的 `FAIL`（3，`retry_num > 0`）。新任务写入 `字符数:task_code+unique_key` 形式的 `active_dedup_key`，其中字符数按 Unicode 码点计数，对应 SQL `CHAR_LENGTH`/`LENGTH`。例如 `a`/`b:c` 为 `1:ab:c`，`a:b`/`c` 为 `3:a:bc`，两者不再碰撞。两段分别最多 128、64 个字符，活动键最多 196 个字符；进入 `SUCCESS` 或重试耗尽的 `FAIL` 时置为 `NULL`，允许同业务键开启下一轮任务。`unique_key` 为 `NULL`、空串或全空白时视为未填写，不生成活动键，也不参与复用。

唯一约束由数据库执行，覆盖跨线程、跨实例并发。若并发竞争者先查询不到活动任务、后遇到唯一约束冲突，创建调用抛出异常并随业务事务回滚，不在已中止事务中再次查询。

创建复用查询同时携带 `task_code`、`unique_key` 与新/旧活动键，只有原始业务字段完全相等的活动任务才会复用。迁移期间即使旧键碰撞，也不会把另一个业务任务的 ID 或参数返回给调用方。

> `active_dedup_key` 是数据库活动唯一性字段，不是幂等请求号。要获得按原始业务键的活动唯一性保证，`task_code` 必须是非空、非全空白的字符串，`unique_key` 最多 64 个 Unicode 字符；超限直接拒绝，不使用截断值复用或判重。`unique_key` 为 `NULL`、空串或全空白时明确表示不参与活动去重和复用，数据库也允许多个此类活动任务。非空白键不做 trim 或归一化，按原始内容精确匹配。默认标识符生成的 MD5 值不为空，自定义 `Identifier` 应提供稳定且非空白的业务键。Web 表单中的空白 `uniqueKey` 保存为 `NULL`。数据库列仍允许 NULL，应用侧约束不应被理解为数据库非空约束。升级期间旧版本代码不会维护此字段，不能将新旧版本混用视为已具备完整去重保证。

## 使用指南

### MySQL
1. 登录 MySQL 数据库
2. 选择目标数据库
3. 执行：`source smart_retry_mysql.sql` 或复制脚本内容执行

### Oracle
1. 使用 SQL*Plus 或 SQL Developer 连接数据库
2. 以具有 DDL 权限的用户登录
3. 复制脚本内容执行（注意：索引名已缩短以适应 30 字符限制）

### PostgreSQL
1. 使用 psql 或 pgAdmin 连接数据库
2. 选择目标数据库
3. 执行：`\i smart_retry_pg.sql` 或复制脚本内容执行

## 注意事项

1. **执行顺序**：建议先执行 `retry_sharding` 表创建，再执行 `retry_task` 表创建
2. **权限要求**：需要 CREATE TABLE、CREATE INDEX、CREATE SEQUENCE（Oracle）、CREATE TRIGGER（Oracle）权限
3. **版本兼容**：
   - MySQL：5.7 或更高版本（`active_dedup_key` 使用 `utf8mb4_bin`；已有表升级须显式设置该列排序规则）
   - Oracle：11g 或更高版本
   - PostgreSQL：10 或更高版本（建表脚本使用 `GENERATED ALWAYS AS IDENTITY`）
4. **字符集**：MySQL 使用 utf8mb4，其他数据库使用默认字符集
5. **自增机制**：
   - MySQL：AUTO_INCREMENT
   - Oracle：序列 + 触发器
   - PostgreSQL：GENERATED ALWAYS AS IDENTITY
6. **空值语义**：MySQL、Oracle 和 PostgreSQL 的本方案均允许多个含 `active_dedup_key=NULL` 的活动任务；PostgreSQL 使用默认 `NULLS DISTINCT`，无需 `NULLS NOT DISTINCT`。Oracle 不应改用 `(task_code, active_dedup_key)` 组合索引，因为活动键为 NULL 时组合键仍含非 NULL 的 `task_code`，会阻止同任务编码的多条终态记录。Oracle 将空字符串视为 NULL，字符串拼接也将 NULL 当空串，因此必须在生成活动键时显式排除空白业务键，不能依赖拼接结果自动变成 NULL。运行期 Mapper 与升级回填均使用 `TRIM(REPLACE(unique_key, tab, ' '))` 判断普通空格和制表符；应用入口按 Java 空白语义将所有空白键归一为 `NULL`。升级前应治理历史空白键，但不要求把历史空白记录改成相同非空业务键。
7. **索引兼容**：Oracle 索引名 `uk_retry_task_active_dedup` 小于 30 字符，兼容 11g；Oracle 建表语句不支持 `IF NOT EXISTS`
8. **Oracle 字符与时间语义**：`task_code`、`unique_key`、`active_dedup_key` 显式使用 `CHAR` 长度语义，与应用的字符数校验一致；`gmt_create` 使用 `TIMESTAMP(3)`，与其他字段及数据库方言保持毫秒精度。已有表须执行 `doc/smart_retry_oracle.sql` 末尾的 `ALTER TABLE ... MODIFY`，不能仅修改新环境建表脚本。
9. **MySQL 心跳时间精度**：`retry_sharding.gmt_create`、`retry_sharding.last_heartbeat` 使用 `DATETIME(3)`。已有 MySQL 表须执行脚本末尾的 `ALTER TABLE retry_sharding ... MODIFY`，才能与新库保持毫秒精度。

## 已有表升级

1. 停止旧版本任务创建与消费，备份 `retry_task`，升级应用与数据库后一起恢复；不要让旧版本继续写入新结构。
2. 查询并人工处理同一 `task_code + unique_key` 的多个活动任务。必须按业务语义决定保留、取消或合并，不能由升级脚本任意选择一条。检查 SQL 已附在三个建表脚本末尾。再检查 NULL/空串/全空白的业务键；MySQL 和 PostgreSQL 可执行以下语句。Oracle 将 `unique_key = ''` 和 `TRIM(task_code) = ''` 的条件省略（空串就是 NULL），保留 `TRIM(unique_key) IS NULL` 和 `TRIM(task_code) IS NULL`，以覆盖 NULL 与全空格。历史空白键不生成活动键，但应按业务语义补全或清理，避免长期保留无效标识。

   ```sql
   SELECT id, task_code, unique_key, status, retry_num
   FROM retry_task
   WHERE unique_key IS NULL
      OR unique_key = ''
      OR TRIM(unique_key) = ''
      OR TRIM(task_code) = '';
   -- Oracle 使用：
   -- WHERE unique_key IS NULL
   --    OR TRIM(unique_key) IS NULL
   --    OR TRIM(task_code) IS NULL;
   ```

3. 执行对应脚本末尾注释的升级语句：添加或扩容 `active_dedup_key`，按活动状态全量回填 `字符数:task_code+unique_key`。从 v1.0.3 升级也必须执行回填，不能保留旧 `task_code:unique_key` 格式。MySQL 使用 `ALTER TABLE ... ADD COLUMN`/`MODIFY`，并执行 `MODIFY` 将 `retry_sharding.gmt_create`、`retry_sharding.last_heartbeat` 升级为 `DATETIME(3)`；PostgreSQL 使用 `ADD COLUMN`/`ALTER COLUMN TYPE`；Oracle 使用 `ADD`/`MODIFY`。Oracle 还须将三个业务键字段改为 `CHAR` 长度语义，并将 `gmt_create` 从 `DATE` 转为 `TIMESTAMP(3)`；若字段已存在则跳过 `ADD`。升级前应停止任务写入、备份并安排表重写变更窗口。三种数据库的回填均显式排除空白唯一键，不能直接拼接后假定结果为 NULL。
4. 回填后、创建唯一索引前，直接检查最终活动键的唯一性。以下检查适用于三种数据库，必须返回 0 行；新加字段尚未回填时全为 NULL，此检查没有预检意义。

   ```sql
   SELECT active_dedup_key, COUNT(*) AS duplicate_count
   FROM retry_task
   WHERE active_dedup_key IS NOT NULL
   GROUP BY active_dedup_key
   HAVING COUNT(*) > 1;
   ```

5. 创建唯一索引：MySQL 使用 `ALTER TABLE ... ADD UNIQUE KEY`，PostgreSQL 和 Oracle 使用 `CREATE UNIQUE INDEX`。创建失败时不得跳过约束继续发布，须重新清理重复活动任务后再执行创建语句。
6. 新环境只需执行对应完整建表脚本，无需再执行末尾注释的升级语句。

## 维护建议

1. 定期监控 `retry_task` 表数据量，考虑历史数据归档
2. 关注 `retry_sharding.last_heartbeat` 字段，确保分片心跳正常
3. 根据业务量调整索引策略
4. 建议对重要字段（如 status、next_plan_time）建立监控告警

## 更新记录

| 日期 | 版本 | 描述 |
|------|------|------|
| 2026-03-27 | 1.0.0 | 初始版本，完善注释和文档 |
| 2026-12-13 | 1.0.2 | 新增活动任务唯一索引及已有表升级步骤 |
| 2026-12-14 | 1.0.3 | 统一三库活动任务字段维护，补充 MySQL 心跳毫秒精度升级步骤 |
| 2026-12-14 | 1.0.4 | 修复含冒号业务键的去重碰撞，统一长度前缀编码及旧键迁移 |

## 联系支持

如有问题，请参考项目代码或联系开发团队。
