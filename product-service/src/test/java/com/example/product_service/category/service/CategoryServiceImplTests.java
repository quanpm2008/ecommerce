package com.example.product_service.category.service;

import com.example.product_service.category.dto.CategoryAdminResponse;
import com.example.product_service.category.entity.Category;
import com.example.product_service.category.enums.CategoryStatus;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.common.AdminAuditTrail;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.search.service.ProductSearchOutbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CategoryServiceImplTests {

    @Mock CategoryRepository categoryRepository;
    @Mock ProductRepository productRepository;
    @Mock AdminAuditTrail auditTrail;
    @Mock ProductSearchOutbox productSearchOutbox;

    private CategoryServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new CategoryServiceImpl(categoryRepository, productRepository, auditTrail, productSearchOutbox);
    }

    @Test
    void getAllCategoriesUsesSingleGroupedProductCountQuery() {
        UUID cat1Id = UUID.randomUUID();
        UUID cat2Id = UUID.randomUUID();
        Category cat1 = Category.builder()
                .categoryId(cat1Id)
                .categoryName("Books")
                .status(CategoryStatus.VISIBLE)
                .build();
        Category cat2 = Category.builder()
                .categoryId(cat2Id)
                .categoryName("Fashion")
                .status(CategoryStatus.HIDDEN)
                .build();

        ProductRepository.CategoryProductCount count1 = mock(ProductRepository.CategoryProductCount.class);
        when(count1.getCategoryId()).thenReturn(cat1Id);
        when(count1.getProductCount()).thenReturn(5L);

        when(categoryRepository.findAllByOrderByCategoryNameAsc()).thenReturn(List.of(cat1, cat2));
        when(productRepository.countProductsGroupedByCategory()).thenReturn(List.of(count1));

        List<CategoryAdminResponse> result = service.getAllCategories().getData();

        assertEquals(2, result.size());
        assertEquals(cat1Id, result.get(0).getCategoryId());
        assertEquals(5L, result.get(0).getProductCount());
        assertEquals(cat2Id, result.get(1).getCategoryId());
        assertEquals(0L, result.get(1).getProductCount());

        verify(productRepository, times(1)).countProductsGroupedByCategory();
        verify(productRepository, never()).countByCategoryId(any());
    }

    @Test
    void getAllCategoriesSkipsProductCountQueryWhenNoCategoriesExist() {
        when(categoryRepository.findAllByOrderByCategoryNameAsc()).thenReturn(List.of());

        List<CategoryAdminResponse> result = service.getAllCategories().getData();

        assertTrue(result.isEmpty());
        verify(productRepository, never()).countProductsGroupedByCategory();
        verify(productRepository, never()).countByCategoryId(any());
    }
}
