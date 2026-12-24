package com.example.product_service.category.service;

import com.example.product_service.category.dto.CategoryAdminResponse;
import com.example.product_service.category.dto.CategoryResponse;
import com.example.product_service.category.dto.CreateCategoryRequest;
import com.example.product_service.category.dto.UpdateCategoryRequest;
import com.example.product_service.category.entity.Category;
import com.example.product_service.category.enums.CategoryStatus;
import com.example.product_service.category.exception.CategoryInUseException;
import com.example.product_service.category.exception.CategoryNameDuplicateException;
import com.example.product_service.category.repository.CategoryRepository;
import com.example.product_service.common.AdminAuditTrail;
import com.example.product_service.common.response.ApiResponse;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.search.service.ProductSearchOutbox;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;


@Service
@RequiredArgsConstructor
public class CategoryServiceImpl implements CategoryService{

    private final CategoryRepository categoryRepository;

    private final ProductRepository productRepository;

    private final AdminAuditTrail auditTrail;

    private final ProductSearchOutbox productSearchOutbox;

    private final VisibleCategoryCache visibleCategoryCache;

    public ApiResponse<List<CategoryResponse>> getVisibleCategories() {
        long readStartedAtMillis = System.currentTimeMillis();
        var cached = visibleCategoryCache.get(readStartedAtMillis);
        if (cached.isPresent()) {
            return ApiResponse.of(cached.get());
        }

        List<Category> categories = categoryRepository.findAllByStatusOrderByCategoryNameAsc(CategoryStatus.VISIBLE);

        List<CategoryResponse> categoryResponses = categories.stream()
                .map(category -> CategoryResponse.builder()
                        .categoryId(category.getCategoryId())
                        .categoryName(category.getCategoryName())
                        .status(category.getStatus())
                        .build())
                .toList();

        visibleCategoryCache.put(categoryResponses, readStartedAtMillis);
        return ApiResponse.of(categoryResponses);
    }

    @Transactional(readOnly = true)
    public ApiResponse<List<CategoryAdminResponse>> getAllCategories() {

        List<Category> categories = categoryRepository.findAllByOrderByCategoryNameAsc();
        if (categories.isEmpty()) {
            return ApiResponse.of(Collections.emptyList());
        }

        Map<UUID, Long> productCounts = productRepository.countProductsGroupedByCategory().stream()
                .collect(Collectors.toMap(
                        ProductRepository.CategoryProductCount::getCategoryId,
                        ProductRepository.CategoryProductCount::getProductCount,
                        Long::sum
                ));

        List<CategoryAdminResponse> categoryAdminResponses = categories.stream()
                .map(category -> CategoryAdminResponse.builder()
                        .categoryId(category.getCategoryId())
                        .categoryName(category.getCategoryName())
                        .status(category.getStatus())
                        .productCount(productCounts.getOrDefault(category.getCategoryId(), 0L))
                        .build())
                .toList();
        return ApiResponse.of(categoryAdminResponses);
    }

    @Transactional
    public ApiResponse<CategoryAdminResponse> createCategory(UUID actorUserId, CreateCategoryRequest request) {

        String categoryName = request.getCategoryName().trim();

        if (categoryRepository.existsByCategoryNameIgnoreCase(categoryName)) {
            throw new CategoryNameDuplicateException("Tên danh mục đã tồn tại: " + categoryName);
        }

        Category category = Category.builder()
                .categoryName(categoryName)
                .status(request.getStatus() != null ? request.getStatus() : CategoryStatus.VISIBLE)
                .build();

        categoryRepository.save(category);
        invalidateVisibleCategoriesAfterCommit();
        auditTrail.record(actorUserId, AdminAuditTrail.Action.CREATE, AdminAuditTrail.Target.CATEGORY,
                category.getCategoryId(), null, null, auditState(category));

        CategoryAdminResponse categoryAdminResponse = CategoryAdminResponse.builder()
                .categoryId(category.getCategoryId())
                .categoryName(category.getCategoryName())
                .status(category.getStatus())
                .productCount(productRepository.countByCategoryId(category.getCategoryId()))
                .build();

        return ApiResponse.of(categoryAdminResponse);
    }

    @Transactional
    public ApiResponse<CategoryAdminResponse> updateCategory(UUID actorUserId, String categoryId, UpdateCategoryRequest request) {

        UUID id = UUID.fromString(categoryId);

        Category category = categoryRepository.findById(id).orElseThrow(
                () -> new EntityNotFoundException("Không tìm thấy danh mục: " + categoryId)
        );

        if (request.getCategoryName() == null && request.getStatus() == null) {
            throw new IllegalArgumentException("Phải cung cấp ít nhất một trường cần cập nhật");
        }

        Map<String, Object> before = auditState(category);

        if (request.getCategoryName() != null) {
            String categoryName = request.getCategoryName().trim();

            if (categoryRepository.existsByCategoryNameIgnoreCaseAndCategoryIdNot(categoryName, id)) {
                throw new CategoryNameDuplicateException("Tên danh mục đã tồn tại: " + categoryName);
            }

            category.setCategoryName(categoryName);
        }

        if (request.getStatus() != null) {
            category.setStatus(request.getStatus());
        }

        Category updated = categoryRepository.save(category);
        invalidateVisibleCategoriesAfterCommit();
        auditTrail.record(actorUserId, AdminAuditTrail.Action.UPDATE, AdminAuditTrail.Target.CATEGORY,
                updated.getCategoryId(), null, before, auditState(updated));
        productSearchOutbox.enqueueCategoryProducts(updated.getCategoryId(), "CATEGORY_UPDATED");

        CategoryAdminResponse categoryAdminResponse = CategoryAdminResponse.builder()
                .categoryName(updated.getCategoryName())
                .categoryId(updated.getCategoryId())
                .status(updated.getStatus())
                .productCount(productRepository.countByCategoryId(category.getCategoryId()))
                .build();

        return ApiResponse.of(categoryAdminResponse);
    }

    @Transactional
    public ApiResponse<Void> deleteCategory(UUID actorUserId, String categoryId) {

        UUID id = UUID.fromString(categoryId);

        Category category = categoryRepository.findById(id).orElseThrow(
                () -> new EntityNotFoundException("Không tìm thấy danh mục: " + categoryId)
        );


        if (productRepository.existsByCategoryId(category.getCategoryId())) {
            throw new CategoryInUseException("Không thể xóa danh mục đang có sản phẩm");
        }

        categoryRepository.deleteById(id);
        invalidateVisibleCategoriesAfterCommit();
        auditTrail.record(actorUserId, AdminAuditTrail.Action.DELETE, AdminAuditTrail.Target.CATEGORY,
                id, null, auditState(category), null);

        return ApiResponse.of(null);
    }

    private void invalidateVisibleCategoriesAfterCommit() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            visibleCategoryCache.invalidate();
                        }
                    });
        } else {
            visibleCategoryCache.invalidate();
        }
    }

    private static Map<String, Object> auditState(Category category) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("categoryName", category.getCategoryName());
        state.put("status", category.getStatus() == null ? null : category.getStatus().name());
        return state;
    }
}
