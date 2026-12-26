package com.tomato.dispatch.test;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OrderStateTransitionTest {

    @Test
    void allowsValidForwardTransitions() {
        assertDoesNotThrow(() -> validateTransition("PLACED", "ACCEPTED"));
        assertDoesNotThrow(() -> validateTransition("ACCEPTED", "READY"));
        assertDoesNotThrow(() -> validateTransition("READY", "PICKED_UP"));
        assertDoesNotThrow(() -> validateTransition("PICKED_UP", "DELIVERED"));
    }

    @Test
    void rejectsSkippingStatesAndBackwardMoves() {
        assertThrows(IllegalStateException.class, () -> validateTransition("PLACED", "DELIVERED"));
        assertThrows(IllegalStateException.class, () -> validateTransition("DELIVERED", "READY"));
        assertThrows(IllegalStateException.class, () -> validateTransition("DELIVERED", "PLACED"));
    }

    private void validateTransition(String from, String to) {
        boolean valid = switch (from + "->" + to) {
            case "PLACED->ACCEPTED", "ACCEPTED->READY", "READY->PICKED_UP", "PICKED_UP->DELIVERED" -> true;
            default -> false;
        };
        if (!valid) {
            throw new IllegalStateException("Invalid transition: " + from + " -> " + to);
        }
    }
}
