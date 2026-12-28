package com.getjobs.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * boss_data 表实体
 */
@Data
@TableName("boss_data")
public class BossJobDataEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("encrypt_id")
    private String encryptId;

    @TableField("encrypt_user_id")
    private String encryptUserId;

    @TableField("company_name")
    private String companyName;

    @TableField("job_name")
    private String jobName;

    @TableField("salary")
    private String salary;

    @TableField("location")
    private String location;

    @TableField("experience")
    private String experience;

    @TableField("degree")
    private String degree;

    @TableField("hr_name")
    private String hrName;

    @TableField("hr_position")
    private String hrPosition;

    @TableField("hr_active_status")
    private String hrActiveStatus;

    @TableField("delivery_status")
    private String deliveryStatus; // 默认 未投递 / 已投递 / 已过滤 / 投递失败

    @TableField("job_description")
    private String jobDescription;

    @TableField("job_url")
    private String jobUrl;

    @TableField("recruitment_status")
    private String recruitmentStatus;
    /** 命中的搜索关键词：记录该岗位由哪个关键词搜索到 */
    @TableField("keyword")
    private String keyword;
    /** 岗位方向：AI开发/AI应用/Python及相关技术/全栈开发/小程序开发；为空表示与目标方向不相关 */
    @TableField("direction")
    private String direction;

    @TableField("company_address")
    private String companyAddress;

    @TableField("industry")
    private String industry;

    @TableField("introduce")
    private String introduce;

    @TableField("financing_stage")
    private String financingStage;

    @TableField("company_scale")
    private String companyScale;

    /** 是否已拉黑：1=已拉黑（岗位列表默认隐藏，可在「已拉黑岗位」页释放），0/NULL=正常 */
    @TableField("blocked")
    private Integer blocked;

    /** 拉黑时间，便于在拉黑列表中按时间排序 */
    @TableField("blocked_at")
    private LocalDateTime blockedAt;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}