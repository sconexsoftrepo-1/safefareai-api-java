package com.safefare.fleet.audit;

import com.safefare.fleet.security.AuthPrincipal;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.common.web.RequestCorrelationFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Writes audit rows inside the caller's transaction. Never stores passwords, tokens or vendor keys:
 * callers pass sanitized snapshots only.
 */
@Service
public class AuditService {

    private static final int MAX_USER_AGENT = 300;

    private final AuditLogRepository repository;
    private final ObjectMapper mapper;

    public AuditService(AuditLogRepository repository, ObjectMapper mapper) {
        this.repository = repository;
        this.mapper = mapper;
    }

    public void record(Long tenantId, Long actorUserId, String action, String entityType, Object entityId,
                       Object before, Object after) {
        HttpServletRequest request = currentRequest();
        String ip = request == null ? null : request.getRemoteAddr();
        String agent = request == null ? null : request.getHeader("User-Agent");
        if (agent != null && agent.length() > MAX_USER_AGENT) {
            agent = agent.substring(0, MAX_USER_AGENT);
        }
        if (tenantId != null && tenantId == AuthPrincipal.ALL_TENANTS) {
            tenantId = null; // an all-tenant read by the Safe-Fare Admin is not about one tenant
        }
        repository.save(new AuditLog(tenantId, actorUserId, action, entityType,
                entityId == null ? null : entityId.toString(), json(before), json(after), ip, agent,
                RequestCorrelationFilter.currentRequestId(), Times.now()));
    }

    private String json(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                ? attrs.getRequest() : null;
    }
}
