package com.safefare.fleet.common.error;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.ErrorDetails.FieldErrorDto;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.authorization.AuthorizationDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * Maps every failure to the shared envelope. Never returns SQL, stack traces or
 * internal exception messages; unexpected errors only expose the request id.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Constraint and index names from db/migration/V1__init_fleet_bff_schema.sql mapped to specific codes. */
    private static final Map<String, ErrorCode> CONSTRAINTS = Map.of(
            "uq_users_tenant_email", ErrorCode.EMAIL_TAKEN,
            "uq_users_tenant_phone", ErrorCode.PHONE_TAKEN,
            "uq_roles_code", ErrorCode.ROLE_CODE_TAKEN,
            "uq_menu_items_menu_key", ErrorCode.MENU_KEY_TAKEN,
            "uq_drivers_card", ErrorCode.IC_CARD_TAKEN,
            "uq_devices_terminal", ErrorCode.TERMINAL_NO_TAKEN,
            "fk_users_role_id", ErrorCode.ROLE_IN_USE,
            "fk_menu_items_parent_id", ErrorCode.MENU_HAS_CHILDREN);

    /** SQL Server error numbers: 2627 unique constraint, 2601 unique index, 547 FK/CHECK conflict, 515 NULL. */
    private static final int SQL_UNIQUE_CONSTRAINT = 2627;
    private static final int SQL_UNIQUE_INDEX = 2601;
    private static final int SQL_CONSTRAINT_CONFLICT = 547;
    private static final int SQL_NULL_NOT_ALLOWED = 515;

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApi(ApiException ex) {
        return ErrorResponses.entity(ex.errorCode(), ex.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleBodyValidation(MethodArgumentNotValidException ex) {
        List<FieldErrorDto> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(GlobalExceptionHandler::toDto)
                .toList();
        return ErrorResponses.entity(ErrorCode.VALIDATION_FAILED, ErrorCode.VALIDATION_FAILED.defaultMessage(), errors);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ApiResponse<Void>> handleParameterValidation(HandlerMethodValidationException ex) {
        List<FieldErrorDto> errors = ex.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> new FieldErrorDto(result.getMethodParameter().getParameterName(),
                                error.getDefaultMessage())))
                .toList();
        return ErrorResponses.entity(ErrorCode.VALIDATION_FAILED, ErrorCode.VALIDATION_FAILED.defaultMessage(), errors);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(ConstraintViolationException ex) {
        List<FieldErrorDto> errors = ex.getConstraintViolations().stream()
                .map(v -> new FieldErrorDto(v.getPropertyPath().toString(), v.getMessage()))
                .toList();
        return ErrorResponses.entity(ErrorCode.VALIDATION_FAILED, ErrorCode.VALIDATION_FAILED.defaultMessage(), errors);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    public ResponseEntity<ApiResponse<Void>> handleMalformed(Exception ex) {
        return ErrorResponses.entity(ErrorCode.MALFORMED_REQUEST, ErrorCode.MALFORMED_REQUEST.defaultMessage());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethod(HttpRequestMethodNotSupportedException ex) {
        return ErrorResponses.entity(ErrorCode.METHOD_NOT_ALLOWED, ErrorCode.METHOD_NOT_ALLOWED.defaultMessage());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResource(NoResourceFoundException ex) {
        return ErrorResponses.entity(ErrorCode.NOT_FOUND, ErrorCode.NOT_FOUND.defaultMessage());
    }

    @ExceptionHandler(AuthorizationDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleDenied(AuthorizationDeniedException ex) {
        return ErrorResponses.entity(ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage());
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuthentication(AuthenticationException ex) {
        return ErrorResponses.entity(ErrorCode.UNAUTHENTICATED, ErrorCode.UNAUTHENTICATED.defaultMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleIntegrity(DataIntegrityViolationException ex) {
        String constraint = constraintName(ex);
        ErrorCode code = constraint == null ? null : CONSTRAINTS.get(constraint);
        if (code == null) {
            code = switch (sqlErrorNumber(ex)) {
                case SQL_UNIQUE_CONSTRAINT, SQL_UNIQUE_INDEX -> ErrorCode.DUPLICATE;
                case SQL_CONSTRAINT_CONFLICT -> constraint != null && constraint.startsWith("ck_")
                        ? ErrorCode.INVALID_VALUE : ErrorCode.RESOURCE_IN_USE;
                case SQL_NULL_NOT_ALLOWED -> ErrorCode.INVALID_VALUE;
                default -> ErrorCode.RESOURCE_IN_USE;
            };
        }
        log.warn("Data integrity violation mapped to {} (constraint={})", code, constraint);
        return ErrorResponses.entity(code, code.defaultMessage());
    }

    @ExceptionHandler({DataAccessResourceFailureException.class, CannotCreateTransactionException.class})
    public ResponseEntity<ApiResponse<Void>> handleDatabaseUnavailable(Exception ex) {
        log.error("Database unavailable: {}", ex.getClass().getSimpleName());
        return ErrorResponses.entity(ErrorCode.SERVICE_UNAVAILABLE, ErrorCode.SERVICE_UNAVAILABLE.defaultMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        return ErrorResponses.entity(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage());
    }

    private static FieldErrorDto toDto(FieldError error) {
        return new FieldErrorDto(error.getField(), error.getDefaultMessage());
    }

    private static String constraintName(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof org.hibernate.exception.ConstraintViolationException cve && cve.getConstraintName() != null) {
                return cve.getConstraintName();
            }
        }
        return null;
    }

    private static int sqlErrorNumber(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() != 0) {
                return sql.getErrorCode();
            }
        }
        return 0;
    }
}
