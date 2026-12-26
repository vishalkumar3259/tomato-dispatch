package com.tomato.dispatch.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import java.util.Map;
import org.springframework.http.ResponseEntity;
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
    public ResponseEntity<Map<String, Object>> chat(@RequestBody(required = false) ChatRequest request) {
        String orderId = (request != null) ? request.orderId() : null;
        String message = (request == null || request.message() == null || request.message().isBlank())
                ? "What is my order status?"
                : request.message().trim();

        return ResponseEntity.ok(supportChatService.reply(orderId, message));
    }

    public record ChatRequest(
            @JsonAlias("order_id") String orderId,
            String message
    ) {}
}
