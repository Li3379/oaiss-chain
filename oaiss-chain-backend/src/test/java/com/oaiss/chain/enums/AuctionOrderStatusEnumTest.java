package com.oaiss.chain.enums;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("AuctionOrderStatusEnum unit tests")
class AuctionOrderStatusEnumTest {

    @Test
    @DisplayName("fromCode should resolve all known codes")
    void fromCode_shouldResolveKnownCodes() {
        assertEquals(AuctionOrderStatusEnum.PENDING, AuctionOrderStatusEnum.fromCode(0));
        assertEquals(AuctionOrderStatusEnum.PARTIALLY_MATCHED, AuctionOrderStatusEnum.fromCode(1));
        assertEquals(AuctionOrderStatusEnum.FULLY_MATCHED, AuctionOrderStatusEnum.fromCode(2));
        assertEquals(AuctionOrderStatusEnum.CANCELLED, AuctionOrderStatusEnum.fromCode(3));
    }

    @Test
    @DisplayName("fromCode should return null for unknown code")
    void fromCode_shouldReturnNullForUnknownCode() {
        assertNull(AuctionOrderStatusEnum.fromCode(99));
    }

    @Test
    @DisplayName("fromCode should return null for null input")
    void fromCode_shouldReturnNullForNullInput() {
        assertNull(AuctionOrderStatusEnum.fromCode(null));
    }

    @Test
    @DisplayName("isCancellable should be true for PENDING and PARTIALLY_MATCHED")
    void isCancellable_shouldBeTrueForPendingAndPartiallyMatched() {
        assertTrue(AuctionOrderStatusEnum.PENDING.isCancellable());
        assertTrue(AuctionOrderStatusEnum.PARTIALLY_MATCHED.isCancellable());
    }

    @Test
    @DisplayName("isCancellable should be false for FULLY_MATCHED and CANCELLED")
    void isCancellable_shouldBeFalseForFullyMatchedAndCancelled() {
        assertFalse(AuctionOrderStatusEnum.FULLY_MATCHED.isCancellable());
        assertFalse(AuctionOrderStatusEnum.CANCELLED.isCancellable());
    }
}
