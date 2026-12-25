package com.stock.example.tag.dto.response;

import com.stock.example.tag.entity.Tag;

public record TagResponse(Long id, String name) {
    public static TagResponse from(Tag tag) {
        return new TagResponse(tag.getId(), tag.getName());
    }
}
