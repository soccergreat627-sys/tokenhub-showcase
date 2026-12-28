package com.tokenhub.common;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tokenhub.config.MaxBodyFilter;
import com.tokenhub.controller.ChatController;
import com.tokenhub.upstream.UpstreamException;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 只管 /v1 的接口：错误用 OpenAI 的格式 {"error": {message, type, code, request_id}}，SDK 才认得。 */
@Slf4j
@RestControllerAdvice(assignableTypes = ChatController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class V1ErrorHandler {

    public record OpenAiError(ErrorBody error) {
        public record ErrorBody(String message, String type, String code,
                                @JsonProperty("request_id") String requestId) {}
    }

    @ExceptionHandler(RateLimitedException.class)
    public ResponseEntity<OpenAiError> tooFast(RateLimitedException e, HttpServletRequest http) {
        // Build once. A first overload burst must not trigger lazy HttpHeaders iterator
        // loading on every carrier while copying an already-built response.
        return respond(e.getStatus(), typeOf(e.getStatus()), e.getCode().toLowerCase(java.util.Locale.ROOT),
                e.getMessage(), http, e.getRetryAfterSeconds());
    }

    @ExceptionHandler(BizException.class)
    public ResponseEntity<OpenAiError> biz(BizException e, HttpServletRequest http) {
        if (e instanceof com.tokenhub.billing.ReservationService.DuplicateRequest duplicate)
            http.setAttribute(ChatController.REQUEST_ID_ATTR,duplicate.original);
        return respond(e.getStatus(), typeOf(e.getStatus()), e.getCode().toLowerCase(), e.getMessage(), http);
    }

    /** 成员只知道"模型那边出了什么事"，不告诉他是哪家上游。请求自己写错时例外：把上游说的原因转给他，他才知道改哪里。 */
    @ExceptionHandler(UpstreamException.class)
    public ResponseEntity<OpenAiError> upstream(UpstreamException e, HttpServletRequest http) {
        if (e.isRequestFault()) {                                            // 回 400，SDK 才不会白白重试
            String reason = e.getUpstreamMessage() == null ? "the model rejected this request" : e.getUpstreamMessage();
            return respond(HttpStatus.BAD_REQUEST, "invalid_request_error", "upstream_rejected", reason, http);
        }
        return switch (e.getKind()) {
            case LOCAL_TIMEOUT -> respond(HttpStatus.GATEWAY_TIMEOUT, "gateway_timeout", "gateway_timeout", "deadline elapsed before sending the request", http);
            case TIMEOUT, STALLED -> respond(HttpStatus.GATEWAY_TIMEOUT, "upstream_timeout", "upstream_timeout", "the model did not answer in time", http);
            case UNREACHABLE -> respond(HttpStatus.BAD_GATEWAY, "upstream_unreachable", "upstream_unreachable", "the model is temporarily unreachable", http);
            case BAD_STATUS, BAD_RESPONSE, BROKEN -> respond(HttpStatus.BAD_GATEWAY, "upstream_error", "upstream_error", "the model returned an error", http);
        };
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<OpenAiError> malformed(HttpMessageNotReadableException e, HttpServletRequest http) {
        if (e.getMostSpecificCause() instanceof MaxBodyFilter.BodyTooLargeException tooLarge) {
            return respond(HttpStatus.CONTENT_TOO_LARGE, "invalid_request_error", "request_too_large", tooLarge.getMessage(), http);
        }
        return respond(HttpStatus.BAD_REQUEST, "invalid_request_error", "malformed_request", "request body is not valid JSON", http);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<OpenAiError> notSentAsJson(HttpMediaTypeNotSupportedException e, HttpServletRequest http) {
        return respond(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "invalid_request_error", "unsupported_media_type", "send the body as Content-Type: application/json", http);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<OpenAiError> unexpected(Exception e, HttpServletRequest http) {
        log.error("unhandled error on {}", http.getRequestURI(), e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, "server_error", "internal_error", "internal error", http);
    }

    private static String typeOf(HttpStatus status) {
        return switch (status) {
            case BAD_REQUEST -> "invalid_request_error";
            case UNAUTHORIZED -> "authentication_error";
            case PAYMENT_REQUIRED -> "insufficient_credit";
            case FORBIDDEN -> "permission_denied";
            case NOT_FOUND -> "model_not_found";
            case CONFLICT -> "idempotency_conflict";
            case TOO_MANY_REQUESTS -> "rate_limit_error";
            case SERVICE_UNAVAILABLE -> "no_route";
            default -> "server_error";
        };
    }

    private static ResponseEntity<OpenAiError> respond(HttpStatus status, String type, String code, String message,
                                                       HttpServletRequest http) {
        return respond(status, type, code, message, http, null);
    }

    private static ResponseEntity<OpenAiError> respond(HttpStatus status, String type, String code, String message,
                                                       HttpServletRequest http, Long retryAfter) {
        String requestId = (String) http.getAttribute(ChatController.REQUEST_ID_ATTR);
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON);                      // 写死：流式的客户端会说"我只收事件流"，不写死就变成 406 了
        if (retryAfter != null) {
            builder.header("Retry-After", Long.toString(retryAfter));
        }
        if (requestId != null) {
            builder.header("X-Request-Id", requestId);
        }
        return builder.body(new OpenAiError(new OpenAiError.ErrorBody(message, type, code, requestId)));
    }
}