package com.getjobs.worker.service;

import com.getjobs.application.service.ConfigService;
import com.getjobs.worker.boss.Boss;
import com.getjobs.worker.boss.BossConfig;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.PlaywrightManager;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Boss直聘任务服务
 * 管理Boss平台的投递任务执行和状态
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BossJobService implements JobPlatformService {
    private static final String PLATFORM = "boss";

    private final PlaywrightManager playwrightManager;
    private final ConfigService configService;
    private final ObjectProvider<Boss> bossProvider;
    private final com.getjobs.application.service.BossService bossService;

    // 任务运行状态
    private volatile boolean isRunning = false;
    // 停止标志
    private volatile boolean shouldStop = false;
    // 本次任务的开始时间（毫秒），用于判断任务是不是卡死了
    private volatile long runningSince = 0L;

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        if (isRunning) {
            progressCallback.accept(JobProgressMessage.warning(PLATFORM, "任务已在运行中"));
            return;
        }

        try {
            // 浏览器可能已经被关掉（手动关窗口 / Chrome 崩溃），这时各字段仍非空，
            // 但每个操作都会抛 TargetClosedError。先确保浏览器可用，必要时重新拉起。
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensureReady();

            // 获取Boss页面实例
            Page page = playwrightManager.getBossPage();
            if (page == null) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "Boss页面未初始化"));
                return;
            }

            // 检查是否已登录
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                progressCallback.accept(JobProgressMessage.error(PLATFORM, "请先登录Boss直聘"));
                return;
            }

            // 通过校验后再标记运行
            isRunning = true;
            shouldStop = false;
            runningSince = System.currentTimeMillis();

            // 暂停后台登录监控，避免与投递流程并发访问同一Page
            playwrightManager.pauseBossMonitoring();

            // 加载配置（统一从 boss_config 专表读取）
            BossConfig config = configService.getBossConfig();
            progressCallback.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            progressCallback.accept(JobProgressMessage.info(PLATFORM, "开始投递任务..."));

            // 创建Boss实例并执行投递
            Boss.ProgressCallback bossCallback = (message, current, total) -> {
                if (current != null && total != null) {
                    progressCallback.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                } else {
                    progressCallback.accept(JobProgressMessage.info(PLATFORM, message));
                }
            };

            Boss boss = bossProvider.getObject();
            boss.setPage(page);
            boss.setConfig(config);
            boss.setProgressCallback(bossCallback);
            boss.setShouldStopCallback(this::shouldStop);
            boss.prepare();

            // 整个投递流程必须跑在 Playwright 专用线程上。
            // 原来跑在 ForkJoinPool 上，会和 scheduling-1 的登录监控同时操作同一条
            // Playwright 连接，导航被打断报 net::ERR_ABORTED，整个任务直接挂掉。
            int deliveredCount = playwrightManager.callOnPlaywright(boss::execute);

            progressCallback.accept(JobProgressMessage.success(PLATFORM,
                String.format("投递任务完成，共发起%d个聊天", deliveredCount)));
        } catch (Exception e) {
            log.error("Boss投递任务执行失败", e);
            progressCallback.accept(JobProgressMessage.error(PLATFORM, "投递失败: " + e.getMessage()));
        } finally {
            isRunning = false;
            shouldStop = false;
            runningSince = 0L;
            // 恢复后台登录监控
            try {
                playwrightManager.resumeBossMonitoring();
            } catch (Exception ignored) {}
        }
    }

    /**
     * 只检索不投递：按当前配置遍历 Boss 搜索列表，统计已投递岗位之外的新职位。
     * 不会点击岗位卡片、不会发起任何打招呼。
     */
    public Map<String, Object> previewOnly(String keywordOverrideCsv) {
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        if (isRunning) {
            resp.put("success", false);
            resp.put("message", "Boss任务正在运行，请先停止任务再做检索");
            return resp;
        }
        try {
            playwrightManager.ensureReady();
            Page page = playwrightManager.getBossPage();
            if (page == null) {
                resp.put("success", false);
                resp.put("message", "Boss页面未初始化");
                return resp;
            }
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                resp.put("success", false);
                resp.put("message", "请先登录Boss直聘");
                return resp;
            }
            playwrightManager.pauseBossMonitoring();
            try {
                BossConfig config = configService.getBossConfig();
                Boss boss = bossProvider.getObject();
                boss.setPage(page);
                boss.setConfig(config);
                boss.setProgressCallback((message, current, total) -> log.info("[Boss检索] {}", message));
                boss.setShouldStopCallback(() -> false);
                if (keywordOverrideCsv != null && !keywordOverrideCsv.trim().isEmpty()) {
                    java.util.List<String> override = new java.util.ArrayList<>();
                    for (String kw : keywordOverrideCsv.split("[,，]")) {
                        if (!kw.trim().isEmpty()) {
                            override.add(kw.trim());
                        }
                    }
                    boss.setPreviewKeywordsOverride(override);
                    log.info("[Boss检索] 使用临时关键词覆盖：{}", override);
                }
                boss.prepare();
                Map<String, Object> data = playwrightManager.callOnPlaywright(boss::previewOnly);
                resp.put("success", true);
                if (data != null) {
                    resp.putAll(data);
                }
            } finally {
                try { playwrightManager.resumeBossMonitoring(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.error("Boss检索失败", e);
            resp.put("success", false);
            resp.put("message", "检索失败: " + e.getMessage());
        }
        return resp;
    }

    /**
     * 批量补全缺少详情（工作内容为空）的岗位：只检索入库的岗位只有列表卡片信息。
     * 通过页面内的详情接口逐条拉取，只补空缺字段，不覆盖已有内容。
     */
    public Map<String, Object> backfillMissingDetails(int limit) {
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        if (isRunning) {
            resp.put("success", false);
            resp.put("message", "Boss任务正在运行，请先停止任务再补全详情");
            return resp;
        }
        try {
            java.util.List<String> ids = bossService.listMissingDetailEncryptIds(limit);
            resp.put("candidates", ids.size());
            if (ids.isEmpty()) {
                resp.put("success", true);
                resp.put("updated", 0);
                resp.put("message", "没有缺少详情的岗位");
                return resp;
            }
            playwrightManager.ensureReady();
            Page page = playwrightManager.getBossPage();
            if (page == null) {
                resp.put("success", false);
                resp.put("message", "Boss页面未初始化");
                return resp;
            }
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                resp.put("success", false);
                resp.put("message", "请先登录Boss直聘");
                return resp;
            }
            playwrightManager.pauseBossMonitoring();
            try {
                Boss boss = bossProvider.getObject();
                boss.setPage(page);
                boss.setConfig(configService.getBossConfig());
                boss.setProgressCallback((message, current, total) -> log.info("[Boss补详情] {}", message));
                boss.setShouldStopCallback(() -> false);
                boss.prepare();
                int ok = playwrightManager.callOnPlaywright(() -> boss.backfillJobDetails(ids));
                resp.put("success", true);
                resp.put("updated", ok);
                resp.put("message", "补全完成：成功 " + ok + " / " + ids.size());
            } finally {
                try { playwrightManager.resumeBossMonitoring(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.error("Boss补全详情失败", e);
            resp.put("success", false);
            resp.put("message", "补全失败: " + e.getMessage());
        }
        return resp;
    }

    /**
     * 单岗位自动投递：打开指定岗位详情页并发起一次打招呼。
     * 需要浏览器已打开且已登录；批量任务运行期间拒绝执行，避免共用同一个 Page。
     */
    public Map<String, Object> deliverOne(String jobUrl, String encryptId, String encryptUserId) {
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("success", false);
        if (isRunning) {
            resp.put("message", "Boss 投递任务正在运行，请先在配置页停止任务，再单岗位投递");
            return resp;
        }
        if (jobUrl == null || jobUrl.trim().isEmpty()) {
            resp.put("message", "该岗位没有详情链接，请改用“打开页面手动投递”");
            return resp;
        }
        try {
            playwrightManager.ensureReady();
            Page page = playwrightManager.getBossPage();
            if (page == null) {
                resp.put("message", "Boss 页面未初始化，请先在 Boss 页面扫码登录");
                return resp;
            }
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                resp.put("message", "请先在 Boss 页面扫码登录");
                return resp;
            }
            playwrightManager.pauseBossMonitoring();
            try {
                BossConfig config = configService.getBossConfig();
                Boss boss = bossProvider.getObject();
                boss.setPage(page);
                boss.setConfig(config);
                boss.setProgressCallback((message, current, total) -> log.info("[单岗位投递] {}", message));
                boss.setShouldStopCallback(() -> false);
                Map<String, Object> result = playwrightManager.callOnPlaywright(
                        () -> boss.deliverOne(jobUrl, encryptId, encryptUserId));
                if (result != null) resp.putAll(result);
            } finally {
                try { playwrightManager.resumeBossMonitoring(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.error("单岗位自动投递失败", e);
            resp.put("message", "自动投递失败：" + e.getMessage());
        }
        return resp;
    }

    @Override
    public void stopDelivery() {
        if (!isRunning) {
            return;
        }
        log.info("收到停止Boss投递任务的请求");
        shouldStop = true;

        // shouldStop 只在投递流程的检查点生效；如果任务卡在某个 Playwright 调用里，
        // 它永远看不到这个标志，isRunning 就会一直是 true，把"开始投递"永久堵死。
        // 这里给它一段时间自行退出，超时就强制把状态复位，至少让界面能重新发起任务。
        new Thread(() -> {
            long deadline = System.currentTimeMillis() + FORCE_RESET_GRACE_MS;
            while (isRunning && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (isRunning) {
                log.warn("Boss投递任务在 {} 秒内未响应停止指令，强制复位运行状态（后台可能仍有残留操作）",
                        FORCE_RESET_GRACE_MS / 1000);
                isRunning = false;
                runningSince = 0L;
                try {
                    playwrightManager.resumeBossMonitoring();
                } catch (Exception ignored) {}
            }
        }, "boss-stop-watchdog").start();
    }

    /** 停止指令发出后，等待任务自行退出的宽限时间 */
    private static final long FORCE_RESET_GRACE_MS = 15_000L;

    /** 任务已经跑了多久（毫秒）；没在跑返回 0 */
    public long runningForMillis() {
        long since = runningSince;
        return since == 0L ? 0L : System.currentTimeMillis() - since;
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", isRunning);
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
        return status;
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }

    @Override
    public boolean isRunning() {
        return isRunning;
    }

    /**
     * 检查是否应该停止
     * 供Boss.java调用
     */
    public boolean shouldStop() {
        return shouldStop;
    }

    
}
