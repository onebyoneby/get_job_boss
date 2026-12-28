package com.getjobs.worker.boss;

import com.getjobs.application.service.BossService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/**
 * 投递去重判定：已投递过、本批次重复、同公司同岗位同HR 都必须被拦下。
 */
class BossDedupTest {

    @Test
    void blocksDeliveredRepeatedAndSameBusinessKeyJobs() throws Exception {
        Boss boss = new Boss(mock(BossService.class), null, null);
        setField(boss, "deliveredEncryptIds", Set.of("delivered-1"));
        handledSet(boss, "handledEncryptIds").add("handled-1");
        handledSet(boss, "handledJobKeys").add(jobKey("公司A", "Java", "张三"));

        Method skipReason = Boss.class.getDeclaredMethod(
                "skipReason", String.class, String.class, String.class, String.class);
        skipReason.setAccessible(true);

        // 库里已投递
        assertEquals("已投递过", skipReason.invoke(boss, "delivered-1", "公司B", "Python", "李四"));
        // 本批次已经处理过
        assertEquals("本批次重复职位", skipReason.invoke(boss, "handled-1", "公司B", "Python", "李四"));
        // encryptId 变化，但公司/岗位/招聘者相同
        assertEquals("同公司同岗位已在本次/历史处理过",
                skipReason.invoke(boss, "new-1", "公司A", "Java", "张三"));
        // 全新职位放行
        assertNull(skipReason.invoke(boss, "new-2", "公司C", "Go", "王五"));
    }

    @Test
    void fallsBackToBusinessKeyWhenEncryptIdMissing() throws Exception {
        Boss boss = new Boss(mock(BossService.class), null, null);
        handledSet(boss, "handledJobKeys").add(jobKey("公司A", "Java", "张三"));

        Method skipReason = Boss.class.getDeclaredMethod(
                "skipReason", String.class, String.class, String.class, String.class);
        skipReason.setAccessible(true);

        assertEquals("同公司同岗位已在本次/历史处理过",
                skipReason.invoke(boss, null, "公司A", "Java", "张三"));
        assertNull(skipReason.invoke(boss, " ", "公司D", "Java", "赵六"));
    }

    @Test
    void jobKeyIgnoresBlankFieldsButRejectsEmptyIdentity() throws Exception {
        Method jobKey = Boss.class.getDeclaredMethod("jobKey", String.class, String.class, String.class);
        jobKey.setAccessible(true);

        assertEquals("公司a|java|", jobKey.invoke(null, " 公司A ", "Java ", null));
        assertEquals("公司a||", jobKey.invoke(null, "公司A", "  ", ""));
        assertNull(jobKey.invoke(null, "  ", "", null));
        assertNull(jobKey.invoke(null, null, null, null));
    }

    private static String jobKey(String company, String jobName, String recruiter) {
        if (company == null && jobName == null) return null;
        String c = company == null ? "" : company.trim();
        String j = jobName == null ? "" : jobName.trim();
        String r = recruiter == null ? "" : recruiter.trim();
        if (c.isEmpty() && j.isEmpty()) return null;
        return (c + "|" + j + "|" + r).toLowerCase(java.util.Locale.ROOT);
    }

    private static void setField(Boss boss, String name, Object value) throws Exception {
        Field field = Boss.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(boss, value);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> handledSet(Boss boss, String name) throws Exception {
        Field field = Boss.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Set<String>) field.get(boss);
    }
}
