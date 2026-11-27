package com.oaiss.chain.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("PageRequest Tests")
class PageRequestTest {

    @Nested
    @DisplayName("Get Offset Tests")
    class GetOffsetTests {

        @Test
        @DisplayName("Should calculate offset for first page")
        void getOffset_WhenFirstPage_ShouldReturnZero() {
            PageRequest request = PageRequest.builder()
                    .pageNum(1)
                    .pageSize(10)
                    .build();

            assertEquals(0L, request.getOffset());
        }

        @Test
        @DisplayName("Should calculate offset for second page")
        void getOffset_WhenSecondPage_ShouldReturnPageSize() {
            PageRequest request = PageRequest.builder()
                    .pageNum(2)
                    .pageSize(10)
                    .build();

            assertEquals(10L, request.getOffset());
        }

        @Test
        @DisplayName("Should calculate offset for large page number")
        void getOffset_WhenLargePageNumber_ShouldCalculateCorrectly() {
            PageRequest request = PageRequest.builder()
                    .pageNum(100)
                    .pageSize(20)
                    .build();

            assertEquals(1980L, request.getOffset());
        }

        @Test
        @DisplayName("Should calculate offset with different page sizes")
        void getOffset_WhenDifferentPageSizes_ShouldCalculateCorrectly() {
            PageRequest request = PageRequest.builder()
                    .pageNum(3)
                    .pageSize(25)
                    .build();

            assertEquals(50L, request.getOffset());
        }
    }

    @Nested
    @DisplayName("To Pageable Tests")
    class ToPageableTests {

        @Test
        @DisplayName("Should convert to Pageable without sorting")
        void toPageable_WhenNoSorting_ShouldCreateUnsortedPageable() {
            PageRequest request = PageRequest.builder()
                    .pageNum(2)
                    .pageSize(15)
                    .build();

            Pageable pageable = request.toPageable();

            assertEquals(1, pageable.getPageNumber());
            assertEquals(15, pageable.getPageSize());
            assertFalse(pageable.getSort().isSorted());
        }

        @Test
        @DisplayName("Should convert to Pageable with ascending sort")
        void toPageable_WhenAscendingSort_ShouldCreateSortedPageable() {
            PageRequest request = PageRequest.builder()
                    .pageNum(1)
                    .pageSize(10)
                    .sortBy("name")
                    .sortOrder("asc")
                    .build();

            Pageable pageable = request.toPageable();

            assertEquals(0, pageable.getPageNumber());
            assertEquals(10, pageable.getPageSize());
            assertTrue(pageable.getSort().isSorted());
            assertEquals(Sort.Direction.ASC, pageable.getSort().getOrderFor("name").getDirection());
        }

        @Test
        @DisplayName("Should convert to Pageable with descending sort")
        void toPageable_WhenDescendingSort_ShouldCreateSortedPageable() {
            PageRequest request = PageRequest.builder()
                    .pageNum(1)
                    .pageSize(10)
                    .sortBy("createdAt")
                    .sortOrder("desc")
                    .build();

            Pageable pageable = request.toPageable();

            assertTrue(pageable.getSort().isSorted());
            assertEquals(Sort.Direction.DESC, pageable.getSort().getOrderFor("createdAt").getDirection());
        }

        @Test
        @DisplayName("Should default to descending sort for unknown order")
        void toPageable_WhenUnknownSortOrder_ShouldDefaultToDescending() {
            PageRequest request = PageRequest.builder()
                    .pageNum(1)
                    .pageSize(10)
                    .sortBy("id")
                    .sortOrder("invalid")
                    .build();

            Pageable pageable = request.toPageable();

            assertEquals(Sort.Direction.DESC, pageable.getSort().getOrderFor("id").getDirection());
        }

        @Test
        @DisplayName("Should handle uppercase sort order")
        void toPageable_WhenUppercaseSortOrder_ShouldWork() {
            PageRequest request = PageRequest.builder()
                    .pageNum(1)
                    .pageSize(10)
                    .sortBy("name")
                    .sortOrder("ASC")
                    .build();

            Pageable pageable = request.toPageable();

            assertEquals(Sort.Direction.ASC, pageable.getSort().getOrderFor("name").getDirection());
        }

        @Test
        @DisplayName("Should handle empty sortBy")
        void toPageable_WhenEmptySortBy_ShouldCreateUnsortedPageable() {
            PageRequest request = PageRequest.builder()
                    .pageNum(1)
                    .pageSize(10)
                    .sortBy("")
                    .sortOrder("asc")
                    .build();

            Pageable pageable = request.toPageable();

            assertFalse(pageable.getSort().isSorted());
        }
    }

    @Nested
    @DisplayName("Static Factory Tests")
    class StaticFactoryTests {

        @Test
        @DisplayName("Should create PageRequest with page and size")
        void of_WhenPageAndSize_ShouldCreatePageRequest() {
            PageRequest request = PageRequest.of(3, 25);

            assertEquals(3, request.getPageNum());
            assertEquals(25, request.getPageSize());
            assertNull(request.getSortBy());
            assertNull(request.getSortOrder());
        }

        @Test
        @DisplayName("Should create PageRequest with sorting")
        void of_WhenWithSorting_ShouldCreateSortedPageRequest() {
            PageRequest request = PageRequest.of(2, 20, "name", "asc");

            assertEquals(2, request.getPageNum());
            assertEquals(20, request.getPageSize());
            assertEquals("name", request.getSortBy());
            assertEquals("asc", request.getSortOrder());
        }
    }
}
