package com.zdmj.common.exception;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import java.net.URI;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.databind.exc.ValueInstantiationException;

/**
 * 统一业务异常和请求参数错误的响应，其他 MVC 异常沿用框架 Problem Details。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Object> handleBusinessException(BusinessException ex, WebRequest request) {
        log.warn("业务异常: code={}, message={}", ex.getCode(), ex.getMessage());
        return handleExceptionInternal(
                ex,
                ProblemDetailSupport.of(ex.getErrorCode(), ex.getMessage()),
                new HttpHeaders(),
                ex.getErrorCode().getHttpStatus(),
                request);
    }

    /**
     * 将请求体缺失、JSON 语法错误和字段类型错误统一为参数校验失败。
     *
     * @param ex 请求体读取异常
     * @param headers 框架响应头
     * @param status 框架状态码
     * @param request 当前请求
     * @return 不回显输入和内部类型的错误响应
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(
            @NonNull HttpMessageNotReadableException ex, @NonNull HttpHeaders headers,
            @NonNull HttpStatusCode status, @NonNull WebRequest request) {
        if (ex.getCause() instanceof ValueInstantiationException failure
                && !(failure.getCause() instanceof IllegalArgumentException)) {
            return handleUncaughtException(ex, request);
        }
        String detail = ex.getCause() == null ? "请求体不能为空" : "请求参数类型或格式错误";
        return validationProblem(ex, detail, request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Object> handleConstraintViolationException(
            ConstraintViolationException ex, WebRequest request) {
        String detail = ex.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.joining(", "));
        log.warn("参数校验失败: {}", detail);
        return validationProblem(ex, detail, request);
    }

    /**
     * 返回请求字段绑定及校验错误。
     *
     * @param ex 请求参数绑定异常
     * @param request 当前请求
     * @return 包含字段提示和校验错误码的响应
     */
    @ExceptionHandler(BindException.class)
    public ResponseEntity<Object> handleBindException(BindException ex, WebRequest request) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.isBindingFailure() ? error.getField() + " 格式不正确" : error.getDefaultMessage())
                .collect(Collectors.joining(", "));
        log.warn("参数绑定失败: {}", detail);
        return validationProblem(ex, detail, request);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUncaughtException(Exception ex, WebRequest request) {
        log.error("未捕获异常: ", ex);
        return handleExceptionInternal(
                ex,
                ProblemDetailSupport.of(ErrorCode.SYSTEM_EXCEPTION),
                new HttpHeaders(),
                ErrorCode.SYSTEM_EXCEPTION.getHttpStatus(),
                request);
    }

    /**
     * 统一返回控制器参数绑定及校验错误。
     *
     * @param ex 请求参数校验异常
     * @param headers 框架响应头
     * @param status 框架响应状态
     * @param request 当前请求
     * @return 参数校验错误响应
     */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            @NonNull MethodArgumentNotValidException ex,
            @NonNull HttpHeaders headers,
            @NonNull HttpStatusCode status,
            @NonNull WebRequest request) {
        return handleBindException(ex, request);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            @NonNull HandlerMethodValidationException ex,
            @NonNull HttpHeaders headers,
            @NonNull HttpStatusCode status,
            @NonNull WebRequest request) {
        String detail = ex.getAllErrors().stream()
                .map(error -> error.getDefaultMessage() != null ? error.getDefaultMessage() : error.toString())
                .collect(Collectors.joining(", "));
        log.warn("方法参数校验失败: {}", detail);
        return validationProblem(ex, detail, request);
    }

    @Override
    protected ResponseEntity<Object> createResponseEntity(
            @Nullable Object body,
            @NonNull HttpHeaders headers,
            @NonNull HttpStatusCode statusCode,
            @NonNull WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            applyInstance(problem, request);
            ProblemDetailSupport.attachTraceId(problem);
        }
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.putAll(headers);
        // ErrorResponse 可能给出只读 HttpHeaders.EMPTY
        responseHeaders.setContentType(ProblemDetailSupport.PROBLEM_JSON);
        return new ResponseEntity<>(body, responseHeaders, statusCode);
    }

    private ResponseEntity<Object> validationProblem(Exception ex, String detail, WebRequest request) {
        String message = (detail == null || detail.isBlank())
                ? ErrorCode.VALIDATION_ERROR.getMessage()
                : ErrorCode.VALIDATION_ERROR.getMessage() + ": " + detail;
        return handleExceptionInternal(
                ex,
                ProblemDetailSupport.of(ErrorCode.VALIDATION_ERROR, message),
                new HttpHeaders(),
                ErrorCode.VALIDATION_ERROR.getHttpStatus(),
                request);
    }

    private static void applyInstance(ProblemDetail problem, WebRequest request) {
        URI instance = getInstanceUri(request);
        if (instance != null) {
            problem.setInstance(instance);
        }
    }

    @Nullable
    private static URI getInstanceUri(WebRequest request) {
        if (request instanceof ServletWebRequest servletWebRequest) {
            return URI.create(servletWebRequest.getRequest().getRequestURI());
        }
        return null;
    }
}
