package com.smart.retry.web.service;

import com.smart.retry.web.dao.RetryShardingDao;
import com.smart.retry.web.dao.RetryTaskDao;
import com.smart.retry.web.entity.RetryShardingDO;
import com.smart.retry.web.dto.PageResult;
import com.smart.retry.web.dto.instance.InstanceQueryRequest;
import com.smart.retry.web.dto.instance.InstanceUpdateRequest;
import com.smart.retry.web.dto.instance.InstanceVO;
import com.smart.retry.web.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 实例管理服务
 */
@Service
@RequiredArgsConstructor
public class InstanceService {

    private static final Pattern INSTANCE_ID_PATTERN = Pattern.compile(InstanceUpdateRequest.INSTANCE_ID_PATTERN);
    private static final int UNASSIGNED_SHARDING_STATUS = 0;

    private static final Logger log = LoggerFactory.getLogger(InstanceService.class);
    
    private final RetryShardingDao retryShardingDao;
    private final RetryTaskDao retryTaskDao;
    
    /**
     * 分页查询实例列表
     */
    public PageResult<InstanceVO> queryInstances(InstanceQueryRequest request) {
        // 查询总数
        long total = retryShardingDao.countAll(request.getCreatorId(), request.getInstanceId());
        
        if (total == 0) {
            return new PageResult<>(new ArrayList<>(), 0L, request.getPageNum(), request.getPageSize());
        }
        
        // 查询列表
        List<RetryShardingDO> doList = retryShardingDao.selectAllWithPage(
                request.getOffset(), 
                request.getPageSize(),
                request.getCreatorId(),
                request.getInstanceId()
        );
        
        List<InstanceVO> voList = new ArrayList<>();
        for (RetryShardingDO shardingDO : doList) {
            InstanceVO vo = new InstanceVO();
            BeanUtils.copyProperties(shardingDO, vo);
            voList.add(vo);
        }
        
        return new PageResult<>(voList, total, request.getPageNum(), request.getPageSize());
    }
    
    /**
     * 更新实例信息
     */
    @Transactional(rollbackFor = Exception.class)
    public void updateInstance(InstanceUpdateRequest request) {
        if (request.getInstanceId() == null || !INSTANCE_ID_PATTERN.matcher(request.getInstanceId()).matches()) {
            throw new BusinessException(400, "instanceId必须是IPv4:端口，可附加启动UUID");
        }

        RetryShardingDO current = retryShardingDao.selectById(request.getId());
        if (current == null) {
            throw new BusinessException(404, "实例不存在，更新失败");
        }
        if (current.getStatus() != UNASSIGNED_SHARDING_STATUS) {
            throw new BusinessException(409, "活跃分片正在执行任务，不能修改实例ID");
        }
        
        int result = retryShardingDao.updateInstanceId(request.getId(), request.getInstanceId());
        if (result == 0) {
            current = retryShardingDao.selectById(request.getId());
            if (current == null) {
                throw new BusinessException(404, "实例不存在，更新失败");
            }
            if (current.getStatus() != UNASSIGNED_SHARDING_STATUS) {
                throw new BusinessException(409, "分片状态已变化，活跃分片不能修改实例ID");
            }
            throw new BusinessException(409, "实例ID已被其他分片使用，不能合并分片归属");
        }
        
        log.info("[InstanceService#updateInstance]更新实例成功，id: {}, instanceId: {}", request.getId(), request.getInstanceId());
    }
    
    /**
     * 删除实例
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteInstance(Long id) {
        // 查询分片信息
        RetryShardingDO shardingDO = retryShardingDao.selectById(id);
        if (shardingDO == null) {
            throw new BusinessException(404, "实例不存在");
        }
            
        // 校验当前实例下是否存在不能删除的任务
        // 包括：待执行(0)、执行中(1)、失败但重试次数大于0的任务
        int undeletableCount = retryTaskDao.countUndeletableTasksByShardingKey(shardingDO.getId());
        if (undeletableCount > 0) {
            throw new BusinessException(
                409, String.format("该实例下存在%d个待执行、执行中或可重试的任务，无法删除。请先处理相关任务。", undeletableCount)
            );
        }
            
        log.info("[InstanceService#deleteInstance]实例任务校验通过，id: {}, instanceId: {}", id, shardingDO.getInstanceId());
            
        // 删除该实例下的所有任务
        //retryTaskDao.deleteByShardingKey(shardingDO.getId());
        //log.info("[InstanceService#deleteInstance]删除实例下的所有任务成功，id: {}, instanceId: {}", id, shardingDO.getInstanceId());
            
        // 原子删除实例：SQL 内再次校验不存在活动任务，防止预检后新增任务竞态。
        int result = retryShardingDao.deleteById(id);
        if (result == 0) {
            throw new BusinessException(409, "实例不存在或存在待执行、执行中或可重试任务，无法删除");
        }
            
        log.info("[InstanceService#deleteInstance]删除实例成功，id: {}, instanceId: {}", id, shardingDO.getInstanceId());
    }
}
