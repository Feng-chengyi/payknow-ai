package com.payknow.server.dto;

/**
 * POST /api/ask 请求体。
 *
 * <p>mode / route 字段仅为兼容前端旧请求而保留，服务端路由决策只认环境变量与 JWT 角色，
 * 请求体中的越权字段一律忽略。scene 仅用于 qa_records 分类，默认 payment。
 */
public class AskRequest {

    private String question = "";
    private String scene = "payment";
    private String mode = "";
    private String route = "";

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question == null ? "" : question;
    }

    public String getScene() {
        return scene == null || scene.isBlank() ? "payment" : scene;
    }

    public void setScene(String scene) {
        this.scene = scene == null ? "payment" : scene;
    }

    public String getMode() {
        return mode == null ? "" : mode;
    }

    public void setMode(String mode) {
        this.mode = mode == null ? "" : mode;
    }

    public String getRoute() {
        return route == null ? "" : route;
    }

    public void setRoute(String route) {
        this.route = route == null ? "" : route;
    }
}
