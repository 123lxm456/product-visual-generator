package com.productvisual.common;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import java.util.Map;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<?> business(BusinessException e) {
        return response(e.status(), e.code(), e.getMessage());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, ConstraintViolationException.class,
            IllegalArgumentException.class, org.springframework.web.bind.ServletRequestBindingException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<?> invalid(Exception e) { return response(400, "INVALID_REQUEST", "请求参数无效"); }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<?> upload(Exception e) { return response(413, "UPLOAD_TOO_LARGE", "图片不得超过20MB"); }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    ResponseEntity<?> missing(Exception e) { return response(404, "NOT_FOUND", "资源不存在"); }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    ResponseEntity<?> method(Exception e) { return response(405, "METHOD_NOT_ALLOWED", "请求方法不支持"); }

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    ResponseEntity<?> media(Exception e) { return response(415, "UNSUPPORTED_MEDIA_TYPE", "请求格式不支持"); }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unexpected(Exception e) {
        LOG.error("request_failed type={}", e.getClass().getSimpleName());
        return response(500, "INTERNAL_ERROR", "服务暂时不可用，请凭请求编号联系管理员");
    }

    private ResponseEntity<?> response(int status, String code, String detail) {
        return ResponseEntity.status(status).body(Map.of("error_code", code, "detail", detail,
                "request_id", String.valueOf(MDC.get("requestId"))));
    }
}
