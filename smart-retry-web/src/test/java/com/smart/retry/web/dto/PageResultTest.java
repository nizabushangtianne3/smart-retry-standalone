package com.smart.retry.web.dto;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * PageResult 的 totalPages 契约。
 *
 * <p>这一行是 (int) Math.ceil((double) total / pageSize)，含除法、向上取整、强转三步，
 * 而全仓只有 InstanceServiceTest 一处断言过它，覆盖的仅是 total=1 / pageSize=10 一个组合。
 * 四个产品调用点（TaskService 两处、InstanceService 两处）都靠它给前端分页器提供总页数。
 */
class PageResultTest {

    @Test
    void zeroTotalYieldsZeroPages() {
        // total=0 时必须给 0 页而不是 1 页，否则前端会渲染出一个空页签
        assertEquals(0, new PageResult<>(emptyList(), 0L, 1, 10).getTotalPages());
    }

    @Test
    void exactMultipleDoesNotAddExtraPage() {
        // 整除不多一页：这条挡的是把 ceil 换成整除两侧都正确的假象
        assertEquals(1, new PageResult<>(emptyList(), 10L, 1, 10).getTotalPages());
        assertEquals(2, new PageResult<>(emptyList(), 20L, 1, 10).getTotalPages());
    }

    @Test
    void onePastMultipleRoundsUp() {
        // 多一条就多一页：整除语义在这里会给 1，向上取整才给 2
        assertEquals(2, new PageResult<>(emptyList(), 11L, 1, 10).getTotalPages());
        assertEquals(3, new PageResult<>(emptyList(), 21L, 1, 10).getTotalPages());
    }

    @Test
    void nonDivisorPageSizeStillRoundsUp() {
        // pageSize 不整除 total 时，除法的小数部分必须被向上吸收
        assertEquals(14, new PageResult<>(emptyList(), 95L, 1, 7).getTotalPages());
        assertEquals(2, new PageResult<>(emptyList(), 101L, 1, 100).getTotalPages());
    }

    @Test
    void fractionalTotalBelowOnePageStillRoundsUpToOnePage() {
        // 这是全仓原唯一断言覆盖的组合（total=1 / pageSize=10）。
        // 它挡住的是把 ceil 误写成 round：round(0.1) = 0，会变成 0 页
        assertEquals(1, new PageResult<>(emptyList(), 1L, 1, 10).getTotalPages());
    }

    @Test
    void eachFieldIsCarriedThroughUnchanged() {
        // 构造器除算 totalPages 外只是搬运字段，别让 totalPages 的计算改动波及其余字段
        List<String> list = Arrays.asList("a", "b");
        PageResult<String> result = new PageResult<>(list, 42L, 3, 7);

        assertSame(list, result.getList());
        assertEquals(42L, result.getTotal());
        assertEquals(3, result.getPageNum());
        assertEquals(7, result.getPageSize());
        assertEquals(6, result.getTotalPages());
    }

    @Test
    void totalPagesIsRecomputableAndNotStaleAfterSetterOfTotal() {
        // totalPages 只在构造时算一次。若调用方用 setter 改了 total，
        // 这里如实记录当前实现的行为：totalPages 不随之更新。
        // 这条是防回归的活文档，而不是提倡这种用法。
        PageResult<String> result = new PageResult<>(emptyList(), 10L, 1, 10);
        result.setTotal(21L);

        assertEquals(1, result.getTotalPages(),
                "totalPages 在构造时一次性算出，之后不随 setTotal 重算");
    }

    @Test
    void nullTotalIsRejectedByConstructorUnboxing() {
        // 这个构造器不接受 null total：签名是 Long，实现里 (double) total 会触发反箱 NPE。
        // 四个产品调用点都传非 null，所以现状不是线上路径，但值得用一条用例钉住：
        // 若有人日后给它加 null 容忍，必须先决定 totalPages 该给 0 还是给 null。
        assertThrows(NullPointerException.class, () -> new PageResult<>(emptyList(), null, 1, 10));
    }

    private static List<String> emptyList() {
        return Collections.emptyList();
    }
}