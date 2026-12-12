package com.onlinejudge.common.api;

import org.slf4j.MDC;

public class ApiResponse<T> {

    private boolean success;
    private T data;
    private ApiError error;
    private String traceId;

    public ApiResponse() {
    }

    private ApiResponse(boolean success, T data, ApiError error) {
        this.success = success;
        this.data = data;
        this.error = error;
        this.traceId = MDC.get("traceId");
    }

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(true, data, null);
    }

    public static ApiResponse<Void> ok() {
        return new ApiResponse<>(true, null, null);
    }

    public static <T> ApiResponse<T> fail(String code, String message) {
        return new ApiResponse<>(false, null, new ApiError(code, message));
    }

    public boolean isSuccess() {
        return success;
    }

    public T getData() {
        return data;
    }

    public ApiError getError() {
        return error;
    }

    public String getTraceId() {
        return traceId;
    }

    public void setSuccess(boolean success) {
        this.success = success;
    }

    public void setData(T data) {
        this.data = data;
    }

    public void setError(ApiError error) {
        this.error = error;
    }

    public void setTraceId(String traceId) {
        this.traceId = traceId;
    }

    public record ApiError(String code, String message) {
    }
}
