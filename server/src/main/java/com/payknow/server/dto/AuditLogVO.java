package com.payknow.server.dto;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import com.payknow.server.entity.AuditLogEntity;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 审计日志查询视图（DTO 与 Entity 分离，避免直接把数据库实体暴露给 HTTP）。
 *
 * <p>字段名通过 SnakeCaseStrategy 对齐接口契约：event_time / actor / role / scene /
 * action / detail / ip / result；分页外壳固定包含 items、total、page、size。
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class AuditLogVO {

    private Long id = 0L;
    private LocalDateTime eventTime;
    private String actor = "";
    private String role = "";
    private String scene = "";
    private String action = "";
    private String detail = "";
    private String ip = "";
    private String result = "";

    /** 由数据库实体转换为只读视图，空字段统一回落空串，避免 JSON 省略字段。 */
    public static AuditLogVO fromEntity(AuditLogEntity entity) {
        AuditLogVO vo = new AuditLogVO();
        vo.setId(entity.getId());
        vo.setEventTime(entity.getEventTime());
        vo.setActor(entity.getActor() == null ? "" : entity.getActor());
        vo.setRole(entity.getRole() == null ? "" : entity.getRole());
        vo.setScene(entity.getScene() == null ? "" : entity.getScene());
        vo.setAction(entity.getAction() == null ? "" : entity.getAction());
        vo.setDetail(entity.getDetail() == null ? "" : entity.getDetail());
        vo.setIp(entity.getIp() == null ? "" : entity.getIp());
        vo.setResult(entity.getResult() == null ? "" : entity.getResult());
        return vo;
    }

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

    /** 分页响应体：{"items":[...],"total":120,"page":1,"size":20}。 */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Page {

        private List<AuditLogVO> items = new ArrayList<>();
        private long total = 0L;
        private int page = 1;
        private int size = 20;

        public List<AuditLogVO> getItems() {
            return items;
        }

        public void setItems(List<AuditLogVO> items) {
            this.items = items;
        }

        public long getTotal() {
            return total;
        }

        public void setTotal(long total) {
            this.total = total;
        }

        public int getPage() {
            return page;
        }

        public void setPage(int page) {
            this.page = page;
        }

        public int getSize() {
            return size;
        }

        public void setSize(int size) {
            this.size = size;
        }
    }
}
