package com.getjobs.worker.boss;

import com.getjobs.application.entity.AiEntity;
import com.getjobs.application.entity.BossJobDataEntity;
import com.getjobs.application.service.AiService;
import com.getjobs.application.service.BossResumeImageService;
import com.getjobs.application.service.BossService;
import com.getjobs.worker.utils.Job;
import com.getjobs.worker.utils.JobFilterUtil;
import com.getjobs.worker.utils.JobUtils;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static com.getjobs.worker.boss.Locators.*;


/**
 * @author loks666
 * 项目链接: <a href=
 * "https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 * Boss直聘自动投递
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Boss {

    @Setter
    private Page page;
    /** 浏览器在任务执行途中被关闭：置位后本次任务立即收尾，不再逐个关键词空跑 */
    private boolean browserGone = false;
    /** 命中 Boss 风控/安全验证：立即停止本轮，避免封禁状态下继续发起请求 */
    private boolean riskControlStopped = false;
    @Setter
    private BossConfig config;
    private final BossService bossService;
    private final AiService aiService;
    private final BossResumeImageService bossResumeImageService;
    private Set<String> blackCompanies;
    private Set<String> blackRecruiters;
    private Set<String> blackJobs;
    // 记录 encryptId -> encryptUserId 的映射，用于后续更新投递状态
    private final ConcurrentMap<String, String> encryptIdToUserId = new ConcurrentHashMap<>();
    /** 历史已投递岗位（boss_data 中 delivery_status=已投递），投递前先拦截，防止重复投递 */
    private Set<String> deliveredEncryptIds = ConcurrentHashMap.newKeySet();
    /** 历史已投递公司（归一化后的公司名）：同一家公司只投一次，避免反复沟通同一单位 */
    private Set<String> deliveredCompanies = ConcurrentHashMap.newKeySet();
    /** 本批次已处理过的 encryptId：同一职位在多个关键词/城市下只会投递一次 */
    private final Set<String> handledEncryptIds = ConcurrentHashMap.newKeySet();
    /** 本批次已处理过的"公司|岗位|HR"业务键：encryptId 变化时兜底去重 */
    private final Set<String> handledJobKeys = ConcurrentHashMap.newKeySet();
    /** 今日打招呼次数是否已用尽（Boss 在 120 次时弹提示、达到上限后拒绝沟通），用尽后立即停止任务 */
    private volatile boolean greetingQuotaExhausted = false;
    /** 排除销售类 / 陪跑类岗位：与目标岗位（AI/全栈/小程序/Python 开发）无关 */
    private static final java.util.regex.Pattern EXCLUDE_ROLE = java.util.regex.Pattern.compile(
            "(?i)(销售|客户经理|大客户|商务拓展|渠道|招商|加盟|代理|推广|电销|电话销售|陪跑|培训|讲师|顾问|bd)");
    /** 明确不属于技术岗位的职能关键词：即使标题里混进了 AI 等字样也不投递（代账会计、社群运营、行政人事…） */
    private static final java.util.regex.Pattern NON_TECH_ROLE = java.util.regex.Pattern.compile(
            "(?i)(会计|财务|出纳|代账|记账|审计|税务|行政|人事|hrbp|招聘专员|客服|文员|助理|秘书|前台"
                    + "|运营|社群|新媒体|文案|编辑|策划|市场|营销|pr|公关|主播|直播|带货"
                    + "|教师|老师|助教|课程|教育|培训师|护士|医师|药"
                    + "|律师|法务|采购|供应链|仓管|物流|司机|保安|保洁|店长|收银"
                    + "|设计|美工|剪辑|摄影|原画|插画|平面)");
    /** 独立单词"AI"的匹配（避免 email / daily / maintain 之类误判） */
    private static final java.util.regex.Pattern AI_WORD = java.util.regex.Pattern.compile("(^|[^a-z])ai([^a-z]|$)");
    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;
    /** 仅检索模式下的关键词覆盖（为空则用配置里的关键词），不影响已保存配置 */
    @Setter
    private List<String> previewKeywordsOverride;
    /** 当前正在搜索的关键词：入库时给岗位记录标注"由哪个关键词搜到" */
    private String currentKeyword;

    private final List<Job> resultList = new ArrayList<>();

    /** Boss 首页，UI 搜索的入口 */
    private static final String BOSS_HOME_URL = "https://www.zhipin.com";
    /**
     * true=先回首页、在搜索框里做一次真实 UI 搜索再进列表页；false=直接拼 URL 跳转。
     * <p>
     * 默认关掉。实测 Boss 首页在受控标签页里会一直转圈加载不完，navigate 要 60 秒才返回，
     * 期间 evaluate / locator 全部无限期阻塞（这两个 API 没有默认超时）—— 启动慢、投递卡死、
     * 管理页面按钮没反应都出在这。而岗位列表页在同一个浏览器里是秒开的。
     * 想重新试 UI 搜索路径时再打开。
     */
    private static final boolean USE_UI_SEARCH = false;
    /** 等待页面加载状态的超时（毫秒），绝不能不设 —— 见 waitForPageSettled 的说明 */
    private static final double LOAD_STATE_TIMEOUT = 10_000;
    /** 图片选择完成后，等待聊天区出现本人图片消息的最长时间 */
    private static final int IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS = 45;

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    // 通过 Lombok @RequiredArgsConstructor 使用构造器注入 bossService 与 aiService

    public void prepare() {
        // 调整 boss_data 表结构：将 encrypt_id、encrypt_user_id 前置
        try { bossService.ensureBossDataColumnOrder(); } catch (Throwable ignore) {}
        // 清理历史重复记录并建立唯一索引，保证入库幂等
        try { bossService.ensureBossDataDedup(); } catch (Throwable ignore) {}
        // boss_data 增加 keyword 列（标注岗位由哪个关键词搜索命中）
        try { bossService.ensureBossDataKeywordColumn(); } catch (Throwable ignore) {}
        // 从数据库加载黑名单
        this.blackCompanies = bossService.getBlackCompanies();
        this.blackRecruiters = bossService.getBlackRecruiters();
        this.blackJobs = bossService.getBlackJobs();
        // 加载历史已投递岗位，作为本次投递的去重基线
        loadDeliveredJobs();

        log.info("黑名单加载完成: 公司({}) 招聘者({}) 职位({})",
                blackCompanies != null ? blackCompanies.size() : 0,
                blackRecruiters != null ? blackRecruiters.size() : 0,
                blackJobs != null ? blackJobs.size() : 0);
        // 不在页面初始化阶段入库，仅用于后续点击卡片时按需入库
    }

    /**
     * 载入历史已投递岗位：encryptId 精确去重 + 公司/岗位/HR 兜底去重。
     */
    private void loadDeliveredJobs() {
        Set<String> ids = ConcurrentHashMap.newKeySet();
        try {
            List<BossJobDataEntity> delivered = bossService.getDeliveredJobs();
            if (delivered != null) {
                for (BossJobDataEntity entity : delivered) {
                    String encryptId = entity.getEncryptId();
                    if (encryptId != null && !encryptId.trim().isEmpty()) {
                        ids.add(encryptId.trim());
                    }
                    String key = jobKey(entity.getCompanyName(), entity.getJobName(), entity.getHrName());
                    if (key != null) {
                        handledJobKeys.add(key);
                    }
                    String company = normalizeCompany(entity.getCompanyName());
                    if (company != null) {
                        deliveredCompanies.add(company);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("加载历史已投递岗位失败，本次仅按运行期去重：{}", e.getMessage());
        }
        deliveredEncryptIds = ids;
        log.info("历史已投递岗位加载完成：{} 条，涉及公司 {} 家，本次将跳过这些职位与公司",
                ids.size(), deliveredCompanies.size());
    }

    /**
     * 同一职位的业务键：公司 + 岗位 + 招聘者。encryptId 缺失或变更时用它兜底去重。
     */
    private static String jobKey(String company, String jobName, String recruiter) {
        String c = company == null ? "" : company.trim();
        String j = jobName == null ? "" : jobName.trim();
        String r = recruiter == null ? "" : recruiter.trim();
        if (c.isEmpty() && j.isEmpty()) {
            return null;
        }
        return (c + "|" + j + "|" + r).toLowerCase(Locale.ROOT);
    }

    /** 单岗位投递明细：招聘单位、发布日期、职位状态等一次性打出，便于按关键字检索与汇总。 */
    private void logDeliveryDetail(int index, int total, String keyword, Job job, String encryptId,
                                   String publishDate, String jobStatus, String hrName, String hrTitle,
                                   String hrActive) {
        String link = (encryptId == null || encryptId.isBlank())
                ? "-" : "https://www.zhipin.com/job_detail/" + encryptId + ".html";
        log.info("[投递明细] 序号={}/{} | 关键词={} | 招聘单位={} | 岗位={} | 薪资={} | 城市/经验/学历={} | "
                        + "HR={}（{}） | HR活跃={} | 发布日期={} | 职位状态={} | 链接={} | 时间={}",
                index, total, dashIfBlank(keyword), dashIfBlank(job.getCompanyName()), dashIfBlank(job.getJobName()),
                dashIfBlank(job.getSalary()), dashIfBlank(job.getJobArea()),
                dashIfBlank(hrName), dashIfBlank(hrTitle), dashIfBlank(hrActive),
                (publishDate == null || publishDate.isBlank()) ? "未提供（Boss网页端无该字段）" : publishDate,
                dashIfBlank(jobStatus), link, currentTimestamp());
    }

    private static String dashIfBlank(String value) {
        return (value == null || value.trim().isEmpty()) ? "-" : value.trim();
    }

    private static String currentTimestamp() {
        return java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * 该职位是否已投递过或本批次已处理过；返回跳过原因，可投递返回 null。
     */
    private String skipReason(String encryptId, String company, String jobName, String recruiter) {
        if (encryptId != null && !encryptId.trim().isEmpty()) {
            String id = encryptId.trim();
            if (deliveredEncryptIds.contains(id)) {
                return "已投递过";
            }
            if (handledEncryptIds.contains(id)) {
                return "本批次重复职位";
            }
        }
        String key = jobKey(company, jobName, recruiter);
        if (key != null && handledJobKeys.contains(key)) {
            return "同公司同岗位已在本次/历史处理过";
        }
        return null;
    }

    /**
     * 判断异常是否源于"浏览器/页面已经被关闭"。
     * 这类故障与单个关键词无关，继续跑下一个关键词只会重复同样的失败，
     * 所以应当立刻收尾，而不是把每个关键词都当成普通失败跳一遍。
     */
    private boolean isBrowserClosedError(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 8) {
            String name = t.getClass().getSimpleName();
            if (name != null && name.contains("TargetClosed")) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null && (msg.contains("has been closed")
                    || msg.contains("Target page, context or browser"))) {
                return true;
            }
            t = t.getCause();
        }
        try {
            return page != null && page.isClosed();
        } catch (Throwable ignore) {
            return true;
        }
    }

    /**
     * 识别平台风控/安全校验类异常。遇到这类错误继续重试只会加重限制，
     * 所以与"单个关键词失败"分开处理：直接终止本轮，并提示人工处理。
     */
    private boolean isRiskControlError(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 8) {
            String msg = t.getMessage();
            if (msg != null && (msg.contains("环境存在异常") || msg.contains("安全验证")
                    || msg.contains("访问频繁") || msg.contains("操作频繁")
                    || msg.contains("账号异常") || msg.contains("verify-slider")
                    || msg.contains("verify.html"))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * 执行投递
     */
    public int execute() {
        browserGone = false;
        riskControlStopped = false;
        List<String> cityCodes = config.getCityCode() == null ? Collections.emptyList() : config.getCityCode();
        for (int cityIndex = 0; cityIndex < cityCodes.size(); cityIndex++) {
            String cityCode = cityCodes.get(cityIndex);
            if (browserGone || riskControlStopped) {
                break;
            }
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                break;
            }
            postJobByCity(cityCode);
            if (browserGone || riskControlStopped) {
                break;
            }
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                progressCallback.accept("用户取消投递", 0, 0);
                break;
            }
            if (cityIndex < cityCodes.size() - 1 && !isStopRequested()) {
                pauseBetweenKeywords();
            }
        }
        log.info("[任务汇总] 投递结束 | 成功投递岗位数={} | 结束时间={}", resultList.size(), currentTimestamp());
        return resultList.size();
    }

    /**
     * 只检索、不投递：按当前配置的关键词/城市遍历 Boss 搜索列表，读取卡片信息，
     * 与历史已投递岗位去重，返回新增岗位统计。
     * <p>
     * 全程不点击岗位卡片、不发任何招呼，仅做列表读取。
     */
    public Map<String, Object> previewOnly() {
        Map<String, Object> result = new LinkedHashMap<>();
        Set<String> delivered = new HashSet<>(deliveredEncryptIds);
        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> newJobs = new ArrayList<>();
        Map<String, Integer> directionStats = new LinkedHashMap<>();
        Map<String, Integer> channelStats = new LinkedHashMap<>();
        List<Map<String, Object>> perKeyword = new ArrayList<>();
        browserGone = false;
        riskControlStopped = false;

        int rawTotal = 0, dupDelivered = 0, dupCross = 0, filteredRole = 0,
                filteredSalary = 0, filteredEdu = 0, filteredBlack = 0;
        int savedToDb = 0;
        int deliveredToday = 0;
        try {
            deliveredToday = bossService.countDeliveredToday();
        } catch (Exception ignored) {
        }
        Integer maxSalaryK = 25;

        List<String> cityCodes = config.getCityCode() == null ? Collections.emptyList() : config.getCityCode();
        List<String> keywords = (previewKeywordsOverride != null && !previewKeywordsOverride.isEmpty())
                ? previewKeywordsOverride
                : (config.getKeywords() == null ? Collections.emptyList() : config.getKeywords());

        // 监听列表页的 joblist 接口响应：卡片 DOM 里公司名经常取不到（Boss 改版后 .company-name 失效），
        // 从接口返回的 brandName 建立映射，给每张卡片的公司名兜底
        Map<String, String> brandByEncryptId = new HashMap<>();
        Map<String, String> securityIdByEncryptId = new HashMap<>();
        List<com.microsoft.playwright.Response> pendingListResponses = new ArrayList<>();
        java.util.function.Consumer<com.microsoft.playwright.Response> listListener = resp -> {
            try {
                String u = resp.url();
                if (u != null && u.contains("/wapi/zpgeek/search/joblist.json")) {
                    pendingListResponses.add(resp);
                }
            } catch (Throwable ignore) {
            }
        };
        try {
            if (page != null) {
                page.onResponse(listListener);
            }
        } catch (Throwable ignore) {
        }

        for (int ci = 0; ci < cityCodes.size(); ci++) {
            String cityCode = cityCodes.get(ci);
            if (browserGone || riskControlStopped || isStopRequested()) {
                break;
            }
            String searchUrl = getSearchUrl(cityCode);
            for (int ki = 0; ki < keywords.size(); ki++) {
                String keyword = keywords.get(ki);
                if (browserGone || riskControlStopped || isStopRequested()) {
                    break;
                }
                Map<String, Object> kwStat = new LinkedHashMap<>();
                kwStat.put("keyword", keyword);
                kwStat.put("cityCode", cityCode);
                this.currentKeyword = keyword;
                int found = 0, added = 0, d1 = 0, d2 = 0, f1 = 0, f2 = 0, f3 = 0, f4 = 0;
                int savedBefore = savedToDb;
                try {
                    String encodedKeyword = URLEncoder.encode(keyword, StandardCharsets.UTF_8);
                    String url = searchUrl + (searchUrl.contains("?") ? "&" : "?") + "query=" + encodedKeyword;
                    openJobListWithRetry(keyword, url, cityCode);
                    previewScrollToLoadAll(keyword);
                    drainListResponses(pendingListResponses, brandByEncryptId, securityIdByEncryptId);
                    List<Map<String, String>> cards = readJobCards();
                    found = cards.size();

                    for (Map<String, String> card : cards) {
                        String encryptId = trimToNull(card.get("encryptId"));
                        String title = trimToNull(card.get("title"));
                        String company = trimToNull(card.get("company"));
                        String salary = trimToNull(card.get("salary"));
                        String area = trimToNull(card.get("area"));
                        String tags = trimToNull(card.get("tags"));

                        if (encryptId == null) {
                            continue;
                        }
                        if (company == null) {
                            // 卡片 DOM 里取不到公司名时，用 joblist 接口数据兜底
                            company = brandByEncryptId.get(encryptId);
                        }
                        if (delivered.contains(encryptId)) {
                            d1++;
                            continue;
                        }
                        if (!seen.add(encryptId)) {
                            d2++;
                            continue;
                        }
                        String text = title == null ? "" : title;
                        // 与投递时一致：先排除销售/陪跑类，再匹配目标方向
                        if (EXCLUDE_ROLE.matcher(text).find()) {
                            f1++;
                            continue;
                        }
                        String direction = classifyDirection(text);
                        if (direction == null) {
                            f1++;
                            continue;
                        }
                        if (isBlacklisted(company, text)) {
                            f3++;
                            continue;
                        }
                        if (JobFilterUtil.isSalaryTooHigh(salary, maxSalaryK)) {
                            f2++;
                            continue;
                        }
                        String edu = extractDegree(tags);
                        if (JobFilterUtil.isMasterOrAbove(edu)) {
                            f4++;
                            continue;
                        }

                        Map<String, Object> job = new LinkedHashMap<>();
                        job.put("jobId", encryptId);
                        job.put("title", title);
                        job.put("company", company);
                        job.put("salary", salary);
                        job.put("area", area);
                        job.put("tags", tags);
                        job.put("direction", direction);
                        job.put("keyword", keyword);
                        job.put("channel", "Boss搜索 / 关键词:" + keyword + " / city:" + cityCode);
                        job.put("url", "https://www.zhipin.com/job_detail/" + encryptId + ".html");
                        newJobs.add(job);
                        directionStats.merge(direction, 1, Integer::sum);
                        channelStats.merge("关键词:" + keyword, 1, Integer::sum);
                        // 入库为“未投递”，这样投递分析页可直接看到这批候选岗位
                        if (savePreviewJobToDb(encryptId, title, company, salary, area, tags, keyword)) {
                            savedToDb++;
                        }
                        added++;
                    }
                } catch (Exception e) {
                    if (isBrowserClosedError(e)) {
                        browserGone = true;
                        kwStat.put("error", "浏览器已关闭");
                        perKeyword.add(kwStat);
                        log.error("【{}】检索时浏览器已被关闭，中止本次检索：{}", keyword, e.getMessage());
                        break;
                    }
                    if (isRiskControlError(e)) {
                        riskControlStopped = true;
                        kwStat.put("error", "疑似触发风控，已停止");
                        perKeyword.add(kwStat);
                        log.error("【{}】检索时疑似触发 Boss 风控，已停止本轮：{}", keyword, e.getMessage());
                        break;
                    }
                    kwStat.put("error", e.getMessage());
                    log.warn("【{}】检索失败：{}", keyword, e.getMessage());
                }
                rawTotal += found;
                dupDelivered += d1;
                dupCross += d2;
                filteredRole += f1;
                filteredSalary += f2;
                filteredBlack += f3;
                filteredEdu += f4;
                kwStat.put("found", found);
                kwStat.put("new", added);
                kwStat.put("skippedDelivered", d1);
                kwStat.put("skippedCrossDuplicate", d2);
                kwStat.put("filteredRole", f1);
                kwStat.put("filteredSalaryOver25K", f2);
                kwStat.put("filteredBlacklist", f3);
                kwStat.put("filteredMasterDegree", f4);
                kwStat.put("savedToDb", savedToDb - savedBefore);
                perKeyword.add(kwStat);
                // 注意区分：added=通过筛选的候选数（可能早就入库过），newInDb=真正新写入数据库的数量
                log.info("[Boss检索] 关键词={} | 列表岗位={} | 通过筛选={} | 新入库={} | 已投递重复={} | 跨词重复={} | 方向不匹配={} | 薪资超限={} | 学历超限={}",
                        keyword, found, added, savedToDb - savedBefore, d1, d2, f1, f2, f4);
                boolean hasMore = ki < keywords.size() - 1 || ci < cityCodes.size() - 1;
                if (hasMore && !browserGone && !riskControlStopped && !isStopRequested()) {
                    pauseBetweenKeywords();
                }
            }
        }

        // 消费剩余响应并摘掉监听器（页面由管理器复用，不能把监听器留在页面上）
        drainListResponses(pendingListResponses, brandByEncryptId, securityIdByEncryptId);
        try {
            if (page != null) {
                page.offResponse(listListener);
            }
        } catch (Throwable ignore) {
        }

        // 检索入库的岗位只有列表卡片信息：批量请求详情接口补全「工作内容/岗位要求」等
        List<String> idsForDetail = new ArrayList<>();
        for (Map<String, Object> j : newJobs) {
            Object id = j.get("jobId");
            if (id != null) {
                idsForDetail.add(String.valueOf(id));
            }
        }
        // 历史检索入库、仍缺详情的岗位：只要本次检索命中（拿得到 securityId），一并补全
        try {
            java.util.Set<String> missingDetails = new java.util.HashSet<>(bossService.listMissingDetailEncryptIds(500));
            for (String sid : securityIdByEncryptId.keySet()) {
                if (missingDetails.contains(sid) && !idsForDetail.contains(sid)) {
                    idsForDetail.add(sid);
                }
            }
        } catch (Throwable ignore) {
        }
        // 单批上限，避免一次请求过多触发风控；账号有风控记录时再减半，宁可分多次补
        if (idsForDetail.size() > 20) {
            idsForDetail = new ArrayList<>(idsForDetail.subList(0, 20));
        }
        // 已熔断就不补详情：受限状态下继续请求只会加重限制
        if (!riskControlStopped && !browserGone && !idsForDetail.isEmpty()) {
            if (progressCallback != null) {
                progressCallback.accept("正在补全 " + idsForDetail.size() + " 个岗位的详情内容", null, null);
            }
            backfillJobDetails(idsForDetail, securityIdByEncryptId);
        }

        result.put("success", true);
        result.put("deliveredToday", deliveredToday);
        result.put("deliveredTotal", delivered.size());
        result.put("cityCodes", cityCodes);
        result.put("keywords", keywords);
        result.put("searchIntervalSeconds", resolveSearchIntervalSeconds());
        result.put("rawTotal", rawTotal);
        result.put("newJobCount", newJobs.size());
        result.put("savedToDb", savedToDb);
        result.put("skippedDelivered", dupDelivered);
        result.put("skippedCrossDuplicate", dupCross);
        result.put("filteredRole", filteredRole);
        result.put("filteredSalaryOver25K", filteredSalary);
        result.put("filteredBlacklist", filteredBlack);
        result.put("filteredMasterDegree", filteredEdu);
        result.put("directionStats", directionStats);
        result.put("channelStats", channelStats);
        result.put("perKeyword", perKeyword);
        result.put("newJobs", newJobs);
        return result;
    }

    /** 检索结果入库：已存在的跳过，不存在则写为“未投递”，便于在投递分析页查看 */
    private boolean savePreviewJobToDb(String encryptId, String title, String company,
                                       String salary, String area, String tags, String keyword) {
        try {
            BossJobDataEntity entity = new BossJobDataEntity();
            entity.setEncryptId(encryptId);
            entity.setJobName(title);
            entity.setCompanyName(company);
            entity.setKeyword(keyword);
            entity.setDirection(directionOrDefault(title));
            // Boss 列表页的薪资数字用私有区字形渲染，需要按字体映射还原成 0-9
            entity.setSalary(decodeSalary(salary));
            entity.setLocation(area);
            entity.setDegree(extractDegree(tags));
            entity.setExperience(extractExperience(tags));
            entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            return bossService.savePreviewJob(entity);
        } catch (Exception e) {
            return false;
        }
    }

    /** 消费监听器收集的 joblist 响应，提取 encryptId -> brandName / securityId（公司名兜底与详情补全用） */
    private void drainListResponses(List<com.microsoft.playwright.Response> pending,
                                    Map<String, String> brandByEncryptId,
                                    Map<String, String> securityIdByEncryptId) {
        for (com.microsoft.playwright.Response resp : pending) {
            try {
                JSONObject root = new JSONObject(resp.text());
                JSONObject zpData = root.optJSONObject("zpData");
                if (zpData == null) {
                    continue;
                }
                org.json.JSONArray jobListArr = zpData.optJSONArray("jobList");
                if (jobListArr == null) {
                    // 兼容 zpData.jobList.list 的嵌套结构
                    JSONObject jobListObj = zpData.optJSONObject("jobList");
                    jobListArr = jobListObj == null ? null : jobListObj.optJSONArray("list");
                }
                if (jobListArr == null) {
                    continue;
                }
                for (int i = 0; i < jobListArr.length(); i++) {
                    JSONObject item = jobListArr.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String eid = trimToNull(item.optString("encryptJobId", null));
                    if (eid == null) {
                        eid = trimToNull(item.optString("encryptId", null));
                    }
                    String brand = trimToNull(item.optString("brandName", null));
                    if (brand == null) {
                        JSONObject bc = item.optJSONObject("brandComInfo");
                        brand = bc == null ? null : trimToNull(bc.optString("brandName", null));
                    }
                    if (eid != null && brand != null) {
                        brandByEncryptId.put(eid, brand);
                    }
                    // 详情接口必需 securityId，只能从列表接口拿
                    String sid = trimToNull(item.optString("securityId", null));
                    if (eid != null && sid != null) {
                        securityIdByEncryptId.put(eid, sid);
                    }
                }
            } catch (Throwable ignore) {
                // 响应体可能因页面跳转被释放，忽略即可
            }
        }
        pending.clear();
    }

    /**
     * 批量补全岗位详情：检索入库的岗位只有列表卡片信息（无工作内容、无 HR、无地址等），
     * 这里直接请求页面内的详情接口拿到完整数据并回填（已存在的行只补空缺字段，不覆盖）。
     *
     * @return 成功补全的条数
     */
    public int backfillJobDetails(java.util.Collection<String> encryptIds) {
        return backfillJobDetails(encryptIds, null);
    }

    /**
     * @param securityIds 保留参数以兼容调用方：改为打开真实详情页抓取后，已不需要 securityId
     */
    public int backfillJobDetails(java.util.Collection<String> encryptIds, Map<String, String> securityIds) {
        if (encryptIds == null || encryptIds.isEmpty() || page == null) {
            return 0;
        }
        int ok = 0;
        int fail = 0;
        int consecutiveFail = 0;
        for (String id : encryptIds) {
            if (id == null || id.trim().isEmpty()) {
                continue;
            }
            if (shouldStopCallback != null && shouldStopCallback.get()) {
                break;
            }
            String encryptId = id.trim();
            Page detailPage = null;
            try {
                // 必须走真实页面：页面内手动 fetch 详情接口会被风控判定“环境存在异常”（code=37）。
                // 详情页由服务端直出，直接解析 DOM 里的职位描述区块最稳妥。
                detailPage = page.context().newPage();
                detailPage.setDefaultTimeout(15000);
                detailPage.navigate("https://www.zhipin.com/job_detail/" + encryptId + ".html");
                // 命中安全验证/风控页就立即熔断整个补全批，别在已受限状态下继续刷
                if (isSecurityVerifyUrl(detailPage.url())) {
                    riskControlStopped = true;
                    log.warn("补全详情时进入 Boss 安全验证页，立即停止本批任务（url={}）", detailPage.url());
                    break;
                }
                detailPage.waitForSelector("div.job-sec-text",
                        new Page.WaitForSelectorOptions().setTimeout(12000));
                Locator secTexts = detailPage.locator("div.job-sec-text");
                StringBuilder desc = new StringBuilder();
                int secCount = secTexts.count();
                for (int i = 0; i < secCount; i++) {
                    String t = secTexts.nth(i).innerText();
                    if (t != null && !t.trim().isEmpty()) {
                        if (desc.length() > 0) {
                            desc.append("\n\n");
                        }
                        desc.append(t.trim());
                    }
                }
                if (desc.length() > 0) {
                    com.getjobs.application.entity.BossJobDataEntity patch =
                            new com.getjobs.application.entity.BossJobDataEntity();
                    patch.setEncryptId(encryptId);
                    patch.setJobDescription(desc.toString());
                    // 只补空缺字段，不覆盖已有内容
                    bossService.backfillJobFields(encryptId, patch);
                    ok++;
                    consecutiveFail = 0;
                } else {
                    fail++;
                    consecutiveFail++;
                    if (fail <= 3) {
                        log.warn("详情页未取到职位描述（encryptId={}）", encryptId);
                    }
                }
            } catch (Exception e) {
                fail++;
                consecutiveFail++;
                if (fail <= 3) {
                    log.warn("补全岗位详情失败 encryptId={}：{}", encryptId, e.getMessage());
                }
            } finally {
                if (detailPage != null) {
                    try {
                        detailPage.close();
                    } catch (Throwable ignore) {
                    }
                }
            }
            // 连续失败说明被风控或页面异常，本批收手，避免账号风险
            if (consecutiveFail >= 8) {
                log.warn("连续 {} 次补全失败，中止本批详情补全（成功 {} 条）", consecutiveFail, ok);
                break;
            }
            try {
                // 保持接近人工浏览的节奏；考虑到账号已触发过风控，节奏再放慢一档
                Thread.sleep(5000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(5000));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log.info("岗位详情补全完成：成功 {} 条，失败 {} 条", ok, fail);
        return ok;
    }

    /** 从卡片标签里取经验要求 */
    private static String extractExperience(String tags) {
        if (tags == null) {
            return null;
        }
        for (String t : tags.split("\\|")) {
            String v = t == null ? "" : t.trim();
            if (v.contains("经验") || v.matches(".*\\d+\\s*-\\s*\\d+\\s*年.*")) {
                return v;
            }
        }
        return null;
    }

    /** 检索用滚动加载：只滚页面，不点击任何卡片 */
    private void previewScrollToLoadAll(String keyword) {
        int lastCount = -1;
        int stable = 0;
        for (int i = 0; i < 80; i++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                return;
            }
            try {
                page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))");
                int now = countJobCards();
                if (now == lastCount) {
                    stable++;
                } else {
                    stable = 0;
                }
                lastCount = now;
                if (stable >= 6) {
                    break;
                }
            } catch (Exception e) {
                if (!isStaleObjectError(e)) {
                    break;
                }
                PlaywrightUtil.sleep(1);
            }
        }
        log.info("【{}】检索滚动结束，卡片数={}", keyword, countJobCards());
    }

    /** 读取列表页卡片信息（一次 evaluate 取完，避免逐张访问） */
    @SuppressWarnings("unchecked")
    private List<Map<String, String>> readJobCards() {
        List<Map<String, String>> list = new ArrayList<>();
        try {
            // 文本用 encodeURIComponent 转成纯 ASCII 再回传：Windows 下 driver 管道
            // 曾把 UTF-8 文本按 Latin-1 解读，导致入库的岗位名变成 "å¤§æ¨¡å" 这类乱码。
            Object raw = page.evaluate("""
                    () => {
                      const enc = (s) => encodeURIComponent((s || '').trim());
                      return Array.from(document.querySelectorAll('ul.rec-job-list li.job-card-box, ul.job-list-box li.job-card-box'))
                      .map(li => {
                        const a = li.querySelector('a.job-name');
                        const txt = (sel) => { const e = li.querySelector(sel); return e ? (e.textContent || '').trim() : ''; };
                        const tags = Array.from(li.querySelectorAll('.tag-list li')).map(x => (x.textContent || '').trim());
                        return {
                          href: a ? (a.getAttribute('href') || '') : '',
                          title: enc(a ? a.textContent : ''),
                          company: enc(txt('.company-name, .company-info .company-name, .company-info h3, .company-name a, .company-segmentation, .company-info a')),
                          salary: enc(txt('.job-salary') || txt('.salary')),
                          area: enc(txt('.job-area, .job-area-list, .job-area-wrapper, .job-area-box')),
                          tags: enc(tags.join('|'))
                        };
                      });
                    }
                    """);
            if (raw instanceof List<?> rows) {
                for (Object row : rows) {
                    if (!(row instanceof Map<?, ?> m)) {
                        continue;
                    }
                    Map<String, String> card = new LinkedHashMap<>();
                    card.put("encryptId", extractEncryptId(str(m.get("href"))));
                    card.put("title", decodeCardText(m.get("title")));
                    card.put("company", decodeCardText(m.get("company")));
                    card.put("salary", decodeCardText(m.get("salary")));
                    card.put("area", decodeCardText(m.get("area")));
                    card.put("tags", decodeCardText(m.get("tags")));
                    list.add(card);
                }
            }
        } catch (Exception e) {
            log.warn("读取岗位卡片失败：{}", e.getMessage());
        }
        return list;
    }

    /** readJobCards 里用 encodeURIComponent 传回的文本，在这里还原成 UTF-8 */
    private static String decodeCardText(Object value) {
        String s = str(value);
        if (s == null || s.isEmpty()) {
            return s;
        }
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return s;
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o).trim();
    }

    private static String trimToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s.trim();
    }

    /** 公司名归一化：去首尾空白、去省略号（列表卡片里公司名会被截断成"XX集团..."） */
    private static String normalizeCompany(String company) {
        if (company == null) {
            return null;
        }
        String c = company.replace("...", "").replace("…", "").trim();
        return c.isEmpty() ? null : c;
    }

    /** 该公司是否已经投递过（公司级去重） */
    private boolean isDeliveredCompany(String company) {
        String c = normalizeCompany(company);
        return c != null && deliveredCompanies.contains(c);
    }

    /**
     * 岗位分类标签：能识别出目标方向就返回具体方向；
     * 识别不出（与目标方向不相关）的统一归入"开发"，保证每个岗位都有分类标签。
     * 注意：投递过滤仍用 classifyDirection 的原值判断，不相关岗位只是有标签，不会投递。
     */
    private static String directionOrDefault(String title) {
        String d = classifyDirection(title);
        return d != null ? d : "开发";
    }

    /** 岗位方向归类：小程序/全栈/AI应用/AI开发/Python；不属于目标方向返回 null */
    private static String classifyDirection(String title) {
        if (title == null || title.isEmpty()) {
            return null;
        }
        String t = title.toLowerCase(Locale.ROOT);
        // 明确非技术职能（会计/运营/设计等）直接判为不相关，避免"AI"等字样误命中
        if (NON_TECH_ROLE.matcher(t).find()) {
            return null;
        }
        if (t.contains("小程序") || t.contains("uniapp") || t.contains("uni-app") || t.contains("微信开发")) {
            return "小程序开发";
        }
        if (t.contains("全栈")) {
            return "全栈开发";
        }
        if (t.contains("ai应用") || t.contains("ai 应用") || t.contains("大模型应用") || t.contains("ai落地")
                || t.contains("智能体") || t.contains("agent") || t.contains("rag")) {
            return "AI应用";
        }
        if (AI_WORD.matcher(t).find() || t.contains("人工智能") || t.contains("算法") || t.contains("机器学习")
                || t.contains("深度学习") || t.contains("大模型") || t.contains("llm") || t.contains("nlp")
                || t.contains("视觉") || t.contains("模型")) {
            return "AI开发";
        }
        if (t.contains("python") || t.contains("django") || t.contains("flask") || t.contains("fastapi")
                || t.contains("爬虫")) {
            return "Python及相关技术";
        }
        return null;
    }

    /** 从卡片标签里取学历要求 */
    private static String extractDegree(String tags) {
        if (tags == null) {
            return null;
        }
        for (String t : tags.split("\\|")) {
            String v = t == null ? "" : t.trim();
            if (v.contains("学历") || v.contains("本科") || v.contains("硕士") || v.contains("博士")
                    || v.contains("大专") || v.contains("中专") || v.contains("高中")) {
                return v;
            }
        }
        return null;
    }

    /** 黑名单命中判断（公司/岗位） */
    private boolean isBlacklisted(String company, String jobName) {
        try {
            if (company != null && blackCompanies != null) {
                for (String b : blackCompanies) {
                    if (b != null && !b.isEmpty() && company.contains(b)) {
                        return true;
                    }
                }
            }
            if (jobName != null && blackJobs != null) {
                for (String b : blackJobs) {
                    if (b != null && !b.isEmpty() && jobName.contains(b)) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * 获取结果列表
     */
    public List<Job> getResultList() {
        return new ArrayList<>(resultList);
    }

    /**
     * 更新黑名单（从聊天记录中）
     */
    public Map<String, Set<String>> updateBlacklistFromChats() {
        page.navigate("https://www.zhipin.com/web/geek/chat");
        PlaywrightUtil.sleep(3);

        int newBlacklistCount = 0;
        boolean shouldBreak = false;
        while (!shouldBreak) {
            try {
                Locator bottomLocator = page.locator(FINISHED_TEXT);
                if (bottomLocator.count() > 0 && "没有更多了".equals(bottomLocator.textContent())) {
                    shouldBreak = true;
                }
            } catch (Exception ignore) {
            }

            Locator items = page.locator(CHAT_LIST_ITEM);
            int itemCount = items.count();

            for (int i = 0; i < itemCount; i++) {
                try {
                    Locator companyElements = page.locator(COMPANY_NAME_IN_CHAT);
                    Locator messageElements = page.locator(LAST_MESSAGE);

                    if (i >= companyElements.count() || i >= messageElements.count()) {
                        break;
                    }

                    String companyName = null;
                    String message = null;
                    int retryCount = 0;

                    while (true) {
                        try {
                            companyName = companyElements.nth(i).textContent();
                            message = messageElements.nth(i).textContent();
                            break;
                        } catch (Exception e) {
                            retryCount++;
                            if (retryCount >= 2) {
                                log.info("尝试获取元素文本2次失败，放弃本次获取");
                                break;
                            }
                            log.info("页面元素已变更，正在重试第{}次获取元素文本...", retryCount);
                            PlaywrightUtil.sleep(1);
                        }
                    }

                    if (companyName != null && message != null) {
                        boolean match = message.contains("不") || message.contains("感谢") || message.contains("但")
                                || message.contains("遗憾") || message.contains("需要本") || message.contains("对不");
                        boolean nomatch = message.contains("不是") || message.contains("不生");
                        if (match && !nomatch) {
                            if (blackCompanies.stream().anyMatch(companyName::contains)) {
                                continue;
                            }
                            companyName = companyName.replaceAll("\\.{3}", "");
                            if (companyName.matches(".*(\\p{IsHan}{2,}|[a-zA-Z]{4,}).*")) {
                                blackCompanies.add(companyName);
                                // 保存到数据库
                                bossService.addBlacklist("company", companyName);
                                newBlacklistCount++;
                                log.info("黑名单公司：【{}】，信息：【{}】", companyName, message);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.error("寻找黑名单公司异常...", e);
                }
            }

            try {
                Locator scrollElement = page.locator(SCROLL_LOAD_MORE);
                if (scrollElement.count() > 0) {
                    scrollElement.scrollIntoViewIfNeeded();
                } else {
                    page.evaluate("window.scrollTo(0, document.body.scrollHeight);");
                }
            } catch (Exception e) {
                log.error("滚动元素出错", e);
                break;
            }
        }
        log.info("黑名单公司数量：{}，本次新增：{}", (blackCompanies != null ? blackCompanies.size() : 0), newBlacklistCount);

        Map<String, Set<String>> result = new HashMap<>();
        result.put("blackCompanies", new HashSet<>(blackCompanies != null ? blackCompanies : Collections.emptySet()));
        result.put("blackRecruiters", new HashSet<>(blackRecruiters != null ? blackRecruiters : Collections.emptySet()));
        result.put("blackJobs", new HashSet<>(blackJobs != null ? blackJobs : Collections.emptySet()));
        return result;
    }

    private void postJobByCity(String cityCode) {
        String searchUrl = getSearchUrl(cityCode);
        List<String> keywords = config.getKeywords() == null ? Collections.emptyList() : config.getKeywords();
        for (int keywordIndex = 0; keywordIndex < keywords.size(); keywordIndex++) {
            String keyword = keywords.get(keywordIndex);
            this.currentKeyword = keyword;
            // 检查是否需要停止
            if (shouldStopCallback.get()) {
                progressCallback.accept("用户取消投递", 0, 0);
                return;
            }
            // 今日沟通次数已用尽，剩余关键词不再尝试
            if (greetingQuotaExhausted) {
                log.warn("今日沟通次数已达上限，跳过剩余关键词：{}", keyword);
                return;
            }

            int postCount = 0;
            // 使用 URLEncoder 对关键词进行编码
            String encodedKeyword = URLEncoder.encode(keyword, StandardCharsets.UTF_8);

            String url = searchUrl + (searchUrl.contains("?") ? "&" : "?") + "query=" + encodedKeyword;
            // 单个关键词失败不该让整个投递任务中止，下面整段都包在 try 里
            try {
            // 进列表页 + 等列表渲染，整段带重试
            openJobListWithRetry(keyword, url, cityCode);

            // 1. 基于 footer 出现滚动到底，确保加载全部岗位
            int lastCount = -1;
            int stableTries = 0;
            int staleHits = 0;
            // 上限 300 轮：原来写的是 5000，而且 stableTries 只触发强制触底、从不退出循环，
            // 一旦 footer 选择器匹配不到就会空转几千轮，每轮一次 evaluate + count，
            // 能把 playwright 线程占死几十分钟 —— 整个应用跟着卡住、投递任务也永远结束不了。
            boolean loadedAll = false;
            for (int i = 0; i < 300; i++) {
                // 停止检查：滚动加载过程中也要及时响应
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return;
                }
                // 滚动加载期间 Boss 会频繁增删 frame，Playwright 派发这些事件时可能
                // 引用到已销毁的 frame（Object doesn't exist: frame@...），异常会顺着
                // 当时在飞的那个调用抛出来。这类异常和调用本身无关，跳过这一轮继续滚就行。
                try {
                    // footer 可见不能立刻就当作"加载完了"：窗口最大化时首屏很短，
                    // 第一轮 footer 就是可见的，会导致只拿到首屏 15 个岗位就退出
                    // （实测同样的搜索条件，正常滚完是 300 个）。
                    // 必须先滚一段、并且连着几轮没有新增岗位，footer 才算数。
                    boolean footerVisible = false;
                    Locator footer = page.locator("div#footer, #footer");
                    if (footer.count() > 0 && footer.first().isVisible()) {
                        footerVisible = true;
                    }
                    if (footerVisible && stableTries >= 2) {
                        log.info("【{}】已滚动到底部且连续 {} 轮无新增，判定加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                    // 按视口高度的90%渐进滚动，触发懒加载
                    page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))");

                    // 获取卡片数量变化，判断是否需要强制触底
                    Locator cardsProbe = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                    int currentCount = cardsProbe.count();
                    if (currentCount == lastCount) {
                        stableTries++;
                    } else {
                        stableTries = 0;
                    }
                    lastCount = currentCount;

                    if (stableTries >= 3) { // 连续多次无新增，则强制触底一次
                        page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)");
                        // 触底不再等待，继续检测 footer 出现
                    }
                    // 强制触底之后仍然连着好几轮没有新岗位，就认定加载完了。
                    // 不能只靠 footer —— Boss 有些版式根本没有 #footer，只等它就是死循环。
                    if (stableTries >= 8) {
                        log.info("【{}】连续 {} 轮没有新增岗位，判定已加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                } catch (Exception e) {
                    if (!isStaleObjectError(e)) {
                        throw e;
                    }
                    staleHits++;
                    if (staleHits > 20) {
                        log.warn("【{}】滚动期间反复出现失效对象异常({}次)，停止继续加载", keyword, staleHits);
                        break;
                    }
                    PlaywrightUtil.sleep(1);
                }
            }
            if (!loadedAll) {
                log.warn("【{}】滚动到达 300 轮上限仍未确认加载完毕，按当前已加载的岗位继续", keyword);
            }
            // 统计最终岗位数量
            int loadedCount = countJobCards();
            log.info("【{}】岗位已全部加载，总数:{}", keyword, loadedCount);
            progressCallback.accept("岗位加载完成：" + keyword, 0, loadedCount);

            // 预扫描每张卡片的 encrypt_id：列表本身会重复（多关键词/多城市/懒加载回填），
            // 先按卡片顺序记录目标职位，命中"已投递/本批次已处理"的直接跳过，不再点开。
            Map<Integer, String> cardEncryptIds = scanCardEncryptIds();
            int skippedDelivered = 0;
            int skippedRepeated = 0;

            // 2. 回到页面顶部
            page.evaluate("window.scrollTo(0, 0);");
            PlaywrightUtil.sleep(1);

            // 3. 逐个遍历所有岗位
            Locator cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
            int count = cards.count();
            for (int i = 0; i < count; i++) {
                // 检查是否需要停止
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", i, count);
                    return;
                }

                // 列表页已知的职位标识：已投递过或本次已处理过，直接跳过，避免重复打招呼
                String plannedEncryptId = cardEncryptIds.get(i);
                if (plannedEncryptId != null) {
                    if (deliveredEncryptIds.contains(plannedEncryptId)) {
                        log.info("被过滤：已投递过 | 岗位序号：{} | encryptId：{}", i + 1, plannedEncryptId);
                        skippedDelivered++;
                        continue;
                    }
                    if (handledEncryptIds.contains(plannedEncryptId)) {
                        log.info("被过滤：本次搜索重复出现 | 岗位序号：{} | encryptId：{}", i + 1, plannedEncryptId);
                        skippedRepeated++;
                        continue;
                    }
                }

                // 重新获取卡片，避免元素过期
                cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                // 在点击卡片时同步等待岗位详情接口返回，随后解析并入库
                Response detailResp = null;
                try {
                    if (i == 0 && count > 1) {
                        // 第一个卡片默认展开不会触发请求：先切到第二个，再切回第一个，并在返回第一个时监听响应
                        final Locator secondCard = cards.nth(1);
                        secondCard.click();
                        PlaywrightUtil.sleep(1);
                        final Locator firstCard = cards.nth(0);
                        detailResp = page.waitForResponse(r -> {
                            try {
                                return r.url() != null && r.url().contains("/wapi/zpgeek/job/detail.json")
                                        && "GET".equalsIgnoreCase(r.request().method());
                            } catch (Throwable ignore) { return false; }
                        }, firstCard::click);
                    } else {
                        final Locator cardToClick = cards.nth(i);
                        detailResp = page.waitForResponse(r -> {
                            try {
                                return r.url() != null && r.url().contains("/wapi/zpgeek/job/detail.json")
                                        && "GET".equalsIgnoreCase(r.request().method());
                            } catch (Throwable ignore) { return false; }
                        }, cardToClick::click);
                    }
                } catch (Throwable ignore) {
                }
                PlaywrightUtil.sleep(1);

                // 统一从请求返回的 JSON 中获取数据并做过滤
                String jobName = null;
                String jobSalary = null;
                java.util.List<String> tags = new java.util.ArrayList<>();
                String jobDesc = null;
                String bossName = null;
                String bossActive = null;
                String bossCompany = null;
                String bossJobTitle = null;
                String jobEncryptId = null;
                String jobPublishDate = null;
                String jobStatusDesc = null;

                if (detailResp != null) {
                    try {
                        String body = detailResp.text();
                        // 保存原始 JSON 便于调试
                        appendRawJson(body);
                        // 解析并入库（仅在点击卡片触发时执行）
                        processJobDetailJsonAndInsert(body);

                        // 从 JSON 构建用于投递与过滤的字段
                        org.json.JSONObject root = new org.json.JSONObject(body);
                        org.json.JSONObject zpData = root.optJSONObject("zpData");
                        org.json.JSONObject jobInfo = zpData != null ? zpData.optJSONObject("jobInfo") : null;
                        org.json.JSONObject brand = zpData != null ? zpData.optJSONObject("brandComInfo") : null;
                        org.json.JSONObject boss = zpData != null ? zpData.optJSONObject("bossInfo") : null;

                        if (jobInfo != null) {
                            jobEncryptId = jobInfo.optString("encryptId", null);
                            jobName = jobInfo.optString("jobName", "");
                            jobSalary = jobInfo.optString("salaryDesc", "");
                            String city = jobInfo.optString("locationName", "");
                            String exp = jobInfo.optString("experienceName", "");
                            String deg = jobInfo.optString("degreeName", "");
                            if (!city.isEmpty()) tags.add(city);
                            if (!exp.isEmpty()) tags.add(exp);
                            if (!deg.isEmpty()) tags.add(deg);
                            jobDesc = jobInfo.optString("postDescription", "");
                            jobStatusDesc = jobInfo.optString("jobStatusDesc", "");
                            // Boss 网页端未暴露职位发布时间；接口若哪天补了字段，这里无需再改
                            jobPublishDate = jobInfo.optString("publishTime", "");
                            if (jobPublishDate.isEmpty()) jobPublishDate = jobInfo.optString("jobTime", "");
                        }

                        if (boss != null) {
                            bossName = boss.optString("name", "");
                            bossActive = boss.optString("activeTimeDesc", "");
                            bossJobTitle = boss.optString("title", "");
                        }

                        if (brand != null) {
                            bossCompany = brand.optString("brandName", "");
                        }
                    } catch (Throwable e) {
                        log.debug("点击卡片后解析岗位详情用于过滤失败：{}", e.getMessage());
                    }
                }

                // 过滤（全部基于 JSON 字段），并输出过滤原因
                if (jobName != null && blackJobs != null && blackJobs.stream().anyMatch(jobName::contains)) {
                    String term = findMatchedTerm(blackJobs, jobName);
                    log.info("被过滤：职位黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName, term != null ? term : "");
                    continue;
                }
                // HR活跃状态过滤：当开启过滤开关且活跃描述包含“年”时，视为不活跃
                boolean hrInactiveByYear = bossActive != null && bossActive.contains("年");
                if (Boolean.TRUE.equals(config.getFilterDeadHR()) && hrInactiveByYear) {
                    log.info("被过滤：HR活跃状态包含‘年’ | 公司：{} | 岗位：{} | 活跃：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossActive);
                    continue;
                }
                if (bossCompany != null && blackCompanies != null && blackCompanies.stream().anyMatch(bossCompany::contains)) {
                    String term = findMatchedTerm(blackCompanies, bossCompany);
                    log.info("被过滤：公司黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany, jobName != null ? jobName : "", term != null ? term : "");
                    continue;
                }
                if (bossJobTitle != null && blackRecruiters != null && blackRecruiters.stream().anyMatch(bossJobTitle::contains)) {
                    String term = findMatchedTerm(blackRecruiters, bossJobTitle);
                    log.info("被过滤：招聘者黑名单命中 | 公司：{} | 岗位：{} | 招聘者：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossJobTitle, term != null ? term : "");
                    continue;
                }

                // 详情接口没返回时退回列表页预扫描到的标识；两者都没有则无法判重，直接跳过
                if (jobEncryptId == null || jobEncryptId.trim().isEmpty()) {
                    jobEncryptId = plannedEncryptId;
                }
                if ((jobEncryptId == null || jobEncryptId.trim().isEmpty())
                        && jobKey(bossCompany, jobName, bossName) == null) {
                    log.warn("被过滤：无法识别职位标识，为避免重复投递跳过 | 公司：{} | 岗位：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "");
                    continue;
                }

                // 岗位方向过滤：排除销售类 / 陪跑类岗位
                if (jobName != null && EXCLUDE_ROLE.matcher(jobName).find()) {
                    log.info("被过滤：销售/陪跑类岗位 | 公司：{} | 岗位：{}",
                            bossCompany != null ? bossCompany : "", jobName);
                    continue;
                }

                // 岗位相关性过滤：只投 AI / 大模型 / Python / 全栈 / 小程序 方向的岗位，
                // 其余（代账会计、社群运营、纯 Java、行政人事等）一律不投递
                String jobDirection = classifyDirection(jobName);
                if (jobDirection == null) {
                    log.info("被过滤：岗位方向不匹配 | 公司：{} | 岗位：{}",
                            bossCompany != null ? bossCompany : "", jobName != null ? jobName : "");
                    continue;
                }

                // 公司级去重：同一家公司此前已投过（或本轮已投过），不再重复沟通
                if (bossCompany != null && isDeliveredCompany(bossCompany)) {
                    log.info("被过滤：该公司已投递过 | 公司：{} | 岗位：{}",
                            bossCompany, jobName != null ? jobName : "");
                    continue;
                }

                // 去重：已投递过 / 本批次已处理过（跨关键词、跨城市、同公司同岗位同HR）
                String skipReason = skipReason(jobEncryptId, bossCompany, jobName, bossName);
                if (skipReason != null) {
                    log.info("被过滤：{} | 公司：{} | 岗位：{} | encryptId：{}", skipReason,
                            bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", jobEncryptId != null ? jobEncryptId : "");
                    if ("已投递过".equals(skipReason)) {
                        skippedDelivered++;
                    } else {
                        skippedRepeated++;
                    }
                    continue;
                }
                // 真正开始投递前先占位，防止同一职位在后续关键词里再次命中
                if (jobEncryptId != null && !jobEncryptId.trim().isEmpty()) {
                    handledEncryptIds.add(jobEncryptId.trim());
                }
                String handledKey = jobKey(bossCompany, jobName, bossName);
                if (handledKey != null) {
                    handledJobKeys.add(handledKey);
                }

                // 创建Job对象（全部基于 JSON 字段）
                Job job = new Job();
                job.setJobName(jobName != null ? jobName : "");
                job.setSalary(jobSalary != null ? jobSalary : "");
                job.setJobArea(String.join(", ", tags));
                job.setCompanyName(bossCompany != null ? bossCompany : "");
                job.setRecruiter(bossName != null ? bossName : "");
                job.setJobInfo(jobDesc != null ? jobDesc : "");

                // 输出
                progressCallback.accept("正在投递：" + jobName, i + 1, count);
                logDeliveryDetail(i + 1, count, keyword, job, jobEncryptId, jobPublishDate,
                        jobStatusDesc, bossName, bossJobTitle, bossActive);
                if (resumeSubmission(keyword, job, jobEncryptId)) {
                    postCount++;
                } else {
                    log.info("[投递结果] 状态=未成功 | 招聘单位={} | 岗位={} | 时间={}",
                            dashIfBlank(job.getCompanyName()), dashIfBlank(job.getJobName()), currentTimestamp());
                }
                if (greetingQuotaExhausted) {
                    log.warn("今日沟通次数已达上限，提前结束【{}】的投递 | 已成功 {} 个", keyword, postCount);
                    break;
                }

                // 为避免点击下面的卡片触发页面刷新：在点击5个卡片之后，每次点击后适度下滑
                try {
                    if (i >= 5) {
                        page.evaluate("window.scrollBy(0, 140);");
                        PlaywrightUtil.sleep(1);
                    }
                } catch (Throwable ignore) {}

                // 按 wait_time 降速，别把风控刷出来
                pauseBetweenJobs();

                // 停顿期间可能已经被弹到安全验证页，发现了就停下来等人工过验证，
                // 而不是继续闷头点下去（继续点只会让后面的关键词全部失败）
                if (isSecurityVerifyUrl(safeUrl())) {
                    log.warn("【{}】遍历过程中被跳转到安全验证页：{}", keyword, safeUrl());
                    if (progressCallback != null) {
                        progressCallback.accept("触发Boss安全校验，请在浏览器中手动完成验证", i + 1, count);
                    }
                    waitForSliderVerify(page);
                }
            }
            log.info("【{}】岗位已投递完毕！已投递岗位数量:{} | 跳过已投递:{} | 跳过重复:{}",
                    keyword, postCount, skippedDelivered, skippedRepeated);
            } catch (Exception e) {
                if (isBrowserClosedError(e)) {
                    browserGone = true;
                    log.error("【{}】执行中浏览器已被关闭，终止本次投递任务：{}", keyword, e.getMessage());
                    if (progressCallback != null) {
                        progressCallback.accept("浏览器已被关闭，投递任务已中止；重新启动任务会自动重开浏览器", 0, 0);
                    }
                    return;
                }
                if (isRiskControlError(e)) {
                    riskControlStopped = true;
                    log.error("【{}】疑似触发 Boss 风控，已停止本轮任务：{}", keyword, e.getMessage());
                    if (progressCallback != null) {
                        progressCallback.accept("疑似触发 Boss 风控，任务已停止；请按平台提示人工处理，勿连续重试", 0, 0);
                    }
                    return;
                }
                log.error("【{}】处理失败，跳过该关键词继续下一个：{}", keyword, e.getMessage(), e);
                if (progressCallback != null) {
                    progressCallback.accept("关键词[" + keyword + "]失败已跳过：" + e.getMessage(), 0, 0);
                }
            }
            boolean hasMore = keywordIndex < keywords.size() - 1;
            if (hasMore && !browserGone && !riskControlStopped && !greetingQuotaExhausted && !isStopRequested()) {
                pauseBetweenKeywords();
            }
        }
    }

    /**
     * 解析岗位详情 JSON 并进行入库与黑名单处理（只在点击卡片时调用）。
     */
    private void processJobDetailJsonAndInsert(String body) {
        if (body == null || body.isEmpty()) return;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return;

            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            JSONObject brand = zpData.optJSONObject("brandComInfo");
            JSONObject bossInfo = zpData.optJSONObject("bossInfo");
            if (jobInfo == null) return;

            String encryptId = jobInfo.optString("encryptId", null);
            String encryptUserId = jobInfo.optString("encryptUserId", null);
            if (encryptUserId == null && bossInfo != null) {
                // 兼容部分页面字段落在 bossInfo 内
                encryptUserId = bossInfo.optString("encryptUserId", null);
                if (encryptUserId == null) {
                    // 进一步兼容可能的字段命名
                    encryptUserId = bossInfo.optString("encryptBossId", null);
                }
            }
            if (encryptId != null && encryptUserId != null) {
                encryptIdToUserId.put(encryptId, encryptUserId);
            }

            com.getjobs.application.entity.BossJobDataEntity entity = new com.getjobs.application.entity.BossJobDataEntity();
            entity.setJobName(jobInfo.optString("jobName", null));
            entity.setSalary(jobInfo.optString("salaryDesc", null));
            entity.setLocation(jobInfo.optString("locationName", null));
            entity.setExperience(jobInfo.optString("experienceName", null));
            entity.setDegree(jobInfo.optString("degreeName", null));
            entity.setJobDescription(jobInfo.optString("postDescription", null));
            entity.setRecruitmentStatus(jobInfo.optString("jobStatusDesc", null));
            entity.setCompanyAddress(jobInfo.optString("address", null));
            entity.setEncryptId(encryptId);
            entity.setEncryptUserId(encryptUserId);

            entity.setCompanyName(brand != null ? brand.optString("brandName", null) : null);
            entity.setIndustry(brand != null ? brand.optString("industryName", null) : null);
            entity.setIntroduce(brand != null ? brand.optString("introduce", null) : null);
            entity.setFinancingStage(brand != null ? brand.optString("stageName", null) : null);
            entity.setCompanyScale(brand != null ? brand.optString("scaleName", null) : null);

            entity.setHrName(bossInfo != null ? bossInfo.optString("name", null) : null);
            entity.setHrPosition(bossInfo != null ? bossInfo.optString("title", null) : null);
            entity.setHrActiveStatus(bossInfo != null ? bossInfo.optString("activeTimeDesc", null) : null);

            if (encryptId != null && !encryptId.isEmpty()) {
                entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            }

            // 黑名单处理
            boolean filtered = false;
            String companyName = entity.getCompanyName() != null ? entity.getCompanyName() : "";
            String positionName = entity.getJobName() != null ? entity.getJobName() : "";
            String hrPosition = entity.getHrPosition() != null ? entity.getHrPosition() : "";
            try {
                if (blackCompanies != null && blackCompanies.stream().anyMatch(companyName::contains)) filtered = true;
                if (!filtered && blackJobs != null && blackJobs.stream().anyMatch(positionName::contains)) filtered = true;
                if (!filtered && blackRecruiters != null && blackRecruiters.stream().anyMatch(hrPosition::contains)) filtered = true;
            } catch (Throwable ignore) {}

            // HR活跃状态过滤：开启过滤且活跃描述包含“年”，则标记为已过滤，但仍入库
            if (!filtered && Boolean.TRUE.equals(config.getFilterDeadHR())) {
                String hrActive = entity.getHrActiveStatus();
                if (hrActive != null && hrActive.contains("年")) {
                    filtered = true;
                }
            }

            entity.setDeliveryStatus(filtered ? "已过滤" : "未投递");
            entity.setKeyword(currentKeyword);
            entity.setDirection(directionOrDefault(entity.getJobName()));

            // 入库（若不存在），优先以 encrypt_id + encrypt_user_id 去重；若 userId 缺失，则以 encrypt_id 去重
            if (encryptId != null) {
                try {
                    // 唯一索引建在 encrypt_id 上：判重必须按 encrypt_id，
                    // 否则检索阶段已入库（encrypt_user_id 为空）的记录会被漏判，insert 撞唯一约束
                    boolean exists = bossService.existsBossJobByEncryptId(encryptId);
                    if (!exists) {
        bossService.insertBossJob(entity);
                        log.debug("岗位入库：{} | 公司：{} | HR：{} | 状态：{}", entity.getJobName(), entity.getCompanyName(), entity.getHrName(), entity.getDeliveryStatus());
                    } else {
                        // 早期入库的记录可能缺公司名/关键词，用详情数据补齐（不覆盖已有值）
                        bossService.backfillJobFields(encryptId, entity);
                    }
                } catch (Exception e) {
                    log.warn("岗位入库失败：{}", e.getMessage());
                    // 兜底：并发或历史脏数据导致撞唯一约束时，改为回填补齐
                    try {
                        bossService.backfillJobFields(encryptId, entity);
                    } catch (Exception ignore) {
                    }
                }
            }
        } catch (Throwable e) {
            log.debug("解析岗位详情 JSON 失败：{}", e.getMessage());
        }
    }

    public String decodeSalary(String text) {
        if (text == null || text.isEmpty()) return text;
        Map<Character, Character> fontMap = new HashMap<>();
        fontMap.put('\uE8F0', '0');
        fontMap.put('\uE8F1', '1');
        fontMap.put('\uE8F2', '2');
        fontMap.put('\uE8F3', '3');
        fontMap.put('\uE8F4', '4');
        fontMap.put('\uE8F5', '5');
        fontMap.put('\uE8F6', '6');
        fontMap.put('\uE8F7', '7');
        fontMap.put('\uE8F8', '8');
        fontMap.put('\uE8F9', '9');
        // 2026-11 起 Boss 换成另一套码位：U+E031~U+E03A 依次表示 0~9
        final char altBase = '\uE031';
        StringBuilder result = new StringBuilder();
        for (char c : text.toCharArray()) {
            Character mapped = fontMap.get(c);
            if (mapped != null) {
                result.append(mapped);
            } else if (c >= altBase && c <= altBase + 9) {
                result.append((char) ('0' + (c - altBase)));
            } else {
                result.append(c);
            }
        }
        return result.toString();
    }

    // 安全获取单个文本内容
    public String safeText(Locator root, String selector) {
        Locator node = root.locator(selector);
        try {
            if (node.count() > 0 && node.innerText() != null) {
                return node.innerText().trim();
            }
        } catch (Exception e) {
            // ignore
        }
        return "";
    }

    // 安全获取多个文本内容
    public List<String> safeAllText(Locator root, String selector) {
        try {
            return root.locator(selector).allInnerTexts();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // Boss姓名+活跃状态拆分
    public String[] splitBossName(String raw) {
        String[] bossParts = raw.trim().split("\\s+");
        String bossName = bossParts[0];
        String bossActive = bossParts.length > 1 ? String.join(" ", Arrays.copyOfRange(bossParts, 1, bossParts.length)) : "";
        return new String[]{bossName, bossActive};
    }

    // Boss公司+职位拆分
    public String[] splitBossTitle(String raw) {
        String[] parts = raw.trim().split(" · ");
        String company = parts[0];
        String job = parts.length > 1 ? parts[1] : "";
        return new String[]{company, job};
    }

    // 匹配命中词条（用于日志输出过滤原因）
    private String findMatchedTerm(java.util.Collection<String> patterns, String text) {
        if (patterns == null || text == null) return null;
        try {
            for (String p : patterns) {
                if (p != null && !p.isEmpty() && text.contains(p)) {
                    return p;
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    public static String buildSearchUrl(BossConfig config, String cityCode) {
        String baseUrl = "https://www.zhipin.com/web/geek/jobs";
        if (config == null) {
            return baseUrl;
        }
        List<String> params = new ArrayList<>();
        addParam(params, JobUtils.appendParam("city", cityCode));
        addParam(params, JobUtils.appendParam("jobType", config.getJobType()));
        addParam(params, JobUtils.appendListParam("salary", config.getSalary()));
        addParam(params, JobUtils.appendListParam("experience", config.getExperience()));
        addParam(params, JobUtils.appendListParam("degree", config.getDegree()));
        addParam(params, JobUtils.appendListParam("scale", config.getScale()));
        addParam(params, JobUtils.appendListParam("industry", config.getIndustry()));
        addParam(params, JobUtils.appendListParam("stage", config.getStage()));
        if (params.isEmpty()) {
            return baseUrl;
        }
        return baseUrl + "?" + String.join("&", params);
    }

    private static void addParam(List<String> params, String param) {
        if (param == null || param.isEmpty()) {
            return;
        }
        params.add(param.startsWith("&") ? param.substring(1) : param);
    }

    private String getSearchUrl(String cityCode) {
        return buildSearchUrl(config, cityCode);
    }

    /**
     * 进入岗位列表页。
     * <p>
     * 优先模拟真人路径：回首页 -> 在搜索框里逐字输入关键词 -> 点搜索按钮，
     * 而不是冷启动直接把拼好的列表页 URL 丢给浏览器。
     * <p>
     * UI 搜索只能带上关键词和首页当前城市，config 里的城市/薪资/经验等筛选项仍然只能靠 URL，
     * 所以落地之后如果条件对不上，会再做一次同标签页跳转 —— 此时已经是热会话 + 同源 referer，
     * 和冷启动直闯不是一回事。UI 搜索任何一步失败都会退回原来的直接跳转，不影响主流程。
     */
    private void openJobList(String keyword, String targetUrl, String cityCode) {
        boolean uiSearchDone = USE_UI_SEARCH && searchFromHomePage(keyword);
        if (!uiSearchDone) {
            navigateToJobList(targetUrl);
        } else if (needsUrlFilters(targetUrl, cityCode)) {
            log.info("【{}】UI搜索已落地，补充筛选条件跳转：{}", keyword, targetUrl);
            navigateToJobList(targetUrl);
        }
        warnIfSecurityCheck(keyword);
    }

    /**
     * 在 Boss 首页搜索框里做一次真实的 UI 搜索。
     *
     * @return 是否成功落到岗位列表页
     */
    private boolean searchFromHomePage(String keyword) {
        try {
            String current = page.url();
            if (current == null || !current.startsWith(BOSS_HOME_URL) || current.contains("/web/geek/")) {
                navigateTo(BOSS_HOME_URL);
            }
            // 首页落地后还会自己跳一次（/shanghai/?seoRefer=index 之类），
            // 不等它跳完就找搜索框，会卡在 "waiting for navigation to finish" 直到超时
            waitForPageSettled();

            Locator input = page.locator(HOME_SEARCH_INPUT).first();
            input.waitFor(new Locator.WaitForOptions().setTimeout(10_000));
            input.click();
            input.fill("");
            // 逐字输入，模拟真人打字节奏；一次性 fill 在输入行为层面太干净了
            input.pressSequentially(keyword, new Locator.PressSequentiallyOptions().setDelay(140));
            PlaywrightUtil.sleep(1);

            Locator searchBtn = page.locator(HOME_SEARCH_BUTTON).first();
            if (searchBtn.count() > 0) {
                searchBtn.click();
            } else {
                input.press("Enter");
            }
            // 表单提交是当前标签页跳转；若 Boss 改成新开标签页，这里会超时并退回直接跳转
            page.waitForURL("**/web/geek/jobs**", new Page.WaitForURLOptions().setTimeout(15_000));
            log.info("【{}】已通过首页搜索框进入岗位列表：{}", keyword, page.url());
            return true;
        } catch (Exception e) {
            log.warn("【{}】首页UI搜索失败，退回直接跳转：{}", keyword, e.getMessage());
            return false;
        }
    }

    /**
     * UI 搜索落地后，判断还需不需要用 URL 把筛选条件补上。
     */
    private boolean needsUrlFilters(String targetUrl, String cityCode) {
        String landed = page.url();
        if (landed == null) {
            return true;
        }
        // 首页搜索用的是首页当前城市，不一定等于配置里的城市
        if (cityCode != null && !cityCode.isEmpty() && !landed.contains("city=" + cityCode)) {
            return true;
        }
        // 除 city/query 外还有别的筛选项（薪资、经验、学历……），UI 搜索带不上
        int queryStart = targetUrl.indexOf('?');
        if (queryStart < 0) {
            return false;
        }
        for (String param : targetUrl.substring(queryStart + 1).split("&")) {
            int eq = param.indexOf('=');
            String name = eq < 0 ? param : param.substring(0, eq);
            String value = eq < 0 ? "" : param.substring(eq + 1);
            if (value.isEmpty() || "city".equals(name) || "query".equals(name)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private void navigateToJobList(String url) {
        navigateTo(url);
    }

    /**
     * 导航并重试一次。
     * <p>
     * Boss 页面自己会做客户端跳转，撞上时 Playwright 报 net::ERR_ABORTED；
     * 这类失败重试一次基本就过了，不该让整个投递任务因此中止。
     */
    private void navigateTo(String url) {
        // Boss 的 SPA 在网络不佳或被限流时，15 秒常常不够，之前实测连着两次都超时
        Page.NavigateOptions options = new Page.NavigateOptions()
                .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)
                .setTimeout(45_000);
        try {
            page.navigate(url, options);
        } catch (Exception first) {
            // 导航期间页面自己又跳了一次时，Playwright 会抛 "Object doesn't exist: request@/frame@"，
            // 但页面其实已经到位了。先看落地 URL，别白白重试一遍。
            if (landedOn(url)) {
                log.debug("导航报了失效对象异常但页面已到位，忽略：{}", first.getMessage());
                settleAfterNavigation();
                return;
            }
            log.warn("导航失败，1秒后重试一次：{} | {}", url, first.getMessage());
            PlaywrightUtil.sleep(1);
            try {
                page.navigate(url, options);
            } catch (Exception second) {
                if (!landedOn(url)) {
                    throw second;
                }
                log.debug("重试同样报失效对象异常但页面已到位，忽略：{}", second.getMessage());
            }
        }
        settleAfterNavigation();
    }

    /**
     * 判断页面是否已经落在目标地址上（只比较路径，查询参数会被 Boss 改写）。
     */
    private boolean landedOn(String targetUrl) {
        try {
            String current = page.url();
            if (current == null) {
                return false;
            }
            String targetPath = targetUrl.split("\\?")[0];
            return current.startsWith(targetPath);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 等页面真正稳定下来再继续。
     * <p>
     * DOMCONTENTLOADED 返回之后 Boss 还会自己做客户端跳转，此时 frame 被替换，
     * 后续任何 locator 调用都会报 "Object doesn't exist: frame@..."。
     */
    private void settleAfterNavigation() {
        waitForPageSettled();
    }

    /**
     * 等页面进入 domcontentloaded，最多等 {@value #LOAD_STATE_TIMEOUT} 毫秒。
     * <p>
     * 两个坑都踩过了：
     * 一是不能等 LOAD/NETWORKIDLE —— Boss 是 SPA + WebSocket 长连接，这两个状态可能永远不到；
     * 二是必须显式给超时 —— 不给超时就是无限期挂起，而"卡住"不是异常，
     * 外面包 try/catch 完全没用（实测把线程挂了两分钟以上还在等）。
     */
    private void waitForPageSettled() {
        try {
            page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED,
                    new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception ignore) {
            // 等不到就算了，后面的 locator 调用自己有超时
        }
        PlaywrightUtil.sleep(2);
    }

    /**
     * 判断是不是 Playwright 的"对象已失效"异常。
     * <p>
     * 页面频繁增删 frame 时，Playwright Java 在派发事件时会引用到已经销毁的对象，
     * 抛 "Object doesn't exist: frame@..."。这个异常和当时在飞的那个调用没有因果关系，
     * 连接本身仍然可用，重试即可。
     */
    private static boolean isStaleObjectError(Throwable e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        // 两类都是"页面在动"导致的瞬时异常，跟调用本身没有因果关系，重试就好：
        // - Object doesn't exist: frame@/request@  事件派发时引用到已销毁的对象
        // - Execution context was destroyed         求值期间页面发生了导航
        return message.contains("Object doesn't exist")
                || message.contains("Execution context was destroyed");
    }

    /**
     * 进入岗位列表并等列表渲染出来，整段带重试。
     * Boss 首页/列表页在登录态下会连着跳好几次，一次失败很正常。
     */
    private void openJobListWithRetry(String keyword, String targetUrl, String cityCode) {
        // 只重试一次：每次都要走导航(最长45秒×2) + 等列表(15秒×3)，
        // 试三轮的话一个关键词失败要耗掉好几分钟，界面上看着就是"卡住不动"
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                openJobList(keyword, targetUrl, cityCode);
                waitForJobList();
                return;
            } catch (RuntimeException e) {
                last = e;
                log.warn("【{}】进入岗位列表失败（第{}/2次）：{}", keyword, attempt,
                        e.getMessage() == null ? e.toString() : e.getMessage().split("\n")[0]);
                if (attempt < 2) {
                    PlaywrightUtil.sleep(3);
                }
            }
        }
        throw last;
    }

    /**
     * 统计当前列表里的岗位卡片数量，对失效对象异常做重试。
     */
    private int countJobCards() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return page.locator(JOB_LIST_SELECTOR).count();
            } catch (Exception e) {
                if (!isStaleObjectError(e) || attempt == 3) {
                    if (isStaleObjectError(e)) {
                        log.warn("统计岗位数量始终失败，按 0 处理：{}", e.getMessage());
                        return 0;
                    }
                    throw e;
                }
                PlaywrightUtil.sleep(1);
            }
        }
        return 0;
    }

    /**
     * 预扫描列表页：按卡片顺序读取 a.job-name 的 href，解析出 encrypt_id。
     * <p>
     * 卡片本身就带 /job_detail/{encryptId}.html，不必点开就能判断这个职位是否已经投递过，
     * 可以避免对重复项发起多余的详情请求。
     */
    private Map<Integer, String> scanCardEncryptIds() {
        Map<Integer, String> result = new LinkedHashMap<>();
        try {
            Object raw = page.evaluate("""
                    () => Array.from(document.querySelectorAll("ul.rec-job-list li.job-card-box"))
                            .map(li => {
                              const a = li.querySelector('a.job-name');
                              return a ? (a.getAttribute('href') || '') : '';
                            })""");
            if (raw instanceof List<?> hrefs) {
                for (int i = 0; i < hrefs.size(); i++) {
                    String href = hrefs.get(i) == null ? null : String.valueOf(hrefs.get(i));
                    String encryptId = extractEncryptId(href);
                    if (encryptId != null && !encryptId.trim().isEmpty()) {
                        result.put(i, encryptId.trim());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("预扫描职位列表失败，将在点击卡片后按详情去重：{}", e.getMessage());
        }
        log.info("职位列表预扫描完成：{} 张卡片中识别到 {} 个职位标识", countJobCards(), result.size());
        return result;
    }

    /**
     * 等待岗位列表容器出现，带重试。
     * 页面在这期间可能还在跳转，一次失败不代表真的没有列表。
     */
    private void waitForJobList() {
        // Boss 改版频繁，推荐页和搜索结果页的容器类名不一样。
        // 用逗号把候选选择器拼成一个，让 Playwright 一次性等"任意一个先出现"，
        // 不要逐个 8 秒串行试 —— 那样一轮就要 48 秒，页面正常时也慢得像卡死。
        String containers = String.join(", ",
                "ul.rec-job-list",
                "ul.job-list-box",
                ".job-list-box",
                ".search-job-result",
                "li.job-card-box",
                "li.job-card-wrapper");

        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                page.waitForSelector(containers,
                        new Page.WaitForSelectorOptions().setTimeout(15_000));
                log.info("岗位列表容器已出现（第{}次尝试）", attempt);
                return;
            } catch (Exception e) {
                log.warn("等待岗位列表失败（第{}/3次），当前页面: {}", attempt, safeUrl());
                settleAfterNavigation();
            }
        }
        dumpListPageStructure();
        throw new IllegalStateException("岗位列表始终未出现，当前页面: " + safeUrl());
    }

    private String safeUrl() {
        try {
            return page.url();
        } catch (Exception e) {
            return "(取不到URL)";
        }
    }

    /**
     * 列表容器一个都没命中时，把页面上的候选列表结构打出来，方便修选择器。
     */
    private void dumpListPageStructure() {
        try {
            Object info = page.evaluate("""
                    () => {
                      const uls = Array.from(document.querySelectorAll('ul,div'))
                        .filter(el => el.className && typeof el.className === 'string'
                                   && /job|list|rec/i.test(el.className))
                        .slice(0, 15)
                        .map(el => el.tagName.toLowerCase() + '.' + el.className.trim().replace(/\\s+/g, '.')
                                 + ' (children=' + el.childElementCount + ')');
                      const main = document.querySelector('.page-jobs-main') || document.querySelector('.page-jobs');
                      const bodyText = (document.body.innerText || '').replace(/\\s+/g, ' ').slice(0, 400);
                      const mainHtml = main ? main.innerHTML.replace(/\\s+/g, ' ').slice(0, 700) : '(无 .page-jobs-main)';
                      return {
                        title: document.title,
                        url: location.href,
                        bodyText,
                        mainHtml,
                        candidates: uls
                      };
                    }""");
            log.warn("列表页结构快照: {}", info);
        } catch (Exception e) {
            log.warn("抓取列表页结构失败: {}", e.getMessage());
        }
    }

    /**
     * 落地后检查是否被弹到风控/验证页，日志里能直接看出是哪一步触发的。
     */
    private void warnIfSecurityCheck(String keyword) {
        String url = page.url();
        if (url == null) {
            return;
        }
        if (isSecurityVerifyUrl(url)) {
            log.warn("【{}】进入岗位列表时被跳转到验证页：{}", keyword, url);
            if (progressCallback != null) {
                progressCallback.accept("触发Boss安全校验，请手动完成验证", 0, 0);
            }
            waitForSliderVerify(page);
        }
    }

    /**
     * 备注：目前Boss无法通过新标签页打开立即沟通按钮，所以只能点击更多详情，然后从更多详情里打开聊天按钮
     */
    @SneakyThrows
    private boolean resumeSubmission(String keyword, Job job) {
        return resumeSubmission(keyword, job, null);
    }

    /**
     * @param encryptId 列表页/详情接口拿到的职位标识，用于投递成功后落库（缺失时再从详情链接解析）
     */
    @SneakyThrows
    private boolean resumeSubmission(String keyword, Job job, String encryptId) {
        // 若收到停止指令，直接短路返回
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            log.info("停止指令已触发，跳过投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }
        // 调试模式：仅遍历不投递
        if (Boolean.TRUE.equals(config.getDebugger())) {
            log.info("调试模式：仅遍历岗位，不投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }

        // 1. 查找"查看更多信息"按钮（必须存在且新开页）
        Locator moreInfoBtn = page.locator("a.more-job-btn");
        if (moreInfoBtn.count() == 0) {
            log.warn("未找到\"查看更多信息\"按钮，跳过...");
            return false;
        }
        // 强制用js新开tab
        String href = moreInfoBtn.first().getAttribute("href");
        if (href == null || !href.startsWith("/job_detail/")) {
            log.warn("未获取到岗位详情链接，跳过...");
            return false;
        }
        String detailUrl = "https://www.zhipin.com" + href;
        // 2. 在新窗口打开详情页
        Page detailPage = page.context().newPage();
        try (BossChatNavigator navigator = new BossChatNavigator(detailPage)) {
            detailPage.navigate(detailUrl);
            PlaywrightUtil.sleep(1);

            // 3. 根据开关选择是否允许对已沟通过的Boss再次发送消息
            Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
            boolean foundChatBtn = false;
            boolean repeatChat = false;
            String repeatMessage = null;
            for (int i = 0; i < 5; i++) {
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    log.info("停止指令已触发，结束查找聊天按钮 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return false;
                }
                if (chatBtn.count() > 0) {
                    String buttonText = chatBtn.first().textContent();
                    if (buttonText != null && buttonText.contains("继续沟通")
                            && !Boolean.TRUE.equals(config.getAllowRepeatChat())) {
                        log.info("已关闭重复沟通，跳过已沟通Boss | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                        try { detailPage.close(); } catch (Exception ignore) {}
                        return false;
                    }
                    if (buttonText != null && (buttonText.contains("立即沟通")
                            || (buttonText.contains("继续沟通") && Boolean.TRUE.equals(config.getAllowRepeatChat())))) {
                        foundChatBtn = true;
                        repeatChat = buttonText.contains("继续沟通");
                        break;
                    }
                }
                PlaywrightUtil.sleep(1);
            }
            if (!foundChatBtn) {
                log.warn("未找到可用的沟通按钮，跳过岗位: {}", job.getJobName());
                // 关闭详情页
                try {
                    detailPage.close();
                } catch (Exception ignore) {
                }
                return false;
            }
            if (repeatChat) {
                repeatMessage = config.randomRepeatChatMessage();
                if (repeatMessage == null) {
                    log.info("重复沟通消息列表为空，跳过岗位：{}", job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return false;
                }
            }
            BossChatNavigator.Chat chat = navigator.open(chatBtn.first(), repeatChat,
                    Boolean.TRUE.equals(config.getAllowRepeatChat()), shouldStopCallback, 20_000);
            if (chat == null) return false;
            detailPage = chat.page();
            repeatChat = chat.repeat();
            // 重复沟通状态由岗位按钮决定，通知框本身不代表旧会话。
            if (repeatChat && repeatMessage == null) {
                repeatMessage = config.randomRepeatChatMessage();
                if (repeatMessage == null) {
                    log.info("重复沟通消息列表为空，跳过岗位：{}", job.getJobName());
                    return false;
                }
            }
            Locator inputLocator = chat.input();

            // 5. AI智能生成打招呼语
            String aiMessage = null;
            if (!repeatChat && Boolean.TRUE.equals(config.getEnableAI())) {
                String jd = job.getJobInfo();
                if (jd != null && !jd.isEmpty()) {
                    AiMessageDecision decision = generateAiMessage(keyword, job.getJobName(), jd);
                    if (decision.skipCurrentJob()) {
                        log.info("AI返回false，跳过当前岗位投递 | 公司：{} | 岗位：{}",
                                job.getCompanyName(), job.getJobName());
                        if (progressCallback != null) {
                            progressCallback.accept("AI判断不匹配，跳过当前岗位：" + job.getJobName(), 0, 0);
                        }
                        try { detailPage.close(); } catch (Exception ignore) {}
                        return false;
                    }
                    aiMessage = decision.message();
                }
            }
            String message = repeatChat ? repeatMessage : (isValidString(aiMessage) ? aiMessage : config.getSayHi());

            // 6. 输入打招呼语
            Locator input = inputLocator.first();
            input.click();
            Object tagObj = input.evaluate("el => el.tagName.toLowerCase()");
            if (tagObj instanceof String && ((String) tagObj).equals("textarea")) {
                input.fill(message);
            } else {
                // 对 contenteditable 节点写入文本并派发 input 事件
                input.evaluate("(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }", message);
            }

            // 7. 点击发送按钮（div.send-message 或 button.btn-send）
            Locator sendText = detailPage.locator("div.send-message, button[type='send'].btn-send, button.btn-send");
            boolean sendSuccess = false;
            if (sendText.count() > 0) {
                sendText.first().click();
                PlaywrightUtil.sleep(1);
                sendSuccess = true;
            } else {
                log.warn("未找到发送按钮，自动跳过！岗位：{}", job.getJobName());
            }

            // 8. 发送图片简历（可选）
            boolean imgResume = false;
            if (sendSuccess && Boolean.TRUE.equals(config.getSendImgResume())) {
                imgResume = sendImageResume(detailPage);
            }

            log.info("[投递结果] 状态=成功 | 招聘单位={} | 岗位={} | 薪资={} | 招呼语={} | 图片简历={} | 时间={}",
                    dashIfBlank(job.getCompanyName()), dashIfBlank(job.getJobName()), dashIfBlank(job.getSalary()),
                    dashIfBlank(message), imgResume ? "已发送" : "未发送", currentTimestamp());

            // 9. 关闭新打开的详情页
            try {
                detailPage.close();
            } catch (Exception ignore) {
            }
            PlaywrightUtil.sleep(1);

            // 10. 更新数据库投递状态 & 成功投递加入结果
            // 状态回写只依赖 encrypt_id：encrypt_user_id 抓不到时也必须落库，
            // 否则"招呼已发、库里仍是未投递"，下一次任务会重复投递同一职位。
            String finalEncryptId = (encryptId != null && !encryptId.trim().isEmpty())
                    ? encryptId.trim() : extractEncryptId(detailUrl);
            String finalEncryptUserId = finalEncryptId != null ? encryptIdToUserId.get(finalEncryptId) : null;
            if (sendSuccess) {
                if (finalEncryptId != null) {
                    boolean saved = false;
                    for (int attempt = 1; attempt <= 2 && !saved; attempt++) {
                        try {
                            bossService.markDelivered(finalEncryptId, finalEncryptUserId);
                            saved = true;
                            log.info("投递成功 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}",
                                    job.getCompanyName(), job.getJobName(), finalEncryptId, finalEncryptUserId);
                        } catch (Exception e) {
                            log.warn("更新投递状态为已投递失败（第{}/2次）：{}", attempt, e.getMessage());
                        }
                    }
                    if (saved) {
                        deliveredEncryptIds.add(finalEncryptId);
                        // 记录公司，本轮内同公司其它岗位也不再投递
                        String deliveredCompany = normalizeCompany(job.getCompanyName());
                        if (deliveredCompany != null) {
                            deliveredCompanies.add(deliveredCompany);
                        }
                    } else {
                        log.error("投递状态写入失败，该岗位下次可能被重复投递 | encryptId：{}", finalEncryptId);
                    }
                } else {
                    log.warn("未能解析 encryptId，无法记录投递状态，该岗位下次可能被重复投递 | detailUrl：{}", detailUrl);
                }
                resultList.add(job);
            } else {
                if (finalEncryptId != null) {
                    try {
                        bossService.updateDeliveryStatus(finalEncryptId, finalEncryptUserId, "投递失败");
                        log.warn("投递失败 | 公司：{} | 岗位：{} | encryptId：{}", job.getCompanyName(), job.getJobName(), finalEncryptId);
                    } catch (Exception e) {
                        log.warn("更新投递状态为投递失败异常：{}", e.getMessage());
                    }
                }
            }
            return sendSuccess;
        } catch (BossChatNavigator.GreetingQuotaException quota) {
            greetingQuotaExhausted = true;
            log.error("今日打招呼次数已达上限，本次任务将停止投递 | 原因：{}", quota.getMessage());
            if (progressCallback != null) {
                progressCallback.accept("今日沟通次数已达上限，任务停止：" + quota.getMessage(), 0, 0);
            }
            try { detailPage.close(); } catch (Exception ignore) {}
            return false;
        }
    }

    

    /**
     * 注册页面响应监听：拦截 /wapi/zpgeek/job/detail.json 请求并解析写库
     */
    private void attachJobDetailResponseListener() {
        if (page == null) return;
        page.onResponse(resp -> {
            try {
                String url = resp.url();
                if (url == null) return;
                // 仅处理 Boss 岗位详情接口（GET）
                if (url.contains("/wapi/zpgeek/job/detail.json") &&
                        "GET".equalsIgnoreCase(resp.request().method())) {
                    String body = null;
                    try {
                        body = resp.text();
                    } catch (Throwable ignore) {
                        // 某些情况下可能拿不到文本，忽略
                    }
                    if (body == null || body.isEmpty()) return;

                    // 保存原始 JSON 到 target/job.txt
                    appendRawJson(body);

                    // 仅记录映射与原始 JSON；入库逻辑已移动到点击卡片时
                    JSONObject root = new JSONObject(body);
                    JSONObject zpData = root.optJSONObject("zpData");
                    if (zpData == null) return;
                    JSONObject jobInfo = zpData.optJSONObject("jobInfo");
                    if (jobInfo == null) return;
                    String encryptId = jobInfo.optString("encryptId", null);
                    String encryptUserId = jobInfo.optString("encryptUserId", null);
                    if (encryptId != null && encryptUserId != null) {
                        encryptIdToUserId.put(encryptId, encryptUserId);
                    }
                }
            } catch (Throwable e) {
                log.debug("监听岗位详情响应处理异常：{}", e.getMessage());
            }
        });
    }


    /**
     * 追加保存原始 JSON 到 target/job.txt
     */
    private void appendRawJson(String body) {
        try {
            java.io.File dir = new java.io.File("target");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, "job.txt");
            try (java.io.FileWriter fw = new java.io.FileWriter(file, true)) {
                fw.write(body);
                fw.write(System.lineSeparator());
                fw.write("\n");
            }
        } catch (Exception e) {
            log.debug("写入 target/job.txt 失败：{}", e.getMessage());
        }
    }

    /**
     * 从详情页 URL 中提取 encrypt_id
     */
    private String extractEncryptId(String detailUrl) {
        try {
            if (detailUrl == null) return null;
            String key = "/job_detail/";
            int idx = detailUrl.indexOf(key);
            if (idx < 0) return null;
            int start = idx + key.length();
            int end = detailUrl.indexOf(".html", start);
            if (end < 0) end = detailUrl.length();
            return detailUrl.substring(start, end);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isValidString(String str) {
        return str != null && !str.isEmpty();
    }

    /**
     * 单岗位投递：直接打开已知的岗位详情页并发起一次打招呼。
     * 仅供列表页“自动投递”按钮使用，与批量任务共用同一套聊天入口逻辑。
     */
    public Map<String, Object> deliverOne(String jobUrl, String encryptId, String encryptUserId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", false);
        if (jobUrl == null || jobUrl.trim().isEmpty()) {
            resp.put("message", "该岗位没有详情链接，无法自动投递，请改用“打开页面手动投递”");
            return resp;
        }
        if (page == null || page.isClosed()) {
            resp.put("message", "Boss 页面未就绪，请先在 Boss 页面完成登录");
            return resp;
        }
        if (config == null) {
            resp.put("message", "Boss 配置未加载，无法自动投递");
            return resp;
        }

        String url = jobUrl.trim();
        if (url.startsWith("/")) url = "https://www.zhipin.com" + url;

        Page detailPage = null;
        try {
            detailPage = page.context().newPage();
            detailPage.navigate(url);
            PlaywrightUtil.sleep(1);

            Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
            boolean found = false;
            boolean repeatChat = false;
            String buttonText = null;
            for (int i = 0; i < 5; i++) {
                if (chatBtn.count() > 0) {
                    buttonText = chatBtn.first().textContent();
                    if (buttonText != null && buttonText.contains("立即沟通")) {
                        found = true;
                        break;
                    }
                    if (buttonText != null && buttonText.contains("继续沟通")) {
                        if (!Boolean.TRUE.equals(config.getAllowRepeatChat())) {
                            resp.put("message", "该岗位已沟通过，当前配置不允许向已沟通 Boss 再发消息");
                            return resp;
                        }
                        found = true;
                        repeatChat = true;
                        break;
                    }
                }
                PlaywrightUtil.sleep(1);
            }
            if (!found) {
                resp.put("message", "未找到可用的沟通按钮"
                        + (buttonText != null ? "（当前按钮：" + buttonText.trim() + "）" : "")
                        + "，岗位可能已关闭或页面要求人工验证");
                return resp;
            }

            String message = repeatChat ? config.randomRepeatChatMessage() : config.getSayHi();
            if (message == null || message.trim().isEmpty()) {
                resp.put("message", repeatChat
                        ? "重复沟通消息为空，请先在 Boss 配置页填写"
                        : "打招呼语为空，请先在 Boss 配置页填写");
                return resp;
            }

            BossChatNavigator navigator = new BossChatNavigator(detailPage);
            try {
                BossChatNavigator.Chat chat = navigator.open(chatBtn.first(), repeatChat,
                        Boolean.TRUE.equals(config.getAllowRepeatChat()), shouldStopCallback, 20_000);
                if (chat == null) {
                    resp.put("message", "未能打开聊天窗口，请检查是否弹出验证码或沟通次数提示");
                    return resp;
                }
                Page chatPage = chat.page();
                Locator input = chat.input();
                input.click();
                Object tagObj = input.evaluate("el => el.tagName.toLowerCase()");
                if (tagObj instanceof String && "textarea".equals(tagObj)) {
                    input.fill(message);
                } else {
                    input.evaluate("(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }", message);
                }

                Locator sendBtn = chatPage.locator("div.send-message, button[type='send'].btn-send, button.btn-send");
                if (sendBtn.count() == 0) {
                    resp.put("message", "未找到发送按钮，消息未发送");
                    return resp;
                }
                sendBtn.first().click();
                PlaywrightUtil.sleep(1);

                if (Boolean.TRUE.equals(config.getSendImgResume())) {
                    try {
                        sendImageResume(chatPage);
                    } catch (Exception e) {
                        log.warn("单岗位投递发送图片简历失败：{}", e.getMessage());
                    }
                }

                String finalId = (encryptId != null && !encryptId.trim().isEmpty())
                        ? encryptId.trim() : extractEncryptId(url);
                if (finalId != null) {
                    try {
                        bossService.markDelivered(finalId, encryptUserId);
                        // 同步内存去重集合，避免同一会话内后续批量任务重复投递该岗位
                        if (deliveredEncryptIds != null) {
                            deliveredEncryptIds.add(finalId);
                        }
                    } catch (Exception e) {
                        log.warn("单岗位投递状态回写失败：{}", e.getMessage());
                    }
                }
                resp.put("success", true);
                resp.put("message", "已向该岗位发出打招呼");
                resp.put("deliveryStatus", "已投递");
                log.info("[单岗位投递] 成功 | encryptId={} | url={}", finalId, url);
                return resp;
            } finally {
                navigator.close();
            }
        } catch (BossChatNavigator.GreetingQuotaException quota) {
            greetingQuotaExhausted = true;
            resp.put("message", "今日打招呼次数已达上限：" + quota.getMessage());
            return resp;
        } catch (Exception e) {
            log.warn("单岗位自动投递失败：{}", e.getMessage(), e);
            resp.put("message", "自动投递失败：" + e.getMessage());
            return resp;
        } finally {
            if (detailPage != null) {
                try {
                    if (!detailPage.isClosed()) detailPage.close();
                } catch (Exception ignore) {
                }
            }
        }
    }

    private boolean sendImageResume(Page page) {
        try {
            Optional<java.nio.file.Path> resumeImage = bossResumeImageService.getCurrentImagePath();
            if (resumeImage.isEmpty()) {
                log.warn("未上传图片简历，跳过图片发送；请先在 Boss 管理页面上传");
                return false;
            }
            java.nio.file.Path imagePath = resumeImage.get();

            Locator imageInput = prepareImageUploadInput(page);
            if (imageInput == null) {
                log.error("发送图片简历失败：当前聊天层和重新进入的完整聊天页中均未找到图片上传控件，页面：{}",
                        safePageUrl(page));
                return false;
            }

            // 必须在完整聊天页就绪后再记录基线；否则重新进入聊天时加载出的历史图片会被误判为本次发送。
            JSONObject beforeState = readOwnImageMessageState(page);
            int imageMessageCountBefore = beforeState.optInt("imageCount", 0);

            imageInput.setInputFiles(imagePath);
            log.info("已选择图片简历，等待 Boss 确认发送：{}", imagePath.getFileName());

            // 必须等到聊天记录中出现新的本人图片消息，并且上传/发送状态已经结束。
            // 这一步完成前不能关闭详情页，否则大图片或网络较慢时上传会被中断。
            return waitForImageMessageSent(page, imageMessageCountBefore, imagePath.getFileName().toString());
        } catch (Throwable e) {
            log.error("发送图片简历失败：{}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * 获取可用的图片上传控件。
     * <p>
     * Boss 第一次“立即沟通”有时只打开简化打招呼层，发完文字后该层不会提供图片按钮。
     * 此时关闭简化层并重新点击“继续沟通”，等待完整聊天 DOM；不等待 URL，避免导航期间
     * Patchright 持有旧 frame 而出现 Object doesn't exist: frame@...。
     */
    private Locator prepareImageUploadInput(Page page) {
        Locator currentInput = waitForImageUploadInput(page, 2);
        if (currentInput != null) {
            log.info("当前聊天层已找到图片上传控件");
            return currentInput;
        }

        log.info("当前打招呼层没有图片上传控件，尝试重新进入完整聊天页面");
        closeLightweightChatPanel(page);

        Locator chatButton = findVisibleChatButton(page);
        if (chatButton == null) {
            log.warn("重新进入完整聊天失败：未找到【继续沟通/立即沟通】按钮，页面：{}", safePageUrl(page));
            return null;
        }

        try {
            String buttonText = Optional.ofNullable(chatButton.textContent()).orElse("").trim();
            chatButton.click(new Locator.ClickOptions().setTimeout(10_000));
            log.info("已点击【{}】，等待完整聊天页面的图片控件", buttonText.isEmpty() ? "继续沟通" : buttonText);
        } catch (Throwable clickError) {
            // 点击可能已经触发导航，只是旧 frame 在回包时被销毁；继续通过新 Locator 探测 DOM。
            log.debug("点击沟通按钮时页面发生切换，将继续检查新聊天页面：{}", clickError.getMessage());
        }

        Locator reopenedInput = waitForImageUploadInput(page, 15);
        if (reopenedInput != null) {
            log.info("重新进入完整聊天页面后已找到图片上传控件");
        }
        return reopenedInput;
    }

    private void closeLightweightChatPanel(Page page) {
        try {
            Locator closeButtons = page.locator("i.icon-close");
            int count = closeButtons.count();
            for (int i = 0; i < count; i++) {
                Locator closeButton = closeButtons.nth(i);
                if (closeButton.isVisible()) {
                    closeButton.click(new Locator.ClickOptions().setTimeout(5_000));
                    PlaywrightUtil.sleep(1);
                    log.debug("已关闭不含图片控件的简化打招呼层");
                    return;
                }
            }
        } catch (Throwable closeError) {
            log.debug("关闭简化打招呼层失败，将直接尝试重新进入聊天：{}", closeError.getMessage());
        }
    }

    private Locator findVisibleChatButton(Page page) {
        try {
            Locator buttons = page.locator("a.btn-startchat, a.op-btn-chat");
            int count = buttons.count();
            for (int i = 0; i < count; i++) {
                Locator button = buttons.nth(i);
                if (button.isVisible()) {
                    return button;
                }
            }
        } catch (Throwable findError) {
            log.debug("查找沟通按钮失败：{}", findError.getMessage());
        }
        return null;
    }

    /** 每轮都重新创建 Locator，以适应点击沟通按钮后发生的主 frame 替换。 */
    private Locator waitForImageUploadInput(Page page, int timeoutSeconds) {
        for (int second = 0; second < timeoutSeconds; second++) {
            if (page.isClosed()) {
                return null;
            }
            Locator input = findAttachedImageUploadInput(page);
            if (input != null) {
                return input;
            }
            PlaywrightUtil.sleep(1);
        }
        return null;
    }

    private Locator findAttachedImageUploadInput(Page page) {
        List<String> selectors = List.of(
                "div.btn-sendimg[aria-label='发送图片'] input[type='file']",
                "div[aria-label='发送图片'].btn-sendimg input[type='file']",
                "[aria-label='发送图片'] input[type='file']",
                "input[type='file'][accept*='image/gif'][accept*='image/jpeg']"
        );

        try {
            // 完整聊天页在不同版本中可能位于主 frame 或子 frame，因此逐个检查。
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) {
                    continue;
                }
                for (String selector : selectors) {
                    try {
                        Locator candidate = frame.locator(selector).first();
                        if (candidate.count() > 0) {
                            // 文件输入框通常隐藏，只需确认已挂载，不能要求 visible。
                            candidate.waitFor(new Locator.WaitForOptions()
                                    .setState(WaitForSelectorState.ATTACHED)
                                    .setTimeout(1_000));
                            return candidate;
                        }
                    } catch (Throwable staleFrame) {
                        // 页面切换中的旧 frame 会失效，下一轮会重新获取 page.frames()。
                    }
                }
            }
        } catch (Throwable frameListError) {
            log.debug("检查图片上传控件时页面正在切换：{}", frameListError.getMessage());
        }
        return null;
    }

    private String safePageUrl(Page page) {
        try {
            return page.url();
        } catch (Throwable ignore) {
            return "无法读取";
        }
    }

    /**
     * 等待图片真正进入本人消息列表，而不是仅确认文件已选择。
     */
    private boolean waitForImageMessageSent(Page page, int imageMessageCountBefore, String filename) {
        JSONObject lastState = null;
        int stableSeconds = 0;
        for (int second = 1; second <= IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS; second++) {
            if (page.isClosed()) {
                log.error("图片简历发送确认失败：聊天页面已关闭，文件：{}", filename);
                return false;
            }

            try {
                lastState = readOwnImageMessageState(page);
                int currentCount = lastState.optInt("imageCount", 0);
                boolean failed = lastState.optBoolean("failed", false);
                boolean sending = lastState.optBoolean("sending", false);
                String status = lastState.optString("status", "");

                if (currentCount > imageMessageCountBefore && failed) {
                    log.error("图片简历发送失败，聊天消息显示失败状态，文件：{}，状态：{}", filename, status);
                    return false;
                }
                if (currentCount > imageMessageCountBefore && !sending) {
                    stableSeconds++;
                    // 新图片消息连续稳定三秒后再关闭页面，避免刚插入的临时消息仍在后台上传。
                    if (stableSeconds >= 3) {
                        log.info("图片简历已出现在本人聊天记录中，确认发送完成，文件：{}，状态：{}",
                                filename, status);
                        return true;
                    }
                } else {
                    stableSeconds = 0;
                }
            } catch (Throwable probeError) {
                stableSeconds = 0;
                log.debug("等待图片简历发送确认时读取聊天状态失败（第{}秒）：{}", second, probeError.getMessage());
            }
            PlaywrightUtil.sleep(1);
        }

        log.error("图片简历已选择，但{}秒内没有确认出现在本人聊天记录中，按发送失败处理。文件：{}，最后状态：{}",
                IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS,
                filename,
                lastState != null ? lastState.toString() : "无法读取");
        return false;
    }

    /**
     * 读取 Boss 聊天区本人图片消息的数量及最后一条图片消息状态。
     * item-myself 是本人消息，item-friend 是招聘者消息；只检查 message-content，避免把头像误判为图片消息。
     */
    private JSONObject readOwnImageMessageState(Page page) {
        String probeScript = """
                () => {
                  const root = document.querySelector('.chat-message .im-list')
                    || document.querySelector('.chat-record');
                  if (!root) {
                    return JSON.stringify({ imageCount: 0, sending: false, failed: false, status: '', rootFound: false });
                  }

                  const ownMessages = Array.from(root.querySelectorAll('li.message-item.item-myself'));
                  const imageMessages = ownMessages.filter(item => {
                    const content = item.querySelector('.message-content');
                    if (!content) return false;
                    return Boolean(content.querySelector(
                      'img, [class*="image-content"], [class*="message-image"], [class*="message-img"], ' +
                      '[class*="picture"], [style*="background-image"]'
                    ));
                  });

                  const last = imageMessages.length > 0 ? imageMessages[imageMessages.length - 1] : null;
                  if (!last) {
                    return JSON.stringify({ imageCount: 0, sending: false, failed: false, status: '', rootFound: true });
                  }

                  const statusEl = last.querySelector('.message-status');
                  const status = statusEl ? (statusEl.textContent || '').trim() : '';
                  const classText = [last, ...last.querySelectorAll('*')]
                    .map(el => typeof el.className === 'string' ? el.className : '')
                    .join(' ')
                    .toLowerCase();
                  const messageText = (last.textContent || '').trim();
                  const sending = /uploading|sending|upload-progress|send-progress/.test(classText)
                    || /上传中|发送中/.test(messageText + status);
                  const failed = /upload-fail|upload-error|send-fail|send-error|message-fail/.test(classText)
                    || /上传失败|发送失败|重新发送|点击重试/.test(messageText + status);

                  return JSON.stringify({
                    imageCount: imageMessages.length,
                    sending,
                    failed,
                    status,
                    rootFound: true
                  });
                }
                """;

        try {
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) {
                    continue;
                }
                try {
                    Object stateJson = frame.evaluate(probeScript);
                    JSONObject state = new JSONObject(String.valueOf(stateJson));
                    if (state.optBoolean("rootFound", false)) {
                        return state;
                    }
                } catch (Throwable staleFrame) {
                    // frame 正在替换时忽略，本轮按未找到聊天记录处理。
                }
            }
        } catch (Throwable frameListError) {
            log.debug("读取聊天图片状态时页面正在切换：{}", frameListError.getMessage());
        }
        return new JSONObject()
                .put("imageCount", 0)
                .put("sending", false)
                .put("failed", false)
                .put("status", "")
                .put("rootFound", false);
    }

    /**
     * 检查岗位薪资是否符合预期
     *
     * @return boolean
     * true 不符合预期
     * false 符合预期
     * 期望的最低薪资如果比岗位最高薪资还小，则不符合（薪资给的太少）
     * 期望的最高薪资如果比岗位最低薪资还小，则不符合(要求太高满足不了)
     */
    private boolean isSalaryNotExpected(String salary) {
        try {
            // 1. 如果没有期望薪资范围，直接返回 false，表示"薪资并非不符合预期"
            List<Integer> expectedSalary = config.getExpectedSalary();
            if (!hasExpectedSalary(expectedSalary)) {
                return false;
            }

            // 2. 清理薪资文本（比如去掉 "·15薪"）
            salary = removeYearBonusText(salary);

            // 3. 如果薪资格式不符合预期（如缺少 "K" / "k"），直接返回 true，表示"薪资不符合预期"
            if (!isSalaryInExpectedFormat(salary)) {
                return true;
            }

            // 4. 进一步清理薪资文本，比如去除 "K"、"k"、"·" 等
            salary = cleanSalaryText(salary);

            // 5. 判断是 "月薪" 还是 "日薪"
            String jobType = detectJobType(salary);
            salary = removeDayUnitIfNeeded(salary); // 如果是按天，则去除 "元/天"

            // 6. 解析薪资范围并检查是否超出预期
            Integer[] jobSalaryRange = parseSalaryRange(salary);
            return isSalaryOutOfRange(jobSalaryRange,
                    getMinimumSalary(expectedSalary),
                    getMaximumSalary(expectedSalary),
                    jobType);

        } catch (Exception e) {
            log.error("岗位薪资获取异常！薪资文本【{}】,异常信息【{}】", salary, e.getMessage(), e);
            // 出错时，您可根据业务需求决定返回 true 或 false
            // 这里假设出错时无法判断，视为不满足预期 => 返回 true
            return true;
        }
    }

    /**
     * 是否存在有效的期望薪资范围
     */
    private boolean hasExpectedSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty();
    }

    /**
     * 去掉年终奖信息，如 "·15薪"、"·13薪"。
     */
    private String removeYearBonusText(String salary) {
        if (salary.contains("薪")) {
            // 使用正则去除 "·任意数字薪"
            return salary.replaceAll("·\\d+薪", "");
        }
        return salary;
    }

    /**
     * 判断是否是按天计薪，如发现 "元/天" 则认为是日薪
     */
    private String detectJobType(String salary) {
        if (salary.contains("元/天")) {
            return "day";
        }
        return "mouth";
    }

    /**
     * 如果是日薪，则去除 "元/天"
     */
    private String removeDayUnitIfNeeded(String salary) {
        if (salary.contains("元/天")) {
            return salary.replaceAll("元/天", "");
        }
        return salary;
    }

    private Integer getMinimumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty() ? expectedSalary.get(0) : null;
    }

    private Integer getMaximumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && expectedSalary.size() > 1 ? expectedSalary.get(1) : null;
    }

    private boolean isSalaryInExpectedFormat(String salaryText) {
        return salaryText.contains("K") || salaryText.contains("k") || salaryText.contains("元/天");
    }

    private String cleanSalaryText(String salaryText) {
        salaryText = salaryText.replace("K", "").replace("k", "");
        int dotIndex = salaryText.indexOf('·');
        if (dotIndex != -1) {
            salaryText = salaryText.substring(0, dotIndex);
        }
        return salaryText;
    }

    private boolean isSalaryOutOfRange(Integer[] jobSalary, Integer miniSalary, Integer maxSalary,
                                       String jobType) {
        if (jobSalary == null) {
            return true;
        }
        if (miniSalary == null) {
            return false;
        }
        if (Objects.equals("day", jobType)) {
            // 期望薪资转为平均每日的工资
            maxSalary = BigDecimal.valueOf(maxSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
            miniSalary = BigDecimal.valueOf(miniSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
        }
        // 如果职位薪资下限低于期望的最低薪资，返回不符合
        if (jobSalary[1] < miniSalary) {
            return true;
        }
        // 如果职位薪资上限高于期望的最高薪资，返回不符合
        return maxSalary != null && jobSalary[0] > maxSalary;
    }

    public boolean containsDeadStatus(String activeTimeText, List<String> deadStatus) {
        for (String status : deadStatus) {
            if (activeTimeText.contains(status)) {
                return true;// 一旦找到包含的值，立即返回 true
            }
        }
        return false;// 如果没有找到，返回 false
    }

    /** AI 生成结果：skipCurrentJob=true 表示只跳过当前岗位，不影响同企业的其他岗位。 */
    private record AiMessageDecision(boolean skipCurrentJob, String message) {}

    private AiMessageDecision generateAiMessage(String keyword, String jobName, String jd) {
        AiEntity aiConfig = aiService.getAiConfig();
        String introduce = (aiConfig != null && aiConfig.getIntroduce() != null) ? aiConfig.getIntroduce() : "";
        String prompt = (aiConfig != null) ? aiConfig.getPrompt() : null;

        String requestMessage = (prompt != null)
                ? String.format(prompt, introduce, keyword, jobName, jd, config.getSayHi())
                : buildDefaultPrompt(introduce, keyword, jobName, jd);

        try {
            String result = aiService.sendRequest(requestMessage);
            if (result == null) {
                return new AiMessageDecision(false, config.getSayHi());
            }
            if (isAiRejectResponse(result)) {
                return new AiMessageDecision(true, null);
            }
            return new AiMessageDecision(false, result);
        } catch (Exception e) {
            log.warn("AI请求失败，使用原有打招呼语: {}", e.getMessage());
            return new AiMessageDecision(false, config.getSayHi());
        }
    }

    /**
     * 只把独立的 false（允许引号、反引号和常见句末标点）识别为拒绝，
     * 避免正常招呼语中偶然出现 false 字样时误跳过企业。
     */
    private boolean isAiRejectResponse(String result) {
        return result != null
                && result.trim().matches("(?i)^[*`'\"\\s]*false[*`'\"。.!！\\s]*$");
    }

    private String buildDefaultPrompt(String introduce, String keyword, String jobName, String jd) {
        return "请基于以下信息生成简洁友好的中文打招呼语，不超过60字：\n" +
                "个人介绍：" + introduce + "\n" +
                "关键词：" + keyword + "\n" +
                "职位名称：" + jobName + "\n" +
                "职位描述：" + jd + "\n" +
                "参考语：" + config.getSayHi();
    }

    private Integer[] parseSalaryRange(String salaryText) {
        try {
            return Arrays.stream(salaryText.split("-")).map(s -> s.replaceAll("[^0-9]", "")) // 去除非数字字符
                    .map(Integer::parseInt) // 转换为Integer
                    .toArray(Integer[]::new); // 转换为Integer数组
        } catch (Exception e) {
            log.error("薪资解析异常！{}", e.getMessage(), e);
        }
        return null;
    }

    /** wait_time 没配或配得不合法时用的秒数 */
    private static final int DEFAULT_WAIT_TIME_SECONDS = 10;

    /**
     * 取配置里的 wait_time（秒），非法值一律退回默认值。
     */
    private int resolveWaitTimeSeconds() {
        try {
            String raw = config == null ? null : config.getWaitTime();
            if (raw != null && !raw.isBlank()) {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed > 0) {
                    return parsed;
                }
            }
        } catch (NumberFormatException ignored) {
            // 配置里塞了非数字，用默认值
        }
        return DEFAULT_WAIT_TIME_SECONDS;
    }

    /**
     * 每处理完一个岗位后的停顿。
     * <p>
     * 上一轮实测 7 分钟连刷 297 个岗位详情，直接把 Boss 风控触发了，
     * 后续关键词全部被弹到安全验证页。这里按 wait_time 降速：
     * 正常模式在 [wait_time/2, wait_time] 之间随机，避免固定节奏本身成为特征；
     * 调试模式固定用最大值 wait_time，方便观察。
     */
    private void pauseBetweenJobs() {
        int waitTime = resolveWaitTimeSeconds();
        int seconds;
        if (Boolean.TRUE.equals(config.getDebugger())) {
            seconds = waitTime;
        } else {
            int min = Math.max(1, waitTime / 2);
            seconds = min >= waitTime ? waitTime
                    : ThreadLocalRandom.current().nextInt(min, waitTime + 1);
        }
        log.debug("岗位间停顿 {} 秒（wait_time={}，debugger={}）", seconds, waitTime, config.getDebugger());
        PlaywrightUtil.sleep(seconds);
    }

    /** search_interval_seconds 没配或配得不合法时用的秒数 */
    private static final int DEFAULT_SEARCH_INTERVAL_SECONDS = 10;

    private boolean isStopRequested() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    /** 取配置里的搜索间隔基准秒数，非法值一律退回默认值并限制在 1~3600 秒 */
    private int resolveSearchIntervalSeconds() {
        int value = DEFAULT_SEARCH_INTERVAL_SECONDS;
        if (config != null && config.getSearchIntervalSeconds() != null) {
            int parsed = config.getSearchIntervalSeconds();
            if (parsed > 0) {
                value = parsed;
            }
        }
        return Math.max(1, Math.min(3600, value));
    }

    /**
     * 每搜完一个关键词后的停顿（含城市切换、投递过程中的关键词切换）。
     * <p>
     * 连续切换关键词会不断请求 Boss 搜索列表接口，间隔太短容易被判定为异常流量。
     * 正常模式在 [基准/2, 基准] 之间随机，避免固定节奏；调试模式固定为基准值。
     * 停顿按 500ms 切片检查停止标志，用户点停止后可快速退出。
     */
    private void pauseBetweenKeywords() {
        int interval = resolveSearchIntervalSeconds();
        int seconds;
        if (Boolean.TRUE.equals(config.getDebugger())) {
            seconds = interval;
        } else {
            int min = Math.max(1, interval / 2);
            seconds = min >= interval ? interval
                    : ThreadLocalRandom.current().nextInt(min, interval + 1);
        }
        log.info("关键词间停顿 {} 秒（search_interval_seconds={}，debugger={}）",
                seconds, interval, config.getDebugger());
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (isStopRequested()) {
                log.info("停顿期间收到停止请求，提前结束等待");
                return;
            }
            long remaining = deadline - System.currentTimeMillis();
            try {
                Thread.sleep(Math.min(500L, Math.max(50L, remaining)));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 判断是不是 Boss 的安全验证页。
     * <p>
     * 实测密集遍历后会被弹到 /web/passport/zp/verify.html（极验滑块，页面上是
     * div.geetest_success_correct 那一套），而原来的判断只认 verify-slider，
     * 导致真正遇到验证时程序把关键词当失败跳过，人也不知道要去过验证。
     */
    private static boolean isSecurityVerifyUrl(String url) {
        if (url == null) {
            return false;
        }
        return url.contains("/web/user/safe/verify-slider")
                || url.contains("/web/passport/zp/verify")
                || url.contains("/web/passport/zp/security")
                || url.contains("security-check");
    }

    private void waitForSliderVerify(Page page) {
        // 最多等待5分钟（防呆，防止死循环）
        long start = System.currentTimeMillis();
        while (true) {
            String url = page.url();
            if (isSecurityVerifyUrl(url)) {
                progressCallback.accept("请手动完成Boss直聘滑块验证，通过后在控制台回车继续...", 0, 0);
                System.out.println("\n【滑块验证】请手动完成Boss直聘滑块验证，通过后在控制台回车继续…");
                try {
                    System.in.read();
                } catch (Exception e) {
                    log.error("等待滑块验证输入异常: {}", e.getMessage());
                }
                PlaywrightUtil.sleep(1);
                // 验证通过后页面url会变，循环再检测一次
                continue;
            }
            if ((System.currentTimeMillis() - start) > 5 * 60 * 1000) {
                throw new RuntimeException("滑块验证超时！");
            }
            break;
        }
    }


    private boolean isLoginRequired() {
        try {
            Locator buttonLocator = page.locator(LOGIN_BTNS);
            if (buttonLocator.count() > 0 && buttonLocator.textContent().contains("登录")) {
                return true;
            }
        } catch (Exception e) {
            try {
                page.locator(PAGE_HEADER).waitFor();
                Locator errorLoginLocator = page.locator(ERROR_PAGE_LOGIN);
                if (errorLoginLocator.count() > 0) {
                    errorLoginLocator.click();
                }
                return true;
            } catch (Exception ex) {
                log.info("没有出现403访问异常");
            }
            log.info("cookie有效，已登录...");
            return false;
        }
        return false;
    }

}
