package com.getjobs.worker.liepin;

import com.getjobs.worker.utils.JobFilterUtil;
import com.getjobs.worker.utils.PlaywrightUtil;
import com.getjobs.application.service.LiepinService;
import com.getjobs.application.entity.LiepinEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

// 移除保存页面源码相关的导入
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static com.getjobs.worker.liepin.Locators.*;


/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 */
@Slf4j
@Component
@Scope("prototype")
public class Liepin {
    static {
        // 在类加载时就设置日志文件名，确保Logger初始化时能获取到正确的属性
        System.setProperty("log.name", "liepin");
    }

    private int maxPage = 50;
    private final List<String> resultList = new ArrayList<>();
    private final List<LiepinEntity> lastApiEntities = new ArrayList<>();
    /** 本页接口数据按 jobId 索引：避免用“卡片下标”去取接口数组导致错位、点错岗位 */
    private final Map<Long, LiepinEntity> entityByJobId = new ConcurrentHashMap<>();
    /** 当前页按 DOM 顺序采集到的 jobId，用于逐个顺序投递 */
    private final List<Long> pageJobIds = new ArrayList<>();
    /** jobId -> 卡片下标缓存：点击后列表重排时先试探，不符再全量扫描 */
    private final Map<Long, Integer> cardIndexByJobId = new ConcurrentHashMap<>();
    private boolean monitoringRegistered = false;
    /** 历史已投递 jobId（liepin_data.delivered=1），投递前拦截，避免重复投递 */
    private Set<Long> deliveredJobIds = ConcurrentHashMap.newKeySet();
    /** 本批次已处理的 jobId：同一岗位在多个关键词下只投一次 */
    private final Set<Long> handledJobIds = ConcurrentHashMap.newKeySet();
    /** 目标岗位方向：AI / 全栈 / Python 等，搜索关键词命中之外再做一次标题过滤 */
    private static final Pattern TARGET_ROLE = Pattern.compile(
            "(?i)(ai|人工智能|大模型|llm|agent|rag|机器学习|深度学习|算法|python|全栈|小程序|java|后端|服务端|数据|平台|架构|开发)");
    /** 排除销售类 / 陪跑类岗位（与目标岗位无关） */
    private static final Pattern EXCLUDE_ROLE = Pattern.compile(
            "(?i)(销售|客户经理|大客户|商务拓展|渠道|招商|加盟|代理|推广|电销|电话销售|陪跑|培训|讲师|顾问|bd)");
    /** 目标城市：猎聘城市字典没有“宁波”，改为全国检索后在本地按城市过滤 */
    private static final String TARGET_CITY = "宁波";
    /** 当前搜索关键词，用于日志 */
    private String currentKeyword;
    @Setter
    private LiepinConfig config;
    @Getter
    private Date startDate;
    @Setter
    private Page page;
    @Autowired
    private LiepinService liepinService;

    public interface ProgressCallback {
        void onProgress(String message, Integer current, Integer total);
    }

    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    public void prepare() {
        this.startDate = new Date();
        this.resultList.clear();
        // 加载历史已投递岗位，作为去重基线
        try {
            deliveredJobIds = liepinService.getDeliveredJobIds();
            log.info("[liepin] 历史已投递岗位加载完成：{} 条，本次将跳过这些职位", deliveredJobIds.size());
        } catch (Exception e) {
            log.warn("[liepin] 加载历史已投递岗位失败，本次仅按运行期去重：{}", e.getMessage());
        }

        // 监控猎聘接口请求与返回，输出被拦截的URL（精确匹配PC搜索相关接口）
        if (page != null && !monitoringRegistered) {
            // 请求拦截日志（仅搜索岗位接口）
            page.onRequest(req -> {
                try {
                    String url = req.url();
                    if (url != null && url.contains("com.liepin.searchfront4c.pc-search-job")
                            && !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init")) {
                        // log.info("[拦截][请求] {}", url);
                    }
                } catch (Exception ignored) {}
            });
            page.onResponse((Response response) -> {
                try {
                    if (isSearchJobResponse(response)) {
                        log.info("[拦截][响应] {}", response.url());
                        String contentType = null;
                        try { contentType = response.headers().get("content-type"); } catch (Exception ignored) {}
                        if (contentType == null || contentType.contains("application/json")) {
                            String text = response.text();
                            if (text != null && !text.isEmpty()) {
                                // 尝试解析，若结构不符合则在方法内直接返回
                                parseAndPersistLiepinData(text);
                            }
                        }
                    }
                } catch (Exception e) {
                    log.warn("监控猎聘接口响应时发生错误: {}", e.getMessage());
                }
            });
            monitoringRegistered = true;
        }
    }

