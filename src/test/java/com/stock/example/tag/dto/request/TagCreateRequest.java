package com.stock.example.tag.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record TagCreateRequest(@NotBlank @Size(max = 30) String name) {}
