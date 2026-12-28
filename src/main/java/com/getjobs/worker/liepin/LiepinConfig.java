package com.getjobs.worker.liepin;

import lombok.Data;

import java.util.List;

/**
 * @author loks666
 * 项目链接: <a href="https://github.com/loks666/get_jobs">https://github.com/loks666/get_jobs</a>
 */
@Data
public class LiepinConfig {
    /**
     * 搜索关键词列表
     */
    private List<String> keywords;

    /**
     * 城市编码
     */
    private String cityCode;

    /**
     * 薪资范围
     */
    private String salary;

    /**
     * 薪资上限（单位 K）：岗位薪资下限达到该值就不自动投递；为空或 0 表示不限制
     */
    private Integer maxSalaryK;

    /**
     * 是否跳过学历要求硕士及以上的岗位
     */
    private Boolean skipMasterDegree;

}
