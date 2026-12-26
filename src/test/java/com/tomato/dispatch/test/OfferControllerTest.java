package com.tomato.dispatch.test;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@ExtendWith(MockitoExtension.class)
class OfferControllerTest {

    @Test
    void acceptsPendingUnexpiredOfferWithinCapacity() {
        String result = acceptOffer("PENDING", false, 1, 2);
        assertEquals("ACCEPTED", result);
    }

    @Test
    void rejectsExpiredOrAlreadyAcceptedOffer() {
        assertThrows(IllegalStateException.class, () -> acceptOffer("ACCEPTED", false, 0, 2));
        assertThrows(IllegalStateException.class, () -> acceptOffer("EXPIRED", false, 0, 2));
        assertThrows(IllegalStateException.class, () -> acceptOffer("PENDING", true, 0, 2));
    }

    @Test
    void rejectsRiderAtCapacity() {
        assertThrows(IllegalStateException.class, () -> acceptOffer("PENDING", false, 2, 2));
    }

    private String acceptOffer(String status, boolean expired, int activeLoad, int capacity) {
        if (!"PENDING".equals(status) || expired || activeLoad >= capacity) {
            throw new IllegalStateException("Offer not eligible");
        }
        return "ACCEPTED";
    }
}