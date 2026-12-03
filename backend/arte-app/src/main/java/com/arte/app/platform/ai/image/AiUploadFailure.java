package com.arte.app.platform.ai.image;

import com.arte.core.enums.ResultCodeEnum;

/**
 * 图片上传的受控错误，供 HTTP 和异步处理统一映射，不携带文件或供应商响应。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 12:00 ✾
 */
final class AiUploadFailure extends RuntimeException {
    static final String INVALID = "IMAGE_INVALID";
    static final String LIMIT = "IMAGE_LIMIT_EXCEEDED";
    static final String STORAGE = "IMAGE_STORAGE_UNAVAILABLE";
    static final String INTERRUPTED = "IMAGE_UPLOAD_INTERRUPTED";

    final String code;
    final int status;
    final ResultCodeEnum result;

    AiUploadFailure(String code, int status, ResultCodeEnum result) {
        super(code);
        this.code = code;
        this.status = status;
        this.result = result;
    }

    static AiUploadFailure notFound() {
        return new AiUploadFailure("IMAGE_NOT_FOUND", 404, ResultCodeEnum.AI_NOT_FOUND);
    }

    static AiUploadFailure conflict() {
        return new AiUploadFailure("IDEMPOTENCY_CONFLICT", 409, ResultCodeEnum.AI_IDEMPOTENCY_CONFLICT);
    }

    static AiUploadFailure version() {
        return new AiUploadFailure("IMAGE_VERSION_CONFLICT", 409, ResultCodeEnum.AI_VERSION_CONFLICT);
    }

    static AiUploadFailure limit() {
        return new AiUploadFailure(LIMIT, 413, ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED);
    }

    static AiUploadFailure invalid() {
        return new AiUploadFailure(INVALID, 422, ResultCodeEnum.FAIL);
    }

    static AiUploadFailure codecUnavailable() {
        return new AiUploadFailure("IMAGE_CODEC_UNAVAILABLE", 503, ResultCodeEnum.SYSTEM_EXCEPTION);
    }

    static AiUploadFailure documentInvalid() {
        return new AiUploadFailure("DOCUMENT_INVALID", 422, ResultCodeEnum.FAIL);
    }

    static AiUploadFailure documentNoText() {
        return new AiUploadFailure("DOCUMENT_NO_TEXT", 422, ResultCodeEnum.FAIL);
    }

    static AiUploadFailure documentLimit() {
        return new AiUploadFailure("DOCUMENT_LIMIT_EXCEEDED", 413, ResultCodeEnum.AI_INPUT_LIMIT_EXCEEDED);
    }

    static AiUploadFailure storage() {
        return new AiUploadFailure(STORAGE, 503, ResultCodeEnum.SYSTEM_EXCEPTION);
    }

    static AiUploadFailure busy() {
        return new AiUploadFailure("IMAGE_UPLOAD_BUSY", 429, ResultCodeEnum.AI_EXECUTION_LIMIT_EXCEEDED);
    }
}
