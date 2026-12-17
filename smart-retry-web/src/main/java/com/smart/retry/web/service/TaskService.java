package com.smart.retry.web.service;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import com.smart.retry.common.constant.RetryTaskStatus;
import com.smart.retry.common.utils.ActiveDedupKeys;
import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.entity.RetryShardingDO;
import com.smart.retry.web.entity.RetryTaskDO;
import com.smart.retry.web.entity.query.RetryTaskQuery;
import com.smart.retry.web.dto.PageResult;
import com.smart.retry.web.dto.task.*;
import com.smart.retry.web.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.sql.SQLException;
import java.util.Locale;

/**
 * 任务管理服务
 */
@Service
@RequiredArgsConstructor
public class TaskService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TaskService.class);
    
    private final RetryTaskDao retryTaskDao;
    private final RetryShardingDao retryShardingDao;
    
    private static final Gson GSON = new Gson();

    /**
     * 单次批量删除的条数上限。
     *
     * <p>不设上限时，{@code batchDeleteByIds} 的 {@code IN <foreach>} 会把 id 列表
     * 展开成同等数量的占位符，直接撞 MySQL 的 parser/packet 限制；下面的逐条
     * {@code selectById} 循环也会先被打成同等次数的查询。上限取 1000，与框架内部
     * 批量规模（{@code SimpleContainer} 一次取 1000）对齐。
     */
    private static final int MAX_BATCH_DELETE = 1000;
    
    /**
     * 分页查询任务列表
     */
    public PageResult<TaskVO> queryTasks(TaskQueryRequest request) {
        // 构建查询条件
        RetryTaskQuery query = new RetryTaskQuery();
        query.setOffset(request.getOffset());
        query.setLimit(request.getPageSize());
        query.setId(request.getId());
        query.setTaskCode(request.getTaskCode());
        query.setTaskDesc(request.getTaskDesc());
        query.setStatus(request.getStatus());
        query.setCreator(request.getCreator());
        query.setShardingKeyList(request.getShardingKey() != null ? 
                Collections.singletonList(request.getShardingKey()) : null);
        query.setMinGmtCreate(request.getGmtCreateStart());
        query.setMaxGmtCreate(request.getGmtCreateEnd());
        
        // 查询总数
        int total = retryTaskDao.countByQuery(query);
        
        if (total == 0) {
            return new PageResult<>(new ArrayList<>(), 0L, request.getPageNum(), request.getPageSize());
        }
        
        // 查询列表
        List<RetryTaskDO> doList = retryTaskDao.selectByQuery(query);
        
        // 批量查询分片信息，避免 N+1 查询
        Map<Long, RetryShardingDO> shardingMap = new HashMap<>();
        List<Long> shardingKeys = doList.stream()
                .map(RetryTaskDO::getShardingKey)
                .distinct()
                .toList();
        if (!shardingKeys.isEmpty()) {
            for (RetryShardingDO sharding : retryShardingDao.selectByIds(shardingKeys)) {
                shardingMap.put(sharding.getId(), sharding);
            }
        }
        
        List<TaskVO> voList = new ArrayList<>();
        for (RetryTaskDO taskDO : doList) {
            TaskVO vo = new TaskVO();
            BeanUtils.copyProperties(taskDO, vo);
            
            // 设置分片信息：ip(分片id)
            long shardingKey = taskDO.getShardingKey();
            RetryShardingDO sharding = shardingMap.get(shardingKey);
            if (sharding != null && sharding.getInstanceId() != null) {
                vo.setShardingInfo(sharding.getInstanceId() + "(" + sharding.getId() + ")");
            } else {
                vo.setShardingInfo(taskDO.getShardingKey()+"");
            }
            
            voList.add(vo);
        }
        
        return new PageResult<>(voList, (long) total, request.getPageNum(), request.getPageSize());
    }
    
    /**
     * 创建任务
     */
    @Transactional(rollbackFor = Exception.class)
    public Long createTask(TaskCreateRequest request) {
        validateCreateRequest(request);
        // 校验JSON格式
        validateJson(request.getParam());
        
        // 创建任务对象
        RetryTaskDO taskDO = new RetryTaskDO();
        taskDO.setTaskCode(request.getTaskCode());
        taskDO.setUniqueKey(ActiveDedupKeys.normalizeUniqueKey(request.getUniqueKey()));
        taskDO.setTaskDesc(request.getTaskDesc());
        taskDO.setRetryNum(request.getRetryNum());
        taskDO.setOriginRetryNum(request.getRetryNum()); // 默认和retryNum一样
        taskDO.setDelaySecond(request.getDelaySecond());
        taskDO.setIntervalSecond(request.getIntervalSecond());
        taskDO.setParameters(request.getParam());
        taskDO.setShardingKey(request.getShardingKey());
        taskDO.setNextPlanTimeStrategy(request.getNextPlanTimeStrategy());
        taskDO.setStatus(RetryTaskStatus.WAITING.getCode());
        taskDO.setCreator("custom"); // 默认人为创建
        
        // 计算下次执行时间：当前时间 + delaySecond
        Calendar calendar = Calendar.getInstance();
        calendar.add(Calendar.SECOND, request.getDelaySecond());
        taskDO.setNextPlanTime(calendar.getTime());

        if (taskDO.getUniqueKey() != null) {
            RetryTaskQuery query = new RetryTaskQuery();
            query.setTaskCode(taskDO.getTaskCode());
            query.setUniqueKey(taskDO.getUniqueKey());
            query.setActiveDedupKey(ActiveDedupKeys.encode(
                    ActiveDedupKeys.of(taskDO.getTaskCode(), taskDO.getUniqueKey())));
            query.setLegacyActiveDedupKey(ActiveDedupKeys.encode(
                    ActiveDedupKeys.legacyOf(taskDO.getTaskCode(), taskDO.getUniqueKey())));
            query.setLimit(1);
            List<RetryTaskDO> existingTasks = retryTaskDao.selectByQuery(query);
            if (!existingTasks.isEmpty()) {
                return existingTasks.get(0).getId();
            }
        }
        taskDO.setActiveDedupKey(ActiveDedupKeys.encode(ActiveDedupKeys.ofPersisted(
                taskDO.getTaskCode(), taskDO.getUniqueKey(),
                taskDO.getStatus(), taskDO.getRetryNum())));
        
        validateSharding(request.getShardingKey());
        
        // 插入数据库
        try {
            retryTaskDao.insert(taskDO);
        } catch (RuntimeException exception) {
            throw translateActiveDedupConflict(exception);
        }
        if (taskDO.getId() == null) {
            validateSharding(request.getShardingKey());
            throw new BusinessException(409, "执行实例已失效，请重新选择");
        }
        
        log.info("[TaskService#createTask]创建任务成功，id: {}, taskCode: {}", taskDO.getId(), taskDO.getTaskCode());
        return taskDO.getId();
    }
    
    /**
     * 更新任务
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateTask(TaskUpdateRequest request) {
        // 查询当前任务
        RetryTaskDO taskDO = retryTaskDao.selectById(request.getId());
        if (taskDO == null) {
            throw new BusinessException(404, "任务不存在");
        }
        int expectedStatus = taskDO.getStatus();
        int expectedRetryNum = taskDO.getRetryNum();
        
        // 检查任务状态，执行中的任务不能编辑
        if (RetryTaskStatus.RUNNING.getCode().equals(taskDO.getStatus())) {
            throw new BusinessException(409, "执行中的任务无法编辑");
        }
        
        // 只允许编辑 nextPlanTime, retryNum, param, status
        if (request.getNextPlanTime() != null) {
            taskDO.setNextPlanTime(request.getNextPlanTime());
        }
        
        if (request.getRetryNum() != null) {
            if (request.getRetryNum() < 0 || request.getRetryNum() > 100) {
                throw new BusinessException(400, "重试次数必须在0到100之间");
            }
            Integer originRetryNum = taskDO.getOriginRetryNum();
            int consumedAttempts = originRetryNum == null
                    ? 0
                    : Math.max(0, originRetryNum - taskDO.getRetryNum());
            long adjustedOriginRetryNum = (long) consumedAttempts + request.getRetryNum();
            if (adjustedOriginRetryNum > Integer.MAX_VALUE) {
                throw new BusinessException(400, "重试次数调整后超出支持范围");
            }
            taskDO.setOriginRetryNum((int) adjustedOriginRetryNum);
            taskDO.setRetryNum(request.getRetryNum());
        }
        
        if (request.getParam() != null) {
            // 校验JSON格式
            validateJson(request.getParam());
            taskDO.setParameters(request.getParam());
        }
        
        // 处理状态更新：只有失败(3)或成功(2)的任务可以调整为待执行(0)
        if (request.getStatus() != null) {
            Integer currentStatus = taskDO.getStatus();
            Integer newStatus = request.getStatus();
            
            // 执行中状态不能被设置
            if (RetryTaskStatus.RUNNING.getCode().equals(newStatus)) {
                throw new BusinessException(400, "不能将任务状态设置为执行中");
            }
            if (!RetryTaskStatus.WAITING.getCode().equals(newStatus)
                    && !RetryTaskStatus.SUCCESS.getCode().equals(newStatus)
                    && !RetryTaskStatus.FAIL.getCode().equals(newStatus)) {
                throw new BusinessException(400, "不支持的任务状态: " + newStatus);
            }
            
            // 只有失败或成功的任务可以重置为待执行
            if (RetryTaskStatus.WAITING.getCode().equals(newStatus)) {
                if (!RetryTaskStatus.WAITING.getCode().equals(currentStatus)) {
                    if (!RetryTaskStatus.FAIL.getCode().equals(currentStatus)
                        && !RetryTaskStatus.SUCCESS.getCode().equals(currentStatus)) {
                        throw new BusinessException(409, "只有失败或成功的任务才能重置为待执行");
                    }
                    if (taskDO.getRetryNum() <= 0) {
                        throw new BusinessException(400, "重置为待执行的任务必须仍有剩余重试次数");
                    }
                }
            }
            
            taskDO.setStatus(newStatus);
        }

        if (RetryTaskStatus.WAITING.getCode().equals(taskDO.getStatus()) && taskDO.getRetryNum() <= 0) {
            throw new BusinessException(400, "待执行任务必须保留至少一次重试次数");
        }
        
        taskDO.setActiveDedupKey(ActiveDedupKeys.encode(ActiveDedupKeys.ofPersisted(
                taskDO.getTaskCode(), taskDO.getUniqueKey(),
                taskDO.getStatus(), taskDO.getRetryNum())));
        
        int updated;
        try {
            updated = retryTaskDao.updateIfUnchanged(taskDO, expectedStatus, expectedRetryNum);
        } catch (RuntimeException exception) {
            throw translateActiveDedupConflict(exception);
        }
        if (updated == 0) {
            throw new BusinessException(409, "任务正在执行中、已删除或状态已变化，无法保存");
        }
        log.info("[TaskService#updateTask]更新任务成功，id: {}", request.getId());
    }
    
    /**
     * 删除任务
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteTask(Long id) {
        RetryTaskDO taskDO = retryTaskDao.selectById(id);
        if (taskDO == null) {
            throw new BusinessException(404, "任务不存在");
        }
        
        // 执行中的任务不能删除
        if (RetryTaskStatus.RUNNING.getCode().equals(taskDO.getStatus())) {
            throw new BusinessException(409, "执行中的任务无法删除");
        }
        
        int deleted = retryTaskDao.deleteById(id);
        if (deleted == 0) {
            throw new BusinessException(409, "任务正在执行中或已被删除，无法删除");
        }
        log.info("[TaskService#deleteTask]删除任务成功，id: {}", id);
    }
    
    /**
     * 批量删除任务
     */
    @Transactional(rollbackFor = Exception.class)
    public void batchDeleteTasks(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (ids.size() > MAX_BATCH_DELETE) {
            throw new BusinessException(400,
                    "单次批量删除最多" + MAX_BATCH_DELETE + "条，当前 " + ids.size() + " 条");
        }
        if (ids.stream().anyMatch(Objects::isNull) || new HashSet<>(ids).size() != ids.size()) {
            throw new BusinessException(400, "任务ID不能为空或重复");
        }
        
        // 检查是否有执行中的任务。
        //
        // 一次 selectByIds 拿全量，再按调用方给的 ids 顺序遍历：
        // - 不存在的 id 在 map 里取不到，行为与原先 selectById 返回 null 一致，
        //   仍交给下面 deleted != ids.size() 兜底抛 409，不新增校验条件。
        // - 按 ids 顺序遍历，报的仍是请求顺序里第一个 RUNNING 的 id，
        //   那是运维唯一能用来定位任务的线索。
        // - 不把 rows.size() != ids.size() 当校验：那会把"id 不存在"从兜底路径
        //   提前暴露，改变可观察行为。
        Map<Long, RetryTaskDO> tasksById = new HashMap<>();
        for (RetryTaskDO taskDO : retryTaskDao.selectByIds(ids)) {
            tasksById.put(taskDO.getId(), taskDO);
        }
        for (Long id : ids) {
            RetryTaskDO taskDO = tasksById.get(id);
            if (taskDO != null && RetryTaskStatus.RUNNING.getCode().equals(taskDO.getStatus())) {
                throw new BusinessException(409, "任务ID " + id + " 正在执行中，无法删除");
            }
        }
        
        int deleted = retryTaskDao.batchDeleteByIds(ids);
        if (deleted != ids.size()) {
            throw new BusinessException(409, "部分任务正在执行中或已被删除，批量删除已回滚");
        }
        log.info("[TaskService#batchDeleteTasks]批量删除任务成功，数量: {}", ids.size());
    }
    
    /**
     * 获取分片选择列表
     */
    public List<ShardingOptionVO> getShardingOptions() {
        List<ShardingOptionVO> options = new ArrayList<>();
        for (RetryShardingDO sharding : retryShardingDao.selectShardingOptions()) {
            ShardingOptionVO vo = new ShardingOptionVO();
            vo.setInstanceId(sharding.getInstanceId());
            vo.setShardingKey(sharding.getId());
            vo.setDisplayText(sharding.getInstanceId());
            options.add(vo);
        }
        return options;
    }
    
    /**
     * 校验JSON格式
     */
    private void validateJson(String json) {
        if (json == null) {
            throw new BusinessException(400, "参数不能为空");
        }
        try {
            JsonParser.parseString(json);
        } catch (Exception e) {
            throw new BusinessException(400, "参数不是有效的JSON格式: " + e.getMessage());
        }
    }

    private void validateCreateRequest(TaskCreateRequest request) {
        if (request.getTaskCode() == null || request.getTaskCode().isBlank()
                || ActiveDedupKeys.codePointLength(request.getTaskCode())
                > ActiveDedupKeys.MAX_TASK_CODE_LENGTH) {
            throw new BusinessException(400, "taskCode长度必须为1到128个字符");
        }
        if (ActiveDedupKeys.codePointLength(ActiveDedupKeys.normalizeUniqueKey(request.getUniqueKey()))
                > ActiveDedupKeys.MAX_UNIQUE_KEY_LENGTH) {
            throw new BusinessException(400, "uniqueKey长度不能超过64个字符");
        }
        if (request.getRetryNum() == null || request.getRetryNum() < 1 || request.getRetryNum() > 100) {
            throw new BusinessException(400, "重试次数必须在1到100之间");
        }
        if (request.getDelaySecond() == null || request.getDelaySecond() <= 0) {
            throw new BusinessException(400, "延迟时间必须大于0");
        }
        if (request.getIntervalSecond() == null || request.getIntervalSecond() <= 0) {
            throw new BusinessException(400, "执行间隔必须大于0");
        }
        if (request.getNextPlanTimeStrategy() == null
                || request.getNextPlanTimeStrategy() < 1
                || request.getNextPlanTimeStrategy() > 4) {
            throw new BusinessException(400, "不支持的执行策略");
        }
    }

    private void validateSharding(long shardingKey) {
        RetryShardingDO sharding = retryShardingDao.selectById(shardingKey);
        if (sharding == null || sharding.getInstanceId() == null || sharding.getInstanceId().isBlank()) {
            throw new BusinessException(409, "执行实例不存在或已失效，请重新选择");
        }
    }

    private RuntimeException translateActiveDedupConflict(RuntimeException exception) {
        if (isActiveDedupViolation(exception)) {
            return new BusinessException(409, "相同任务编码和唯一Key的活动任务已存在", exception);
        }
        return exception;
    }

    private boolean isActiveDedupViolation(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof SQLException sqlException) {
                String message = sqlException.getMessage();
                boolean activeDedupViolation = message != null
                        && (message.toLowerCase(Locale.ROOT).contains("uk_retry_task_active_dedup")
                        || message.toLowerCase(Locale.ROOT).contains("active_dedup_key"));
                // 三库唯一约束冲突码：MySQL 1062、PostgreSQL SQLSTATE 23505、Oracle ORA-00001(errno 1)。
                // 只认 MySQL 会让 PG/Oracle 上的活动键冲突退化为 500 系统异常，而不是 409 业务冲突。
                if (activeDedupViolation && ("23505".equals(sqlException.getSQLState())
                        || sqlException.getErrorCode() == 1062
                        || sqlException.getErrorCode() == 1)) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }
}
