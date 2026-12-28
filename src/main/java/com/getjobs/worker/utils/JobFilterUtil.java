package com.getjobs.worker.utils;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 岗位过滤工具：薪资区间解析、学历门槛判断，供各平台共用。
 */
public final class JobFilterUtil {

    /** 薪资区间：25-40K / 15-25k / 1.5-2万 等，只取“数字 + 单位”部分 */
    private static final Pattern SALARY_RANGE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*[-~至]\\s*(\\d+(?:\\.\\d+)?)\\s*([kK千万])");
    /** 单一薪资：25K / 2万 等 */
    private static final Pattern SALARY_SINGLE = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*([kK千万])");
    /** 硕士及以上学历要求 */
    private static final Pattern MASTER_DEGREE = Pattern.compile(
            "(硕士|博士|研究生|MBA|EMBA|master)", Pattern.CASE_INSENSITIVE);

    private JobFilterUtil() {
    }

    /**
     * 薪资是否高于配置上限：取薪资区间下限判断，达到阈值即视为“薪资在阈值以上”。
     *
     * @param salaryText 薪资文本，如 "25-40K·14薪"、"1.5-2万"
     * @param limitK     上限（单位 K），为空或 <= 0 表示不限制
     */
    public static boolean isSalaryTooHigh(String salaryText, Integer limitK) {
        if (limitK == null || limitK <= 0) {
            return false;
        }
        Double minK = parseSalaryMinK(salaryText);
        return minK != null && minK >= limitK;
    }

    /** 从薪资文本里解析下限（单位 K）；解析不出（如“面议”）返回 null */
    public static Double parseSalaryMinK(String salaryText) {
        if (salaryText == null || salaryText.isBlank()) {
            return null;
        }
        String text = salaryText.replace(" ", "");
        Double minK = null;
        Matcher range = SALARY_RANGE.matcher(text);
        if (range.find()) {
            minK = toK(range.group(1), range.group(3));
        } else {
            Matcher single = SALARY_SINGLE.matcher(text);
            if (single.find()) {
                minK = toK(single.group(1), single.group(2));
            }
        }
        if (minK == null) {
            return null;
        }
        // 年薪（如 15-30万/年）换算成月薪，避免把年薪当成月薪过滤掉
        if (text.contains("/年") || text.contains("每年") || text.contains("年薪")) {
            minK = minK / 12;
        }
        return minK;
    }

    private static Double toK(String number, String unit) {
        try {
            double value = Double.parseDouble(number);
            if ("万".equals(unit)) {
                return value * 10;
            }
            // k / K / 千 都按 K 计
            return value;
        } catch (Exception e) {
            return null;
        }
    }

    /** 学历要求是否为硕士及以上 */
    public static boolean isMasterOrAbove(String eduReq) {
        if (eduReq == null || eduReq.isBlank()) {
            return false;
        }
        return MASTER_DEGREE.matcher(eduReq).find();
    }
}
