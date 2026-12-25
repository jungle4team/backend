package com.stock.example.tag.controller;

import com.stock.api.common.response.ApiResponse;
import com.stock.example.tag.dto.request.TagCreateRequest;
import com.stock.example.tag.dto.response.TagResponse;
import com.stock.example.tag.service.TagService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/tags")
public class TagController {
    private final TagService service;

    public TagController(TagService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "종목 태그 등록", tags = "태그")
    public ApiResponse<TagResponse> create(@Valid @RequestBody TagCreateRequest request) {
        return new ApiResponse<>(service.create(request));
    }

    @GetMapping("/{id}")
    @Operation(summary = "종목 태그 조회", tags = "태그")
    public ApiResponse<TagResponse> find(@PathVariable("id") Long id) {
        return new ApiResponse<>(service.find(id));
    }
}
