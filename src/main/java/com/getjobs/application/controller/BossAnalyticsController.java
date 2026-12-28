package com.getjobs.application.controller;

import com.getjobs.application.entity.BossJobDataEntity;
import com.getjobs.application.service.BossService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/boss")
public class BossAnalyticsController {

    /** 投递状态白名单（与 Boss 投递流程写入的值保持一致） */
    private static final List<String> ALLOWED_DELIVERY_STATUS =
            List.of("未投递", "已投递", "已过滤", "投递失败");

    private final BossService bossService;

    public BossAnalyticsController(BossService bossService) {
        this.bossService = bossService;
    }

    /**
     * 投递分析统计与图表（支持与列表相同的筛选条件）
     */
    @GetMapping("/stats")
    public BossService.StatsResponse getStats(
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "filterHeadhunter", required = false) Boolean filterHeadhunter
    ) {
        List<String> statusList = null;
        if (statuses != null && !statuses.trim().isEmpty()) {
            statusList = Arrays.stream(statuses.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        return bossService.getBossStats(
                statusList,
                location,
                experience,
                degree,
                minK,
                maxK,
                keyword,
                filterHeadhunter != null && filterHeadhunter
        );
    }

    /**
     * 岗位列表（分页 + 筛选）
     */
    @GetMapping("/list")
    public BossService.PagedResult list(
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "direction", required = false) String direction,
            @RequestParam(value = "filterHeadhunter", required = false) Boolean filterHeadhunter,
            @RequestParam(value = "page", required = false, defaultValue = "1") Integer page,
            @RequestParam(value = "size", required = false, defaultValue = "20") Integer size,
            @RequestParam(value = "sortBy", required = false, defaultValue = "created_desc") String sortBy,
            @RequestParam(value = "blocked", required = false) Boolean blocked
    ) {
        List<String> statusList = null;
        if (statuses != null && !statuses.trim().isEmpty()) {
            statusList = Arrays.stream(statuses.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        return bossService.listBossJobs(
                statusList,
                location,
                experience,
                degree,
                minK,
                maxK,
                keyword,
                direction,
                page,
                size,
                filterHeadhunter != null && filterHeadhunter,
                sortBy,
                blocked
        );
    }

    /**
     * 拉黑岗位：拉黑后不在岗位列表与统计中展示，可在「已拉黑岗位」页释放恢复。
     */
    @PostMapping("/job/block")
    public ResponseEntity<Map<String, Object>> blockJob(@RequestParam("id") Long id) {
        return ResponseEntity.ok(changeBlocked(id, true));
    }

    /**
     * 释放岗位：取消拉黑，恢复在岗位列表中的展示。
     */
    @PostMapping("/job/unblock")
    public ResponseEntity<Map<String, Object>> unblockJob(@RequestParam("id") Long id) {
        return ResponseEntity.ok(changeBlocked(id, false));
    }

    private Map<String, Object> changeBlocked(Long id, boolean blocked) {
        Map<String, Object> resp = new java.util.HashMap<>();
        if (id == null) {
            resp.put("success", false);
            resp.put("message", "缺少岗位 id");
            return resp;
        }
        boolean updated = bossService.setJobBlocked(id, blocked);
        resp.put("success", updated);
        resp.put("message", updated
                ? (blocked ? "已拉黑该岗位，列表中将不再展示" : "已释放该岗位，已恢复正常展示")
                : "未能更新，请确认岗位是否存在");
        resp.put("blocked", blocked);
        return resp;
    }

    /**
     * 更新单个岗位的投递状态（手动投递后回写“已投递”等）
     */
    @PostMapping("/job/status")
    public ResponseEntity<Map<String, Object>> updateJobStatus(
            @RequestParam(value = "status") String status,
            @RequestParam(value = "id", required = false) Long id,
            @RequestParam(value = "encryptId", required = false) String encryptId,
            @RequestParam(value = "encryptUserId", required = false) String encryptUserId
    ) {
        Map<String, Object> resp = new java.util.HashMap<>();
        String target = status == null ? "" : status.trim();
        // 只允许写回既有的四种状态，避免任意字符串污染 delivery_status
        if (!ALLOWED_DELIVERY_STATUS.contains(target)) {
            resp.put("success", false);
            resp.put("message", "不支持的投递状态：" + status);
            return ResponseEntity.badRequest().body(resp);
        }

        boolean updated;
        if (encryptId != null && !encryptId.trim().isEmpty()) {
            updated = bossService.updateDeliveryStatus(encryptId.trim(), encryptUserId, target);
            // encrypt_id 与库里不一致时，退化为主键更新
            if (!updated && id != null) {
                updated = bossService.updateDeliveryStatusById(id, target);
            }
        } else {
            updated = bossService.updateDeliveryStatusById(id, target);
        }
        if (!updated) {
            BossJobDataEntity job = bossService.getBossJobById(id);
            updated = job != null && target.equals(job.getDeliveryStatus());
            if (!updated) {
                resp.put("success", false);
                resp.put("message", "未能更新，请确认岗位是否存在");
                return ResponseEntity.badRequest().body(resp);
            }
        }

        BossJobDataEntity job = bossService.getBossJobById(id);
        resp.put("success", true);
        resp.put("message", "投递状态已更新为 " + target);
        resp.put("deliveryStatus", job != null && job.getDeliveryStatus() != null
                ? job.getDeliveryStatus() : target);
        return ResponseEntity.ok(resp);
    }

    /**
     * 刷新 boss_data（列顺序检查 + VACUUM）
     */
    @GetMapping("/reload")
    public Map<String, Object> reload() {
        return bossService.reloadBossData();
    }
}