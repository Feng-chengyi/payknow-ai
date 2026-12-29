package com.payknow.server.entity;

import java.time.LocalDateTime;

/**
 * 只追加审计日志（audit_logs）实体。
 *
 * <p>记录谁在哪个场景执行了什么操作及结果，Mapper 层刻意不提供 UPDATE / DELETE，
 * 从代码层面保证 append-only 语义。
 */
public class AuditLogEntity {

    private Long id;
    private LocalDateTime eventTime;
    private String actor;
    private String role;
    private String scene;
    private String action;
    private String detail;
    private String ip;
    private String result;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public LocalDateTime getEventTime() {
        return eventTime;
    }

    public void setEventTime(LocalDateTime eventTime) {
        this.eventTime = eventTime;
    }

    public String getActor() {
        return actor;
    }

    public void setActor(String actor) {
        this.actor = actor;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getScene() {
        return scene;
    }

    public void setScene(String scene) {
        this.scene = scene;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public String getDetail() {
        return detail;
    }

    public void setDetail(String detail) {
        this.detail = detail;
    }

    public String getIp() {
        return ip;
    }

    public void setIp(String ip) {
        this.ip = ip;
    }

    public String getResult() {
        return result;
    }

    public void setResult(String result) {
        this.result = result;
    }
}
