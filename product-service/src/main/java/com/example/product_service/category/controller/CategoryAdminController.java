package com.example.product_service.category.controller;

import com.example.product_service.category.dto.CategoryAdminResponse;
import com.example.product_service.category.dto.CreateCategoryRequest;
import com.example.product_service.category.dto.UpdateCategoryRequest;
import com.example.product_service.category.service.CategoryService;
import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@Tag(name = "6. Categories - Admin", description = "Quản trị danh mục (Admin)")
@RestController
@RequestMapping("/admin/categories")
@RequiredArgsConstructor
public class CategoryAdminController {

    private final CategoryService categoryService;
    private final IdentityClientAdapter identityClientAdapter;

    @Operation(summary = "Xem tất cả danh mục bao gồm cả danh mục ẩn (kèm số lượng sản phẩm)")
    @GetMapping
    public ResponseEntity<ApiResponse<List<CategoryAdminResponse>>> getAllCategories() {
        identityClientAdapter.requirePermission("category:manage");
        ApiResponse<List<CategoryAdminResponse>> response = categoryService.getAllCategories();
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Thêm mới danh mục")
    @PostMapping
    public ResponseEntity<ApiResponse<CategoryAdminResponse>> createCategory(@Valid @RequestBody CreateCategoryRequest request) {
        UUID actor = identityClientAdapter.requirePermission("category:manage");
        ApiResponse<CategoryAdminResponse> response = categoryService.createCategory(actor, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(response);
    }

    @Operation(summary = "Cập nhật tên hoặc ẩn/hiện danh mục")
    @PatchMapping("/{categoryId}")
    public ResponseEntity<ApiResponse<CategoryAdminResponse>> updateCategory(
            @PathVariable String categoryId,
            @Valid @RequestBody UpdateCategoryRequest request) {
        UUID actor = identityClientAdapter.requirePermission("category:manage");
        ApiResponse<CategoryAdminResponse> response = categoryService.updateCategory(actor, categoryId, request);
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "Xóa danh mục (chỉ xóa được khi danh mục chưa gắn với sản phẩm nào)")
    @DeleteMapping("/{categoryId}")
    public ResponseEntity<Void> deleteCategory(@PathVariable String categoryId) {
        UUID actor = identityClientAdapter.requirePermission("category:manage");
        categoryService.deleteCategory(actor, categoryId);
        return ResponseEntity
                .status(HttpStatus.NO_CONTENT)
                .build();
    }
}
