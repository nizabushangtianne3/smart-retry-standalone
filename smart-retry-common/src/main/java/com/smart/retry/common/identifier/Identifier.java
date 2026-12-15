package com.smart.retry.common.identifier;

/**
 * @Author xiaoqiang
 * @Version Identifier.java, v 0.1 2025年02月12日 12:50 xiaoqiang
 * @Description: 按任务编码与参数计算任务的唯一标识
 */
public interface Identifier {

    String identify(String taskCode,String argStr);
}
