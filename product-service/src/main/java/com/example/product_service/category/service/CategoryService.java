package com.example.product_service.category.service;

import com.example.product_service.category.dto.CategoryAdminResponse;
import com.example.product_service.category.dto.CategoryResponse;
import com.example.product_service.category.dto.CreateCategoryRequest;
import com.example.product_service.category.dto.UpdateCategoryRequest;
import com.example.product_service.common.response.ApiResponse;

import java.util.List;
import java.util.UUID;

public interface CategoryService {

    ApiResponse<List<CategoryResponse>> getVisibleCategories();

    ApiResponse<List<CategoryAdminResponse>> getAllCategories();

    ApiResponse<CategoryAdminResponse> createCategory(UUID actorUserId, CreateCategoryRequest request);

    ApiResponse<CategoryAdminResponse> updateCategory(UUID actorUserId, String categoryId, UpdateCategoryRequest request);

    ApiResponse<Void> deleteCategory(UUID actorUserId, String categoryId);

}
