package com.payknow.server.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一 API 响应外壳：成功固定 {"code":0,"data":...,"message":"ok"}，
 * 异常时 code 非 0 且 data 为 null。
 *
 * <p>类名沿用清单中的 ApiError，兼作静态 ok/fail 工厂，避免额外增加响应包装类。
 */
public class ApiError {

    private int code;
    /** 错误响应也必须显式输出 data:null，符合 P2 统一 JSON 契约。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    private Object data;
    private String message;

    public ApiError() {
    }

    public ApiError(int code, Object data, String message) {
        this.code = code;
        this.data = data;
        this.message = message;
    }

    public static ApiError ok(Object data) {
        return new ApiError(0, data, "ok");
    }

    public static ApiError fail(int code, String message) {
        return new ApiError(code, null, message);
    }

    /** 构造精简的字段错误负载，避免把内部异常堆栈返回给前端。 */
    public static Map<String, Object> detail(String field, String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("field", field);
        map.put("message", message);
        return map;
    }

    public int getCode() {
        return code;
    }

    public void setCode(int code) {
        this.code = code;
    }

    public Object getData() {
        return data;
    }

    public void setData(Object data) {
        this.data = data;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}
