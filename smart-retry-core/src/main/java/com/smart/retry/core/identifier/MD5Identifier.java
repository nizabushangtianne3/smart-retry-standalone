package com.smart.retry.core.identifier;

import com.smart.retry.common.identifier.Identifier;
import org.apache.commons.codec.digest.DigestUtils;

/**
 * @Author xiaoqiang
 * @Version MD5Identifier.java, v 0.1 2025年02月13日 19:15 xiaoqiang
 * @Description: 以 MD5 将任务编码与参数序列生成去重唯一键
 */
public class MD5Identifier implements Identifier {

    @Override
    public String identify( String taskCode, String argStr) {
        return DigestUtils.md5Hex( taskCode +":"+ argStr);
    }
}