    public int execute() {
        if (page == null) {
            throw new IllegalStateException("Liepin.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Liepin.config 未设置");
        }

        // 在开始执行前确保已注册接口监听
        prepare();

        List<String> keywords = config.getKeywords();
        if (keywords == null || keywords.isEmpty()) {
            log.warn("未配置关键词，执行结束");
            return 0;
        }

        for (String keyword : keywords) {
            if (shouldStop()) {
                info("收到停止指令，提前结束关键词循环");
                break;
            }
            submit(keyword);
        }
        return resultList.size();
    }

    // ========== 解析接口JSON并保存到数据库 ==========
    private void parseAndPersistLiepinData(String json) {
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(json);
            // 兼容两种结构：data.data.jobCardList 或 data.jobCardList
            JsonNode cardList = root.path("data").path("data").path("jobCardList");
            if (!cardList.isArray()) {
                cardList = root.path("data").path("jobCardList");
            }
            if (!cardList.isArray()) {
                return;
            }
            lastApiEntities.clear();
            for (JsonNode item : cardList) {
                JsonNode job = item.path("job");
                JsonNode comp = item.path("comp");
                JsonNode recruiter = item.path("recruiter");

                Long jobId = readLong(job.path("jobId"));
                if (jobId == null) {
                    continue;
                }

                LiepinEntity entity = new LiepinEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(readText(job.path("title")));
                entity.setJobLink(readText(job.path("link")));
                entity.setJobSalaryText(readText(job.path("salary")));
                entity.setJobArea(readText(job.path("dq")));
                entity.setJobEduReq(readText(job.path("requireEduLevel")));
                entity.setJobExpReq(readText(job.path("requireWorkYears")));
                entity.setJobPublishTime(readText(job.path("refreshTime")));

                entity.setCompId(readLong(comp.path("compId")));
                entity.setCompName(readText(comp.path("compName")));
                entity.setCompIndustry(readText(comp.path("compIndustry")));
                entity.setCompScale(readText(comp.path("compScale")));

                entity.setHrId(readText(recruiter.path("recruiterId")));
                entity.setHrName(readText(recruiter.path("recruiterName")));
                entity.setHrTitle(readText(recruiter.path("recruiterTitle")));
                entity.setHrImId(readText(recruiter.path("imId")));

                // 缓存到内存供页面投递显示使用（避免从页面读取文本）
                lastApiEntities.add(entity);
                // 同一页内接口可能被多次触发（如打开聊天后列表刷新），这里按 jobId 合并，
                // 保证页面卡片能稳定映射到自己的数据
                entityByJobId.put(jobId, entity);
            }
            // 批量持久化：仅不存在时插入，默认 delivered=0
            try {
                liepinService.insertSnapshotsIfNotExistsBatch(lastApiEntities);
            } catch (Exception e) {
                log.warn("批量保存猎聘岗位数据失败: {}", e.getMessage());
            }
        } catch (Exception e) {
            log.warn("解析猎聘JSON失败: {}", e.getMessage());
        }
    }

    private String readText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText();
        return (v == null || v.isEmpty()) ? null : v;
    }

    private Long readLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        try {
            if (node.isNumber()) {
                long v = node.asLong();
                return v == 0 ? null : v;
            }
            if (node.isTextual()) {
                String t = node.asText();
                if (t == null || t.isEmpty()) return null;
                long v = Long.parseLong(t.trim());
                return v == 0 ? null : v;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private String safeText(String s) {
        if (s == null) return null;
        return s.replaceAll("\n", " ").replaceAll("【 ", "[").replaceAll(" 】", "]");
    }

    /** 日志用时间戳，精确到秒，便于按岗位追溯。 */
    private static String timestamp() {
        return java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void info(String msg) {
        if (progressCallback != null) {
            progressCallback.onProgress(msg, null, null);
        } else {
            log.info(msg);
        }
    }

    private void submit(String keyword) {
        // 清洗关键词：去掉前后引号与多余空白
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        this.currentKeyword = cleanKeyword;

        // 首页：导航后等搜索接口真正返回，避免拿到旧列表就开始点
        clearPageCache();
        try {
            page.waitForResponse(this::isSearchJobResponse,
                    new Page.WaitForResponseOptions().setTimeout(15000),
                    () -> page.navigate(getSearchUrl(0) + "&key=" + cleanKeyword));
        } catch (Exception e) {
            log.warn("[liepin] 等待首屏岗位接口超时，按页面已有内容继续: {}", e.getMessage());
        }

        // 等待分页元素加载
        page.waitForSelector(PAGINATION_BOX, new Page.WaitForSelectorOptions().setTimeout(10000));
        setMaxPage(page.locator(PAGINATION_BOX).locator("li"));

        for (int pageIndex = 0; pageIndex < maxPage; pageIndex++) {
            if (shouldStop()) {
                info("收到停止指令，结束分页循环");
                return;
            }
            if (pageIndex > 0 && !gotoNextPage(pageIndex, cleanKeyword)) {
                info(String.format("第【%d】页没能翻过去，结束分页", pageIndex + 1));
                break;
            }
            closeSubscribePopup();

            // 等待岗位卡片挂载（不要求可见，避免因遮挡造成超时）
            try {
                page.waitForSelector(
                        JOB_CARDS,
                        new Page.WaitForSelectorOptions()
                                .setState(WaitForSelectorState.ATTACHED)
                                .setTimeout(15000)
                );
            } catch (Exception e) {
                info(String.format("第【%d】页未加载到岗位列表，结束分页", pageIndex + 1));
                break;
            }

            // 极端情况下接口响应晚于卡片渲染，这里再等一会儿数据
            if (entityByJobId.isEmpty()) {
                try {
                    page.waitForResponse(this::isSearchJobResponse,
                            new Page.WaitForResponseOptions().setTimeout(5000), () -> {});
                } catch (Exception ignored) {}
            }

            info(String.format("正在投递【%s】第【%d】页...", cleanKeyword, pageIndex + 1));
            submitJob();
            info(String.format("已投递第【%d】页所有的岗位...", pageIndex + 1));

            if (isLastPage()) {
                info("已到最后一页，结束分页");
                break;
            }
        }
        info(String.format("【%s】关键词投递完成！", cleanKeyword));
    }

    /** 是否为猎聘岗位搜索接口响应（排除条件初始化接口） */
    private boolean isSearchJobResponse(Response response) {
        try {
            String url = response.url();
            return url != null && response.status() == 200
                    && url.contains("com.liepin.searchfront4c.pc-search-job")
                    && !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init");
        } catch (Exception e) {
            return false;
        }
    }

    /** 清空当前页缓存：翻页前调用，防止上一页数据串到下一页 */
    private void clearPageCache() {
        lastApiEntities.clear();
        entityByJobId.clear();
        pageJobIds.clear();
        cardIndexByJobId.clear();
    }

    private void closeSubscribePopup() {
        try {
            Locator closeBtn = page.locator(SUBSCRIBE_CLOSE_BTN);
            if (closeBtn.count() > 0 && closeBtn.first().isVisible()) {
                closeBtn.first().click();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 翻到下一页：优先点“下一页”按钮；点击后列表没变化或是点不动时，用 URL 的 currentPage 参数兜底。
     * 返回 true 表示页面已经切换到新的一批岗位。
     */
    private boolean gotoNextPage(int pageIndex, String cleanKeyword) {
        List<Long> before = new ArrayList<>(pageJobIds);
        if (clickNextPage() && waitPageJobIdsChanged(before)) {
            return true;
        }
        log.warn("[liepin] 点击下一页未生效，改用 URL 跳转到第{}页", pageIndex + 1);
        clearPageCache();
        try {
            page.waitForResponse(this::isSearchJobResponse,
                    new Page.WaitForResponseOptions().setTimeout(15000),
                    () -> page.navigate(getSearchUrl(pageIndex) + "&key=" + cleanKeyword));
        } catch (Exception e) {
            log.warn("[liepin] 按 URL 跳转到第{}页超时: {}", pageIndex + 1, e.getMessage());
            return false;
        }
        return waitPageJobIdsChanged(before);
    }

    /** 点击分页条上的“下一页”，并等到搜索接口返回 */
    private boolean clickNextPage() {
        try {
            Locator nextLi = page.locator(PAGINATION_BOX).locator(NEXT_PAGE);
            if (nextLi.count() == 0) {
                return false;
            }
            String cls = nextLi.first().getAttribute("class");
            if (cls != null && cls.contains("ant-pagination-disabled")) {
                return false;
            }
            clearPageCache();
            Locator btn = nextLi.first().locator("button.ant-pagination-item-link");
            page.waitForResponse(this::isSearchJobResponse,
                    new Page.WaitForResponseOptions().setTimeout(15000),
                    () -> {
                        if (btn.count() > 0) {
                            btn.first().click();
                        } else {
                            nextLi.first().click();
                        }
                    });
            return true;
        } catch (Exception e) {
            log.warn("[liepin] 点击下一页失败: {}", e.getMessage());
            return false;
        }
    }

    /** 等待列表切换成新的一批岗位（对比首张卡片的 jobId 是否变化），最多约 6 秒 */
    private boolean waitPageJobIdsChanged(List<Long> before) {
        Long beforeFirst = before.isEmpty() ? null : before.get(0);
        for (int i = 0; i < 20; i++) {
            if (shouldStop()) {
                return false;
            }
            Long first = firstCardJobId();
            if (first != null && !first.equals(beforeFirst)) {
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

    private Long firstCardJobId() {
        try {
            return extractJobIdFromCard(page.locator(JOB_CARDS).first());
        } catch (Exception e) {
            return null;
        }
    }

    /** 分页条上的“下一页”是否已禁用（即最后一页） */
    private boolean isLastPage() {
        try {
            Locator nextLi = page.locator(PAGINATION_BOX).locator(NEXT_PAGE);
            if (nextLi.count() == 0) {
                return true;
            }
            String cls = nextLi.first().getAttribute("class");
            return cls != null && cls.contains("ant-pagination-disabled");
        } catch (Exception e) {
            return false;
        }
    }

    private String getSearchUrl(int pageIndex) {
        String baseUrl = "https://www.liepin.com/zhaopin/?";
        StringBuilder sb = new StringBuilder(baseUrl);
        // 直接拼接参数，参数为空则忽略
        if (config.getCityCode() != null && !config.getCityCode().isEmpty()) {
            sb.append("city=").append(config.getCityCode()).append("&");
            sb.append("dq=").append(config.getCityCode()).append("&");
        }
        if (config.getSalary() != null && !config.getSalary().isEmpty()) {
            sb.append("salary=").append(config.getSalary()).append("&");
        }
        // currentPage 从 0 开始：0 = 第 1 页，1 = 第 2 页
        sb.append("currentPage=").append(Math.max(pageIndex, 0));
        return sb.toString();
    }

    private void setMaxPage(Locator lis) {
        try {
            int count = lis.count();
            if (count >= 2) {
                String pageText = lis.nth(count - 2).textContent();
                int page = Integer.parseInt(pageText);
                if (page > 1) {
                    maxPage = page;
                }
            }
        } catch (Exception ignored) {
        }
    }

    /** 按 DOM 顺序采集本页岗位的 jobId（去重），用于逐个顺序投递 */
    private List<Long> collectPageJobIds() {
        List<Long> ids = new ArrayList<>();
        cardIndexByJobId.clear();
        Locator cards = page.locator(JOB_CARDS);
        int count;
        try {
            count = cards.count();
        } catch (Exception e) {
            return ids;
        }
        for (int idx = 0; idx < count; idx++) {
            Long jobId = null;
            try {
                jobId = extractJobIdFromCard(cards.nth(idx));
            } catch (Exception ignored) {
            }
            if (jobId == null && idx < lastApiEntities.size()) {
                // 兜底：卡片未带 jobId 时按接口数组同下标取（仅页面刚加载、尚未点击时可靠）
                jobId = lastApiEntities.get(idx).getJobId();
            }
            if (jobId == null || ids.contains(jobId)) {
                continue;
            }
            ids.add(jobId);
            cardIndexByJobId.put(jobId, idx);
        }
        return ids;
    }

    /**
     * 按 jobId 定位岗位卡片：先用缓存下标试探，不符再全量扫描。
     * 这样即使点击后列表重排，也始终操作同一个岗位，不会重复点击其它卡片。
     */
    private Locator locateCardByJobId(Long jobId) {
        if (jobId == null) {
            return null;
        }
        Locator cards = page.locator(JOB_CARDS);
        int count = cards.count();
        Integer hint = cardIndexByJobId.get(jobId);
        if (hint != null && hint < count && jobId.equals(extractJobIdFromCard(cards.nth(hint)))) {
            return cards.nth(hint);
        }
        for (int idx = 0; idx < count; idx++) {
            if (jobId.equals(extractJobIdFromCard(cards.nth(idx)))) {
                cardIndexByJobId.put(jobId, idx);
                return cards.nth(idx);
            }
        }
        return null;
    }

    /** 薪资是否高于配置上限：取薪资区间下限，达到阈值即视为“薪资在阈值以上” */
    private boolean isSalaryTooHigh(String salaryText) {
        return config != null && JobFilterUtil.isSalaryTooHigh(salaryText, config.getMaxSalaryK());
    }

    /** 是否要求硕士及以上学历（可在页面配置是否跳过） */
    private boolean isEduTooHigh(String eduReq) {
        return config != null
                && Boolean.TRUE.equals(config.getSkipMasterDegree())
                && JobFilterUtil.isMasterOrAbove(eduReq);
    }

    private void submitJob() {
        // 按页面顺序采集本轮要处理的 jobId：以卡片自身的 jobId 为准逐个处理，
        // 不再用“卡片下标 == 接口数组下标”取数据，避免列表重排后重复点击同一岗位。
        pageJobIds.clear();
        pageJobIds.addAll(collectPageJobIds());
        int count = pageJobIds.size();
        if (count == 0) {
            log.info("[liepin] 本页未解析到可投递岗位（jobId 缺失或列表为空）");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (shouldStop()) {
                info("收到停止指令，结束卡片遍历");
                return;
            }
            Long jobId = pageJobIds.get(i);
            if (jobId == null) {
                continue;
            }
            // 从接口数据获取展示所需字段，若接口数据缺失则使用缺省占位，仍尝试打招呼
            LiepinEntity apiEntity = entityByJobId.get(jobId);
            String jobName = apiEntity == null ? null : safeText(apiEntity.getJobTitle());
            String companyName = apiEntity == null ? null : safeText(apiEntity.getCompName());
            String salary = apiEntity == null ? null : safeText(apiEntity.getJobSalaryText());
            String recruiterName = apiEntity == null ? null : safeText(apiEntity.getHrName());
            String jobCity = apiEntity == null ? null : safeText(apiEntity.getJobArea());
            String publishTime = apiEntity == null ? null : safeText(apiEntity.getJobPublishTime());
            String jobLink = apiEntity == null ? null : safeText(apiEntity.getJobLink());
            String eduReq = apiEntity == null ? null : safeText(apiEntity.getJobEduReq());
            String expReq = apiEntity == null ? null : safeText(apiEntity.getJobExpReq());
            String hrTitle = apiEntity == null ? null : safeText(apiEntity.getHrTitle());
            if (recruiterName == null) recruiterName = "HR";
            if (salary == null) salary = "";
            if (jobName == null) jobName = "岗位";
            if (companyName == null) companyName = "公司";

            // 去重：历史已投递 / 本批次已处理，命中直接跳过，不再点“聊一聊”
            if (deliveredJobIds.contains(jobId)) {
                log.info("[liepin] 被过滤：已投递过 | 公司={} | 岗位={} | jobId={}", companyName, jobName, jobId);
                continue;
            }
            if (!handledJobIds.add(jobId)) {
                log.info("[liepin] 被过滤：本批次重复出现 | 公司={} | 岗位={} | jobId={}", companyName, jobName, jobId);
                continue;
            }
            // 岗位方向过滤：只要 AI / 全栈 / 小程序 / Python 等开发方向，排除销售、陪跑类
            if (!"岗位".equals(jobName) && !TARGET_ROLE.matcher(jobName).find()) {
                log.info("[liepin] 被过滤：岗位方向不匹配 | 公司={} | 岗位={}", companyName, jobName);
                continue;
            }
            if (EXCLUDE_ROLE.matcher(jobName).find()) {
                log.info("[liepin] 被过滤：销售/陪跑类岗位 | 公司={} | 岗位={}", companyName, jobName);
                continue;
            }
            // 城市过滤：全国检索时只保留目标城市
            if (TARGET_CITY != null && jobCity != null && !jobCity.contains(TARGET_CITY)) {
                log.info("[liepin] 被过滤：城市不匹配（{}） | 公司={} | 岗位={}", jobCity, companyName, jobName);
                continue;
            }
            // 薪资过滤：岗位薪资下限达到页面上配置的上限时跳过（默认 25K）
            if (isSalaryTooHigh(salary)) {
                log.info("[liepin] 被过滤：薪资高于上限（{}K） | 公司={} | 岗位={} | 薪资={}",
                        config.getMaxSalaryK(), companyName, jobName, salary);
                continue;
            }
            // 学历过滤：岗位要求硕士及以上时跳过（页面可开关）
            if (isEduTooHigh(eduReq)) {
                log.info("[liepin] 被过滤：学历要求硕士及以上（{}） | 公司={} | 岗位={}", eduReq, companyName, jobName);
                continue;
            }
            Locator currentJobCard = locateCardByJobId(jobId);
            if (currentJobCard == null) {
                log.warn("[liepin] 卡片已不在当前页面（列表可能已刷新），跳过 | jobId={}", jobId);
                continue;
            }
            log.info("[投递明细] 平台=猎聘 | 关键词={} | 序号={} | 招聘单位={} | 岗位={} | 薪资={} | 城市={} | "
                            + "经验/学历={}/{} | HR={}（{}） | 发布日期={} | 链接={} | 时间={}",
                    currentKeyword, (i + 1) + "/" + count, companyName, jobName, salary, jobCity,
                    expReq, eduReq, recruiterName, hrTitle,
                    publishTime == null || publishTime.isBlank() ? "未提供" : publishTime,
                    jobLink == null ? "-" : jobLink, timestamp());
            
            try {
                // 使用JavaScript滚动到卡片位置，更稳定
                try {
                    // 先滚动到卡片位置
                    page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1); // 等待滚动完成
                    
                    // 再次确保元素在视窗中
                    page.evaluate("(element) => { const rect = element.getBoundingClientRect(); if (rect.top < 0 || rect.bottom > window.innerHeight) { element.scrollIntoView({behavior: 'instant', block: 'center'}); } }", currentJobCard.elementHandle());
                    // PlaywrightUtil.sleep(1);
                } catch (Exception scrollError) {
                    log.warn("JavaScript滚动失败，尝试页面滚动: {}", scrollError.getMessage());
                    // 备用方案：滚动页面到大概位置
                    page.evaluate("window.scrollBy(0, " + (i * 200) + ")");
                    // PlaywrightUtil.sleep(1);
                }
                
                // 查找HR区域 - 尝试多种可能的HR标签选择器
                Locator hrArea = null;
                String[] hrSelectors = {
                    ".recruiter-info-box",  // 根据页面源码，这是主要的HR区域类名
                    ".recruiter-info, .hr-info, .contact-info",
                    "[class*='recruiter'], [class*='hr-'], [class*='contact']",
                    ".job-card-footer, .card-footer",
                    ".job-bottom, .bottom-info"
                };
                
                for (String selector : hrSelectors) {
                    Locator tempHrArea = currentJobCard.locator(selector);
                    if (tempHrArea.count() > 0) {
                        hrArea = tempHrArea.first();
                        log.debug("找到HR区域，使用选择器: {}", selector);
                        break;
                    }
                }
                
                // 如果找不到特定的HR区域，使用整个卡片
                if (hrArea == null) {
                    log.debug("未找到特定HR区域，使用整个岗位卡片");
                    hrArea = currentJobCard;
                }
                
                // 鼠标悬停到HR区域，触发按钮显示 - 简化悬停逻辑
                boolean hoverSuccess = false;
                int hoverRetries = 3;
                for (int retry = 0; retry < hoverRetries; retry++) {
                    try {
                        // 检查HR区域是否可见，如果不可见则跳过悬停
                        if (!hrArea.isVisible()) {
                            log.debug("HR区域不可见，跳过悬停操作");
                            hoverSuccess = true; // 设为成功，继续后续流程
                            break;
                        }
                        
                        // 直接悬停，不再进行复杂的微调
                        hrArea.hover(new Locator.HoverOptions().setTimeout(5000));
                        hoverSuccess = true;
                        break;
                    } catch (Exception hoverError) {
                        log.warn("第{}次悬停失败: {}", retry + 1, hoverError.getMessage());
                        if (retry < hoverRetries - 1) {
                            // 重试前重新滚动确保元素可见
                            try {
                                page.evaluate("(element) => element.scrollIntoView({behavior: 'instant', block: 'center'})", currentJobCard.elementHandle());
                                Thread.sleep(500); // 等待滚动完成
                            } catch (Exception e) {
                                log.warn("重试前滚动失败: {}", e.getMessage());
                            }
                        }
                    }
                }
                
                if (!hoverSuccess) {
                    log.warn("悬停操作失败，但继续查找按钮");
                    // 不再跳过，而是继续查找按钮，因为有些按钮可能不需要悬停就能显示
                }
                
                // PlaywrightUtil.sleep(1); // 等待按钮显示
                
                // 获取hr名字
                // 已从接口获取 HR 名字，无需再从页面读
                
            } catch (Exception e) {
                log.error("处理岗位卡片失败: {}", e.getMessage());
                continue;
            }
            
            // 查找聊一聊按钮
            Locator button = null;
            String buttonText = "";
            try {
                // 在当前岗位卡片中查找按钮，尝试多种选择器
                
                String[] buttonSelectors = {
                    "button.ant-btn.ant-btn-primary.ant-btn-round",
                    "button.ant-btn.ant-btn-round.ant-btn-primary", 
                    "button[class*='ant-btn'][class*='primary']",
                    "button[class*='ant-btn'][class*='round']",
                    "button[class*='chat'], button[class*='talk']",
                    ".chat-btn, .talk-btn, .contact-btn",
                    "button:has-text('聊一聊')",
                    "button" // 最后尝试所有按钮
                };
                
                for (String selector : buttonSelectors) {
                    try {
                        Locator tempButtons = currentJobCard.locator(selector);
                        int buttonCount = tempButtons.count();
                        log.debug("选择器 '{}' 找到 {} 个按钮", selector, buttonCount);
                        
                        for (int j = 0; j < buttonCount; j++) {
                            Locator tempButton = tempButtons.nth(j);
                            try {
                                if (tempButton.isVisible()) {
                                    String text = tempButton.textContent();
                                    log.debug("按钮文本: '{}'", text);
                                    if (text != null && !text.trim().isEmpty()) {
                                        button = tempButton;
                                        buttonText = text.trim();
                                        // 只关注"聊一聊"按钮
                                        if (text.contains("聊一聊")) {
                                            log.debug("找到目标按钮: '{}'", text);
                                            break;
                                        }
                                    }
                                }
                            } catch (Exception ignore) {
                                log.debug("获取按钮文本失败: {}", ignore.getMessage());
                            }
                        }
                        
                        if (button != null && buttonText.contains("聊一聊")) {
                            break;
                        }
                    } catch (Exception e) {
                        log.debug("选择器 '{}' 查找失败: {}", selector, e.getMessage());
                    }
                }
                
            } catch (Exception e) {
                log.error("查找按钮失败: {}", e.getMessage());
                // 不再保存页面源码
                continue;
            }
            
            // jobId 已在采集阶段确定，直接用于更新投递状态
            Long jobIdForUpdate = jobId;

            // 检查按钮文本并点击
            if (button != null && buttonText.contains("聊一聊")) {
                try {
                    // 在点击按钮前进行鼠标微调，先向右移动2像素，再向左移动2像素
                    try {
                        var boundingBox = button.boundingBox();
                        if (boundingBox != null) {
                            double centerX = boundingBox.x + boundingBox.width / 2;
                            double centerY = boundingBox.y + boundingBox.height / 2;
                            
                            // 先移动到按钮中心
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            // 向右移动2像素
                            page.mouse().move(centerX + 2, centerY);
                            Thread.sleep(50);
                            
                            // 向左移动2像素（回到中心再向左2像素）
                            page.mouse().move(centerX - 2, centerY);
                            Thread.sleep(50);
                            
                            // 回到中心位置
                            page.mouse().move(centerX, centerY);
                            Thread.sleep(50);
                            
                            log.debug("完成鼠标微调，准备点击按钮");
                        }
                    } catch (Exception moveError) {
                        log.warn("鼠标微调失败，直接点击按钮: {}", moveError.getMessage());
                    }
                    
                    button.click();
                    // PlaywrightUtil.sleep(1); // 等待点击响应
                    
                    // 猎聘会自动发送打招呼语，所以我们只需要关闭聊天窗口
                    try {
                        // 等待聊天界面加载
                        page.waitForSelector(CHAT_HEADER, new Page.WaitForSelectorOptions().setTimeout(3000));
                        
                        // 直接关闭聊天窗口
                        Locator close = page.locator(CHAT_CLOSE);
                        if (close.count() > 0) {
                            PlaywrightUtil.sleep(1);
                            close.click();
                        }
                        
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        log.info("[投递结果] 平台=猎聘 | 状态=成功 | 招聘单位={} | 岗位={} | 薪资={} | 链接={} | 时间={}",
                                companyName, jobName, salary, jobLink == null ? "-" : jobLink, timestamp());
                        // 点击成功后标记为已投递
                        if (jobIdForUpdate != null) {
                            liepinService.markDelivered(jobIdForUpdate);
                            deliveredJobIds.add(jobIdForUpdate);
                        }
                        
                    } catch (Exception e) {
                        log.warn("关闭聊天窗口失败，但投递可能已成功: {}", e.getMessage());
                        // 即使关闭失败，也认为投递成功
                        resultList.add(sb.append("【").append(companyName).append(" ").append(jobName).append(" ").append(salary).append(" ").append(recruiterName).append(" ").append("】").toString());
                        sb.setLength(0);
                        log.info("[投递结果] 平台=猎聘 | 状态=成功（聊天窗口未正常关闭） | 招聘单位={} | 岗位={} | 薪资={} | 链接={} | 时间={}",
                                companyName, jobName, salary, jobLink == null ? "-" : jobLink, timestamp());
                        if (jobIdForUpdate != null) {
                            liepinService.markDelivered(jobIdForUpdate);
                            deliveredJobIds.add(jobIdForUpdate);
                        }
                    }
                    
                } catch (Exception e) {
                    log.error("点击按钮失败: {}", e.getMessage());
                }
            } else {
                // 如果按钮是“继续聊”，视为已投递
                if (button != null && buttonText.contains("继续聊") && jobIdForUpdate != null) {
                    liepinService.markDelivered(jobIdForUpdate);
                }
                if (button != null) {
                    log.debug("跳过岗位（按钮文本不匹配）: 【{}】的【{}·{}】岗位，按钮文本: '{}'", companyName, jobName, salary, buttonText);
                } else {
                    // 不再保存页面源码
                }
            }
        }
    }

    // 从岗位卡片的 data 属性中提取 jobId（兼容 lastApiEntities 缺失场景）
    private Long extractJobIdFromCard(Locator card) {
        try {
            // 新版页面：jobId 在"聊一聊"容器的 data-tlg-ext 里（%7B%22jobId%22%3A%22...）
            Locator chatBox = card.locator("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']");
            if (chatBox.count() > 0) {
                String chatExt = chatBox.first().getAttribute("data-tlg-ext");
                if (chatExt != null && !chatExt.isEmpty()) {
                    String decoded = java.net.URLDecoder.decode(chatExt, java.nio.charset.StandardCharsets.UTF_8);
                    String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded).path("jobId").asText(null);
                    if (id != null && !id.isEmpty()) {
                        return Long.parseLong(id);
                    }
                }
            }
        } catch (Exception ignore) {}
        try {
            String ext = card.getAttribute("data-tlg-ext");
            if (ext != null && !ext.isEmpty()) {
                try {
                    String decoded = java.net.URLDecoder.decode(ext, java.nio.charset.StandardCharsets.UTF_8);
                    com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(decoded);
                    String jobIdStr = node.path("jobId").asText(null);
                    if (jobIdStr != null && !jobIdStr.isEmpty()) {
                        return Long.parseLong(jobIdStr);
                    }
                } catch (Exception ignore) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\\\\"jobId\\\\\":\\\\\"(\\d+)\\\\\"").matcher(ext);
                    if (m.find()) {
                        return Long.parseLong(m.group(1));
                    }
                }
            }
            String scm = card.getAttribute("data-tlg-scm");
            if (scm != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("jobId=(\\d+)").matcher(scm);
                if (m.find()) {
                    return Long.parseLong(m.group(1));
                }
            }
        } catch (Exception ignore) {}
        return null;
    }
}
