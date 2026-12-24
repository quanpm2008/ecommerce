package com.example.product_service.category.service;

import com.example.product_service.category.dto.CategoryAdminResponse;
import com.example.product_service.category.dto.CategoryResponse;
import com.example.product_service.category.dto.CreateCategoryRequest;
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

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
    @Mock VisibleCategoryCache visibleCategoryCache;

    private CategoryServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new CategoryServiceImpl(categoryRepository, productRepository, auditTrail, productSearchOutbox, visibleCategoryCache);
    }

    @Test
    void categoryWriteInvalidatesVisibleCacheOnlyAfterCommit() {
        UUID actorId = UUID.randomUUID();
        Category category = Category.builder().categoryId(UUID.randomUUID())
                .categoryName("Books").status(CategoryStatus.VISIBLE).build();
        when(categoryRepository.existsByCategoryNameIgnoreCase("Books")).thenReturn(false);
        when(categoryRepository.save(any(Category.class))).thenAnswer(invocation -> {
            Category saved = invocation.getArgument(0);
            saved.setCategoryId(category.getCategoryId());
            return saved;
        });
        when(productRepository.countByCategoryId(category.getCategoryId())).thenReturn(0L);

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.createCategory(actorId, CreateCategoryRequest.builder().categoryName("Books").build());

            verify(visibleCategoryCache, never()).invalidate();
            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(TransactionSynchronization::afterCommit);

            verify(visibleCategoryCache).invalidate();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void visibleCategoryCacheHitSkipsDatabaseRead() {
        List<CategoryResponse> cached = List.of(
                CategoryResponse.builder()
                        .categoryId(UUID.randomUUID()).categoryName("Books").status(CategoryStatus.VISIBLE).build());
        when(visibleCategoryCache.get(anyLong())).thenReturn(java.util.Optional.of(cached));

        assertEquals(cached, service.getVisibleCategories().getData());

        verify(categoryRepository, never()).findAllByStatusOrderByCategoryNameAsc(any());
    }

    @Test
    void visibleCategoryCacheMissReadsVisibleCategoriesAndFillsOnlyThatCache() {
        Category category = Category.builder().categoryId(UUID.randomUUID())
                .categoryName("Books").status(CategoryStatus.VISIBLE).build();
        when(visibleCategoryCache.get(anyLong())).thenReturn(java.util.Optional.empty());
        when(categoryRepository.findAllByStatusOrderByCategoryNameAsc(CategoryStatus.VISIBLE))
                .thenReturn(List.of(category));

        assertEquals("Books", service.getVisibleCategories().getData().get(0).getCategoryName());

        verify(visibleCategoryCache).put(any(), anyLong());
        verify(categoryRepository).findAllByStatusOrderByCategoryNameAsc(CategoryStatus.VISIBLE);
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
