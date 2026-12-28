package com.getjobs.worker.job51;

import com.getjobs.application.service.Job51Service;
import com.getjobs.worker.utils.JobFilterUtil;
import com.getjobs.worker.utils.JobUtils;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 * 前程无忧自动投递简历 - Playwright版本
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Job51 {

    // 显式setter，避免对 Lombok 的依赖导致编译问题
    @Setter
    private Page page;

    @Setter
    private Job51Config config;

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<String> resultList = new ArrayList<>();
    private final Job51Service job51Service;
    private boolean networkHooked = false;
    private boolean reachedDailyLimit = false;
    private final java.util.Set<String> processedRequestIds = new java.util.HashSet<>();
    /** 历史已投递 jobId（job51_data.delivered=1），勾选前拦截 */
    private final java.util.Set<Long> deliveredJobIds = new java.util.HashSet<>();
    /** 本批次已处理的 jobId：同一岗位在多个关键词下只投一次 */
    private final java.util.Set<Long> handledJobIds = new java.util.HashSet<>();
    /** 本页实际勾选投递的 jobId（过滤后的结果，用于回写投递状态） */
    private final java.util.List<Long> lastSelectedJobIds = new java.util.ArrayList<>();
    /** 目标岗位方向：AI / 全栈 / 小程序 / Python 等 */
    private static final java.util.regex.Pattern TARGET_ROLE = java.util.regex.Pattern.compile(
            "(?i)(ai|人工智能|大模型|llm|agent|rag|机器学习|深度学习|算法|python|全栈|小程序|java|后端|服务端|数据|平台|架构|开发)");
    /** 排除销售类 / 陪跑类岗位 */
    private static final java.util.regex.Pattern EXCLUDE_ROLE = java.util.regex.Pattern.compile(
            "(?i)(销售|客户经理|大客户|商务拓展|渠道|招商|加盟|代理|推广|电销|电话销售|陪跑|培训|讲师|顾问|bd)");
    private String currentKeyword;
    @Getter
    private int currentPageNum = 0;
    /** 当前页从接口拦截到的岗位明细（按接口顺序），用于与页面卡片对齐、过滤与去重 */
    private final java.util.List<Job51Item> currentPageItems = new java.util.ArrayList<>();
    /** 最近一次搜索接口响应里的 pageNum（-1 表示未知），用于确认翻页真的生效 */
    private volatile int lastSearchPageNum = -1;
    /** 按页码缓存接口数据：站点偶尔会回退请求第 1 页，用它保证拿到的就是目标页的数据 */
    private final java.util.Map<Integer, java.util.List<Job51Item>> itemsByPageNum = new java.util.concurrent.ConcurrentHashMap<>();
    /** 本页“投递简历”接口成功次数，用来判定投递是否真的提交成功 */
    private volatile int applySuccessCount = 0;

    /** 接口返回的岗位明细 */
    private static final class Job51Item {
        Long jobId;
        String title;
        String company;
        String salary;
        String edu;

        String key() {
            return normalizeText(title) + "|" + normalizeText(company);
        }
    }

    private static final int DEFAULT_MAX_PAGE = 50;
    private static final String BASE_URL = "https://we.51job.com/pc/search?";

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    /**
     * 准备工作：加载配置、初始化数据
     */
    public void prepare() {
        resultList.clear();
        // 加载历史已投递岗位，作为去重基线
        try {
            deliveredJobIds.clear();
            deliveredJobIds.addAll(job51Service.getDeliveredJobIds());
            log.info("[51job] 历史已投递岗位加载完成：{} 条，本次将跳过这些职位", deliveredJobIds.size());
        } catch (Exception e) {
            log.warn("[51job] 加载历史已投递岗位失败，本次仅按运行期去重：{}", e.getMessage());
        }
    }

    /**
     * 执行投递任务
     * @return 投递数量
     */
    public int execute() {
        long startTime = System.currentTimeMillis();

        try {
            // 检查配置是否有效
            if (config == null) {
                log.error("[51job] 配置为空，无法执行投递任务");
                sendProgress("配置为空，无法执行投递任务", null, null);
                return 0;
            }
            
            if (config.getKeywords() == null || config.getKeywords().isEmpty()) {
                log.warn("[51job] 关键词列表为空，无法执行投递任务");
                sendProgress("关键词列表为空，请先配置搜索关键词", null, null);
                return 0;
            }
            
            // 遍历所有关键词进行投递
            for (String keyword : config.getKeywords()) {
                if (shouldStop()) {
                    sendProgress("用户取消投递", null, null);
                    break;
                }

                String searchUrl = buildSearchUrl(keyword);
                deliverByKeyword(keyword, searchUrl);
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format("51job投递完成，共投递%d个简历，用时%s",
                resultList.size(), formatDuration(duration));
            sendProgress(message, null, null);

        } catch (Exception e) {
            log.error("51job投递过程出现异常", e);
            sendProgress("投递出现异常: " + e.getMessage(), null, null);
        }

        return resultList.size();
    }

    /**
     * 按关键词投递
     */
    private void deliverByKeyword(String keyword, String searchUrl) {
        try {
            this.currentKeyword = keyword;
            // 换关键词前清空上一轮缓存，避免用旧关键词的岗位数据对新页面做判断
            synchronized (currentPageItems) {
                currentPageItems.clear();
            }
            itemsByPageNum.clear();
            lastSearchPageNum = -1;
            // 收敛日志：不输出关键词级日志，仅保留页级摘要

            // 在跳转前监听 51job 搜索接口，抓取 JSON 并保存到数据库 + 打印诊断日志
            if (!networkHooked) {
                try {
                    page.onResponse(r -> {
                        try {
                            String url = r.url();
                            // 投递相关接口单独记录，用来确认简历到底有没有提交出去
                            if (url != null && !url.contains("search-pc")
                                    && (url.contains("apply") || url.contains("deliver"))) {
                                int st = 0;
                                try { st = r.status(); } catch (Throwable ignored) {}
                                log.info("[51job] 投递相关接口: {} -> {}", url, st);
                                if (st == 200) {
                                    applySuccessCount++;
                                }
                            }
                            if (url != null && url.contains("/api/job/search-pc") && "GET".equalsIgnoreCase(r.request().method())) {
                                // 记录搜索接口地址，翻页参数排查用
                                log.info("[51job] 搜索接口: {}", url);
                                lastSearchPageNum = parsePageNum(url);
                                int status = 0;
                                try { status = r.status(); } catch (Throwable ignored) {}
                                String text = null;
                                try { text = r.text(); } catch (Throwable ignored) {}
                                int len = text == null ? 0 : text.length();
                                // 基于 URL 的 requestId 做去重，避免重复解析
                                String requestId = null;
                                try {
                                    java.net.URI u = new java.net.URI(url);
                                    String q = u.getQuery();
                                    if (q != null) {
                                        for (String part : q.split("&")) {
                                            int i = part.indexOf('=');
                                            if (i > 0 && "requestId".equals(part.substring(0, i))) {
                                                requestId = java.net.URLDecoder.decode(part.substring(i + 1), java.nio.charset.StandardCharsets.UTF_8);
                                                break;
                                            }
                                        }
                                    }
                                } catch (Exception ignored) {}
                                // 注意：同一关键词翻页时 requestId 不变，去重键必须带上 pageNum，
                                // 否则第 2 页之后的数据会被当成重复响应丢掉
                                String dedupeKey = (requestId == null || requestId.isBlank())
                                        ? null : requestId + "#" + parsePageNum(url);
                                if (dedupeKey != null && processedRequestIds.contains(dedupeKey)) {
                                    return;
                                }
                                if (dedupeKey != null) {
                                    processedRequestIds.add(dedupeKey);
                                }
                                if (text != null) {
                                    // 根据 Content-Type 粗判是否为 JSON
                                    boolean isJson = false;
                                    try {
                                        java.util.Map<String, String> headers = r.headers();
                                        if (headers != null) {
                                            String ct = headers.getOrDefault("content-type", headers.get("Content-Type"));
                                            if (ct != null && ct.toLowerCase().contains("json")) isJson = true;
                                        }
                                    } catch (Throwable ignored) {}
                                    if (isJson) {
                                        // 解析并保存到数据库
                                        job51Service.parseAndPersistJob51SearchJson(text);
                                        // 缓存当前页岗位明细：每次响应都整体替换，避免旧页数据串到新页
                                        List<Job51Item> items = extractJobItemsFromJson(text);
                                        synchronized (currentPageItems) {
                                            currentPageItems.clear();
                                            currentPageItems.addAll(items);
                                        }
                                        // 同时按页码存档，防止站点回退请求第 1 页把目标页数据冲掉
                                        int pageNumFromUrl = parsePageNum(url);
                                        if (pageNumFromUrl > 0) {
                                            itemsByPageNum.put(pageNumFromUrl, new ArrayList<>(items));
                                            StringBuilder brief = new StringBuilder();
                                            for (int k = 0; k < Math.min(2, items.size()); k++) {
                                                Job51Item it = items.get(k);
                                                brief.append(it.jobId).append('/').append(it.title).append("  ");
                                            }
                                            log.info("[51job][诊断] 第{}页岗位数={} 前两条: {}", pageNumFromUrl, items.size(), brief);
                                        }
                                    } // 非JSON静默跳过
                                }
                            }
                        } catch (Throwable e) {
                            // 静默错误
                        }
                    });
                    networkHooked = true;
                } catch (Throwable e) {
                    // 静默错误
                }
            }

            // 导航到搜索页面
            page.navigate(searchUrl);
            PlaywrightUtil.sleep(1);

            // 检查是否需要登录
            if (checkNeedLogin()) {
                sendProgress("需要重新登录，跳过关键词: " + keyword, null, null);
                return;
            }

            // 点击排序选项（选择第一个排序方式）
            try {
                Locator sortOptions = page.locator("div.ss");
                if (sortOptions.count() > 0) {
                    sortOptions.first().click();
                    PlaywrightUtil.sleep(1);
                }
            } catch (Exception e) { /* 静默 */ }

            // 首页：等搜索接口数据到达，避免拿空列表/旧列表勾选
            if (currentFirstJobId() == null) {
                waitForFirstPageData(10000);
            }

            // 遍历页面投递
            for (int pageNum = 1; pageNum <= DEFAULT_MAX_PAGE; pageNum++) {
                if (shouldStop()) {
                    sendProgress("用户取消投递", null, null);
                    return;
                }

                sendProgress(String.format("正在投递第%d页", pageNum), pageNum, DEFAULT_MAX_PAGE);
                currentPageNum = pageNum;

                // 翻页并确认页面真的换了，翻不动就结束当前关键词，避免重复勾选上一页
                if (pageNum > 1 && !gotoPage(keyword, pageNum)) {
                    sendProgress(String.format("第%d页翻页未生效，结束当前关键词", pageNum), null, null);
                    break;
                }

                PlaywrightUtil.sleep(2);

                // 检查是否出现访问验证
                if (checkAccessVerification()) {
                    sendProgress("出现访问验证，停止投递", null, null);
                    return;
                }

                // 检测“无职位”文案，提前结束当前关键词
                try {
                    if (detectNoJobs51job()) {
                        sendProgress("该关键词暂无职位，提前结束", null, null);
                        break;
                    }
                } catch (Exception ignored) {}

                // 没有接口数据就无法按 jobId 去重，直接结束，宁可少投也不要重复投
                if (currentFirstJobId() == null) {
                    sendProgress("本页未获取到岗位数据，结束当前关键词", null, null);
                    break;
                }

                // 投递当前页面的所有职位
                deliverCurrentPage();
                if (reachedDailyLimit) break;

                PlaywrightUtil.sleep(3);
            }

            // 关键词完成不输出日志
        } catch (Exception e) { /* 静默 */ }
    }

    /**
     * 投递当前页面的所有职位
     */
    private void deliverCurrentPage() {
        try {
            PlaywrightUtil.sleep(1);

            // 查找所有职位的checkbox
            Locator checkboxes = page.locator("div.ick");
            if (checkboxes.count() == 0) { return; }

            // 查找职位名称和公司名称
            Locator titles = page.locator("[class*='jname text-cut']");
            Locator companies = page.locator("[class*='cname text-cut']");

            int jobCount = checkboxes.count();

            // 当前页接口返回的岗位明细：按「岗位名+公司名」与页面卡片对齐，对不上再按同下标兜底，
            // 这样即使接口顺序与 DOM 顺序不一致也不会把 jobId 挂错岗位
            List<Job51Item> pageItems;
            List<Job51Item> byPage = itemsByPageNum.get(currentPageNum);
            if (byPage != null && !byPage.isEmpty()) {
                pageItems = new ArrayList<>(byPage);
            } else {
                synchronized (currentPageItems) {
                    pageItems = new ArrayList<>(currentPageItems);
                }
            }
            java.util.Map<String, Job51Item> itemByKey = new java.util.HashMap<>();
            java.util.Map<String, Job51Item> itemByTitle = new java.util.HashMap<>();
            for (Job51Item item : pageItems) {
                if (item == null || item.jobId == null) continue;
                itemByKey.putIfAbsent(item.key(), item);
                if (item.title != null) {
                    itemByTitle.putIfAbsent(normalizeText(item.title), item);
                }
            }

            List<Job51Plan> planned = new ArrayList<>();
            int skippedDelivered = 0, skippedRepeated = 0, skippedRole = 0, skippedSalary = 0, skippedEdu = 0, skippedNoId = 0;

            // 只勾选「未投递过 + 未重复 + 方向匹配 + 薪资/学历符合」的岗位，按页面顺序逐个处理
            for (int i = 0; i < jobCount; i++) {
                if (shouldStop()) {
                    return;
                }

                try {
                    String title = normalizeText(i < titles.count() ? titles.nth(i).textContent() : "未知职位");
                    String company = normalizeText(i < companies.count() ? companies.nth(i).textContent() : "未知公司");

                    Job51Item item = itemByKey.get(title + "|" + company);
                    if (item == null) item = itemByTitle.get(title);
                    if (item == null && i < pageItems.size()) item = pageItems.get(i);

                    Long jobId = item == null ? null : item.jobId;
                    String salary = item == null || item.salary == null ? "" : item.salary;
                    String edu = item == null ? null : item.edu;

                    // 没有 jobId 就无法保证不重复，直接跳过
                    if (jobId == null) {
                        log.warn("[51job] 被过滤：未匹配到 jobId | 公司={} | 岗位={}", company, title);
                        skippedNoId++;
                        continue;
                    }
                    if (deliveredJobIds.contains(jobId)) {
                        log.info("[51job] 被过滤：已投递过 | 公司={} | 岗位={} | jobId={}", company, title, jobId);
                        skippedDelivered++;
                        continue;
                    }
                    if (!handledJobIds.add(jobId)) {
                        log.info("[51job] 被过滤：本批次重复出现 | 公司={} | 岗位={} | jobId={}", company, title, jobId);
                        skippedRepeated++;
                        continue;
                    }
                    if (!title.isEmpty() && !TARGET_ROLE.matcher(title).find()) {
                        log.info("[51job] 被过滤：岗位方向不匹配 | 公司={} | 岗位={}", company, title);
                        skippedRole++;
                        continue;
                    }
                    if (EXCLUDE_ROLE.matcher(title).find()) {
                        log.info("[51job] 被过滤：销售/陪跑类岗位 | 公司={} | 岗位={}", company, title);
                        skippedRole++;
                        continue;
                    }
                    // 薪资过滤：岗位薪资下限达到页面上配置的上限时跳过（默认 25K）
                    if (JobFilterUtil.isSalaryTooHigh(salary, config.getMaxSalaryK())) {
                        log.info("[51job] 被过滤：薪资高于上限（{}K） | 公司={} | 岗位={} | 薪资={}",
                                config.getMaxSalaryK(), company, title, salary);
                        skippedSalary++;
                        continue;
                    }
                    // 学历过滤：岗位要求硕士及以上时跳过（页面可开关）
                    if (Boolean.TRUE.equals(config.getSkipMasterDegree()) && JobFilterUtil.isMasterOrAbove(edu)) {
                        log.info("[51job] 被过滤：学历要求硕士及以上（{}） | 公司={} | 岗位={}", edu, company, title);
                        skippedEdu++;
                        continue;
                    }

                    // 勾选：带重试，并确认真的变成「已勾选」状态
                    selectSingleCheckbox(checkboxes.nth(i));
                    planned.add(new Job51Plan(i, jobId, company + " | " + title, salary));
                    resultList.add(company + " | " + title);
                } catch (Exception e) { /* 静默 */ }
            }

            // 回读实际勾选结果：只把真正选中的岗位算作本次投递，避免勾选失败却标记成功
            List<Long> selectedJobIds = new ArrayList<>();
            List<String> selectedPairs = new ArrayList<>();
            List<String> selectedDetails = new ArrayList<>();
            for (Job51Plan plan : planned) {
                boolean checked = false;
                try {
                    String cls = checkboxes.nth(plan.index).getAttribute("class");
                    checked = cls != null && cls.contains("sel-yes");
                } catch (Exception ignored) {
                }
                if (!checked) {
                    log.warn("[51job] 勾选未生效，排除该岗位 | 岗位={}", plan.pair);
                    continue;
                }
                selectedJobIds.add(plan.jobId);
                selectedPairs.add(plan.pair);
                selectedDetails.add(plan.salary == null ? "" : plan.salary);
            }

            log.info("[51job] 本页勾选 {} 个岗位（计划 {}） | 跳过已投递:{} | 跳过重复:{} | 跳过方向不匹配:{} | 跳过薪资过高:{} | 跳过学历过高:{} | 跳过无jobId:{}",
                    selectedJobIds.size(), planned.size(), skippedDelivered, skippedRepeated, skippedRole, skippedSalary, skippedEdu, skippedNoId);
            lastSelectedJobIds.clear();
            lastSelectedJobIds.addAll(selectedJobIds);

            // 本页没有勾选任何岗位时不要去点批量投递，避免误触发弹窗或空投
            if (selectedJobIds.isEmpty()) {
                log.info("[51job] 本页没有符合条件的新岗位，跳过批量投递");
                return;
            }

            // 校验勾选是否真的生效，避免“以为选中了其实没选中”导致空投
            int checkedNow = countChecked();
            log.info("[51job] 勾选校验：页面已勾选 {} 个 / 计划勾选 {} 个", checkedNow, selectedJobIds.size());
            if (checkedNow <= 0) {
                log.warn("[51job] 勾选未生效，跳过本页投递（结构可能已变化）");
                dumpCheckboxStructure();
                return;
            }

            // 逐岗位输出可追溯明细（发布日期来自接口落库的 job_publish_time）
            if (!selectedJobIds.isEmpty()) {
                java.util.Map<Long, String> publishMap = job51Service.getPublishTimeMap(selectedJobIds);
                for (int k = 0; k < selectedJobIds.size(); k++) {
                    Long id = selectedJobIds.get(k);
                    String publish = publishMap.getOrDefault(id, "未提供");
                    String pair = k < selectedPairs.size() ? selectedPairs.get(k) : "-";
                    String salaryText = k < selectedDetails.size() && !selectedDetails.get(k).isEmpty()
                            ? selectedDetails.get(k) : "未提供";
                    log.info("[投递明细] 平台=前程无忧 | 关键词={} | 序号={} | 招聘单位与岗位={} | 薪资={} | 发布日期={} | 链接=https://jobs.51job.com/ | jobId={} | 时间={}",
                            currentKeyword, (k + 1) + "/" + selectedJobIds.size(), pair, salaryText, publish, id, timestamp());
                }
            }

            PlaywrightUtil.sleep(1);

            // 滚动到页面顶部
            page.evaluate("window.scrollTo(0, 0)");
            PlaywrightUtil.sleep(1);

            // 重置投递接口计数，用于判定本页投递是否真的提交成功
            applySuccessCount = 0;

            // 点击批量投递按钮
            clickBatchDeliverButton();

            PlaywrightUtil.sleep(2);

            // 诊断：把当前可见弹窗内容写进日志，便于确认 51job 的投递交互
            dumpDialogs();
            // 点击“一键投递”后持续观察 4 秒：新标签页/提示语/勾选状态，便于定位投递是否真的发生
            logClickFeedback();

            // 部分版本会先弹“确认投递”框，需要再点一次确认
            if (confirmDeliveryIfNeeded()) {
                PlaywrightUtil.sleep(2);
                dumpDialogs();
            }

            PlaywrightUtil.sleep(2);

            // 处理投递成功弹窗
            handleDeliverySuccessDialog();

            // 处理单独投递申请弹窗
            handleSeparateDeliveryDialog();

        } catch (Exception e) {
            log.error("投递当前页面失败", e);
        }
    }

    /**
     * 点击批量投递按钮
     */
    private void clickBatchDeliverButton() {
        int retryCount = 0;
        boolean success = false;

        while (!success && retryCount < 5) {
            try {
                if (shouldStop()) {
                    return;
                }

                // 查找批量投递按钮
                Locator parent = page.locator("div.tabs_in");
                Locator buttons = parent.locator("button.p_but");

                int count = buttons.count();
                if (count == 0) {
                    log.warn("[51job] 未找到批量投递按钮（div.tabs_in button.p_but）");
                    break;
                }

                // 诊断：记录候选按钮文本，方便确认点的是哪个
                java.util.List<String> texts = new java.util.ArrayList<>();
                for (int i = 0; i < count; i++) {
                    texts.add(normalizeText(buttons.nth(i).innerText()));
                }
                log.info("[51job] 批量投递候选按钮: {}", texts);

                // 按钮文本在不同版本里叫「一键投递 / 批量投递 / 投递」，优先按文本匹配
                int targetIndex = -1;
                for (int i = 0; i < count; i++) {
                    String t = texts.get(i);
                    if (t.contains("一键投递") || t.contains("批量投递") || t.contains("批量") || t.contains("投递")) {
                        targetIndex = i;
                        break;
                    }
                }
                if (targetIndex < 0 && count == 1) {
                    targetIndex = 0;
                }
                if (targetIndex < 0 && count > 1) {
                    targetIndex = 1;
                }
                if (targetIndex < 0) {
                    log.warn("[51job] 候选按钮里没有可用的批量投递按钮");
                    break;
                }

                PlaywrightUtil.sleep(1);
                Locator deliverBtn = buttons.nth(targetIndex);
                try {
                    deliverBtn.scrollIntoViewIfNeeded();
                    deliverBtn.click();
                } catch (Exception clickError) {
                    // 被浮动条/弹窗遮挡时用派发事件兜底，前端仍会收到 click
                    log.debug("[51job] 一键投递按钮普通点击失败，改用事件派发: {}", clickError.getMessage());
                    deliverBtn.dispatchEvent("click");
                }
                log.info("[51job] 已点击按钮[{}]: {}", targetIndex, texts.get(targetIndex));

                // 🚨 点击后立即检测“日投递上限”提示（短暂出现，需快速多次检测）
                for (int i = 0; i < 10; i++) {
                    try { Thread.sleep(200); } catch (InterruptedException ignored) {} // 每200ms检测一次
                    if (detectDailyLimitToast51job()) {
                        reachedDailyLimit = true;
                        log.warn("点击投递按钮后，检测到 51job 日投递上限提示，停止投递");
                        sendProgress("检测到日投递上限，任务已停止", null, null);
                        return;
                    }
                }

                success = true;
            } catch (Exception e) {
                retryCount++;
                PlaywrightUtil.sleep(1);
            }
        }
        if (!success) {
            log.warn("[51job] 一键投递按钮点击失败（已重试 {} 次）", retryCount);
        }
    }

    /**
     * 处理投递成功弹窗
     */
    private void handleDeliverySuccessDialog() {
        try {
            PlaywrightUtil.sleep(2);
            boolean marked = false;

            Locator successContent = page.locator("//div[@class='successContent']");
            if (successContent.count() > 0) {
                String text = successContent.textContent();
                if (text != null && text.contains("快来扫码下载")) {
                    log.info("检测到下载App弹窗，关闭中...");
                    // 关闭弹窗
                    Locator closeButton = page.locator("[class*='van-icon van-icon-cross van-popup__close-icon van-popup__close-icon--top-right']");
                    if (closeButton.count() > 0) {
                        closeButton.click();
                        log.info("成功关闭下载App弹窗");
                    }
                }
            }

            // 兼容提示弹框：投递成功N个，未投递M个（更稳健选择器）
            Locator elDialogBody = page.locator(".el-dialog__body");
            if (elDialogBody.count() > 0) {
                String dialogText = elDialogBody.first().innerText();
                if (dialogText != null && dialogText.contains("投递成功")) {
                    Integer successNum = null;
                    Integer failNum = null;
                    try {
                        java.util.regex.Matcher m1 = java.util.regex.Pattern.compile("投递成功\\D*(\\d+)").matcher(dialogText);
                        if (m1.find()) successNum = Integer.parseInt(m1.group(1));
                        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("未投递\\D*(\\d+)").matcher(dialogText);
                        if (m2.find()) failNum = Integer.parseInt(m2.group(1));
                    } catch (Exception ignored) {}
                    log.info("[51job] 投递结果：成功 {} 个，未投递 {} 个", successNum, failNum);
                    sendProgress(String.format("投递结果：成功 %s 个，未投递 %s 个", successNum == null ? "?" : successNum, failNum == null ? "?" : failNum), null, null);

                    // ✅ 投递成功后，标记数据库中的岗位为已投递
                    if (successNum != null && successNum > 0) {
                        try {
                            List<Long> deliveredIds = new ArrayList<>();
                            synchronized (lastSelectedJobIds) {
                                deliveredIds.addAll(lastSelectedJobIds);
                            }
                            if (!deliveredIds.isEmpty()) {
                                // 只标记成功投递的数量（取成功数和缓存数的较小值）
                                int markCount = Math.min(successNum, deliveredIds.size());
                                List<Long> toMark = deliveredIds.subList(0, markCount);
                                job51Service.markDeliveredBatch(toMark);
                                deliveredJobIds.addAll(toMark);
                                marked = true;
                                log.info("[51job] 标记已投递 {} 个职位", toMark.size());
                            } else {
                                log.warn("[51job] 当前页没有缓存的jobId，无法标记投递状态");
                            }
                        } catch (Exception e) {
                            log.warn("[51job] 标记投递状态失败: {}", e.getMessage());
                        }
                    } else {
                        log.warn("[51job] 投递成功数量为0或未解析到，不标记投递状态");
                    }

                    // 优先点击“确定/关闭”按钮，其次点右上角关闭，再次退格键
                    try {
                        Locator okBtn = page.locator(".el-dialog__footer button:has-text('确定'), .el-message-box__btns button:has-text('确定')");
                        if (okBtn.count() > 0) {
                            okBtn.first().click();
                        } else {
                            // 1) 点击关闭图标的父按钮
                            Locator iconClose = page.locator("i.el-dialog__close.el-icon.el-icon-close");
                            boolean closed = false;
                            if (iconClose.count() > 0 && iconClose.first().isVisible()) {
                                try {
                                    // 有些站点图标本身不接收点击，点击其父按钮更稳定
                                    iconClose.first().evaluate("el => el.parentElement && el.parentElement.click()");
                                    closed = true;
                                } catch (Exception ignored) {}
                            }
                            // 2) 直接点击 header 关闭按钮（带 aria-label="Close"）
                            if (!closed) {
                                Locator headerBtn = page.locator("button.el-dialog__headerbtn, .el-dialog__header button.el-dialog__headerbtn, button[aria-label='Close']");
                                if (headerBtn.count() > 0 && headerBtn.first().isVisible()) {
                                    try {
                                        headerBtn.first().click(new Locator.ClickOptions().setForce(true).setTimeout(2000));
                                        closed = true;
                                    } catch (Exception ignored) {}
                                }
                            }
                            // 3) JS 兜底点击
                            if (!closed) {
                                try {
                                    page.evaluate("document.querySelector('button.el-dialog__headerbtn')?.click() || document.querySelector('button[aria-label=\\'Close\\']')?.click() ");
                                    closed = true;
                                } catch (Exception ignored) {}
                            }
                            // 4) 最终兜底：按 ESC
                            if (!closed) {
                                page.keyboard().press("Escape");
                            }
                        }
                        PlaywrightUtil.sleep(1);
                    } catch (Exception ignored) {}
                }
            }

            // 兜底：先看投递接口是否成功（最可靠的证据），再看页面成功提示
            if (!marked) {
                if (applySuccessCount > 0) {
                    log.info("[51job] 投递接口成功 {} 次，判定本页投递成功", applySuccessCount);
                    markCurrentPageDelivered(-1);
                } else {
                    Integer deliveredCount = detectDeliveryResult();
                    if (deliveredCount != null) {
                        markCurrentPageDelivered(deliveredCount);
                    } else {
                        log.warn("[51job] 未识别到投递结果提示，本页不标记已投递（避免误标）");
                    }
                }
            }

            // 统一尝试关闭任何残留的弹框覆盖层
            closeAnyModalOverlays();
            // 弹窗处理后再次检测是否出现“日投递上限”提示
            try {
                if (detectDailyLimitToast51job()) {
                    reachedDailyLimit = true;
                    log.warn("处理成功弹窗后，检测到 51job 日投递上限提示，停止当前页");
                }
            } catch (Exception ignored) {}
        } catch (Exception e) {
            log.debug("未找到投递成功弹窗或处理失败: {}", e.getMessage());
        }
    }

    /** 诊断：输出当前所有可见弹窗/提示的文本，便于定位投递交互 */
    private void dumpDialogs() {
        String[] selectors = {".el-dialog", ".el-message-box", ".van-dialog", ".el-message", ".van-toast", ".el-notification"};
        for (String sel : selectors) {
            try {
                Locator nodes = page.locator(sel);
                int n = nodes.count();
                for (int i = 0; i < Math.min(n, 3); i++) {
                    Locator node = nodes.nth(i);
                    if (!node.isVisible()) {
                        continue;
                    }
                    String text = normalizeText(node.innerText());
                    if (text.isEmpty()) {
                        continue;
                    }
                    log.info("[51job][诊断] 弹窗 {}: {}", sel, text.length() > 300 ? text.substring(0, 300) : text);
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** 本页勾选计划：卡片下标 + 岗位信息 */
    private static final class Job51Plan {
        final int index;
        final Long jobId;
        final String pair;
        final String salary;

        Job51Plan(int index, Long jobId, String pair, String salary) {
            this.index = index;
            this.jobId = jobId;
            this.pair = pair;
            this.salary = salary;
        }
    }

    /** 勾选单个岗位复选框：直接派发 click 事件（不受遮挡影响），并确认变成 sel-yes */
    private void selectSingleCheckbox(Locator checkbox) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                String cls = checkbox.getAttribute("class");
                if (cls != null && cls.contains("sel-yes")) {
                    return;
                }
                try {
                    checkbox.dispatchEvent("click");
                } catch (Exception e) {
                    checkbox.evaluate("el => el.click()");
                }
                Thread.sleep(120);
                cls = checkbox.getAttribute("class");
                if (cls != null && cls.contains("sel-yes")) {
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        log.warn("[51job] 勾选失败（重试 3 次仍未选中）");
    }

    /** 页面上已勾选的复选框数量（51job 用 sel-yes 表示选中；识别不到返回 -1） */
    private int countChecked() {
        try {
            Object v = page.evaluate("() => document.querySelectorAll('div.ick.sel-yes').length");
            if (v instanceof Number) {
                return ((Number) v).intValue();
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** 诊断：输出复选框及其父节点结构，便于适配站点改版 */
    private void dumpCheckboxStructure() {
        try {
            Object html = page.evaluate(
                    "() => { const el = document.querySelector('div.ick'); if (!el) return 'no-ick';"
                            + " let chain = []; let p = el; for (let i = 0; i < 4 && p; i++) { chain.push(p.tagName + '.' + (p.className || '')); p = p.parentElement; }"
                            + " return el.outerHTML.slice(0, 240) + ' || 祖先链: ' + chain.join(' > '); }");
            log.info("[51job][诊断] 复选框结构: {}", html);
        } catch (Exception ignored) {
        }
    }

    /** 点击投递后观察页面反馈：弹窗/提示文字/新标签页/勾选数量，全部写日志 */
    private void logClickFeedback() {
        String lastMsg = "";
        int lastPages = -1;
        String[] selectors = {".el-message", ".van-toast", ".el-notification", ".el-dialog__body",
                ".el-message-box__message", ".el-message-box", ".van-dialog__message"};
        for (int i = 0; i < 20; i++) {
            try {
                int pages = page.context().pages().size();
                if (pages != lastPages) {
                    log.info("[51job][诊断] 浏览器标签页数量={}", pages);
                    lastPages = pages;
                }
                for (String sel : selectors) {
                    Locator nodes = page.locator(sel);
                    int n = nodes.count();
                    for (int k = 0; k < Math.min(n, 3); k++) {
                        if (!nodes.nth(k).isVisible()) {
                            continue;
                        }
                        String text = normalizeText(nodes.nth(k).innerText());
                        if (!text.isEmpty() && !text.equals(lastMsg)) {
                            log.info("[51job][诊断] 点击反馈 {}: {}", sel, text.length() > 200 ? text.substring(0, 200) : text);
                            lastMsg = text;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
        }
        try {
            Object chk = page.evaluate(
                    "() => document.querySelectorAll('div.ick.sel-yes').length + '/' + document.querySelectorAll('div.ick').length");
            log.info("[51job][诊断] 勾选状态(已选/总数)={}，当前URL={}", chk, page.url());
        } catch (Exception ignored) {
        }
    }

    /** 若弹出“确认投递”类弹窗，点掉确认按钮（成功弹窗留给 handleDeliverySuccessDialog 处理） */
    private boolean confirmDeliveryIfNeeded() {
        try {
            Locator dialogs = page.locator(".el-dialog, .el-message-box, .van-dialog");
            int n = dialogs.count();
            for (int i = 0; i < Math.min(n, 3); i++) {
                Locator dialog = dialogs.nth(i);
                if (!dialog.isVisible()) {
                    continue;
                }
                String text = normalizeText(dialog.innerText());
                if (text.isEmpty() || text.contains("投递成功")) {
                    continue;
                }
                boolean needConfirm = text.contains("确认") || text.contains("是否投递")
                        || text.contains("继续投递") || text.contains("投递简历");
                if (!needConfirm) {
                    continue;
                }
                String[] selectors = {
                        ".el-dialog__footer button.el-button--primary", "button.el-button--primary",
                        "button:has-text('确定')", "button:has-text('确认')", ".van-dialog__confirm"
                };
                for (String sel : selectors) {
                    Locator btn = dialog.locator(sel);
                    if (btn.count() > 0 && btn.first().isVisible()) {
                        log.info("[51job] 点击确认投递按钮: {}", normalizeText(btn.first().innerText()));
                        btn.first().click();
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[51job] 确认投递弹窗处理失败: {}", e.getMessage());
        }
        return false;
    }

    /**
     * 从弹窗 / toast / message 里识别投递结果。
     *
     * @return 成功数量；-1 表示有成功提示但没解析到数字；null 表示没识别到成功提示
     */
    private Integer detectDeliveryResult() {
        String[] selectors = {
                ".el-dialog__body", ".el-message-box__message", ".van-dialog__message",
                ".van-toast__text", ".el-message", ".toast", "div[role='alert']"
        };
        for (String sel : selectors) {
            try {
                Locator nodes = page.locator(sel);
                int n = nodes.count();
                for (int i = 0; i < Math.min(n, 5); i++) {
                    String text = normalizeText(nodes.nth(i).innerText());
                    if (text.isEmpty()) {
                        continue;
                    }
                    if (!text.contains("投递成功") && !text.contains("成功投递")
                            && !text.contains("简历已投递") && !text.contains("已成功投递")) {
                        continue;
                    }
                    log.info("[51job] 投递结果提示: {}", text);
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("成功\\D{0,6}(\\d+)").matcher(text);
                    if (m.find()) {
                        return Integer.parseInt(m.group(1));
                    }
                    return -1;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 回写本页已勾选岗位的投递状态（successCount<=0 表示按全部勾选处理） */
    private void markCurrentPageDelivered(int successCount) {
        List<Long> ids = new ArrayList<>();
        synchronized (lastSelectedJobIds) {
            ids.addAll(lastSelectedJobIds);
        }
        if (ids.isEmpty()) {
            log.warn("[51job] 当前页没有缓存的 jobId，无法标记投递状态");
            return;
        }
        int toMarkCount = successCount > 0 ? Math.min(successCount, ids.size()) : ids.size();
        List<Long> toMark = ids.subList(0, toMarkCount);
        try {
            job51Service.markDeliveredBatch(toMark);
            deliveredJobIds.addAll(toMark);
            log.info("[51job] 标记已投递 {} 个职位（成功提示 {}", toMark.size(),
                    successCount > 0 ? successCount + " 个" : "未给出数量");
        } catch (Exception e) {
            log.warn("[51job] 标记投递状态失败: {}", e.getMessage());
        }
    }

    /**
     * 处理单独投递申请弹窗
     */
    private void handleSeparateDeliveryDialog() {
        try {
            Locator dialogContent = page.locator("//div[@class='el-dialog__body']/span");
            if (dialogContent.count() > 0) {
                String text = dialogContent.textContent();
                if (text != null && text.contains("需要到企业招聘平台单独申请")) {
                    log.info("检测到单独投递申请弹窗，关闭中...");
                    // 关闭弹窗
                    Locator closeButton = page.locator("#app > div > div.post > div > div > div.j_result > div > div:nth-child(2) > div > div:nth-child(2) > div:nth-child(2) > div > div.el-dialog__header > button > i");
                    if (closeButton.count() > 0) {
                        closeButton.click();
                        log.info("成功关闭单独投递申请弹窗");
                    }
                }
            }
        } catch (Exception e) {
            log.debug("未找到单独投递申请弹窗或处理失败: {}", e.getMessage());
        }
    }

    /**
     * 跳转到指定页码：用 JS 直接点 Element UI 分页组件（不依赖可见性/遮挡），
     * 点完校验分页条上的“当前页”是否真的变成目标页。
     */
    private boolean jumpToPage(int pageNum) {
        dumpPagerHtml();
        int before = activePage();
        log.info("[51job] 翻页前当前页={}，目标页={}", before, pageNum);
        if (before == pageNum) {
            return true;
        }

        // 1) 下一页按钮（翻页总是 +1，等价于目标页码）
        if (jsClick(".el-pagination .btn-next, .pageation .btn-next, .bottom-page .btn-next")) {
            PlaywrightUtil.sleep(2);
            if (activePage() == pageNum) {
                return true;
            }
        }
        // 2) 直接点页码数字
        if (jsClickPagerNumber(pageNum)) {
            PlaywrightUtil.sleep(2);
            if (activePage() == pageNum) {
                return true;
            }
        }
        // 3) 页码输入框（老版本）
        if (fillJumpPageInput(pageNum)) {
            PlaywrightUtil.sleep(2);
            if (activePage() == pageNum) {
                return true;
            }
        }
        log.warn("[51job] 翻页后当前页仍为 {}（目标 {}）", activePage(), pageNum);
        return false;
    }

    /** 执行 JS：找到第一个匹配元素并点击，返回是否找到 */
    private boolean jsClick(String selector) {
        try {
            Object r = page.evaluate(
                    "(sel) => { const el = document.querySelector(sel); if (!el || el.disabled) return false; el.click(); return true; }",
                    selector);
            return Boolean.TRUE.equals(r);
        } catch (Exception e) {
            log.debug("[51job] JS 点击 {} 失败: {}", selector, e.getMessage());
            return false;
        }
    }

    /** 用 JS 点分页条上指定数字（精确匹配文本） */
    private boolean jsClickPagerNumber(int pageNum) {
        try {
            Object r = page.evaluate(
                    "(p) => { const lis = Array.from(document.querySelectorAll('.el-pager li, .pageation li.number, .bottom-page li.number'));"
                            + " const t = lis.find(li => (li.textContent || '').trim() === String(p));"
                            + " if (!t) return false; t.click(); return true; }",
                    pageNum);
            if (Boolean.TRUE.equals(r)) {
                log.info("[51job] 点击分页数字 {}", pageNum);
                return true;
            }
        } catch (Exception e) {
            log.debug("[51job] 点击分页数字 {} 失败: {}", pageNum, e.getMessage());
        }
        return false;
    }

    /** 分页条上当前激活的页码，识别不到返回 -1 */
    private int activePage() {
        try {
            Object v = page.evaluate(
                    "() => { const el = document.querySelector('.el-pager li.active, .el-pagination .number.active');"
                            + " return el ? (el.textContent || '').trim() : ''; }");
            if (v != null && !v.toString().trim().isEmpty()) {
                return Integer.parseInt(v.toString().trim());
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** 页码输入框 + 跳转按钮（站点改版后选择器可能变化，这里多备几套） */
    private boolean fillJumpPageInput(int pageNum) {
        String[] inputSelectors = {
                "#jump_page", "input.jump_page", ".bottom-page input", ".pager input",
                "input[placeholder*='页']", "input[placeholder*='页码']"
        };
        for (String sel : inputSelectors) {
            Locator input = page.locator(sel);
            if (input.count() == 0) {
                continue;
            }
            try {
                Locator box = input.first();
                if (!box.isVisible()) {
                    continue;
                }
                box.click();
                box.fill("");
                box.fill(String.valueOf(pageNum));

                String[] btnSelectors = {
                        ".jumpPage", "span.jumpPage", ".bottom-page .jumpPage", ".pager .jumpPage",
                        "button:has-text('跳转')", "span:has-text('跳转')", "button:has-text('确定')"
                };
                for (String bsel : btnSelectors) {
                    Locator btn = page.locator(bsel);
                    if (btn.count() > 0 && btn.first().isVisible()) {
                        btn.first().click();
                        break;
                    }
                }
                // 部分版本输入页码后直接回车
                box.press("Enter");
                page.evaluate("window.scrollTo(0, 0)");
                log.info("[51job] 通过页码输入框跳转到第{}页（选择器 {}）", pageNum, sel);
                return true;
            } catch (Exception e) {
                log.debug("[51job] 页码输入框 {} 操作失败: {}", sel, e.getMessage());
            }
        }
        log.warn("[51job] 未找到可用的页码输入框");
        return false;
    }

    /** 直接点分页条上的页码数字 */
    private boolean clickPagerNumber(int pageNum) {
        String[] selectors = {
                ".bottom-page li:has-text('" + pageNum + "')",
                ".pager li:has-text('" + pageNum + "')",
                "li.number:has-text('" + pageNum + "')",
                "a:has-text('" + pageNum + "')"
        };
        for (String sel : selectors) {
            try {
                Locator links = page.locator(sel);
                int count = links.count();
                for (int i = 0; i < Math.min(count, 5); i++) {
                    Locator link = links.nth(i);
                    String text = normalizeText(link.textContent());
                    if (!String.valueOf(pageNum).equals(text)) {
                        continue;
                    }
                    if (!link.isVisible()) {
                        continue;
                    }
                    link.click();
                    page.evaluate("window.scrollTo(0, 0)");
                    log.info("[51job] 点击分页数字 {}（选择器 {}）", pageNum, sel);
                    return true;
                }
            } catch (Exception e) {
                log.debug("[51job] 点击分页数字失败 {}: {}", sel, e.getMessage());
            }
        }
        return false;
    }

    /** 分页区结构诊断：结构变化导致翻页失败时，用日志里的 HTML 快速定位 */
    private void dumpPagerHtml() {
        try {
            Locator pager = page.locator(".bottom-page, .pager, .pagination");
            if (pager.count() == 0) {
                log.warn("[51job][诊断] 未找到分页容器，当前URL={}", page.url());
                return;
            }
            String html = pager.first().innerHTML();
            if (html == null) {
                return;
            }
            html = html.replaceAll("\\s+", " ");
            log.info("[51job][诊断] 分页区HTML: {}", html.length() > 1000 ? html.substring(0, 1000) : html);
        } catch (Exception e) {
            log.debug("[51job][诊断] 读取分页区失败: {}", e.getMessage());
        }
    }

    /**
     * 翻到指定页码：先页内翻页（并校验分页条与接口页码都到了目标页），点不动时用 URL 的 pageNum 兜底。
     * 任何一步没到目标页都把 false 返回，调用方结束该关键词，避免拿上一页的数据重复勾选。
     */
    private boolean gotoPage(String keyword, int pageNum) {
        lastSearchPageNum = -1;
        if (jumpToPage(pageNum) && waitForPageNum(pageNum, 8000)) {
            PlaywrightUtil.sleep(1);
            if (activePage() == pageNum) {
                return true;
            }
        }
        log.warn("[51job] 页面内翻页未生效，改用 URL 参数跳转到第{}页", pageNum);
        lastSearchPageNum = -1;
        try {
            page.navigate(buildSearchUrl(keyword, pageNum));
        } catch (Exception e) {
            log.warn("[51job] 按 URL 跳转到第{}页失败: {}", pageNum, e.getMessage());
            return false;
        }
        boolean ok = waitForPageNum(pageNum, 12000);
        // URL 里的页码会被站点前端状态覆盖，分页条没到目标页就不能继续
        if (ok && activePage() != pageNum) {
            log.warn("[51job] URL 跳转后分页条仍停在第{}页，放弃继续翻页", activePage());
            return false;
        }
        return ok;
    }

    /** 等待首页接口数据到达（不比较页码） */
    private boolean waitForFirstPageData(int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop()) {
                return false;
            }
            if (currentFirstJobId() != null) {
                return true;
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** 从搜索接口 URL 里取 pageNum */
    private int parsePageNum(String url) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[?&]pageNum=(\\d+)").matcher(url);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        } catch (Exception ignored) {
        }
        return -1;
    }

    /** 等待搜索接口返回目标页码的数据 */
    private boolean waitForPageNum(int pageNum, int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop()) {
                return false;
            }
            if (lastSearchPageNum == pageNum && currentFirstJobId() != null) {
                return true;
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** 当前页接口数据里的首条 jobId，用于判断页面是否真的换了 */
    private Long currentFirstJobId() {
        synchronized (currentPageItems) {
            for (Job51Item item : currentPageItems) {
                if (item != null && item.jobId != null) {
                    return item.jobId;
                }
            }
        }
        return null;
    }

    /**
     * 统一关闭可能出现的弹框覆盖层（ElementUI/VanPopup 等）。
     */
    private void closeAnyModalOverlays() {
        try {
            boolean closedOnce = false;
            for (int t = 0; t < 3; t++) {
                boolean closedThisRound = false;
                Locator headerClose = page.locator("button.el-dialog__headerbtn, button[aria-label='Close']");
                if (headerClose.count() > 0 && headerClose.first().isVisible()) {
                    try {
                        headerClose.first().click(new Locator.ClickOptions().setForce(true).setTimeout(2000));
                        closedThisRound = true;
                    } catch (Exception ignored) {}
                }
                // 直接点击关闭图标或其父按钮
                Locator iconClose = page.locator("i.el-dialog__close.el-icon.el-icon-close");
                if (iconClose.count() > 0 && iconClose.first().isVisible()) {
                    try {
                        iconClose.first().evaluate("el => el.parentElement && el.parentElement.click()");
                        closedThisRound = true;
                    } catch (Exception ignored) {}
                }
                Locator okBtn = page.locator(".el-dialog__footer button:has-text('确定'), .el-message-box__btns button:has-text('确定')");
                if (okBtn.count() > 0 && okBtn.first().isVisible()) {
                    okBtn.first().click();
                    closedThisRound = true;
                }
                // JS 一次性点击所有可能的关闭按钮，作为强兜底
                if (!closedThisRound) {
                    try {
                        page.evaluate("document.querySelectorAll('button.el-dialog__headerbtn, button[aria-label=\\'Close\\']').forEach(b=>b.click())");
                    } catch (Exception ignored) {}
                }
                Locator popupClose = page.locator(".van-popup__close-icon, .van-icon-cross");
                if (popupClose.count() > 0 && popupClose.first().isVisible()) {
                    popupClose.first().click();
                    closedThisRound = true;
                }
                if (!closedThisRound) break;
                closedOnce = true;
                PlaywrightUtil.sleep(1);
            }
            if (closedOnce) {
                // 等待弹层移除
                try { page.waitForSelector(".el-dialog__wrapper, .van-popup", new Page.WaitForSelectorOptions().setState(WaitForSelectorState.DETACHED).setTimeout(2000)); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.debug("关闭弹框覆盖层失败: {}", e.getMessage());
        }
    }

    /**
     * 检查是否需要登录
     */
    private boolean checkNeedLogin() {
        try {
            Locator loginElement = page.locator("//a[contains(@class, 'uname')]");
            if (loginElement.count() > 0) {
                String text = loginElement.textContent();
                return text != null && text.contains("登录");
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检测 51job 页面是否出现“日投递上限”提示的浮框（短暂存在，需及时检查）。
     */
    private boolean detectDailyLimitToast51job() {
        try {
            String[] kws = new String[]{
                    "今日投递太多", "您今日投递太多", "休息一下明天再来", "达到上限", "次数过多"
            };
            for (String kw : kws) {
                Locator textToast = page.locator("text=" + kw);
                if (textToast.count() > 0 && textToast.first().isVisible()) {
                    return true;
                }
            }
            Locator msg = page.locator(".el-message, .el-message--info, .toast, .message, div[role='alert'], .el-notification__content");
            if (msg.count() > 0) {
                java.util.List<String> texts = new java.util.ArrayList<>();
                try { texts = msg.allInnerTexts(); } catch (Exception ignored) {}
                for (String t : texts) {
                    if (t == null) continue;
                    String tt = t.replace('\n', ' ').trim();
                    for (String kw : kws) {
                        if (tt.contains(kw)) return true;
                    }
                }
            }
            Object foundObj = page.evaluate("() => { const kws = ['今日投递太多','您今日投递太多','休息一下明天再来','达到上限','次数过多']; const bodyText = document.body ? (document.body.innerText || '') : ''; return kws.some(k=>bodyText.includes(k)); }");
            if (foundObj instanceof Boolean) {
                return (Boolean) foundObj;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检查是否出现访问验证
     */
    private boolean checkAccessVerification() {
        try {
            Locator wafTitle = page.locator("//p[@class='waf-nc-title']");
            Locator wafScript = page.locator("script[name^='aliyunwaf_']");
            Locator verifyText = page.locator("text=访问验证, text=请按住滑块");
            if ((wafTitle.count() > 0 && wafTitle.first().isVisible()) || wafScript.count() > 0 || verifyText.count() > 0) {
                log.error("出现访问验证，需要手动处理");
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检测 51job 页面是否显示“无职位/没有符合条件的职位”等提示。
     */
    private boolean detectNoJobs51job() {
        try {
            String[] kws = new String[]{
                    "暂无职位", "没有符合条件的职位", "暂无符合条件职位", "暂无符合职位", "暂无相关职位"
            };
            for (String kw : kws) {
                Locator t = page.locator("text=" + kw);
                if (t.count() > 0 && t.first().isVisible()) {
                    return true;
                }
            }
            // 常见空态容器（若存在则进一步通过文本确认）
            Locator empty = page.locator(".el-empty, .empty, .no-result, .no_res");
            if (empty.count() > 0) {
                java.util.List<String> texts = new java.util.ArrayList<>();
                try { texts = empty.allInnerTexts(); } catch (Exception ignored) {}
                for (String t : texts) {
                    if (t == null) continue;
                    String tt = t.replace('\n', ' ').trim();
                    for (String kw : kws) {
                        if (tt.contains(kw)) return true;
                    }
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 构建搜索URL
     */
    private String buildSearchUrl(String keyword) {
        return buildSearchUrl(keyword, 0);
    }

    /** 构建指定页码的搜索URL（pageNum 从 1 开始，0 表示不指定） */
    private String buildSearchUrl(String keyword, int pageNum) {
        StringBuilder url = new StringBuilder(BASE_URL);
        url.append(JobUtils.appendListParam("jobArea", config.getJobArea()));
        url.append(JobUtils.appendListParam("salary", config.getSalary()));
        url.append("&keyword=").append(keyword);
        if (pageNum > 0) {
            url.append("&pageNum=").append(pageNum);
        }
        return url.toString();
    }

    /**
     * 采集当前页所有岗位的 jobId（解析 jobdetail 链接/数据属性）
     */
    private List<Long> collectJobIdsOnPage() {
        List<Long> ids = new ArrayList<>();
        try {
            // 1) 解析常见 jobdetail 链接形态
            Locator anchors = page.locator(
                    "a[href*='/pc/jobdetail?jobId='], " +
                    "a[href*='/pc/jobdetail'], " +
                    "a[href*='jobs.51job.com/'], " +
                    "a.jname[href]"
            );
            int count = anchors.count();
            for (int i = 0; i < count; i++) {
                try {
                    String href = anchors.nth(i).getAttribute("href");
                    Long id = parseJobIdFromHref(href);
                    if (id != null) ids.add(id);
                } catch (Exception ignored) {}
            }

            // 2) 解析卡片上的数据属性（部分页面存在）
            try {
                Locator cards = page.locator("[data-jobid], [data-analysis-jobid], [data-job-id]");
                int c = cards.count();
                for (int i = 0; i < c; i++) {
                    try {
                        String v = null;
                        Locator card = cards.nth(i);
                        v = v == null ? card.getAttribute("data-jobid") : v;
                        v = v == null ? card.getAttribute("data-analysis-jobid") : v;
                        v = v == null ? card.getAttribute("data-job-id") : v;
                        if (v != null) {
                            try {
                                Long id = Long.parseLong(v.replaceAll("[^0-9]", ""));
                                if (id != null) ids.add(id);
                            } catch (Exception ignored) {}
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}

            // 去重
            java.util.Set<Long> uniq = new java.util.LinkedHashSet<>(ids);
            ids = new java.util.ArrayList<>(uniq);

            // 记录采集到的数量与部分样例，便于诊断
            try {
                if (!ids.isEmpty()) {
                    String sample = ids.stream().limit(5).map(String::valueOf).collect(java.util.stream.Collectors.joining(", "));
                    log.info("[51job] 当前页采集到 {} 个 jobId, 示例: {}", ids.size(), sample);
                } else {
                    // 采集为空：按用户约定视为达到投递上限/页面结构变化，立即通知并停止
                    log.warn("[51job] 当前页未采集到任何 jobId，可能页面结构变化或选择器不匹配");
                    // 向前端推送警告，便于按钮重置
                    sendProgress("[51job] 当前页未采集到任何 jobId，可能页面结构变化或选择器不匹配", null, null);
                    // 设置达上限标记，外层循环将终止
                    reachedDailyLimit = true;
                }
            } catch (Exception ignored) {}
        } catch (Exception e) {
            log.debug("采集当前页 jobId 失败: {}", e.getMessage());
        }
        return ids;
    }

    private Long parseJobIdFromHref(String href) {
        if (href == null || href.isEmpty()) return null;
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[?&]jobId=(\\d+)").matcher(href);
            if (m.find()) {
                return Long.parseLong(m.group(1));
            }
            java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("/(\\d+)\\.html").matcher(href);
            if (m2.find()) {
                return Long.parseLong(m2.group(1));
            }
            // 兜底：从路径段中找较长数字片段
            java.util.regex.Matcher m3 = java.util.regex.Pattern.compile("(\\d{5,})").matcher(href);
            if (m3.find()) {
                return Long.parseLong(m3.group(1));
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 格式化时长
     */
    private String formatDuration(long millis) {
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;

        if (hours > 0) {
            return String.format("%d小时%d分钟", hours, minutes % 60);
        } else if (minutes > 0) {
            return String.format("%d分钟%d秒", minutes, seconds % 60);
        } else {
            return String.format("%d秒", seconds);
        }
    }

    /**
     * 发送进度消息
     */
    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    /**
     * 检查是否应该停止
     */
    private boolean shouldStop() {
        return shouldStopCallback != null && shouldStopCallback.get();
    }

    /** 岗位/公司文本归一化，去掉换行和首尾空白，避免影响日志与匹配 */
    private static String normalizeText(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    /** 日志用时间戳，精确到秒，便于按岗位追溯 */
    private static String timestamp() {
        return java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * 从JSON文本中提取岗位明细（jobId + 岗位名/公司名/薪资/学历），
     * 用于把页面卡片和接口数据对齐，并做薪资/学历过滤。
     */
    private List<Job51Item> extractJobItemsFromJson(String json) {
        List<Job51Item> items = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return items;
        }

        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(json);

            // 兼容多种列表命名
            com.fasterxml.jackson.databind.JsonNode list = root.path("data").path("items");
            if (!list.isArray()) list = root.path("data").path("jobList");
            if (!list.isArray()) list = root.path("data").path("list");
            if (!list.isArray()) list = root.path("data").path("jobs");
            if (!list.isArray()) list = root.path("resultbody").path("job").path("items");
            if (!list.isArray()) list = root.path("job").path("items");
            if (!list.isArray()) list = root.path("resultbody").path("items");

            if (!list.isArray()) {
                return items;
            }

            for (com.fasterxml.jackson.databind.JsonNode node : list) {
                com.fasterxml.jackson.databind.JsonNode jobIdNode = node.path("jobId");
                if (jobIdNode.isMissingNode() || jobIdNode.isNull()) {
                    continue;
                }
                try {
                    long jobId = jobIdNode.asLong();
                    if (jobId <= 0) {
                        continue;
                    }
                    Job51Item item = new Job51Item();
                    item.jobId = jobId;
                    item.title = firstText(node, "jobName", "jobTitle", "title");
                    item.company = firstText(node, "fullCompanyName", "companyName", "ctmName");
                    item.salary = firstText(node, "provideSalaryString", "salaryDesc", "salary", "salaryText");
                    item.edu = firstText(node, "degreeString", "degree", "requireEduLevel");
                    items.add(item);
                } catch (Exception ignored) {
                    // 忽略单个解析失败
                }
            }
        } catch (Exception e) {
            log.warn("[51job] 解析JSON提取岗位明细失败: {}", e.getMessage());
        }

        return items;
    }

    private static String firstText(com.fasterxml.jackson.databind.JsonNode node, String... keys) {
        for (String key : keys) {
            com.fasterxml.jackson.databind.JsonNode v = node.path(key);
            if (v.isMissingNode() || v.isNull()) {
                continue;
            }
            String s = v.asText(null);
            if (s != null && !s.isEmpty() && !"null".equalsIgnoreCase(s)) {
                return s;
            }
        }
        return null;
    }
}
