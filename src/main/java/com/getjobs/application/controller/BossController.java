package com.getjobs.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.getjobs.application.service.CookieService;
import com.getjobs.worker.dto.JobProgressMessage;
import com.getjobs.worker.manager.PlaywrightManager;
import com.getjobs.worker.service.BossJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Boss 平台控制器（单平台合并版）：进度 SSE 与任务接口
 */
@Slf4j
@RestController
@RequestMapping("/api/boss")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class BossController {
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final BossJobService bossJobService;
    private final PlaywrightManager playwrightManager;
    private final CookieService cookieService;

    private final List<SseEmitter> bossProgressEmitters = new CopyOnWriteArrayList<>();

    /** SSE - Boss投递任务进度推送 */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamBossProgress() {
        SseEmitter emitter = new SseEmitter(0L); // 永不超时
        bossProgressEmitters.add(emitter);

        emitter.onCompletion(() -> {
            log.info("Boss进度SSE连接已完成");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onTimeout(() -> {
            log.info("Boss进度SSE连接超时");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onError(e -> {
            log.error("Boss进度SSE连接错误", e);
            bossProgressEmitters.remove(emitter);
        });

        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到Boss投递进度推送")));
        } catch (IOException e) {
            log.error("发送SSE连接消息失败", e);
        }
        return emitter;
    }

    /** POST - 启动Boss投递任务 */
    @PostMapping("/execute")
    public ResponseEntity<Map<String, Object>> executeBoss() {
        if (bossJobService.isRunning()) {
            return ResponseEntity.ok(Map.of(
                    "status", "already_running",
                    "message", "Boss投递任务已在运行中"
            ));
        }

        CompletableFuture.runAsync(() -> bossJobService.executeDelivery(this::sendBossProgress));

        return ResponseEntity.ok(Map.of(
                "status", "started",
                "message", "Boss投递任务已启动"
        ));
    }

    /** POST - 启动Boss投递任务（前端使用的接口）*/
    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.isLoggedIn("boss")) {
                response.put("success", false);
                response.put("message", "请先登录Boss直聘");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (bossJobService.isRunning()) {
                long seconds = bossJobService.runningForMillis() / 1000;
                response.put("success", false);
                response.put("message", String.format(
                        "Boss任务已在运行中（已运行 %d 分 %d 秒）。如果长时间没有进展，先点\"停止投递\"再重新开始",
                        seconds / 60, seconds % 60));
                response.put("status", "running");
                response.put("runningSeconds", seconds);
                return ResponseEntity.badRequest().body(response);
            }
            CompletableFuture.runAsync(() -> bossJobService.executeDelivery(pm -> {
                sendBossProgress(pm);
                log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
            }));
            response.put("success", true);
            response.put("message", "Boss任务启动成功");
            response.put("status", "started");
            log.info("通过API启动Boss任务成功");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动Boss任务失败", e);
            response.put("success", false);
            response.put("message", "启动Boss任务失败: " + e.getMessage());
            response.put("error", e.getClass().getSimpleName());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * POST - 只检索不投递：核对已投递岗位之外是否还有新职位。
     * 可选参数 keywords（逗号分隔）用于临时覆盖搜索关键词，不修改已保存配置。
     */
    @PostMapping("/preview")
    public ResponseEntity<Map<String, Object>> previewJobs(
            @RequestParam(value = "keywords", required = false) String keywords) {
        return ResponseEntity.ok(bossJobService.previewOnly(keywords));
    }

    /**
     * POST - 单岗位自动投递：打开指定岗位详情页并发起打招呼。
     * 需要浏览器已登录；失败原因通过 message 返回，由前端提示用户改用手动投递。
     */
    @PostMapping("/deliver/one")
    public ResponseEntity<Map<String, Object>> deliverOne(
            @RequestParam("jobUrl") String jobUrl,
            @RequestParam(value = "encryptId", required = false) String encryptId,
            @RequestParam(value = "encryptUserId", required = false) String encryptUserId) {
        Map<String, Object> result = bossJobService.deliverOne(jobUrl, encryptId, encryptUserId);
        boolean success = Boolean.TRUE.equals(result.get("success"));
        return success ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    /** POST - 停止Boss投递任务 */
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!bossJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的Boss任务");
                return ResponseEntity.badRequest().body(response);
            }
            bossJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "Boss任务停止请求已发送");
            log.info("通过API停止Boss任务");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止Boss任务失败", e);
            response.put("success", false);
            response.put("message", "停止Boss任务失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 退出Boss登录 */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.setLoginStatus("boss", false);
            cookieService.clearCookieByPlatform("boss", "manual logout");
            try {
                playwrightManager.callOnPlaywright(() -> {
                    try {
                        playwrightManager.setLoginStatus("boss", false);
                    } catch (Exception e) {
                        log.warn("退出登录时切换Boss页面异常: {}", e.getMessage());
                    }
                    try {
                        playwrightManager.clearBossCookies();
                    } catch (Exception e) {
                        log.warn("清理Boss上下文Cookie异常: {}", e.getMessage());
                    }
                    return null;
                });
            } catch (Exception e) {
                log.warn("退出登录时操作浏览器异常: {}", e.getMessage());
            }
            response.put("success", true);
            response.put("message", "Boss已退出登录，数据库Cookie和上下文Cookie均已清理");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("退出登录失败", e);
            response.put("success", false);
            response.put("message", "退出登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** GET - 获取Boss任务状态 */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getBossStatus() {
        return ResponseEntity.ok(bossJobService.getStatus());
    }

    /** GET - 检查Boss登录状态 */
    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean isLoggedIn = playwrightManager.isLoggedIn("boss");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查Boss登录状态失败", e);
            response.put("success", false);
            response.put("message", "检查登录状态失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 批量补全缺少详情的岗位（只检索入库的岗位没有工作内容/岗位要求） */
    @PostMapping("/backfill-details")
    public ResponseEntity<Map<String, Object>> backfillDetails(
            @RequestParam(value = "limit", required = false, defaultValue = "200") Integer limit) {
        return ResponseEntity.ok(bossJobService.backfillMissingDetails(limit));
    }

    /** POST - 触发Boss扫码登录（弹出浏览器窗口，切到二维码登录页）；force=true 强制重新扫码 */
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerBossLogin(
            @RequestParam(value = "force", required = false) Boolean force) {
        Map<String, Object> response = new HashMap<>();
        boolean forceLogin = force != null && force;
        try {
            if (!forceLogin && playwrightManager.isLoggedIn("boss")) {
                response.put("success", true);
                response.put("message", "Boss已登录，无需扫码");
                return ResponseEntity.ok(response);
            }
            CompletableFuture.runAsync(() -> {
                try {
                    // 所有浏览器操作必须投递到 Playwright 专用线程，避免与监控/任务并发操作同一 Page
                    playwrightManager.callOnPlaywright(() -> {
                        playwrightManager.ensureReady();
                        playwrightManager.triggerBossLogin(forceLogin);
                        return null;
                    });
                } catch (Exception e) {
                    log.error("触发Boss扫码登录失败", e);
                }
            });
            response.put("success", true);
            response.put("message", "已打开Boss二维码登录页，请在弹出的浏览器窗口中扫码");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("触发Boss登录失败", e);
            response.put("success", false);
            response.put("message", "触发登录失败: " + e.getMessage());
            return ResponseEntity.internalServerError().body(response);
        }
    }

    private void sendBossProgress(JobProgressMessage message) {
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(objectMapper.writeValueAsString(message)));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开，移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度消息失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }

    /** 心跳 - Boss进度 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatBossProgress() {
        if (bossProgressEmitters.isEmpty()) return;
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开（心跳），移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度心跳失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }
}