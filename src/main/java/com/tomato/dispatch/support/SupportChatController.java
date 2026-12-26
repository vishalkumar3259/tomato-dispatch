package com.tomato.dispatch.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.dispatch.common.ApiException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
public class SupportChatController {

    private final SupportChatService supportChatService;

    public SupportChatController(SupportChatService supportChatService) {
        this.supportChatService = supportChatService;
    }

    @PostMapping("/chat")
    public ResponseEntity<Map<String, Object>> chat(
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody(required = false) ChatRequest request
    ) {
        return handleSupportQuery(jwt, request);
    }

    @PostMapping("/ask")
    public ResponseEntity<Map<String, Object>> ask(
            @AuthenticationPrincipal Jwt jwt,
            @RequestBody(required = false) ChatRequest request
    ) {
        return handleSupportQuery(jwt, request);
    }

    private ResponseEntity<Map<String, Object>> handleSupportQuery(Jwt jwt, ChatRequest request) {
        if (jwt == null || jwt.getSubject() == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing token subject");
        }
        UUID callerId = UUID.fromString(jwt.getSubject());
        String role = jwt.getClaimAsString("role");
        String orderId = (request != null) ? request.orderId() : null;
        String rawQuestion = (request != null) ? request.resolvedMessage() : null;
        String message = (rawQuestion == null || rawQuestion.isBlank())
                ? "What is my order status and is there any delay?"
                : rawQuestion.trim();

        return ResponseEntity.ok(supportChatService.reply(orderId, message, callerId, role));
    }

    public record ChatRequest(
            @JsonAlias({"order_id", "orderId"}) String orderId,
            @JsonAlias({"message", "question", "query"}) String message
    ) {
        String resolvedMessage() {
            return message;
        }
    }
}
