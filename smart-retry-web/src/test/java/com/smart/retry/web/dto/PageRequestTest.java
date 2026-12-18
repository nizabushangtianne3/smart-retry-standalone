package com.smart.retry.web.dto;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * PageRequest 的翻页偏移契约。
 *
 * <p>getOffset() = (pageNum - 1) * pageSize 是翻页偏移的唯一来源，
 * 被 TaskService 与 InstanceService 直接喂给 mapper 的 offset。
 * 这个类全仓没有 new PageRequest（只由 Spring 反序列化创建），
 * 所以两个字段默认值 1 与 10 只可能来自字段初始化器 —— 
 * 改错一个默认值，此前没有任何用例会报红。
 */
class PageRequestTest {

    @Test
    void defaultsGiveFirstPageWithZeroOffset() {
        // pageNum=1 时第一页 offset 必须是 0，不是 pageSize 也不是 -pageSize
        PageRequest request = new PageRequest();

        assertEquals(1, request.getPageNum());
        assertEquals(10, request.getPageSize());
        assertEquals(0, request.getOffset());
    }

    @Test
    void offsetMultipliesPageNumMinusOneByPageSize() {
        // 现有 InstanceServiceTest 只间接钉住过 (2-1)*10=10 一组取值
        PageRequest request = new PageRequest();
        request.setPageNum(3);
        request.setPageSize(25);

        assertEquals(50, request.getOffset());
    }

    @Test
    void firstPageAlwaysYieldsZeroOffsetRegardlessOfPageSize() {
        // 第一页的 offset 与 pageSize 无关，恒为 0
        for (int pageSize : new int[]{1, 10, 100}) {
            PageRequest request = new PageRequest();
            request.setPageNum(1);
            request.setPageSize(pageSize);

            assertEquals(0, request.getOffset(),
                    "pageSize=" + pageSize + " 时第一页 offset 应仍为 0");
        }
    }

    @Test
    void offsetGrowsLinearlyWithPageNum() {
        // pageSize 固定时 offset 必须随 pageNum 线性增长，相邻页差一个 pageSize
        PageRequest request = new PageRequest();
        request.setPageSize(10);
        int previous = -1;
        for (int pageNum : new int[]{1, 2, 3, 4}) {
            request.setPageNum(pageNum);
            int offset = request.getOffset();

            assertEquals(10 * (pageNum - 1), offset, "pageNum=" + pageNum);
            if (previous >= 0) {
                assertEquals(10, offset - previous, "相邻页 offset 差应为一个 pageSize");
            }
            previous = offset;
        }
    }

    @Test
    void offsetStaysWithinIntRangeAtDeclaredBounds() {
        // 声明的上界 pageNum=1000000 / pageSize=100，乘积不可溢出 int
        // （这条挡的是有人把 offset 改成 (pageNum * pageSize) 之类的写法）
        PageRequest request = new PageRequest();
        request.setPageNum(1000000);
        request.setPageSize(100);

        assertEquals(99999900, request.getOffset());
    }
}
